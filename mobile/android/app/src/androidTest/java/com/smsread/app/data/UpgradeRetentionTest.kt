package com.smsread.app.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.smsread.app.sms.Bank
import com.smsread.app.sms.TemplateMoneyUnit
import com.smsread.app.sms.TemplateUnitSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Runs only with an explicit argument in a disposable, freshly installed CI emulator. */
@RunWith(AndroidJUnit4::class)
class UpgradeRetentionTest {
    @Test fun encryptedStateSurvivesSignedUpgrade() = runBlocking(Dispatchers.IO) {
        val phase = InstrumentationRegistry.getArguments().getString("upgradePhase")
        assumeTrue("Dedicated signed-upgrade emulator only", phase == "seed" || phase == "verify")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dao = SmsDatabase.get(context).events()
        val settings = TemplateUnitSettings(context)
        // Invented transaction; never triggers a sync or a real SMS.
        val event = SmsEvent("upgrade-ci-only", "test", "synthetic upgrade fixture", 100L,
            "REFAH", "WITHDRAWAL", 1250000L, 9990000L, "****6789", "08/15 07:13",
            "PARSED", parserVersion = "bank-template-1")
        val expected = mapOf(Bank.REFAH to TemplateMoneyUnit.RIAL)
        when (phase) {
            "seed" -> {
                assertEquals(0L, dao.observeLocalStats().first().total)
                assertTrue(settings.read().isEmpty())
                settings.save(expected)
                assertTrue(context.getSharedPreferences("bank_template_units", 0).edit().commit())
                dao.insert(event)
            }
            "verify" -> Unit // no writes and no recreation of missing data
        }
        assertEquals(expected, settings.read())
        assertEquals(LocalSmsStats(1, 1, 1, 0, 0), dao.observeLocalStats().first())
        assertEquals(listOf(event), dao.pending())
        Unit
    }
}
