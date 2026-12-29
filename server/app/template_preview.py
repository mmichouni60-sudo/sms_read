"""Bounded synthetic-message preview. No persistence or evaluation of user regex."""
import re
from pydantic import BaseModel, ConfigDict, Field

from .sms_template_models import SmsTemplate, TOKEN, normalized

MAX_IRR = 2**63 - 1
TRANSLATE = str.maketrans("۰۱۲۳۴۵۶۷۸۹٠١٢٣٤٥٦٧٨٩٬،", "01234567890123456789,,")
NUMBER = r"(?:[0-9]{1,19}|[0-9]{1,3}(?:,[0-9]{3}){1,6})"
ACCOUNT = r"[0-9*.-]{1,32}"
CLOCK = r"([0-9]{2}):([0-9]{2})"
MONTH_DAY = r"([0-9]{1,2})/([0-9]{1,2})"
DATES = {
    "JALALI_FULL_SPACE": r"([0-9]{4})/" + MONTH_DAY + " " + CLOCK,
    "JALALI_FULL_DASH": r"([0-9]{4})/" + MONTH_DAY + "-" + CLOCK,
    "JALALI_SHORT_YEAR_DASH": r"([0-9]{1,2})/" + MONTH_DAY + "-" + CLOCK,
    "JALALI_MONTH_DAY_DASH": MONTH_DAY + "-" + CLOCK,
    "JALALI_MONTH_DAY_UNDERSCORE": MONTH_DAY + "_" + CLOCK,
    "JALALI_COMPACT_MONTH_DAY_DASH": r"([0-9]{2})([0-9]{2}) - " + CLOCK,
}


def normalize_fragment(value: str) -> str:
    return normalized(value.replace("\r\n", "\n")).translate(TRANSLATE)


def normalize_message(value: str) -> str:
    return normalize_fragment(value).strip()


class PreviewRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    template: SmsTemplate
    sample_sender: str = Field(min_length=1, max_length=64)
    sample_text: str = Field(min_length=1, max_length=2048)


def rejected(reason: str):
    return {"matched": False, "reason": reason}


def amount_in_rial(value: str, unit: str) -> int:
    result = int(value.replace(",", "")) * (10 if unit == "TOMAN" else 1)
    if not 0 <= result <= MAX_IRR:
        raise ValueError("Amount exceeds storage bounds")
    return result


def date_has_valid_components(value: str, layout: str) -> bool:
    match = re.fullmatch(DATES[layout], value)
    if not match:
        return False
    components = tuple(map(int, match.groups()))
    month, day, hour, minute = components[-4:]
    if layout.startswith("JALALI_FULL") and not 1200 <= components[0] <= 1600:
        return False
    # A missing year is not inferred; preview is not a confirmed calendar conversion.
    return (1 <= month <= 12 and 1 <= day <= (31 if month <= 6 else 30)
            and 0 <= hour <= 23 and 0 <= minute <= 59)


def preview(payload: PreviewRequest):
    t = payload.template
    # The sender match is exact after normalization, never a substring or fuzzy match.
    if normalized(payload.sample_sender) != normalized(t.sender):
        return rejected("SENDER_MISMATCH")
    sample = normalize_message(payload.sample_text)
    safety_text = " ".join(sample.replace("\u200c", " ").split())
    if any(w in safety_text for w in ("رمز", "کد تایید", "کد تأیید", "کد یکبار", "کد یک بار",
                                      "کدیکبار", "otp", "password", "verification code", "cvv")):
        return rejected("AUTHENTICATION_MESSAGE")
    if any(w in safety_text for w in ("ناموفق", "نامعتبر", "لغو", "مسدود", "انجام نشد", "موفق نشد",
                                      "https://", "http://", "www.")):
        return rejected("UNSAFE_MESSAGE")
    pattern = t.pattern
    fields = {"amount": NUMBER, "balance": NUMBER, "account": ACCOUNT}
    if t.date_layout:
        fields["date"] = DATES[t.date_layout]
    # Enumerate at most two complete splits using bounded fixed field grammars.
    # A greedy regex would accept an ambiguous amount/balance split.
    limits = {"amount": 27, "balance": 27, "account": 32, "date": 20}
    literals = []
    names = []
    pos = 0
    for m in TOKEN.finditer(pattern):
        literals.append(normalize_fragment(pattern[pos:m.start()]))
        names.append(m[1])
        pos = m.end()
    literals.append(normalize_fragment(pattern[pos:]))
    if not sample.startswith(literals[0]):
        return rejected("TEXT_MISMATCH")
    matches = []
    budget = 10000

    def visit(i, at, values):
        nonlocal budget
        if len(matches) > 1:
            return
        if i == len(names):
            if at == len(sample):
                matches.append(values)
            return
        name = names[i]
        following = literals[i+1]
        for end in range(at+1, min(len(sample), at+limits[name])+1):
            budget -= 1
            if budget < 0:
                raise RuntimeError("Matching budget exceeded")
            if i == len(names)-1 and end+len(following) != len(sample):
                continue
            if not sample.startswith(following, end):
                continue
            value = sample[at:end]
            if re.fullmatch(fields[name], value):
                visit(i+1, end+len(following), {**values, name: value})
            if len(matches) > 1:
                return

    try:
        visit(0, len(literals[0]), {})
    except RuntimeError:
        return rejected("AMBIGUOUS_TEMPLATE")
    if not matches:
        return rejected("TEXT_MISMATCH")
    if len(matches) != 1:
        return rejected("AMBIGUOUS_TEMPLATE")
    values = matches[0]
    try:
        amount = amount_in_rial(values["amount"], t.unit)
        balance = amount_in_rial(values["balance"], t.unit)
        if amount == 0:
            return rejected("INVALID_AMOUNT")
    except ValueError:
        return rejected("INVALID_AMOUNT")
    if values.get("date") and not date_has_valid_components(values["date"], t.date_layout):
        return rejected("INVALID_DATE")
    digits = "".join(c for c in (values.get("account") or "") if c.isascii() and c.isdigit())
    if values.get("account") and len(digits) < 4:
        return rejected("INVALID_ACCOUNT")
    # JSON strings preserve exact 64-bit amounts in JavaScript. No raw sample is returned.
    return {"matched": True, "direction": t.direction, "amount_irr": str(amount),
            "balance_irr": str(balance), "account_hint": "****"+digits[-4:] if digits else None,
            "reported_date": values.get("date"), "date_confirmed": False}
