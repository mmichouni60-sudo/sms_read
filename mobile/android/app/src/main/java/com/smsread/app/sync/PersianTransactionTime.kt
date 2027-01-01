package com.smsread.app.sync

import android.icu.util.Calendar
import android.icu.util.TimeZone
import android.icu.util.ULocale
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale

/** Strict Persian civil date entry, anchored to Iran's historical timezone rules.
 * Never infer a transaction time from its receipt timestamp.
 */
internal object PersianTransactionTime {
    private val iran = ZoneId.of("Asia/Tehran")
    private val iranian = ULocale("fa_IR@calendar=persian")
    private val pattern = Regex("""([0-9]{4})/([0-9]{1,2})/([0-9]{1,2})[ ]+([0-9]{1,2}):([0-9]{2})(?::([0-9]{2}))?""")

    private fun calendar() = Calendar.getInstance(TimeZone.getTimeZone("UTC"), iranian).apply {
        check(type == "persian")
        isLenient = false
        clear()
    }

    private fun latinDigits(value: String) = value.map { c ->
        when (c) {
            in '۰'..'۹' -> ('0'.code + c.code - '۰'.code).toChar()
            in '٠'..'٩' -> ('0'.code + c.code - '٠'.code).toChar()
            else -> c
        }
    }.joinToString("")

    private fun persianDigits(value: String) = value.map { c ->
        if (c in '0'..'9') ('۰'.code + c.code - '0'.code).toChar() else c
    }.joinToString("")

    /** Empty input stays empty. DST overlaps/gaps are rejected rather than guessed. */
    fun toUtc(input: String, now: Instant = Instant.now()): String {
        if (input.isBlank()) return ""
        val fields = requireNotNull(pattern.matchEntire(latinDigits(input.trim()))) { "Invalid Persian date format" }
            .groupValues
        val y = fields[1].toInt()
        val m = fields[2].toInt()
        val d = fields[3].toInt()
        val h = fields[4].toInt()
        val min = fields[5].toInt()
        val sec = fields[6].takeIf { it.isNotEmpty() }?.toInt() ?: 0
        require(y in 1300..1499 && m in 1..12 && d in 1..31 && h in 0..23 && min in 0..59 && sec in 0..59)
        val cal = calendar().apply { set(y, m - 1, d, h, min, sec); set(Calendar.MILLISECOND, 0) }
        val wall = Instant.ofEpochMilli(cal.timeInMillis).atOffset(ZoneOffset.UTC).toLocalDateTime()
        val offsets = iran.rules.getValidOffsets(wall)
        require(offsets.size == 1) { "Ambiguous or nonexistent Iran local time" }
        val utc = wall.toInstant(offsets.single())
        require(!utc.isAfter(now.plusSeconds(300))) { "Future timestamp" }
        return utc.toString()
    }

    /** Validate a reported Persian date, not an authenticated transaction time.
     * Date-only input remains date-only; noon is used only to validate the civil day.
     */
    fun validatedReportedDate(value: String?, received: Instant): String? {
        if (value.isNullOrBlank()) return null
        return try {
            val normalized = latinDigits(value.trim())
            if (normalized.matches(Regex("""[0-9]{4}/[0-9]{1,2}/[0-9]{1,2}"""))) {
                val instant = Instant.parse(toUtc(normalized + " 12:00", received.plusSeconds(86400)))
                if (instant.atZone(iran).toLocalDate().isAfter(received.atZone(iran).toLocalDate())) null
                else normalized
            } else {
                toUtc(normalized, received)
                normalized
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Format server UTC/offset timestamp in the Persian calendar, independent of phone location. */
    fun format(value: String?): String? {
        if (value.isNullOrBlank()) return null
        return try {
            val wall = OffsetDateTime.parse(value).toInstant().atZone(iran).toLocalDateTime()
            val cal = calendar().apply { timeInMillis = wall.toInstant(ZoneOffset.UTC).toEpochMilli() }
            val result = String.format(Locale.ROOT, "%04d/%02d/%02d %02d:%02d:%02d",
                cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH),
                cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), cal.get(Calendar.SECOND))
            persianDigits(result)
        } catch (_: Exception) {
            null
        }
    }
}
