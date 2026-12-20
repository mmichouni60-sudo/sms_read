package com.smsread.app.sms

import org.junit.Assert.*
import org.junit.Test

class BankSmsParserTest {
    @Test fun parsesMelliDepositInToman() {
        val result = BankSmsParser.parse("BANK", "بانک ملی\nواریز\nمبلغ: ۱۲,۵۰۰ تومان\nمانده: ۴۰,۰۰۰ تومان\n1405/08/25 10:30")
        assertNotNull(result)
        assertEquals(Bank.MELLI, result!!.bank)
        assertEquals(Direction.DEPOSIT, result.direction)
        assertEquals(125000L, result.amountIrr)
        assertEquals(400000L, result.balanceIrr)
    }

    @Test fun parsesMellatWithdrawalInRial() {
        val result = BankSmsParser.parse("BANK", "بانک ملت برداشت مبلغ: 500,000 ریال مانده: 900,000 ریال")
        assertEquals(Bank.MELLAT, result?.bank)
        assertEquals(Direction.WITHDRAWAL, result?.direction)
        assertEquals(500000L, result?.amountIrr)
    }

    @Test fun parsesSaderatDeposit() {
        val result = BankSmsParser.parse("BANK", "بانک صادرات واریز مبلغ: ۷۵۰۰۰ ریال مانده: ۹۵۰۰۰۰ ریال کارت: ****1234")
        assertEquals(Bank.SADERAT, result?.bank)
        assertEquals("****1234", result?.accountHint)
    }

    @Test fun parsesAllFiveAdditionalBanksFromMessage() {
        val fixtures = mapOf(
            Bank.PARSIAN to "بانک پارسیان",
            Bank.SAMAN to "بانک سامان",
            Bank.PASARGAD to "بانک پاسارگاد",
            Bank.TEJARAT to "بانک تجارت",
            Bank.KESHAVARZI to "بانک کشاورزی"
        )
        for ((bank, name) in fixtures) {
            val raw = "$name برداشت مبلغ: ۱۲٬۳۴۵ ریال مانده: ۵۰٬۰۰۰ ریال کارت: ****9876 1405/08/25 12:30"
            val result = BankSmsParser.parse("BANK", raw)
            assertNotNull(name, result)
            assertEquals(bank, result!!.bank)
            assertEquals(Direction.WITHDRAWAL, result.direction)
            assertEquals(12345L, result.amountIrr)
            assertEquals(50000L, result.balanceIrr)
            assertEquals("****9876", result.accountHint)
            assertEquals("1405/08/25 12:30", result.dateText)
            assertEquals(raw, result.rawText)
        }
    }

    @Test fun doesNotTruncateTwoDigitJalaliDayOrMatchInvalidDay() {
        val prefix = "بانک ملی واریز مبلغ: 100 ریال "
        assertEquals("1405/08/25 12:30", BankSmsParser.parse("BANK", prefix + "1405/08/25 12:30")?.dateText)
        assertEquals("1405/8/9 9:05", BankSmsParser.parse("BANK", prefix + "1405/8/9 9:05")?.dateText)
        val invalid = BankSmsParser.parse("BANK", prefix + "1405/08/32 12:30")
        assertNotNull(invalid)
        assertNull(invalid?.dateText)
    }

    @Test fun recognizesAdditionalBanksFromSender() {
        val fixtures = mapOf(
            Bank.PARSIAN to "Bank Parsian",
            Bank.SAMAN to "Bank Saman",
            Bank.PASARGAD to "Bank Pasargad",
            Bank.TEJARAT to "Bank Tejarat",
            Bank.KESHAVARZI to "Bank Keshavarzi"
        )
        for ((bank, sender) in fixtures) {
            val result = BankSmsParser.parse(sender, "واریز مبلغ: 100 تومان")
            assertEquals(bank, result?.bank)
            assertEquals(Direction.DEPOSIT, result?.direction)
            assertEquals(1000L, result?.amountIrr)
        }
    }

