package com.smsread.app.sms

/** A user-confirmed unit for exact bank-specific layouts that omit currency units. */
enum class TemplateMoneyUnit(val rialFactor: Long) { RIAL(1L), TOMAN(10L) }

/**
 * Strict full-message rules derived from anonymized examples. Sender labels are
 * hints, not authenticated bank identities. No arbitrary unitless/SMS arithmetic.
 */
internal object BankTemplateParser {
    const val VERSION = "bank-template-1"
    val supportedBanks = listOf(Bank.MELLAT, Bank.PASARGAD, Bank.SADERAT, Bank.REFAH)
    private const val MONEY = "([0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)"
    private val account = Regex("""حساب[ \t]*:?[ \t]*([0-9]{4,24})""")
    private val balance = Regex("""مانده[ \t]*:?[ \t]*$MONEY""")
    private val mellatSender = Regex("""bank[ \t]+mellat""")
    private val mellatAmount = Regex("""(واریز|برداشت)[ \t]*:?[ \t]*$MONEY""")
    private val pasargadAccount = Regex("""[0-9]{1,12}(?:\.[0-9]{1,12}){3}""")
    private val pasargadAmount = Regex("""([+-])[ \t]*$MONEY""")
    private val saderatAmount = Regex("""$MONEY[ \t]*([+-])""")
    private val saderatHeader = Regex("""بانک[ \t]+صادرات[ \t]+ایران""")
    private val refahHeader = Regex("""بانک[ \t]+رفاه""")
    private val refahAmount = Regex("""(خرید|برداشت|کارت)[ \t]*:?[ \t]*$MONEY[ \t]*-""")
    // This optional descriptive line is retained only as part of encrypted raw SMS.
    private val refahInternetDetail = Regex("""خرید[ \t]+اینترنتی[ \t]+از[ \t]+[^\n]{1,200}""")

    private val mellatDate = Regex("""([0-9]{2})/([0-9]{2})/([0-9]{2})[ \t]*-[ \t]*([0-9]{1,2}):([0-9]{2})""")
    private val pasargadDate = Regex("""([0-9]{2})/([0-9]{2})_([0-9]{1,2}):([0-9]{2})""")
    private val saderatDate = Regex("""([0-9]{2})([0-9]{2})[ \t]*-[ \t]*([0-9]{1,2}):([0-9]{2})""")
    private val refahDate = Regex("""(?:([0-9]{1,2})/)?([0-9]{2})/([0-9]{2})[ \t]*-[ \t]*([0-9]{1,2}):([0-9]{2})""")

    private fun amount(value: String, unit: TemplateMoneyUnit): Long? =
        runCatching { Math.multiplyExact(value.replace(",", "").toLong(), unit.rialFactor) }
            .getOrNull()?.takeIf { it >= 0 }

    private fun reportedDate(year: String?, month: String, day: String, hour: String, minute: String): String? {
        val m = month.toInt()
        val d = day.toInt()
        val h = hour.toInt()
        val min = minute.toInt()
        val maxDay = when (m) { in 1..6 -> 31; in 7..12 -> 30; else -> return null }
        if (d !in 1..maxDay || h !in 0..23 || min !in 0..59) return null
        // Never invent a century or year. The partial Persian date is explicitly
        // unverified and is never used as a confirmed UTC occurrence.
        val prefix = if (year.isNullOrEmpty()) "" else year.padStart(2, '0') + "/"
        return "$prefix$month/$day ${hour.padStart(2, '0')}:$minute"
    }

    private fun date(value: String, pattern: Regex, hasYear: Boolean): String? {
        val match = pattern.matchEntire(value) ?: return null
        val g = match.groupValues
        return if (hasYear) reportedDate(g[1], g[2], g[3], g[4], g[5])
        else reportedDate(null, g[1], g[2], g[3], g[4])
    }

    private fun make(bank: Bank, direction: Direction, amountText: String, balanceText: String,
                     accountText: String, dateText: String, raw: String, unit: TemplateMoneyUnit): ParsedSms? {
        val amountIrr = amount(amountText, unit)?.takeIf { it > 0 } ?: return null
        val balanceIrr = amount(balanceText, unit) ?: return null
        val digits = accountText.filter { it in '0'..'9' }
        if (digits.length < 4) return null
        return ParsedSms(bank, direction, amountIrr, balanceIrr, "****" + digits.takeLast(4),
            raw, dateText, VERSION)
    }

    fun parse(bank: Bank, sender: String, text: String, raw: String, unit: TemplateMoneyUnit): ParsedSms? {
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        return when (bank) {
            Bank.MELLAT -> {
                if (!mellatSender.matches(sender) || lines.size != 4) return null
                val id = account.matchEntire(lines[0])?.groupValues?.get(1) ?: return null
                val money = mellatAmount.matchEntire(lines[1]) ?: return null
                val bal = balance.matchEntire(lines[2])?.groupValues?.get(1) ?: return null
                val dt = date(lines[3], mellatDate, true) ?: return null
                make(bank, if (money.groupValues[1] == "واریز") Direction.DEPOSIT else Direction.WITHDRAWAL,
                    money.groupValues[2], bal, id, dt, raw, unit)
            }
            Bank.PASARGAD -> {
                if (sender != "b.pasargad" || lines.size != 4 || !pasargadAccount.matches(lines[0])) return null
                val money = pasargadAmount.matchEntire(lines[1]) ?: return null
                val dt = date(lines[2], pasargadDate, false) ?: return null
                val bal = balance.matchEntire(lines[3])?.groupValues?.get(1) ?: return null
                make(bank, if (money.groupValues[1] == "+") Direction.DEPOSIT else Direction.WITHDRAWAL,
                    money.groupValues[2], bal, lines[0], dt, raw, unit)
            }
            Bank.SADERAT -> {
                if (lines.size != 5 || !saderatHeader.matches(lines[0])) return null
                val money = saderatAmount.matchEntire(lines[1]) ?: return null
                val id = account.matchEntire(lines[2])?.groupValues?.get(1) ?: return null
                val bal = balance.matchEntire(lines[3])?.groupValues?.get(1) ?: return null
                val dt = date(lines[4], saderatDate, false) ?: return null
                make(bank, if (money.groupValues[2] == "+") Direction.DEPOSIT else Direction.WITHDRAWAL,
                    money.groupValues[1], bal, id, dt, raw, unit)
            }
            Bank.REFAH -> {
                if (lines.size !in 5..6 || !refahHeader.matches(lines[0])) return null
                val id = account.matchEntire(lines[1])?.groupValues?.get(1) ?: return null
                val money = refahAmount.matchEntire(lines[2]) ?: return null
                if (lines.size == 6 && (money.groupValues[1] != "برداشت" ||
                        !refahInternetDetail.matches(lines[3]))) return null
                val bal = balance.matchEntire(lines[lines.lastIndex - 1])?.groupValues?.get(1) ?: return null
                val dt = date(lines.last(), refahDate, true) ?: return null
                make(bank, Direction.WITHDRAWAL, money.groupValues[2], bal, id, dt, raw, unit)
            }
            else -> null
        }
    }
}
