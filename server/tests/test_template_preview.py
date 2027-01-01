import unittest
from uuid import uuid4

from pydantic import ValidationError

from server.app.bank_catalog import PrivateBankCreate
from server.app.template_preview import PreviewRequest, preview


class TemplatePreviewTests(unittest.TestCase):
    def payload(self, text="حساب۱۲۳۴۵۶۷۸\nبرداشت۲٬۱۳۵٬۰۰۰\nمانده۵۰,۸۱۲,۴۰۰\n09/27-10:51",
                sender="TEST.BANK", **template):
        return PreviewRequest(sample_sender=sender, sample_text=text, template={
            "template_id": str(uuid4()), "bank_code": "REFAH", "sender": "TEST.BANK",
            "direction": "WITHDRAWAL", "unit": "RIAL",
            "pattern": "حساب{account}\nبرداشت{amount}\nمانده{balance}\n{date}",
            "date_layout": "JALALI_MONTH_DAY_DASH", **template})

    def test_exact_refah_withdrawal_and_masked_account(self):
        result = preview(self.payload(sender="test.bank"))
        self.assertEqual(result, {"matched": True, "direction": "WITHDRAWAL",
            "amount_irr": "2135000", "balance_irr": "50812400",
            "account_hint": "****5678", "reported_date": "09/27-10:51", "date_confirmed": False})

    def test_real_layouts_using_synthetic_values(self):
        cases = [
            ("حساب12345678\nواریز45,100,000\nمانده56,100,000\n05/09/26-12:15",
             "حساب{account}\nواریز{amount}\nمانده{balance}\n{date}", "JALALI_SHORT_YEAR_DASH", "DEPOSIT"),
            ("777.888.1134.1\n+390,000,000\n09/27_13:03\nمانده: 1,111,200,000",
             "{account}\n+{amount}\n{date}\nمانده: {balance}", "JALALI_MONTH_DAY_UNDERSCORE", "DEPOSIT"),
            ("بانک رفاه\nحساب 12345678\nکارت10,123,000-\nمانده1,280,000,000\n09/29-10:21",
             "بانک رفاه\nحساب {account}\nکارت{amount}-\nمانده{balance}\n{date}", "JALALI_MONTH_DAY_DASH", "WITHDRAWAL"),
            ("بانك صادرات ايران\n 410,090,000-\n حساب:55000\n مانده:82,720,000\n 0927 - 13:03",
             "بانک صادرات ایران\n {amount}-\n حساب:{account}\n مانده:{balance}\n {date}", "JALALI_COMPACT_MONTH_DAY_DASH", "WITHDRAWAL"),
        ]
        for text, pattern, layout, direction in cases:
            with self.subTest(layout=layout):
                result = preview(self.payload(text=text, pattern=pattern, date_layout=layout, direction=direction))
                self.assertTrue(result["matched"], result)

    def test_mismatch_and_authentication_message(self):
        for text, sender, reason in [
            ("irrelevant", "OTHER", "SENDER_MISMATCH"),
            ("رمز پویا 123456", "TEST.BANK", "AUTHENTICATION_MESSAGE"),
            ("حساب12345678\nبرداشت2,135,000\nمانده50,812,400\n09/27-10:51\nextra", "TEST.BANK", "TEXT_MISMATCH"),
            ("حساب12345678\nبرداشت2,03,000\nمانده50,812,400\n09/27-10:51", "TEST.BANK", "TEXT_MISMATCH"),
            ("حساب12\nبرداشت10\nمانده50\n09/27-10:51", "TEST.BANK", "INVALID_ACCOUNT"),
            ("حساب12345678\nبرداشت10\nمانده50\n07/31-10:51", "TEST.BANK", "INVALID_DATE"),
            ("حساب12345678\nبرداشت10\nمانده50\n09/27-24:51", "TEST.BANK", "INVALID_DATE"),
        ]:
            with self.subTest(reason=reason):
                self.assertEqual(preview(self.payload(text=text, sender=sender)), {"matched":False,"reason":reason})

    def test_toman_conversion_exact_bigint_and_overflow(self):
        pattern = "واریز{amount}\nمانده{balance}"
        result = preview(self.payload(text="واریز900719925474099\nمانده0",
            pattern=pattern, date_layout=None, direction="DEPOSIT", unit="TOMAN"))
        self.assertEqual(result["amount_irr"], "9007199254740990")
        for text in ("واریز922337203685477581\nمانده0", "واریز0\nمانده0"):
            self.assertEqual(preview(self.payload(text=text, pattern=pattern, date_layout=None,
                direction="DEPOSIT", unit="TOMAN"))["reason"], "INVALID_AMOUNT")

    def test_literal_not_regular_expression(self):
        pattern="برداشت({amount}) [ریال]\nمانده{balance}"
        self.assertTrue(preview(self.payload(text="برداشت(10) [ریال]\nمانده50",
            pattern=pattern,date_layout=None))["matched"])
        self.assertFalse(preview(self.payload(text="برداشت10 ر\nمانده50",
            pattern=pattern,date_layout=None))["matched"])

    def test_ambiguous_split_and_failed_transaction(self):
        p = self.payload(text="واریز10203\nمانده", pattern="واریز{amount}0{balance}\nمانده",
                         direction="DEPOSIT", date_layout=None)
        self.assertEqual(preview(p), {"matched": False, "reason": "AMBIGUOUS_TEMPLATE"})
        p = self.payload(text="واریز ناموفق10\nمانده99", pattern="واریز ناموفق{amount}\nمانده{balance}",
                         direction="DEPOSIT", date_layout=None)
        self.assertEqual(preview(p), {"matched": False, "reason": "UNSAFE_MESSAGE"})

    def test_private_bank_names(self):
        self.assertEqual(PrivateBankCreate(display_name_fa="  بانك   نمونه ").display_name_fa, "بانک نمونه")
        for name in ("<script>", "12345", "بانک 12345678", "A", "A" * 81):
            with self.subTest(name=name), self.assertRaises(ValidationError):
                PrivateBankCreate(display_name_fa=name)
