package com.smsread.app.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.smsread.app.sms.Bank
import com.smsread.app.sms.TemplateMoneyUnit
import com.smsread.app.sms.TemplateUnitSettings
import com.smsread.app.sync.*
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
        val cache = TemplateProfileStore(context, "upgrade_ci_template_cache", "upgrade_ci_template_key")
        val creds = SyncCredentials("https://example.invalid", "12345678-1234-1234-1234-123456789abc", "synthetic-token")
        val profile = TemplateSettings(TemplateProfile(2, true, emptyList()), listOf(CatalogBank("REFAH", "رفاه", false)))
        when (phase) {
            "seed" -> {
                assertEquals(0L, dao.observeLocalStats().first().total)
                assertTrue(settings.read().isEmpty())
                settings.save(expected)
                assertTrue(context.getSharedPreferences("bank_template_units", 0).edit().commit())
                dao.insert(event)
                assertSame(TemplateCacheRead.Missing, cache.read(creds))
                cache.save(creds, profile, 100L)
            }
            "verify" -> Unit // no writes and no recreation of missing data
        }
        assertEquals(expected, settings.read())
        val downloaded = (cache.read(creds) as TemplateCacheRead.Available).value
        assertEquals(profile, downloaded.settings)
        assertEquals(100L, downloaded.fetchedAtMillis)
        assertEquals(LocalSmsStats(1, 1, 1, 0, 0), dao.observeLocalStats().first())
        assertEquals(listOf(event), dao.pending())
        Unit
    }
}
