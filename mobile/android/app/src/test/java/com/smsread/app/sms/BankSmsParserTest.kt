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
}
