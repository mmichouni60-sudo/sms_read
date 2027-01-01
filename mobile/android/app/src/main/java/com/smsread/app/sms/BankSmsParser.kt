package com.smsread.app.sms

import java.math.BigInteger
import java.util.Locale

enum class Direction { DEPOSIT, WITHDRAWAL }
enum class Bank { MELLI, MELLAT, SADERAT, PARSIAN, SAMAN, PASARGAD, TEJARAT, KESHAVARZI, REFAH }
data class ParsedSms(
    val bank: Bank,
    val direction: Direction,
    val amountIrr: Long,
    val balanceIrr: Long?,
    val accountHint: String?,
    val rawText: String,
    val dateText: String?,
    val parserVersion: String = "prototype-2"
)

/**
 * Conservative parser for synthetic templates. Bank names in SMS are not authenticated.
 * No numeric sender mapping or automatic account/occurrence confirmation.
 */
object BankSmsParser {
    private val banks = mapOf(
        Bank.MELLI to listOf("بانک ملی", "bank melli"),
        Bank.MELLAT to listOf("بانک ملت", "bank mellat"),
        Bank.SADERAT to listOf("بانک صادرات", "bank saderat"),
        Bank.PARSIAN to listOf("بانک پارسیان", "bank parsian"),
        Bank.SAMAN to listOf("بانک سامان", "bank saman"),
        Bank.PASARGAD to listOf("بانک پاسارگاد", "bank pasargad"),
        Bank.TEJARAT to listOf("بانک تجارت", "bank tejarat"),
        Bank.KESHAVARZI to listOf("بانک کشاورزی", "bank keshavarzi"),
        Bank.REFAH to listOf("بانک رفاه", "bank refah")
    )
    private fun token(pattern: String) = Regex("""(?<![\p{L}\p{N}_])(?:$pattern)(?![\p{L}\p{N}_])""")
    private val bankNames = banks.mapValues { (_, names) ->
        token(names.joinToString("|") { it.split(" ").joinToString("""[ \t]+""") { word -> Regex.escape(word) } })
    }
    private val excluded = token(
        """رمز|کد[ \t]+(?:تایید|تأیید|فعال[ \t]+سازی)|ناموفق|نامعتبر|لغو|برگشت|مسدود|درخواست|عدم|نشده|نشد|نمونه|""" +
        """موفق[ \t]+نشد|انجام[ \t]+نشد|در[ \t]+حال|تخفیف|جایزه|تسهیلات|اقساط|OTP|password""".lowercase(Locale.ROOT))
    private val url = Regex("""(?:https?://|www\.)""")
    private val deposit = token("""واریز|بستانکار""")
    private val withdrawal = token("""برداشت|بدهکار|کسر[ \t]+از[ \t]+حساب""")
    private val explicitAmount = token("""مبلغ(?:[ \t]+(?:تراکنش|واریز|برداشت))?""")
    private val balanceLabel = token("""(?:مانده|موجودی)(?:[ \t]+حساب)?(?:[ \t]+(?:قابل[ \t]+برداشت|قابل[ \t]+استفاده|نهایی))?""")
    private val moneyValue = Regex("""^[ \t\n]*[:=]?[ \t\n]*([0-9][0-9,]*)[ \t]*(ریال|تومان|irr|irt)(?![\p{L}\p{N}_])""")
    private val directPrefix = Regex("""^[ \t\n]*(?:[:=]|[+\-]?[0-9])""")
    private val grouping = Regex("""(?:[0-9]+|[0-9]{1,3}(?:,[0-9]{3})+)""")
    private val identifier = token("""شماره[ \t]+(?:حساب|کارت)|حساب|کارت""")
    private val identifierValue = Regex("""^[ \t]*[:=]?[ \t]*([0-9*x-]{4,24})(?![\p{L}\p{N}*x/.-])""")
    private val date = Regex("""(?<![0-9/])1[34][0-9]{2}/[0-9]{1,2}/[0-9]{1,2}(?![0-9/])""")
    private val clockPrefix = Regex("""^[ \t\n]+(?:ساعت[ \t]*[:=]?[ \t]*|[0-9]+:)""")
    private val clock = Regex("""^[ \t\n]+(?:ساعت[ \t]*[:=]?[ \t]*)?([0-9]{1,2}):([0-9]{2})(?::([0-9]{2}))?(?![\p{L}\p{N}:])""")

