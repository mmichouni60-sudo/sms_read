package com.smsread.app.sms

import org.junit.Assert.*
import org.junit.Test

class BankTemplateParserTest {
    private val rial = BankTemplateParser.supportedBanks.associateWith { TemplateMoneyUnit.RIAL }
    // All values below are invented; test only the layout, not personal messages.
    private val mellat = "حساب1111222233\nبرداشت2,100,000\nمانده45,600,000\n05/08/15-07:10"
    private val pasargad = "111.222.33445566.7\n+12,345,000\n08/15_07:11\nمانده: 98,765,000"
    private val saderat = "بانك صادرات ايران\n 1,234,000-\n حساب:12345\n مانده:23,456,000\n 0815 - 07:12"
    private val refah = "بانک رفاه\nحساب123456789\nخرید1,250,000-\nمانده9,990,000\n08/15-07:13"
    private val refahInternet = "بانك رفاه\nحساب 123456789\nبرداشت3,250,000-\nخريد اينترنتي از فروشگاه الف ش·پ123456\nمانده10,000,000\n5/08/15-07:14"

    private fun check(sender: String, raw: String, bank: Bank, direction: Direction, amount: Long,
                      balance: Long, hint: String, date: String) {
        val result = BankSmsParser.parse(sender, raw, rial)
        assertNotNull(bank.name, result)
        result!!
        assertEquals(bank, result.bank)
        assertEquals(direction, result.direction)
        assertEquals(amount, result.amountIrr)
        assertEquals(balance, result.balanceIrr)
        assertEquals(hint, result.accountHint)
        assertEquals(date, result.dateText)
        assertEquals(raw, result.rawText)
        assertEquals(BankTemplateParser.VERSION, result.parserVersion)
    }

    @Test fun mellatWithdrawalAndDeposit() {
        check("Bank Mellat", mellat, Bank.MELLAT, Direction.WITHDRAWAL,
            2100000, 45600000, "****2233", "05/08/15 07:10")
        check("BANK MELLAT", mellat.replace("برداشت", "واریز"), Bank.MELLAT, Direction.DEPOSIT,
            2100000, 45600000, "****2233", "05/08/15 07:10")
    }

    @Test fun pasargadSignedAmountsAndDottedAccount() {
        check("B.Pasargad", pasargad, Bank.PASARGAD, Direction.DEPOSIT,
            12345000, 98765000, "****5667", "08/15 07:11")
        check("B.Pasargad", pasargad.replace("+12", "-12"), Bank.PASARGAD, Direction.WITHDRAWAL,
            12345000, 98765000, "****5667", "08/15 07:11")
    }

    @Test fun saderatTrailingSignAndCompactDate() {
        check("00000", saderat, Bank.SADERAT, Direction.WITHDRAWAL,
            1234000, 23456000, "****2345", "08/15 07:12")
        check("00000", saderat.replace("1,234,000-", "1,234,000+"), Bank.SADERAT, Direction.DEPOSIT,
            1234000, 23456000, "****2345", "08/15 07:12")
    }

    @Test fun refahPosPurchaseAndInternetWithdrawal() {
        check("00000", refah, Bank.REFAH, Direction.WITHDRAWAL,
            1250000, 9990000, "****6789", "08/15 07:13")
        check("00000", refahInternet, Bank.REFAH, Direction.WITHDRAWAL,
            3250000, 10000000, "****6789", "05/08/15 07:14")
    }

    @Test fun refahCardTransferDebit() {
        // Anonymized layout from a physical-device report; every value is synthetic.
        val card = refah.replace("خرید", "کارت")
        check("00000", card, Bank.REFAH, Direction.WITHDRAWAL,
            1250000, 9990000, "****6789", "08/15 07:13")
        val variant = card.replace("بانک", "بانك").replace("کارت", "كارت")
            .replace("1,250,000-", " : ۱٬۲۵۰٬۰۰۰ - ")
        check("Bank Refah", variant, Bank.REFAH, Direction.WITHDRAWAL,
            1250000, 9990000, "****6789", "08/15 07:13")
        val toman = BankSmsParser.parse("00000", card, mapOf(Bank.REFAH to TemplateMoneyUnit.TOMAN))!!
        assertEquals(12500000L, toman.amountIrr)
        assertEquals(99900000L, toman.balanceIrr)
        assertNull(BankSmsParser.parse("00000", card))
        assertNull(BankSmsParser.parse("Bank Mellat", card, rial))
        for (invalid in listOf(
            card.replace("1,250,000-", "1,250,000+"),
            card.replace("1,250,000-", "1,250,000"),
            card.replace("1,250,000-", "1,25,000-"),
            card.replace("مانده9,990,000\n", ""),
            card.replace("08/15-07:13", "08/32-07:13"),
            card.replace("مانده", "خرید اینترنتی از فروشگاه الف\nمانده"),
            card + "\nرمز 123456"
        )) assertNull(invalid, BankSmsParser.parse("00000", invalid, rial))
    }

