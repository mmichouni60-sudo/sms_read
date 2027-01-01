package com.smsread.app.sync

import java.text.Normalizer
import java.util.Locale
import java.util.UUID

/** Server schema v1. These are bounded declarative templates, never executable code or free regex. */
internal data class CatalogBank(val code: String, val displayName: String, val privateBank: Boolean) {
    init {
        require(BANK_CODE.matches(code))
        require(displayName.codePointCount(0, displayName.length) in 1..100)
        require(displayName.isNotBlank() && !displayName.any { it.isISOControl() })
        require(privateBank == code.startsWith("CUSTOM"))
        require(!privateBank || code.length == 32)
    }
    override fun toString() = "CatalogBank(redacted)"
}

internal const val MAX_TEMPLATE_REVISION = 9007199254740991L
internal val BANK_CODE = Regex("[A-Z]{2,32}")
private val senderPattern = Regex("[A-Za-z0-9+._ -]{1,64}")
internal val TEMPLATE_PLACEHOLDER = Regex("""\{(amount|balance|account|date)\}""")
internal val TEMPLATE_DATE_LAYOUTS = setOf(
    "JALALI_FULL_SPACE", "JALALI_FULL_DASH", "JALALI_SHORT_YEAR_DASH",
    "JALALI_MONTH_DAY_DASH", "JALALI_MONTH_DAY_UNDERSCORE", "JALALI_COMPACT_MONTH_DAY_DASH"
)

internal fun normalizedTemplateText(value: String): String =
    Normalizer.normalize(value, Normalizer.Form.NFKC)
        .replace('ي', 'ی').replace('ك', 'ک').lowercase(Locale.ROOT)

internal data class ManagedSmsTemplate(
    val id: String, val bankCode: String, val sender: String, val direction: String,
    val unit: String, val pattern: String, val dateLayout: String?, val enabled: Boolean
) {
    init {
        require(UUID.fromString(id).toString() == id)
        require(BANK_CODE.matches(bankCode))
        require(senderPattern.matches(sender) && sender == sender.trim() && sender.any { it.isLetterOrDigit() })
        require(direction in setOf("DEPOSIT", "WITHDRAWAL") && unit in setOf("RIAL", "TOMAN"))
        require(pattern.codePointCount(0, pattern.length) in 12..1024 && pattern == pattern.trim())
        require(pattern.count { it == '\n' } <= 15)
        var index = 0
        while (index < pattern.length) {
            val cp = pattern.codePointAt(index)
            require(cp == 10 || cp == 0x200c || Character.getType(cp) !in setOf(
                Character.CONTROL.toInt(), Character.FORMAT.toInt(), Character.SURROGATE.toInt(),
                Character.PRIVATE_USE.toInt(), Character.UNASSIGNED.toInt()))
            index += Character.charCount(cp)
        }
        val matches = TEMPLATE_PLACEHOLDER.findAll(pattern).toList()
        val names = matches.map { it.groupValues[1] }
        require(names.size == names.toSet().size && "amount" in names && "balance" in names)
        require(matches.zipWithNext().none { (first, next) -> first.range.last + 1 == next.range.first })
        require((dateLayout != null) == ("date" in names))
        require(dateLayout == null || dateLayout in TEMPLATE_DATE_LAYOUTS)
        val literal = TEMPLATE_PLACEHOLDER.replace(pattern, "")
        require('{' !in literal && '}' !in literal && !Regex("""\p{Nd}{4,}""").containsMatchIn(literal))
        val text = normalizedTemplateText(literal)
        require(listOf("رمز", "کد تایید", "کد تأیید", "کد یکبار", "otp", "password",
            "verification code", "cvv").none { it in text })
        require(listOf("مانده", "موجودی", "balance", "bal:").any { it in text })
        val amount = matches.single { it.groupValues[1] == "amount" }
        val left = pattern.substring(0, amount.range.first).trimEnd()
        val right = pattern.substring(amount.range.last + 1).trimStart()
        val positive = left.endsWith("+") || right.startsWith("+")
        val negative = left.endsWith("-") || right.startsWith("-")
        if (direction == "DEPOSIT") {
            require(!negative && (positive || listOf("واریز", "بستانکار", "deposit", "credit").any { it in text }))
        } else {
            require(!positive && (negative || listOf("برداشت", "خرید", "بدهکار", "withdrawal", "debit",
                "payment", "purchase").any { it in text }))
        }
    }
    override fun toString() = "ManagedSmsTemplate(redacted)"
}

internal data class TemplateProfile(val revision: Long, val configured: Boolean, val templates: List<ManagedSmsTemplate>) {
    init {
        require(revision in 0..MAX_TEMPLATE_REVISION)
        require((revision == 0L) == !configured && (configured || templates.isEmpty()))
        require(templates.size <= 50)
        require(templates.map { it.id }.toSet().size == templates.size)
        require(templates.map { normalizedTemplateText(it.sender) to normalizedTemplateText(it.pattern) }
            .toSet().size == templates.size)
    }
    val activeCount get() = templates.count { it.enabled }
    override fun toString() = "TemplateProfile(revision=$revision, configured=$configured)"
}

internal data class TemplateSettings(val profile: TemplateProfile, val banks: List<CatalogBank>) {
    init {
        require(banks.size in 1..100)
        require(banks.count { it.privateBank } <= 50)
        require(banks.map { it.code }.toSet().size == banks.size)
        val codes = banks.map { it.code }.toSet()
        require(profile.templates.all { it.bankCode in codes })
    }

    /** A profile revision cannot go backwards or change content without incrementing. */
    fun requireSuccessorOf(previous: TemplateSettings) {
        require(profile.revision >= previous.profile.revision)
        if (profile.revision == previous.profile.revision) require(profile == previous.profile)
        // Migration 008 catalog entries are immutable; do not silently lose cached bank names.
        val current = banks.associateBy { it.code }
        require(previous.banks.all { current[it.code] == it })
    }
    override fun toString() = "TemplateSettings(redacted, revision=${profile.revision})"
}
