package com.smsread.app

import com.smsread.app.sync.CatalogBank

internal object BankDisplay {
    val builtIn = linkedMapOf("MELLI" to "ملی", "MELLAT" to "ملت", "SADERAT" to "صادرات",
        "PARSIAN" to "پارسیان", "SAMAN" to "سامان", "PASARGAD" to "پاسارگاد",
        "TEJARAT" to "تجارت", "KESHAVARZI" to "کشاورزی", "REFAH" to "رفاه")

    fun names(catalog: List<CatalogBank>): Map<String,String> = builtIn + catalog.associate { it.code to it.displayName }
    fun name(code: String?, names: Map<String,String> = builtIn): String =
        if (code == null) "نامشخص" else names[code] ?: code

    /** Keep historical bank codes filterable even if configuration is currently unavailable. */
    fun filters(names: Map<String,String>, stored: List<String> = emptyList()): List<Pair<String?,String>> {
        val codes = (names.keys + stored).distinct()
        return listOf(null to "همه بانک‌ها") + codes.map { code ->
            code to if (code in builtIn) "بانک " + name(code, names) else name(code, names)
        }
    }
}