    @Test fun unitlessRequiresExplicitBankPreferenceAndTomanIsConverted() {
        for ((sender, body) in listOf("Bank Mellat" to mellat, "B.Pasargad" to pasargad,
            "00000" to saderat, "00000" to refah)) {
            assertNull(BankSmsParser.parse(sender, body))
        }
        val onlyMellat = mapOf(Bank.MELLAT to TemplateMoneyUnit.TOMAN)
        assertNull(BankSmsParser.parse("B.Pasargad", pasargad, onlyMellat))
        val result = BankSmsParser.parse("Bank Mellat", mellat, onlyMellat)!!
        assertEquals(21000000L, result.amountIrr)
        assertEquals(456000000L, result.balanceIrr)
        assertEquals(100L, BankSmsParser.parse("Bank Mellat", "واریز: 100 ریال", onlyMellat)?.amountIrr)
        assertNull(BankSmsParser.parse("Bank Mellat", "واریز: 100", onlyMellat))
    }

    @Test fun refusesWrongSenderOrConflictingBankIdentity() {
        assertNull(BankSmsParser.parse("not Bank Mellat", mellat, rial))
        assertNull(BankSmsParser.parse("B.Pasargad Extra", pasargad, rial))
        assertNull(BankSmsParser.parse("Bank Mellat", saderat, rial))
        assertNull(BankSmsParser.parse("Bank Melli", refah, rial))
        assertNull(BankSmsParser.parse("Bank Mellat", pasargad, rial))
    }

    @Test fun rejectsAmbiguityBadNumbersAndExtraLines() {
        for (invalid in listOf(
            mellat.replace("2,100,000", "2,10,000"),
            mellat.replace("2,100,000", "0"),
            mellat.replace("2,100,000", "9223372036854775808"),
            mellat.replace("مانده45,600,000", "مانده-45,600,000"),
            mellat.replace("برداشت2,100,000", "برداشت+2,100,000"),
            mellat.replace("برداشت2,100,000", "برداشت2,100,000 ریال"),
            mellat + "\nرمز 123456",
            mellat + "\nمانده45,600,000",
            mellat.replace("05/08/15-07:10", "05/08/31-07:10"),
            mellat.replace("05/08/15-07:10", "05/08/15-25:10"),
            mellat.replace("05/08/15-07:10", "05/08/15-07:60")
        )) assertNull(invalid, BankSmsParser.parse("Bank Mellat", invalid, rial))
        assertNull(BankSmsParser.parse("00000", refah.replace("1,250,000-", "1,250,000+"), rial))
        assertNull(BankSmsParser.parse("00000", refahInternet.replace("فروشگاه الف", "درخواست ناموفق"), rial))
        assertNull(BankSmsParser.parse("Bank Mellat", mellat.replace("2,100,000","922337203685477581"),
            mapOf(Bank.MELLAT to TemplateMoneyUnit.TOMAN)))
    }

    @Test fun normalizesDigitsButPreservesRawAndNeverInventsYear() {
        val persian = mellat.map { if (it in '0'..'9') ('۰'.code + it.code - '0'.code).toChar() else it }.joinToString("")
        check("Bank Mellat", persian.replace("\n", "\r\n"), Bank.MELLAT, Direction.WITHDRAWAL,
            2100000, 45600000, "****2233", "05/08/15 07:10")
        assertEquals("08/15 07:12", BankSmsParser.parse("00000", saderat, rial)?.dateText)
    }
}
