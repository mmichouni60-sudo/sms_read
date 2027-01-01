package com.smsread.app.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant

@RunWith(AndroidJUnit4::class)
class PersianTransactionTimeTest {
    private val now = Instant.parse("2026-12-01T00:00:00Z")

    @Test fun nowruzAndPersianDigits() {
        assertEquals("2025-03-21T07:00:00Z", PersianTransactionTime.toUtc("۱۴۰۴/۰۱/۰۱ ۱۰:۳۰", now))
        assertEquals("۱۴۰۴/۰۱/۰۱ ۱۰:۳۰:۰۰", PersianTransactionTime.format("2025-03-21T07:00:00Z"))
    }

    @Test fun arabicDigitsAndSeconds() {
        assertEquals("2025-03-21T07:00:05Z", PersianTransactionTime.toUtc("١٤٠٤/٠١/٠١ ١٠:٣٠:٠٥", now))
        assertEquals("۱۴۰۴/۰۱/۰۱ ۱۰:۳۰:۰۵", PersianTransactionTime.format("2025-03-21T10:30:05+03:30"))
    }

    @Test fun leapYearAndMidnightCrossing() {
        assertEquals("2021-03-19T20:30:00Z", PersianTransactionTime.toUtc("1399/12/30 00:00", now))
        assertEquals("۱۳۹۹/۱۲/۳۰ ۰۰:۰۰:۰۰", PersianTransactionTime.format("2021-03-19T20:30:00Z"))
    }

    @Test fun usesHistoricalIranDaylightSavingOffset() {
        assertEquals("2021-06-22T06:00:00Z", PersianTransactionTime.toUtc("1400/04/01 10:30", now))
        assertEquals("۱۴۰۰/۰۴/۰۱ ۱۰:۳۰:۰۰", PersianTransactionTime.format("2021-06-22T06:00:00Z"))
    }

    @Test fun invalidDatesAndClockAreRejected() {
        listOf("1400/12/30 10:00", "1404/07/31 10:00", "1404/01/01 24:00",
            "1404/13/01 10:00", "1404/01/01", "1400/01/02 00:30", "1499/01/01 00:00").forEach { input ->
            try {
                PersianTransactionTime.toUtc(input, now)
                fail("Expected invalid date/time: $input")
            } catch (_: IllegalArgumentException) {
                // Invalid Persian date, DST gap, or future.
            }
        }
    }

    @Test fun unknownAndMalformedServerTimeNeverBecomeReceiptTime() {
        assertEquals("", PersianTransactionTime.toUtc(" ", now))
        assertNull(PersianTransactionTime.format(null))
        assertNull(PersianTransactionTime.format("2025-03-21T07:00:00"))
        assertNull(PersianTransactionTime.format("not a timestamp"))
    }
}