    @Test fun rejectsConflictBetweenAdditionalBankSenderAndMessage() {
        assertNull(BankSmsParser.parse("Bank Saman", "بانک پارسیان واریز مبلغ: 100 تومان"))
    }

    @Test fun rejectsUnknownUnitAndAmbiguity() {
        assertNull(BankSmsParser.parse("BANK", "بانک ملی برداشت مبلغ: 1000"))
        assertNull(BankSmsParser.parse("BANK", "بانک ملی بانک ملت برداشت مبلغ: 1000 ریال"))
        assertNull(BankSmsParser.parse("BANK", "بانک ملی واریز برداشت مبلغ: 1000 ریال"))
    }

    @Test fun directAmountsAndAvailableBalanceDoNotCreateFalseWithdrawal() {
        val raw = "بانک‌ملی\nواریز: ۱۲٬۵۰۰ تومان\nمانده قابل برداشت: ۴۰٬۰۰۰ تومان"
        val result = BankSmsParser.parse("12345", raw)!!
        assertEquals(Direction.DEPOSIT, result.direction)
        assertEquals(125000L, result.amountIrr)
        assertEquals(400000L, result.balanceIrr)
        assertEquals(raw, result.rawText)
        assertEquals("prototype-2", result.parserVersion)
    }

    @Test fun explicitAmountAliasesAndDifferentUnits() {
        val result = BankSmsParser.parse("Bank Mellat", "مبلغ برداشت: ۲٬۰۰۰ تومان\nموجودی حساب: ١٠٠٬٠٠٠ ریال")
        assertEquals(Direction.WITHDRAWAL, result?.direction)
        assertEquals(20000L, result?.amountIrr)
        assertEquals(100000L, result?.balanceIrr)
    }

    @Test fun syntheticDirectVariantsForEightBanks() {
        val fixtures = listOf(
            Triple(Bank.MELLI, "بانک ملی واریز: 100 ریال", Direction.DEPOSIT),
            Triple(Bank.MELLAT, "بانک ملت برداشت: 100 ریال", Direction.WITHDRAWAL),
            Triple(Bank.SADERAT, "بانک صادرات بستانکار: 100 ریال", Direction.DEPOSIT),
            Triple(Bank.PARSIAN, "بانک پارسیان بدهکار: 100 ریال", Direction.WITHDRAWAL),
            Triple(Bank.SAMAN, "بانک سامان واریز=100 ریال", Direction.DEPOSIT),
            Triple(Bank.PASARGAD, "بانک پاسارگاد کسر از حساب: 100 ریال", Direction.WITHDRAWAL),
            Triple(Bank.TEJARAT, "بانک تجارت واریز مبلغ تراکنش: 100 ریال", Direction.DEPOSIT),
            Triple(Bank.KESHAVARZI, "بانک کشاورزی مبلغ برداشت: 100 ریال", Direction.WITHDRAWAL)
        )
        for ((bank, raw, direction) in fixtures) {
            val result = BankSmsParser.parse("12345", raw)
            assertNotNull(raw, result)
            assertEquals(bank, result!!.bank)
            assertEquals(direction, result.direction)
            assertEquals(100L, result.amountIrr)
        }
    }

    @Test fun refusesMalformedGroupingSignsDecimalsOverflowAndUnitPrefixes() {
        for (money in listOf("1,23 ریال", "1,,000 ریال", "1,000, ریال", "-100 ریال", "+100 ریال",
            "1.5 تومان", "۱٫۵ تومان", "0 ریال", "9223372036854775808 ریال",
            "922337203685477581 تومان", "100 ریالی", "100 تومانک", "100")) {
            assertNull(money, BankSmsParser.parse("BANK", "بانک ملی واریز مبلغ: $money"))
        }
        assertEquals(Long.MAX_VALUE, BankSmsParser.parse("BANK",
            "بانک ملی واریز مبلغ: 9,223,372,036,854,775,807 ریال")?.amountIrr)
    }

