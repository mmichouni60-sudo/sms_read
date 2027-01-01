package com.smsread.app.sms

import com.smsread.app.sync.*
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID

/** No user regex, no date inference, and no data extraction from authentication messages. */
internal data class RecognizedSms(
    val bankCode: String, val direction: String, val amountIrr: Long, val balanceIrr: Long?,
    val accountHint: String?, val dateText: String?, val parserVersion: String
) {
    override fun toString() = "RecognizedSms(redacted)"
}

internal object ManagedTemplateVersion {
    private val wire = Regex("managed-1:([1-9][0-9]{0,15}):([A-Za-z0-9_-]{22})")
    fun forTemplate(revision: Long, id: String): String {
        require(revision in 1..MAX_TEMPLATE_REVISION)
        val uuid = UUID.fromString(id)
        val bytes = ByteBuffer.allocate(16).putLong(uuid.mostSignificantBits).putLong(uuid.leastSignificantBits).array()
        return "managed-1:$revision:" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
    fun valid(value: String): Boolean {
        val fields = wire.matchEntire(value)?.groupValues ?: return false
        if ((fields[1].toLongOrNull() ?: return false) !in 1..MAX_TEMPLATE_REVISION) return false
        return runCatching {
            val bytes = Base64.getUrlDecoder().decode(fields[2])
            bytes.size == 16 && Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) == fields[2]
        }.getOrDefault(false)
    }
}

internal object ManagedTemplateParser {
    private val money = Regex("""(?:[0-9]{1,19}|[0-9]{1,3}(?:,[0-9]{3}){1,6})""")
    private val account = Regex("""[0-9*.-]{1,32}""")
    private const val CLOCK = """([0-9]{2}):([0-9]{2})"""
    private const val MONTH_DAY = """([0-9]{1,2})/([0-9]{1,2})"""
    private val dates = mapOf(
        "JALALI_FULL_SPACE" to Regex("""([0-9]{4})/""" + MONTH_DAY + " " + CLOCK),
        "JALALI_FULL_DASH" to Regex("""([0-9]{4})/""" + MONTH_DAY + "-" + CLOCK),
        "JALALI_SHORT_YEAR_DASH" to Regex("""([0-9]{1,2})/""" + MONTH_DAY + "-" + CLOCK),
        "JALALI_MONTH_DAY_DASH" to Regex(MONTH_DAY + "-" + CLOCK),
        "JALALI_MONTH_DAY_UNDERSCORE" to Regex(MONTH_DAY + "_" + CLOCK),
        "JALALI_COMPACT_MONTH_DAY_DASH" to Regex("""([0-9]{2})([0-9]{2}) - """ + CLOCK)
    )
    private val excluded = listOf("رمز", "کد تایید", "کد تأیید", "کد یکبار", "کد یک بار",
        "otp", "password", "verification code", "cvv", "ناموفق", "نامعتبر", "لغو", "مسدود",
        "انجام نشد", "موفق نشد", "https://", "http://", "www.")

    internal fun normalizeFragment(value: String): String = buildString {
        for (c in normalizedTemplateText(value.replace("\r\n", "\n"))) {
            append(when (c) {
                in '۰'..'۹' -> ('0'.code + c.code - '۰'.code).toChar()
                in '٠'..'٩' -> ('0'.code + c.code - '٠'.code).toChar()
                '٬', '،' -> ','
                else -> c
            })
        }
    }

    private fun amount(value: String, unit: String): Long? = runCatching {
        Math.multiplyExact(value.replace(",", "").toLong(), if (unit == "TOMAN") 10L else 1L)
    }.getOrNull()?.takeIf { it >= 0 }

