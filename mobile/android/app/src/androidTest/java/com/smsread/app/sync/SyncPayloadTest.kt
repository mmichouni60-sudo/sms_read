package com.smsread.app.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.smsread.app.data.SmsEvent
import com.smsread.app.sms.ManagedTemplateVersion
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant

@RunWith(AndroidJUnit4::class)
class SyncPayloadTest {
    private val event = SmsEvent("3b7c8ccc-99c0-45b2-bb2c-17686d2bd4b0",
        "BANK", "synthetic", 1742540400000L, "MELLI", "DEPOSIT", 100, 200,
        "****1234", "1404/1/1 10:30", "PARSED")

    @Test fun legacyPayloadRemainsIdenticalOnRetryAfterUpgrade() {
        val expected = JSONObject().apply {
            put("event_id", event.eventId)
            put("bank_code", "MELLI")
            put("direction", "DEPOSIT")
            put("amount_irr", 100L)
            put("balance_irr", 200L)
            put("account_hint", "****1234")
            put("occurred_at_utc", JSONObject.NULL)
            put("occurred_at_jalali", JSONObject.NULL)
            put("timestamp_source", "RECEIVED")
            put("received_at_utc", Instant.ofEpochMilli(event.receivedAtMillis).toString())
            put("sender", "BANK")
            put("raw_sms", "synthetic")
            put("parser_version", "1")
        }
        assertEquals(expected.toString(), SyncPayload.transaction(event.copy(attemptCount = 5)).toString())
    }

    @Test fun newPayloadTransmitsReportedDateButNotConfirmedTime() {
        val updated = event.copy(parserVersion = "prototype-2")
        val payload = SyncPayload.transaction(updated)
        assertEquals("1404/1/1 10:30", payload.getString("occurred_at_jalali"))
        assertTrue(payload.isNull("occurred_at_utc"))
        assertEquals("RECEIVED", payload.getString("timestamp_source"))
        assertEquals("prototype-2", payload.getString("parser_version"))
        assertEquals(payload.toString(), SyncPayload.transaction(updated.copy(attemptCount = 9)).toString())
        assertTrue(SyncPayload.transaction(updated.copy(dateText = null)).isNull("occurred_at_jalali"))
    }

    @Test fun bankTemplatePartialDateRemainsUnconfirmedAndReplayStable() {
        val updated = event.copy(bankCode = "REFAH", parserVersion = "bank-template-1", dateText = "08/15 07:13")
        val payload = SyncPayload.transaction(updated)
        assertEquals("REFAH", payload.getString("bank_code"))
        assertEquals("bank-template-1", payload.getString("parser_version"))
        assertEquals("08/15 07:13", payload.getString("occurred_at_jalali"))
        assertTrue(payload.isNull("occurred_at_utc"))
        assertEquals("RECEIVED", payload.getString("timestamp_source"))
        assertEquals(payload.toString(), SyncPayload.transaction(updated.copy(attemptCount = 99)).toString())
    }

    @Test fun managedPayloadPreservesTemplateVersionAndNeverConfirmsTime() {
        val version = ManagedTemplateVersion.forTemplate(123, UUID.randomUUID().toString())
        val updated = event.copy(bankCode = "CUSTOM" + "A".repeat(26), parserVersion=version, dateText="09/27 10:51")
        val payload = SyncPayload.transaction(updated)
        assertEquals(updated.bankCode,payload.getString("bank_code"))
        assertEquals(version,payload.getString("parser_version"))
        assertEquals("09/27 10:51",payload.getString("occurred_at_jalali"))
        assertTrue(payload.isNull("occurred_at_utc"))
        assertEquals("RECEIVED",payload.getString("timestamp_source"))
        assertEquals(payload.toString(), SyncPayload.transaction(updated.copy(attemptCount=12)).toString())
    }

    @Test fun reportedDateValidationPreservesDateOnlyAndRejectsFutureAndNonLeap() {
        val at = Instant.parse("2025-03-21T07:00:00Z")
        assertEquals("1404/1/1", PersianTransactionTime.validatedReportedDate("1404/1/1", at))
        assertEquals("1404/1/1 10:30", PersianTransactionTime.validatedReportedDate("۱۴۰۴/۱/۱ ۱۰:۳۰", at))
        assertNull(PersianTransactionTime.validatedReportedDate("1400/12/30", at))
        assertNull(PersianTransactionTime.validatedReportedDate("1404/1/2", at))
        assertNull(PersianTransactionTime.validatedReportedDate("1404/1/1 11:00", at))
    }
}
