"""User-confirmed account association; never infer identity from a masked hint."""
import logging
from contextlib import closing, contextmanager
from datetime import datetime, timedelta, timezone
from uuid import UUID

from cryptography.fernet import Fernet
from fastapi import APIRouter, Depends, HTTPException, Query
from pydantic import BaseModel, ConfigDict, Field, field_validator

from .config import config
from .db import connect
from .security import Identity, authenticate

router = APIRouter(prefix="/v1")
logger = logging.getLogger(__name__)


class AccountCreate(BaseModel):
    model_config = ConfigDict(extra="forbid")
    account_id: UUID
    bank_code: str = Field(pattern=r"^[A-Z]{2,32}$")
    label: str = Field(min_length=1, max_length=32)

    @field_validator("label", mode="before")
    @classmethod
    def clean_label(cls, value):
        return value.strip() if isinstance(value, str) else value


class AccountConfirmation(BaseModel):
    model_config = ConfigDict(extra="forbid")
    confirmed_occurred_at_utc: datetime | None = None
    expected_revision: int | None = Field(default=None, ge=0, le=2**63-1, strict=True)

    @field_validator("confirmed_occurred_at_utc")
    @classmethod
    def validate_time(cls, value):
        if value is not None and (value.tzinfo is None or value.utcoffset() is None):
            raise ValueError("Timezone-aware timestamp required")
        return value


class AccountCorrection(BaseModel):
    model_config = ConfigDict(extra="forbid")
    expected_account_id: UUID
    expected_revision: int = Field(ge=0, le=2**63-1, strict=True)
    destination_account_id: UUID | None


