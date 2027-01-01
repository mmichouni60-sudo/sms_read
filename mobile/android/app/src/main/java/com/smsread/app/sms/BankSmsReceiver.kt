package com.smsread.app.sms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log
import com.smsread.app.data.SmsDatabase
import com.smsread.app.sync.SyncWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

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
        val pending = goAsync()
        val appContext = context.applicationContext
        Thread {
            try {
                val stored = runBlocking {
                    withTimeout(8000L) {
                        withContext(Dispatchers.IO) {
                            val mode = SmsRecognition.mode(appContext)
                            val event = SmsRecognition.event(sender, raw, receivedAt, mode,
                                if (mode == RecognitionMode.Legacy) TemplateUnitSettings(appContext).read() else emptyMap())
                                ?: return@withContext false
                            SmsDatabase.get(appContext).events().insert(event)
                            true
                        }
                    }
                }
                if (stored) SyncWorker.enqueue(appContext)
            } catch (e: Exception) {
                Log.e("BankSmsReceiver", "Local persistence failed; event may require recovery")
            } finally {
                pending.finish()
            }
        }.start()
    }
}
