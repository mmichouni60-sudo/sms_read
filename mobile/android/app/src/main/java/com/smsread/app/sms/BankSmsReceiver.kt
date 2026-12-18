package com.smsread.app.sms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log
import com.smsread.app.data.SmsDatabase
import com.smsread.app.data.SmsEvent
import com.smsread.app.sync.SyncWorker
import com.smsread.app.sync.PersianTransactionTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.time.Instant

/**
 * Persist a recognized candidate in encrypted storage before queuing network work.
 * Never log raw SMS. Platform multipart delivery and device behavior remain release gates.
 */
class BankSmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val receivedAt = System.currentTimeMillis()
        val messages = try { Telephony.Sms.Intents.getMessagesFromIntent(intent) } catch (_: Exception) { return }
        if (messages.isNullOrEmpty()) return
        val sender = messages.firstOrNull()?.originatingAddress.orEmpty()
        if (sender.isBlank() || messages.any { it?.originatingAddress != sender || it?.messageBody.isNullOrEmpty() }) return
        // Android normally supplies the segments of one message in this intent.
        // Reject mixed senders instead of concatenating unrelated content.
        val raw = messages.joinToString("") { it?.messageBody.orEmpty() }
        val parsed = BankSmsParser.parse(sender, raw, TemplateUnitSettings(context).read()) ?: return
        val reportedDate = if (parsed.parserVersion == BankTemplateParser.VERSION) parsed.dateText
            else PersianTransactionTime.validatedReportedDate(parsed.dateText, Instant.ofEpochMilli(receivedAt))
        val pending = goAsync()
        val appContext = context.applicationContext
        Thread {
            try {
                runBlocking {
                    withTimeout(8000L) {
                        withContext(Dispatchers.IO) {
                            SmsDatabase.get(appContext).events().insert(
                                SmsEvent(
                                    eventId = UUID.randomUUID().toString(),
                                    sender = sender,
                                    rawText = raw,
                                    receivedAtMillis = receivedAt,
                                    bankCode = parsed.bank.name,
                                    direction = parsed.direction.name,
                                    amountIrr = parsed.amountIrr,
                                    balanceIrr = parsed.balanceIrr,
                                    accountHint = parsed.accountHint,
                                    dateText = reportedDate,
                                    parseStatus = "PARSED",
                                    parserVersion = parsed.parserVersion
                                )
                            )
                        }
                    }
                }
                SyncWorker.enqueue(appContext)
            } catch (e: Exception) {
                Log.e("BankSmsReceiver", "Local persistence failed; event may require recovery")
            } finally {
                pending.finish()
            }
        }.start()
    }
}
