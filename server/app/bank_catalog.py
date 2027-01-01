"""Shared catalog plus user-owned banks, with identical access checks on all write paths."""
import secrets
import string
import unicodedata

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field, field_validator

MAX_PRIVATE_BANKS = 50


def normalized_name(value: str) -> str:
    return " ".join(unicodedata.normalize("NFKC", value).replace("ي", "ی").replace("ك", "ک").split())


class PrivateBankCreate(BaseModel):
    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    display_name_fa: str = Field(min_length=2, max_length=80)

    @field_validator("display_name_fa")
    @classmethod
    def safe_name(cls, value):
        value = normalized_name(value)
        if not 2 <= len(value) <= 80 or not any(c.isalpha() for c in value):
            raise ValueError("Invalid bank name")
        if any(not (c.isalpha() or c in " -‌()" or c.isdecimal()) for c in value):
            raise ValueError("Invalid bank name")
        # A bank label is not an account number or a message sample.
        if sum(c.isdecimal() for c in value) > 3:
            raise ValueError("Bank names must not contain account details")
        return value


def bank_is_visible(cursor, user_id: str, bank_code: str) -> bool:
    cursor.execute(
        "SELECT 1 FROM finance.Bank WHERE BankCode=? AND (OwnerUserId IS NULL OR OwnerUserId=?)",
        bank_code, user_id
    )
    return cursor.fetchone() is not None


def read_catalog(cursor, user_id: str):
    cursor.execute(
        "SELECT BankCode,DisplayNameFa,OwnerUserId FROM finance.Bank "
        "WHERE OwnerUserId IS NULL OR OwnerUserId=? ORDER BY BankCode", user_id
    )
    return {"banks": [{"bank_code": row[0], "display_name_fa": row[1],
                       "is_private": row[2] is not None} for row in cursor.fetchall()]}


def create_private_bank(cursor, user_id: str, payload: PrivateBankCreate):
    # Serialize creations for this user, not across unrelated accounts.
    cursor.execute("SELECT UserId FROM finance.AppUser WITH (UPDLOCK,HOLDLOCK) WHERE UserId=?", user_id)
    if cursor.fetchone() is None:
        raise HTTPException(403, "User unavailable")
    visible = read_catalog(cursor, user_id)["banks"]
    name = payload.display_name_fa
    if any(normalized_name(b["display_name_fa"]).casefold() == name.casefold() for b in visible):
        raise HTTPException(409, "Bank name already exists")
    if sum(b["is_private"] for b in visible) >= MAX_PRIVATE_BANKS:
        raise HTTPException(422, "Private bank limit reached")
    code = "CUSTOM" + "".join(secrets.choice(string.ascii_uppercase) for _ in range(26))
    cursor.execute("INSERT INTO finance.Bank(BankCode,DisplayNameFa,OwnerUserId) VALUES (?,?,?)",
                   code, name, user_id)
    return {"bank_code": code, "display_name_fa": name, "is_private": True}
