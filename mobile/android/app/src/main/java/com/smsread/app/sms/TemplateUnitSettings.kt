package com.smsread.app.sms

import android.content.Context
import android.content.SharedPreferences

/** Only a currency preference, never SMS data or account information. */
internal class TemplateUnitSettings(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences(
        "bank_template_units", Context.MODE_PRIVATE))

    fun read(): Map<Bank, TemplateMoneyUnit> = BankTemplateParser.supportedBanks.mapNotNull { bank ->
        val value = runCatching { prefs.getString(bank.name, null)?.let { TemplateMoneyUnit.valueOf(it) } }.getOrNull()
        value?.let { bank to it }
    }.toMap()

    fun save(units: Map<Bank, TemplateMoneyUnit>) {
        val editor = prefs.edit()
        BankTemplateParser.supportedBanks.forEach { bank ->
            val unit = units[bank]
            if (unit == null) editor.remove(bank.name) else editor.putString(bank.name, unit.name)
        }
        editor.apply()
    }
}
