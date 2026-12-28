import unittest
from uuid import uuid4

from pydantic import ValidationError
from server.app.sms_template_models import ProfileSnapshot, ProfileUpdate, SmsTemplate


def fixture(**changes):
    return {
        "template_id": str(uuid4()),
        "bank_code": "REFAH",
        "sender": "TEST.BANK",
        "direction": "WITHDRAWAL",
        "unit": "RIAL",
        "pattern": "بانک رفاه\nحساب{account}\nکارت{amount}-\nمانده{balance}\n{date}",
        "date_layout": "JALALI_MONTH_DAY_DASH",
        **changes,
    }


class TemplateModelTests(unittest.TestCase):
    def test_refah_and_pasargad_declarative_formats(self):
        self.assertEqual(SmsTemplate(**fixture()).bank_code, "REFAH")
        deposit = SmsTemplate(**fixture(
            bank_code="PASARGAD", sender="TEST.PASARGAD", direction="DEPOSIT",
            pattern="{account}\n+{amount}\n{date}\nمانده: {balance}",
            date_layout="JALALI_MONTH_DAY_UNDERSCORE"
        ))
        self.assertEqual(deposit.direction, "DEPOSIT")

    def test_mellat_withdrawal_and_toman(self):
        t = SmsTemplate(**fixture(bank_code="MELLAT", unit="TOMAN", sender="TEST MELLAT",
            pattern="حساب{account}\nبرداشت{amount}\nمانده{balance}\n{date}",
            date_layout="JALALI_SHORT_YEAR_DASH"))
        self.assertEqual(t.unit, "TOMAN")

    def test_amount_and_balance_are_required_and_unique(self):
        for pattern in ("برداشت{amount}", "برداشت{amount}\nمانده{balance}\n{amount}",
                        "برداشت{amount}{balance}", "برداشت{amount}\nمانده{balance}\n{unknown}"):
            with self.subTest(pattern=pattern), self.assertRaises(ValidationError):
                SmsTemplate(**fixture(pattern=pattern, date_layout=None))

    def test_no_otp_or_personal_digits_in_literal(self):
        for pattern in ("رمز پویا\nبرداشت{amount}\nمانده{balance}", "حساب123456789\nبرداشت{amount}\nمانده{balance}",
                        "OTP debit{amount}\nbalance{balance}"):
            with self.subTest(pattern=pattern), self.assertRaises(ValidationError):
                SmsTemplate(**fixture(pattern=pattern, date_layout=None))

    def test_no_wildcard_sender_or_unknown_units(self):
        for changes in ({"sender": "*"}, {"sender": "TEST?"}, {"sender": " "},
                        {"unit": "UNKNOWN"}, {"bank_code": "MELLAT;DROP"}, {"enabled": "true"}):
            with self.subTest(changes=changes), self.assertRaises(ValidationError):
                SmsTemplate(**fixture(**changes))

    def test_date_requires_layout_and_no_extra_fields(self):
        with self.assertRaises(ValidationError):
            SmsTemplate(**fixture(date_layout=None))
        with self.assertRaises(ValidationError):
            SmsTemplate(**fixture(pattern="برداشت{amount}\nمانده{balance}"))
        with self.assertRaises(ValidationError):
            SmsTemplate(**fixture(regex=".*"))

    def test_direction_requires_transaction_marker(self):
        for changes in ({"direction": "DEPOSIT"}, {"pattern": "{amount}\nمانده{balance}", "date_layout": None},
                        {"pattern": "برداشت{amount}+\nمانده{balance}", "date_layout": None}):
            with self.subTest(changes=changes), self.assertRaises(ValidationError):
                SmsTemplate(**fixture(**changes))

    def test_literal_regex_metacharacters_are_data(self):
        t = SmsTemplate(**fixture(pattern="برداشت ({amount})\nمانده: {balance}.", date_layout=None))
        self.assertIn("(", t.pattern)

    def test_profile_cannot_duplicate_id_or_sender_pattern(self):
        first = fixture()
        for duplicate in (first, {**first, "template_id": str(uuid4()), "sender": first["sender"].lower()},
                          {**first, "pattern": "برداشت{amount}\nمانده{balance}", "date_layout": None}):
            with self.subTest(duplicate=duplicate), self.assertRaises(ValidationError):
                ProfileUpdate(expected_revision=0, templates=[first, duplicate])

    def test_boundaries_and_explicit_empty_profile(self):
        for revision in (-1, 2**63, True):
            with self.subTest(revision=revision), self.assertRaises(ValidationError):
                ProfileUpdate(expected_revision=revision, templates=[])
        self.assertEqual(ProfileUpdate(expected_revision=0, templates=[]).templates, [])
        self.assertFalse(ProfileSnapshot(revision=0, configured=False, templates=[]).configured)
        self.assertTrue(ProfileSnapshot(revision=1, configured=True, templates=[]).configured)
        with self.assertRaises(ValidationError):
            ProfileSnapshot(revision=0, configured=True, templates=[])
        with self.assertRaises(ValidationError):
            ProfileSnapshot(revision=1, configured=False, templates=[])

    def test_profile_size_is_bounded(self):
        with self.assertRaises(ValidationError):
            ProfileUpdate(expected_revision=0, templates=[fixture() for _ in range(51)])


if __name__ == "__main__":
    unittest.main()
