package com.smsread.app.sync

import com.smsread.app.data.SmsEvent
import com.smsread.app.sms.ManagedTemplateVersion
import org.json.JSONObject
import java.time.Instant

/**
 * Persist the parser/wire version per event. Never change fields on a previously
 * attempted event: the server hashes the canonical payload for idempotent retry.
 */
internal object SyncPayload {
    fun transaction(event: SmsEvent): JSONObject {
        val reportedDate = when (event.parserVersion) {
            "1" -> null // Exact legacy payload, including null date even if locally extracted.
            "prototype-2", "bank-template-1" -> event.dateText
            else -> if (ManagedTemplateVersion.valid(event.parserVersion)) event.dateText
                else error("Unsupported parser version")
        }
        return JSONObject().apply {
            put("event_id", event.eventId)
            put("bank_code", event.bankCode ?: JSONObject.NULL)
            put("direction", event.direction ?: JSONObject.NULL)
            put("amount_irr", event.amountIrr ?: JSONObject.NULL)
            put("balance_irr", event.balanceIrr ?: JSONObject.NULL)
            put("account_hint", event.accountHint ?: JSONObject.NULL)
            // The reported date is unverified. Only a separate explicit confirmation
            // may turn it into a trusted occurrence time for balance reconciliation.
            put("occurred_at_utc", JSONObject.NULL)
            put("occurred_at_jalali", reportedDate ?: JSONObject.NULL)
            put("timestamp_source", "RECEIVED")
            put("received_at_utc", Instant.ofEpochMilli(event.receivedAtMillis).toString())
            put("sender", event.sender)
            put("raw_sms", event.rawText)
            put("parser_version", event.parserVersion)
        }
    }
}