    fun parse(sender: String, raw: String, templateUnits: Map<Bank, TemplateMoneyUnit> = emptyMap()): ParsedSms? {
        if (raw.isBlank() || raw.length > 4096 || sender.length > 128) return null
        val text = normalize(raw)
        val senderText = normalize(sender).trim()
        if (excluded.containsMatchIn(text) || url.containsMatchIn(text)) return null
        val matches = banks.keys.filter { bank ->
            bankNames.getValue(bank).containsMatchIn(text) ||
                bankNames.getValue(bank).matches(senderText) ||
                bank.name.lowercase(Locale.ROOT) == senderText ||
                (bank == Bank.PASARGAD && senderText == "b.pasargad")
        }
        if (matches.size != 1) return null
        val bank = matches.single()
        // Unit-free rules match only complete, narrowly observed layouts.
        templateUnits[bank]?.let { unit ->
            BankTemplateParser.parse(bank, senderText, text, raw, unit)?.let { return it }
        }

        val balances = balanceLabel.findAll(text).toList()
        if (balances.size > 1) return null
        val remaining = if (balances.isEmpty()) null else readMoney(text, balances.single()) ?: return null
        // "مانده قابل برداشت" is a balance label, not a withdrawal event.
        val withoutBalance = balances.fold(text) { value, match ->
            value.replaceRange(match.range, " ".repeat(match.value.length))
        }
        val deposits = deposit.findAll(withoutBalance).toList()
        val withdrawals = withdrawal.findAll(withoutBalance).toList()
        val direction = when {
            deposits.isNotEmpty() && withdrawals.isEmpty() -> Direction.DEPOSIT
            withdrawals.isNotEmpty() && deposits.isEmpty() -> Direction.WITHDRAWAL
            else -> return null
        }
        val explicit = explicitAmount.findAll(withoutBalance).toList()
        val direct = (deposits + withdrawals).filter { label ->
            explicit.none { label.range.first in it.range } &&
                directPrefix.containsMatchIn(withoutBalance.substring(label.range.last + 1))
        }
        val fields = explicit + direct
        if (fields.size != 1) return null
        val amount = readMoney(withoutBalance, fields.single()) ?: return null
        if (amount <= 0) return null
        return ParsedSms(matches.single(), direction, amount, remaining,
            accountHint(withoutBalance.replaceRange(fields.single().range, " ".repeat(fields.single().value.length))),
            raw, reportedDate(text))
    }

    private fun readMoney(text: String, label: MatchResult): Long? {
        val match = moneyValue.find(text.substring(label.range.last + 1)) ?: return null
        val number = match.groupValues[1]
        if (!grouping.matches(number)) return null
        val factor = if (match.groupValues[2] in listOf("تومان", "irt")) BigInteger.TEN else BigInteger.ONE
        return try {
            val value = BigInteger(number.replace(",", "")).multiply(factor)
            if (value.signum() < 0 || value > BigInteger.valueOf(Long.MAX_VALUE)) null else value.toLong()
        } catch (_: NumberFormatException) { null }
    }

    private fun accountHint(text: String): String? {
        val values = identifier.findAll(text).mapNotNull { label ->
            val tail = text.substring(label.range.last + 1)
            val match = identifierValue.find(tail) ?: return@mapNotNull null
            val after = tail.substring(match.range.last + 1).trimStart(' ', '\t')
            if (listOf("ریال", "تومان", "irr", "irt").any { after.startsWith(it) }) return@mapNotNull null
            // Space-separated digit groups are not a supported identifier format.
            // A separately recognizable date following an identifier is allowed.
            if (after.firstOrNull()?.let { it in '0'..'9' || it == '*' || it == 'x' } == true &&
                date.find(after)?.range?.first != 0) return@mapNotNull null
            match.groupValues[1]
        }.map { it.replace("-", "").replace("x", "*") }.distinct().toList()
        // Multiple different identifiers may mean source and destination; never choose one.
        val value = values.singleOrNull() ?: return null
        val suffix = value.takeLast(4)
        return if (suffix.length == 4 && suffix.all { it in '0'..'9' }) "****$suffix" else null
    }

    private fun reportedDate(text: String): String? {
        val match = date.findAll(text).toList().singleOrNull() ?: return null
        val parts = match.value.split("/").map { it.toInt() }
        val maxDay = when (parts[1]) { in 1..6 -> 31; in 7..11 -> 30; 12 -> 30; else -> return null }
        if (parts[2] !in 1..maxDay) return null
        val tail = text.substring(match.range.last + 1)
        val time = clock.find(tail)
        if (time == null) return if (clockPrefix.containsMatchIn(tail)) null else match.value
        val h = time.groupValues[1].toInt()
        val m = time.groupValues[2].toInt()
        val s = time.groupValues[3].takeIf { it.isNotEmpty() }?.toInt() ?: 0
        if (h !in 0..23 || m !in 0..59 || s !in 0..59) return null
        val seconds = time.groupValues[3].takeIf { it.isNotEmpty() }?.let { ":$it" } ?: ""
        return match.value + " " + time.groupValues[1] + ":" + time.groupValues[2] + seconds
    }

    private fun normalize(value: String): String = buildString {
        for (c in value) {
            when (c) {
                in '۰'..'۹' -> append(('0'.code + c.code - '۰'.code).toChar())
                in '٠'..'٩' -> append(('0'.code + c.code - '٠'.code).toChar())
                'ي', 'ى' -> append('ی')
                'ك' -> append('ک')
                '\u200c', '\u00a0', '\u202f' -> append(' ')
                '\u200e', '\u200f', '\u061c', in '\u202a'..'\u202e', in '\u2066'..'\u2069' -> Unit
                '٬', '،' -> append(',')
                '：' -> append(':')
                '\r' -> append('\n')
                else -> append(c)
            }
        }
    }.lowercase(Locale.ROOT)
}
