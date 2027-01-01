package com.smsread.app.sms

import android.content.Context
import com.smsread.app.data.SmsEvent
import java.util.UUID
import com.smsread.app.sync.*
import java.time.Instant

internal sealed class RecognitionMode {
    object Legacy : RecognitionMode()
    object Unavailable : RecognitionMode()
    data class Managed(val settings: TemplateSettings) : RecognitionMode()
}

/** A missing/invalid snapshot for an enrolled device is not permission to fall back. */
internal object SmsRecognition {
    fun mode(context: Context): RecognitionMode = try {
        val credentials = SyncCredentialStore(context).load()
        if (credentials == null) RecognitionMode.Legacy
        else modeFor(true, TemplateProfileStore(context).read(credentials))
    } catch (_: Exception) { RecognitionMode.Unavailable }

    fun modeFor(enrolled: Boolean, cache: TemplateCacheRead): RecognitionMode = when {
        !enrolled -> RecognitionMode.Legacy
        cache is TemplateCacheRead.Available -> if (cache.value.settings.profile.configured)
            RecognitionMode.Managed(cache.value.settings) else RecognitionMode.Legacy
        else -> RecognitionMode.Unavailable
    }

    fun event(sender: String, body: String, receivedAtMillis: Long, mode: RecognitionMode,
              units: Map<Bank, TemplateMoneyUnit>): SmsEvent? {
        val parsed = parse(sender, body, Instant.ofEpochMilli(receivedAtMillis), mode, units) ?: return null
        return SmsEvent(UUID.randomUUID().toString(), sender, body, receivedAtMillis, parsed.bankCode,
            parsed.direction, parsed.amountIrr, parsed.balanceIrr, parsed.accountHint, parsed.dateText,
            "PARSED", parserVersion = parsed.parserVersion)
    }

    fun parse(sender: String, body: String, received: Instant, mode: RecognitionMode,
              units: Map<Bank, TemplateMoneyUnit>): RecognizedSms? = when (mode) {
        RecognitionMode.Unavailable -> null
        is RecognitionMode.Managed -> ManagedTemplateParser.parse(sender, body, mode.settings)
        RecognitionMode.Legacy -> BankSmsParser.parse(sender, body, units)?.let { parsed ->
            val date = if (parsed.parserVersion == BankTemplateParser.VERSION) parsed.dateText
                else PersianTransactionTime.validatedReportedDate(parsed.dateText, received)
            RecognizedSms(parsed.bank.name, parsed.direction.name, parsed.amountIrr, parsed.balanceIrr,
                parsed.accountHint, date, parsed.parserVersion)
        }
    }
}
