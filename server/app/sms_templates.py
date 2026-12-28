"""Authenticated, revision-checked template configuration for the current user."""
from fastapi import APIRouter, Depends, HTTPException, Response

from .accounts import account_transaction, key_cipher
from .security import Identity, authenticate
from .sms_template_models import MAX_REVISION, ProfileSnapshot, ProfileUpdate

router = APIRouter(prefix="/v1", tags=["SMS template profiles"])


def load_profile(cursor, user_id: str) -> ProfileSnapshot:
    cursor.execute(
        "SELECT Revision,SchemaVersion,PayloadCipher FROM finance.UserSmsTemplateProfile "
        "WITH (UPDLOCK,HOLDLOCK) WHERE UserId=?", user_id
    )
    row = cursor.fetchone()
    if row is None:
        return ProfileSnapshot(revision=0, configured=False, templates=[])
    profile = ProfileSnapshot.model_validate_json(key_cipher().decrypt(bytes(row[2])))
    if profile.revision != row[0] or profile.schema_version != row[1] or not profile.configured:
        raise ValueError("Stored profile metadata mismatch")
    return profile


def read_catalog(cursor):
    cursor.execute("SELECT BankCode,DisplayNameFa FROM finance.Bank ORDER BY BankCode")
    return {"banks": [{"bank_code": row[0], "display_name_fa": row[1]} for row in cursor.fetchall()]}


@router.get("/sms-template-catalog")
def catalog(response: Response, identity: Identity = Depends(authenticate)):
    response.headers["Cache-Control"] = "no-store"
    with account_transaction(identity) as cursor:
        return read_catalog(cursor)


@router.get("/sms-template-profile", response_model=ProfileSnapshot)
def get_profile(response: Response, identity: Identity = Depends(authenticate)):
    response.headers["Cache-Control"] = "no-store"
    with account_transaction(identity) as cursor:
        return load_profile(cursor, str(identity.user_id))


@router.put("/sms-template-profile", response_model=ProfileSnapshot)
def replace_profile(payload: ProfileUpdate, response: Response, identity: Identity = Depends(authenticate)):
    response.headers["Cache-Control"] = "no-store"
    user_id = str(identity.user_id)
    with account_transaction(identity) as cursor:
        return save_profile(cursor, user_id, str(identity.device_id), payload)


def save_profile(cursor, user_id: str, device_id: str | None, payload: ProfileUpdate) -> ProfileSnapshot:
    via = "DEVICE" if device_id is not None else "WEB"
    current = load_profile(cursor, user_id)
    if current.revision != payload.expected_revision:
        raise HTTPException(409, "Template profile has changed; load the latest revision")
    if current.revision == MAX_REVISION:
        raise HTTPException(409, "Template profile revision exhausted")
    cursor.execute("SELECT BankCode FROM finance.Bank")
    known = {row[0] for row in cursor.fetchall()}
    if any(template.bank_code not in known for template in payload.templates):
        raise HTTPException(422, "Unknown bank in template profile")
    if current.configured and current.templates == payload.templates:
        return current  # A no-op save need not invalidate device caches.
    updated = ProfileSnapshot(revision=current.revision + 1, configured=True, templates=payload.templates)
    encrypted = key_cipher().encrypt(updated.model_dump_json().encode("utf-8"))
    if current.configured:
        cursor.execute(
            "UPDATE finance.UserSmsTemplateProfile SET Revision=?,SchemaVersion=?,PayloadCipher=?,"
            "UpdatedByDeviceId=?,UpdatedVia=?,UpdatedAtUtc=SYSUTCDATETIME() WHERE UserId=? AND Revision=?",
            updated.revision, updated.schema_version, encrypted, device_id, via, user_id, current.revision
        )
        if cursor.rowcount != 1:
            raise HTTPException(409, "Template profile has changed; reload")
    else:
        cursor.execute(
            "INSERT INTO finance.UserSmsTemplateProfile(UserId,Revision,SchemaVersion,PayloadCipher,UpdatedByDeviceId,UpdatedVia)"
            " VALUES (?,?,?,?,?,?)", user_id, updated.revision, updated.schema_version, encrypted, device_id, via
        )
    return updated