def normalized_time(value):
    """Match DATETIME2(3) precision before comparisons; never order by ingest time."""
    if value is None:
        return None
    if value.tzinfo is not None:
        try:
            value = value.astimezone(timezone.utc).replace(tzinfo=None)
        except (OverflowError, ValueError):
            raise HTTPException(422, "Invalid confirmed timestamp") from None
    if value > datetime.now(timezone.utc).replace(tzinfo=None) + timedelta(minutes=5):
        raise HTTPException(422, "Confirmed timestamp is in the future")
    return value.replace(microsecond=(value.microsecond // 1000) * 1000)


def utc_output(value):
    return value.replace(tzinfo=timezone.utc) if value is not None else None


def key_cipher():
    return Fernet(config()[2].encode("ascii"))


def decrypt(cipher, value):
    return cipher.decrypt(bytes(value)).decode("utf-8") if value is not None else None


def masked_hint(value):
    if not value:
        return None
    digits = "".join(c for c in value if c.isdecimal())
    return "****" + digits[-4:] if len(digits) >= 4 else None


@contextmanager
def account_transaction(identity):
    """Serialize writes per device/account and reject revoked devices on every route."""
    try:
        with closing(connect()) as connection:
            try:
                cursor = connection.cursor()
                cursor.execute("SET TRANSACTION ISOLATION LEVEL SERIALIZABLE")
                cursor.execute(
                    "SELECT 1 FROM finance.Device WITH (UPDLOCK,HOLDLOCK) "
                    "WHERE DeviceId=? AND UserId=? AND RevokedAtUtc IS NULL",
                    str(identity.device_id), str(identity.user_id)
                )
                if cursor.fetchone() is None:
                    raise HTTPException(403, "Device not registered or revoked")
                yield cursor
                connection.commit()
            except Exception:
                connection.rollback()
                raise
    except HTTPException:
        raise
    except Exception:
        # Never log identifiers, decrypted labels, hints, or financial data.
        logger.error("Account transaction failed")
        raise HTTPException(503, "Temporary database failure") from None


@router.post("/accounts")
def create_account(payload: AccountCreate, identity: Identity = Depends(authenticate)):
    user_id = str(identity.user_id)
    account_id = str(payload.account_id)
    with account_transaction(identity) as cursor:
        cipher = key_cipher()
        cursor.execute(
            "SELECT UserId,BankCode,LabelCipher FROM finance.Account WITH (UPDLOCK,HOLDLOCK) WHERE AccountId=?",
            account_id
        )
        existing = cursor.fetchone()
        if existing is not None:
            if str(existing[0]).lower() != user_id:
                raise HTTPException(409, "Account identifier unavailable")
            if existing[1] != payload.bank_code or decrypt(cipher, existing[2]) != payload.label:
                raise HTTPException(409, "Account identifier already used")
            return {"account_id": account_id, "status": "existing"}
        cursor.execute("SELECT 1 FROM finance.Bank WHERE BankCode=?", payload.bank_code)
        if cursor.fetchone() is None:
            raise HTTPException(422, "Unknown bank")
        cursor.execute(
            "INSERT INTO finance.Account(AccountId,UserId,BankCode,LabelCipher) VALUES (?,?,?,?)",
            account_id, user_id, payload.bank_code, cipher.encrypt(payload.label.encode("utf-8"))
        )
        return {"account_id": account_id, "status": "created"}


@router.get("/accounts")
def list_accounts(limit: int = Query(100, ge=1, le=200), after: UUID | None = None,
                  identity: Identity = Depends(authenticate)):
    with account_transaction(identity) as cursor:
        sql = """
            SELECT TOP (?) a.AccountId,a.BankCode,a.LabelCipher,b.BalanceIrr,b.AsOfUtc,
                b.HasConflict,t.EventId,t.AccountConfirmedAtUtc
            FROM finance.Account a
            LEFT JOIN finance.AccountBalance b ON b.AccountId=a.AccountId
            LEFT JOIN finance.SmsTransaction t ON t.TransactionId=b.SourceTransactionId
            WHERE a.UserId=?
        """
        params = [limit + 1, str(identity.user_id)]
        if after is not None:
            sql += " AND a.AccountId>?"
            params.append(str(after))
        cursor.execute(sql + " ORDER BY a.AccountId", *params)
        rows = cursor.fetchall()
        cipher = key_cipher()
        items = []
        for row in rows[:limit]:
            status = "NO_BALANCE" if row[3] is None else (
                "CONFLICT" if row[5] else "CONFIRMED_SMS" if row[7] is not None else "UNCONFIRMED"
            )
            items.append({
                "account_id": str(row[0]).lower(), "bank_code": row[1],
                "label": decrypt(cipher, row[2]), "balance_status": status,
                "balance_irr": row[3] if status == "CONFIRMED_SMS" else None,
                "as_of_utc": utc_output(row[4]),
                "source_event_id": str(row[6]).lower() if row[6] is not None else None,
            })
        return {"accounts": items, "next_cursor": items[-1]["account_id"] if len(rows) > limit else None}


@router.get("/transactions")
def list_transactions(limit: int = Query(50, ge=1, le=200), before: UUID | None = None,
                      unassigned_only: bool = False, identity: Identity = Depends(authenticate)):
    """Read metadata for review only; never return raw SMS or full account hints."""
    user_id = str(identity.user_id)
    with account_transaction(identity) as cursor:
        sql = """
            SELECT TOP (?) EventId,BankCode,Direction,AmountIrr,BalanceIrr,OccurredAtUtc,
                OccurredAtJalali,TimestampSource,ReceivedAtUtc,ParseStatus,AccountId,
                AccountHintCipher,AccountConfirmedOccurredAtUtc,AssignmentRevision,AccountConfirmedAtUtc
            FROM finance.SmsTransaction WHERE UserId=?
        """
        params = [limit + 1, user_id]
        if before is not None:
            cursor.execute("SELECT TransactionId FROM finance.SmsTransaction WHERE UserId=? AND EventId=?",
                           user_id, str(before))
            row = cursor.fetchone()
            if row is None:
                raise HTTPException(404, "Cursor not found")
            sql += " AND TransactionId<?"
            params.append(row[0])
        if unassigned_only:
            sql += " AND AccountId IS NULL"
        cursor.execute(sql + " ORDER BY TransactionId DESC", *params)
        rows = cursor.fetchall()
        cipher = key_cipher()
        items = [{
            "event_id": str(row[0]).lower(), "bank_code": row[1], "direction": row[2],
            "amount_irr": row[3], "balance_irr": row[4], "occurred_at_utc": utc_output(row[5]),
            "occurred_at_jalali": row[6], "timestamp_source": row[7],
            "received_at_utc": utc_output(row[8]), "parse_status": row[9],
            "account_id": str(row[10]).lower() if row[10] is not None else None,
            "account_hint": masked_hint(decrypt(cipher, row[11])),
            "confirmed_occurred_at_utc": utc_output(row[12]),
            "assignment_revision": row[13], "account_confirmed": row[14] is not None,
        } for row in rows[:limit]]
        return {"transactions": items, "next_cursor": items[-1]["event_id"] if len(rows) > limit else None}


def update_balance(cursor, account_id, transaction_id, balance, occurred):
    if balance is None:
        return "no_balance"
    if occurred is None:
        return "no_confirmed_time"
    cursor.execute(
        "SELECT SourceTransactionId,BalanceIrr,AsOfUtc,HasConflict "
        "FROM finance.AccountBalance WITH (UPDLOCK,HOLDLOCK) WHERE AccountId=?", account_id
    )
    previous = cursor.fetchone()
    if previous is None:
        cursor.execute(
            "INSERT INTO finance.AccountBalance(AccountId,SourceTransactionId,BalanceIrr,AsOfUtc) VALUES (?,?,?,?)",
            account_id, transaction_id, balance, occurred
        )
        return "updated"
    if occurred < previous[2]:
        return "ignored_older"
    if occurred == previous[2]:
        if previous[1] != balance:
            if not previous[3]:
                cursor.execute(
                    "UPDATE finance.AccountBalance SET HasConflict=1,UpdatedAtUtc=SYSUTCDATETIME() WHERE AccountId=?",
                    account_id
                )
            return "conflict"
        return "conflict" if previous[3] else "unchanged"
    cursor.execute(
        "UPDATE finance.AccountBalance SET SourceTransactionId=?,BalanceIrr=?,AsOfUtc=?,"
        "HasConflict=0,UpdatedAtUtc=SYSUTCDATETIME() WHERE AccountId=?",
        transaction_id, balance, occurred, account_id
    )
    return "updated"


@router.post("/accounts/{account_id}/transactions/{event_id}/confirm")
def confirm_transaction(account_id: UUID, event_id: UUID, payload: AccountConfirmation,
                        identity: Identity = Depends(authenticate)):
    user_id = str(identity.user_id)
    account = str(account_id)
    event = str(event_id)
    requested = normalized_time(payload.confirmed_occurred_at_utc)
    with account_transaction(identity) as cursor:
        # Lock order: active device, account, event, snapshot. All writes are atomic.
        cursor.execute(
            "SELECT BankCode FROM finance.Account WITH (UPDLOCK,HOLDLOCK) WHERE AccountId=? AND UserId=?",
            account, user_id
        )
        destination = cursor.fetchone()
        if destination is None:
            raise HTTPException(404, "Account not found")
        cursor.execute("""
            SELECT TransactionId,AccountId,BankCode,ParseStatus,BalanceIrr,OccurredAtUtc,
                TimestampSource,AccountConfirmedOccurredAtUtc,AssignmentRevision,AccountConfirmedAtUtc
            FROM finance.SmsTransaction WITH (UPDLOCK,HOLDLOCK) WHERE UserId=? AND EventId=?
        """, user_id, event)
        row = cursor.fetchone()
        if row is None:
            raise HTTPException(404, "Transaction not found")
        if row[1] is not None and str(row[1]).lower() != account:
            raise HTTPException(409, "Transaction is already assigned to another account")
        if row[2] != destination[0] or row[3] != "PARSED":
            raise HTTPException(409, "Transaction is not eligible for this account")
        if payload.expected_revision is not None and payload.expected_revision != row[8]:
            raise HTTPException(409, "Assignment changed; refresh transaction")
        if payload.expected_revision is None and row[1] is None and row[8] != 0:
            raise HTTPException(409, "Assignment revision required; refresh transaction")
        existing_time = row[7]
        if existing_time is not None:
            if requested is not None and requested != existing_time:
                raise HTTPException(409, "Confirmed timestamp cannot be silently changed")
            occurred = existing_time
        else:
            occurred = requested
            if occurred is None and row[6] == "BANK":
                occurred = normalized_time(row[5])
        changed = row[1] is None or row[9] is None or existing_time != occurred
        revision = row[8] + int(changed)
        cursor.execute("""
            UPDATE finance.SmsTransaction SET AccountId=?,
                AccountConfirmedAtUtc=COALESCE(AccountConfirmedAtUtc,SYSUTCDATETIME()),
                AccountConfirmedOccurredAtUtc=?, AssignmentRevision=?
            WHERE TransactionId=? AND UserId=?
        """, account, occurred, revision, row[0], user_id)
        action = update_balance(cursor, account, row[0], row[4], occurred)
        return {"account_id": account, "event_id": event, "status": "confirmed",
                "balance_action": action, "confirmed_occurred_at_utc": utc_output(occurred),
                "assignment_revision": revision}


def rebuild_confirmed_balance(cursor, account_id, user_id):
    """Assumes the account is locked and its snapshot has been removed.
    Recompute from the surviving explicitly confirmed events, not receipt time.
    """
    eligible = """
        FROM finance.SmsTransaction WITH (UPDLOCK,HOLDLOCK)
        WHERE AccountId=? AND UserId=? AND ParseStatus='PARSED'
            AND AccountConfirmedAtUtc IS NOT NULL AND AccountConfirmedOccurredAtUtc IS NOT NULL
            AND BalanceIrr IS NOT NULL
    """
    cursor.execute(
        "SELECT TOP (1) TransactionId,BalanceIrr,AccountConfirmedOccurredAtUtc " +
        eligible + " ORDER BY AccountConfirmedOccurredAtUtc DESC,TransactionId DESC",
        account_id, user_id
    )
    latest = cursor.fetchone()
    if latest is None:
        return "NO_BALANCE"
    cursor.execute(
        "SELECT TOP (1) 1 " + eligible +
        " AND AccountConfirmedOccurredAtUtc=? AND BalanceIrr<>?",
        account_id, user_id, latest[2], latest[1]
    )
    conflict = cursor.fetchone() is not None
    cursor.execute("""
        INSERT INTO finance.AccountBalance(AccountId,SourceTransactionId,BalanceIrr,AsOfUtc,HasConflict)
        VALUES (?,?,?,?,?)
    """, account_id, latest[0], latest[1], latest[2], conflict)
    return "CONFLICT" if conflict else "CONFIRMED_SMS"


@router.post("/transactions/{event_id}/correct-account")
def correct_transaction_account(event_id: UUID, payload: AccountCorrection,
                                identity: Identity = Depends(authenticate)):
    user_id = str(identity.user_id)
    source = str(payload.expected_account_id)
    target = str(payload.destination_account_id) if payload.destination_account_id is not None else None
    event = str(event_id)
    if source == target:
        raise HTTPException(422, "Destination must differ from current account")
    affected = sorted([source] + ([target] if target is not None else []))
    with account_transaction(identity) as cursor:
        # All account mutations lock accounts before events; lock both in a stable order.
        banks = {}
        for account in affected:
            cursor.execute("""
                SELECT BankCode FROM finance.Account WITH (UPDLOCK,HOLDLOCK)
                WHERE AccountId=? AND UserId=?
            """, account, user_id)
            found = cursor.fetchone()
            if found is None:
                raise HTTPException(404, "Account not found")
            banks[account] = found[0]
        cursor.execute("""
            SELECT TransactionId,AccountId,BankCode,ParseStatus,AccountConfirmedAtUtc,
                AccountConfirmedOccurredAtUtc,AssignmentRevision
            FROM finance.SmsTransaction WITH (UPDLOCK,HOLDLOCK)
            WHERE UserId=? AND EventId=?
        """, user_id, event)
        row = cursor.fetchone()
        if row is None:
            raise HTTPException(404, "Transaction not found")
        if row[1] is None or str(row[1]).lower() != source or row[6] != payload.expected_revision:
            raise HTTPException(409, "Assignment changed; refresh transaction")
        if row[3] != "PARSED" or row[4] is None or row[2] != banks[source] or (
                target is not None and row[2] != banks[target]):
            raise HTTPException(409, "Transaction is not eligible for correction")
        # Remove snapshots first: composite FK prevents moving their source otherwise.
        # All deletes, assignment, rebuilds and audit insert share the same transaction.
        for account in affected:
            cursor.execute("DELETE FROM finance.AccountBalance WHERE AccountId=?", account)
        revision = row[6] + 1
        cursor.execute("""
            UPDATE finance.SmsTransaction SET AccountId=?,
                AccountConfirmedAtUtc=CASE WHEN ?=1 THEN SYSUTCDATETIME() ELSE NULL END,
                AccountConfirmedOccurredAtUtc=?, AssignmentRevision=?
            WHERE TransactionId=? AND UserId=?
        """, target, int(target is not None), row[5] if target is not None else None, revision, row[0], user_id)
        cursor.execute("""
            INSERT INTO finance.AccountCorrectionAudit
                (TransactionId,AssignmentRevision,UserId,DeviceId,PreviousAccountId,DestinationAccountId,
                 PreviousConfirmedOccurredAtUtc)
            VALUES (?,?,?,?,?,?,?)
        """, row[0], revision, user_id, str(identity.device_id), source, target, row[5])
        statuses = {account: rebuild_confirmed_balance(cursor, account, user_id) for account in affected}
        return {"event_id": event, "account_id": target, "status": "corrected",
                "assignment_revision": revision, "account_balance_statuses": statuses}