    private fun reportedDate(value: String, layout: String): String? {
        val groups = dates.getValue(layout).matchEntire(value)?.groupValues?.drop(1) ?: return null
        val parts = groups.map(String::toInt)
        val (m, d, h, min) = parts.takeLast(4)
        if (m !in 1..12 || d !in 1..(if (m <= 6) 31 else 30) || h !in 0..23 || min !in 0..59) return null
        val year = if (parts.size == 5) groups[0] else null
        if (layout.startsWith("JALALI_FULL") && (year?.toInt() ?: 0) !in 1200..1600) return null
        val prefix = year?.padStart(if (layout.startsWith("JALALI_FULL")) 4 else 2, '0')?.plus("/") ?: ""
        fun two(v: Int) = v.toString().padStart(2, '0')
        return prefix + two(m) + "/" + two(d) + " " + two(h) + ":" + two(min)
    }

    private data class Field(val name: String, val grammar: Regex, val limit: Int)
    private data class Match(val template: ManagedSmsTemplate, val values: Map<String, String>)
    private class BudgetExceeded : RuntimeException()

    /** Enumerate bounded splits, not a greedy match. Reject ambiguity even within one template. */
    fun parse(sender: String, raw: String, settings: TemplateSettings): RecognizedSms? {
        if (!settings.profile.configured || sender.isBlank() || sender.length > 64 ||
            raw.isBlank() || raw.codePointCount(0, raw.length) > 2048) return null
        val text = normalizeFragment(raw).trim()
        val safetyText = text.replace('\u200c', ' ').replace(Regex("""\s+"""), " ")
        if (excluded.any { it in safetyText } || "کدیکبار" in safetyText) return null
        val senderName = normalizedTemplateText(sender)
        var budget = 10000
        val found = mutableListOf<Match>()
        for (template in settings.profile.templates) {
            if (!template.enabled || normalizedTemplateText(template.sender) != senderName) continue
            val tokens = TEMPLATE_PLACEHOLDER.findAll(template.pattern).toList()
            val literals = mutableListOf<String>()
            val fields = mutableListOf<Field>()
            var position = 0
            for (token in tokens) {
                literals.add(normalizeFragment(template.pattern.substring(position, token.range.first)))
                val name = token.groupValues[1]
                fields.add(when (name) {
                    "amount", "balance" -> Field(name, money, 27)
                    "account" -> Field(name, account, 32)
                    "date" -> Field(name, dates.getValue(requireNotNull(template.dateLayout)), 20)
                    else -> return null
                })
                position = token.range.last + 1
            }
            literals.add(normalizeFragment(template.pattern.substring(position)))
            if (!text.startsWith(literals.first())) continue
            fun visit(i: Int, at: Int, values: Map<String, String>) {
                if (found.size > 1) return
                if (i == fields.size) {
                    if (at == text.length) found.add(Match(template, values))
                    return
                }
                val field = fields[i]
                val following = literals[i + 1]
                val max = minOf(text.length, at + field.limit)
                for (end in at + 1..max) {
                    if (--budget < 0) throw BudgetExceeded()
                    if (i == fields.lastIndex && end + following.length != text.length) continue
                    if (!text.startsWith(following, end)) continue
                    val value = text.substring(at, end)
                    if (!field.grammar.matches(value)) continue
                    visit(i + 1, end + following.length, values + (field.name to value))
                    if (found.size > 1) return
                }
            }
            try { visit(0, literals.first().length, emptyMap()) }
            catch (_: BudgetExceeded) { return null }
            if (found.size > 1) return null
        }
        val match = found.singleOrNull() ?: return null
        val t = match.template
        val values = match.values
        val amount = amount(values.getValue("amount"), t.unit)?.takeIf { it > 0 } ?: return null
        val balance = amount(values.getValue("balance"), t.unit) ?: return null
        val date = values["date"]?.let { reportedDate(it, requireNotNull(t.dateLayout)) ?: return null }
        val hint = values["account"]?.let {
            val digits = it.filter { c -> c in '0'..'9' }
            if (digits.length < 4) return null
            "****" + digits.takeLast(4)
        }
        return RecognizedSms(t.bankCode, t.direction, amount, balance, hint, date,
            ManagedTemplateVersion.forTemplate(settings.profile.revision, t.id))
    }
}