    @Test fun rejectsDuplicateAndMalformedSecondaryFields() {
        val prefix = "بانک ملی واریز مبلغ: 100 ریال "
        for (tail in listOf("مبلغ: 200 ریال", "مبلغ: 2", "واریز: 200 ریال",
            "مانده: 100 ریال موجودی: 100 ریال", "مانده: 1,00 ریال", "مانده: نامشخص")) {
            assertNull(tail, BankSmsParser.parse("BANK", prefix + tail))
        }
        assertEquals(0L, BankSmsParser.parse("BANK", prefix + "مانده: 0 ریال")?.balanceIrr)
    }

    @Test fun rejectsOtpPromotionLinksFailureAndPendingMessages() {
        val prefix = "بانک ملی واریز مبلغ: 100 ریال "
        for (tail in listOf("رمز پویا 123456", "کد تأیید 1234", "تراکنش ناموفق",
            "درخواست واریز", "در حال پردازش", "جایزه", "https://example.invalid", "انجام نشد", "OTP")) {
            assertNull(tail, BankSmsParser.parse("BANK", prefix + tail))
        }
    }

    @Test fun bankNamesHaveBoundariesAndSenderMustBeExact() {
        assertNull(BankSmsParser.parse("Not Bank Melli", "واریز مبلغ: 100 ریال"))
        assertNull(BankSmsParser.parse("BANK", "بانک ملیت واریز مبلغ: 100 ریال"))
        assertNull(BankSmsParser.parse("MELLAT", "بانک ملی واریز مبلغ: 100 ریال"))
        assertEquals(Bank.MELLI, BankSmsParser.parse("BANK   MELLI", "واریز: 100 ریال")?.bank)
        assertEquals(Bank.MELLI, BankSmsParser.parse("BANK", "بانك ملي واریز: 100 ریال")?.bank)
    }

    @Test fun onlyMasksUnambiguousTerminalDigits() {
        val prefix = "بانک ملی واریز مبلغ: 100 ریال "
        assertEquals("****1234", BankSmsParser.parse("BANK", prefix + "شماره حساب: 0000001234")?.accountHint)
        assertEquals("****9876", BankSmsParser.parse("BANK", prefix + "شماره کارت: 0000-0000-0000-9876")?.accountHint)
        assertNull(BankSmsParser.parse("BANK", prefix + "کارت: 1234xxxx")?.accountHint)
        assertNull(BankSmsParser.parse("BANK", prefix + "کارت: 1234 5678 9012 3456")?.accountHint)
        assertNull(BankSmsParser.parse("BANK", prefix + "کارت: ****1234 حساب: ****5678")?.accountHint)
    }

    @Test fun reportedDateIsOptionalAndNeverGuessesInvalidClock() {
        val prefix = "بانک ملی واریز مبلغ: 100 ریال "
        assertEquals("1404/1/1", BankSmsParser.parse("BANK", prefix + "۱۴۰۴/۱/۱")?.dateText)
        assertEquals("1404/1/1 10:30:45", BankSmsParser.parse("BANK", prefix + "۱۴۰۴/۱/۱ ساعت: ١٠:٣٠:٤٥")?.dateText)
        for (date in listOf("1404/07/31", "1404/01/01 25:00", "1404/01/01 10:99",
            "1404/01/01 10:30:99", "1404/01/01 1404/01/02")) {
            assertNull(date, BankSmsParser.parse("BANK", prefix + date)?.dateText)
        }
    }

    @Test fun rejectsOversizedInputBeforeAnyExtraction() {
        assertNull(BankSmsParser.parse("BANK", "بانک ملی واریز مبلغ: 100 ریال " + "x".repeat(4096)))
        assertNull(BankSmsParser.parse("x".repeat(129), "بانک ملی واریز مبلغ: 100 ریال"))
    }
}
