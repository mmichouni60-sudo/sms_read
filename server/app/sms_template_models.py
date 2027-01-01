"""Versioned declarative SMS template profiles. No executable user input."""
import re
import unicodedata
from typing import Literal
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator

SCHEMA_VERSION = 1
MAX_REVISION = 2**53 - 1  # Exact JSON integer in browser and Android clients.
MAX_TEMPLATES = 50
TOKEN = re.compile(r"\{(amount|balance|account|date)\}")
DATE_LAYOUTS = Literal[
    "JALALI_FULL_SPACE", "JALALI_FULL_DASH", "JALALI_SHORT_YEAR_DASH",
    "JALALI_MONTH_DAY_DASH", "JALALI_MONTH_DAY_UNDERSCORE", "JALALI_COMPACT_MONTH_DAY_DASH",
]


def normalized(text: str) -> str:
    return unicodedata.normalize("NFKC", text).replace("ي", "ی").replace("ك", "ک").casefold()


class SmsTemplate(BaseModel):
    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    template_id: UUID
    bank_code: str = Field(pattern=r"^[A-Z]{2,32}$")
    sender: str = Field(min_length=1, max_length=64, pattern=r"^[A-Za-z0-9+._ -]+$")
    direction: Literal["DEPOSIT", "WITHDRAWAL"]
    unit: Literal["RIAL", "TOMAN"]
    pattern: str = Field(min_length=12, max_length=1024)
    date_layout: DATE_LAYOUTS | None = None
    enabled: bool = Field(default=True, strict=True)

    @field_validator("sender")
    @classmethod
    def exact_sender(cls, value):
        if value != value.strip() or not any(ch.isalnum() for ch in value):
            raise ValueError("An exact, nonempty sender identifier is required")
        return value

    @model_validator(mode="after")
    def safe_pattern(self):
        pattern = self.pattern
        if pattern != pattern.strip() or pattern.count("\n") > 15:
            raise ValueError("Use a bounded full-message template")
        if any(unicodedata.category(ch).startswith("C") and ch not in ("\n", "\u200c") for ch in pattern):
            raise ValueError("Control characters are not allowed in templates")
        matches = list(TOKEN.finditer(pattern))
        names = [match[1] for match in matches]
        literal = TOKEN.sub("", pattern)
        if "{" in literal or "}" in literal:
            raise ValueError("Only supported placeholders may appear between braces")
        if len(names) != len(set(names)) or not {"amount", "balance"} <= set(names):
            raise ValueError("Amount and balance are required once; placeholders must be unique")
        if any(a.end() == b.start() for a, b in zip(matches, matches[1:])):
            raise ValueError("Placeholders require literal separators")
        if ("date" in names) != (self.date_layout is not None):
            raise ValueError("Date layout must be specified exactly when a date placeholder is used")
        if re.search(r"\d{4,}", literal):
            raise ValueError("Use placeholders instead of copying account numbers, dates or amounts")
        text = normalized(literal)
        if any(word in text for word in ("رمز", "کد تایید", "کد تأیید", "کد یکبار", "otp", "password", "verification code", "cvv")):
            raise ValueError("Authentication and one-time-code SMS are not transaction templates")
        if not any(word in text for word in ("مانده", "موجودی", "balance", "bal:")):
            raise ValueError("Balance must have a recognizable transaction label")
        amount = next(match for match in matches if match[1] == "amount")
        left = pattern[:amount.start()].rstrip()
        right = pattern[amount.end():].lstrip()
        positive = left.endswith("+") or right.startswith("+")
        negative = left.endswith("-") or right.startswith("-")
        if positive and negative:
            raise ValueError("Conflicting amount signs")
        if self.direction == "DEPOSIT":
            if negative or not (positive or any(word in text for word in ("واریز", "بستانکار", "deposit", "credit"))):
                raise ValueError("Deposit must have an appropriate transaction label or plus sign")
        else:
            if positive or not (negative or any(word in text for word in ("برداشت", "خرید", "بدهکار", "withdrawal", "debit", "payment", "purchase"))):
                raise ValueError("Withdrawal must have an appropriate transaction label or minus sign")
        return self


class ProfileUpdate(BaseModel):
    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    schema_version: Literal[1] = 1
    expected_revision: int = Field(ge=0, le=MAX_REVISION, strict=True)
    templates: list[SmsTemplate] = Field(max_length=MAX_TEMPLATES)

    @field_validator("templates")
    @classmethod
    def reject_duplicate_templates(cls, templates):
        ids = set()
        patterns = set()
        for template in templates:
            key = (normalized(template.sender), normalized(template.pattern))
            if template.template_id in ids or key in patterns:
                raise ValueError("Duplicate template ID or sender/pattern")
            ids.add(template.template_id)
            patterns.add(key)
        return templates


class ProfileSnapshot(BaseModel):
    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    schema_version: Literal[1] = 1
    revision: int = Field(ge=0, le=MAX_REVISION, strict=True)
    configured: bool = Field(strict=True)
    templates: list[SmsTemplate] = Field(max_length=MAX_TEMPLATES)

    @model_validator(mode="after")
    def valid_snapshot(self):
        ProfileUpdate(expected_revision=self.revision, templates=self.templates)
        if (self.revision == 0) != (not self.configured) or (not self.configured and self.templates):
            raise ValueError("Invalid profile revision/configuration state")
        return self
