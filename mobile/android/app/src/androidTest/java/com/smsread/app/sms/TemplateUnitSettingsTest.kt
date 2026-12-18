package com.smsread.app.sms

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.smsread.app.OfflineSmsPresentation
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class TemplateUnitSettingsTest {
    @Test fun isolatedPreferencesRequireOptInAndPreserveIndividualUnits() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "test-template-units-" + UUID.randomUUID()
        val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val store = TemplateUnitSettings(prefs)
        try {
            assertTrue(store.read().isEmpty())
            val sms = "حساب1111222233\nواریز2,000\nمانده4,000\n05/08/15-07:10"
            assertTrue(OfflineSmsPresentation.preview("Bank Mellat", sms).contains("واحد مبلغ"))
            store.save(mapOf(Bank.MELLAT to TemplateMoneyUnit.RIAL, Bank.REFAH to TemplateMoneyUnit.TOMAN))
            val reread = TemplateUnitSettings(context.getSharedPreferences(name, Context.MODE_PRIVATE)).read()
            assertEquals(TemplateMoneyUnit.RIAL, reread[Bank.MELLAT])
            assertEquals(TemplateMoneyUnit.TOMAN, reread[Bank.REFAH])
            assertNull(reread[Bank.PASARGAD])
            val result = OfflineSmsPresentation.preview("Bank Mellat", sms, templateUnits = reread)
            assertTrue(result.contains("شناسایی شد"))
            assertTrue(result.contains("سال دو رقمی"))
            assertTrue(result.contains("ذخیره نشده"))
            store.save(emptyMap())
            assertTrue(store.read().isEmpty())
            prefs.edit().putString("MELLAT", "CORRUPT").commit()
            assertTrue(store.read().isEmpty())
        } finally { context.deleteSharedPreferences(name) }
    }
}
