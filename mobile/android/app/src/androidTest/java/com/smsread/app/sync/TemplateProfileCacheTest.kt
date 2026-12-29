package com.smsread.app.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyStore
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class TemplateProfileCacheTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val bankCode = "CUSTOM" + "B".repeat(26)
    private val bank = CatalogBank(bankCode, "بانک ساختگی", true)
    private val credentials = SyncCredentials("https://example.invalid", UUID.randomUUID().toString(),
        "synthetic-token", "synthetic-refresh")
    private val template = ManagedSmsTemplate(UUID.randomUUID().toString(), bankCode, "TEST.BANK",
        "DEPOSIT", "TOMAN", "واریز{amount}\nمانده{balance}", null, true)
    private fun settings(revision: Long = 1, active: Boolean = true) =
        TemplateSettings(TemplateProfile(revision, true, listOf(template.copy(enabled = active))), listOf(bank))

    private fun withCache(block: (TemplateProfileStore, String, String) -> Unit) {
        val name = "template_test_" + UUID.randomUUID().toString()
        val alias = name + "_key"
        try { block(TemplateProfileStore(context, name, alias), name, alias) }
        finally {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
        }
    }

    @Test fun strictJsonRoundTripAndInvalidSchemaOrTypes() {
        val valid = settings()
        val p = TemplateSettingsJson.encodeProfile(valid)
        val c = TemplateSettingsJson.encodeCatalog(valid)
        assertEquals(valid, TemplateSettingsJson.decode(p, c))
        for (changed in listOf(JSONObject(p.toString()).put("schema_version", 2),
            JSONObject(p.toString()).put("revision", "1"),
            JSONObject(p.toString()).put("configured", "true"),
            JSONObject(p.toString()).put("unknown", 1))) {
            assertTrue(runCatching { TemplateSettingsJson.decode(changed, c) }.isFailure)
        }
        assertTrue(runCatching { TemplateSettingsJson.decode(p, JSONObject().put("banks", org.json.JSONArray())) }.isFailure)
    }

    @Test fun downloadRequiresBothResponsesInOrder() = runBlocking {
        val calls = mutableListOf<String>()
        val valid = settings()
        val result = downloadTemplateSettings { path ->
            calls.add(path)
            when (path) {
                "/v1/sms-template-profile" -> TemplateSettingsJson.encodeProfile(valid)
                "/v1/sms-template-catalog" -> TemplateSettingsJson.encodeCatalog(valid)
                else -> error("Unexpected endpoint")
            }
        }
        assertEquals(listOf("/v1/sms-template-profile","/v1/sms-template-catalog"), calls)
        assertEquals(valid, result)
        assertTrue(runCatching {
            downloadTemplateSettings { path ->
                if (path.endsWith("profile")) TemplateSettingsJson.encodeProfile(valid)
                else throw java.io.IOException("Synthetic partial response")
            }
        }.isFailure)
    }

    @Test fun encryptedCacheSurvivesReopeningAndTokenRotationButNotOtherDeviceOrServer() = withCache { store, name, alias ->
        assertSame(TemplateCacheRead.Missing, store.read(credentials))
        val original = store.save(credentials, settings(3), 123456L)
        val raw = context.getSharedPreferences(name, Context.MODE_PRIVATE).getString("envelope", "")!!
        for (sensitive in listOf(template.pattern, template.sender, bank.displayName, credentials.endpoint,
            credentials.deviceId, credentials.accessToken, credentials.refreshToken!!))
            assertFalse(raw.contains(sensitive))
        val reopened = TemplateProfileStore(context, name, alias)
        val rotated = credentials.copy(accessToken = "rotated", refreshToken = "rotated-refresh")
        assertEquals(original, (reopened.read(rotated) as TemplateCacheRead.Available).value)
        val otherDevice = credentials.copy(deviceId = UUID.randomUUID().toString())
        assertSame(TemplateCacheRead.Foreign, reopened.read(otherDevice))
        assertSame(TemplateCacheRead.Foreign, reopened.read(credentials.copy(endpoint = "https://other.invalid")))
        reopened.clearFor(otherDevice)
        assertTrue(reopened.read(credentials) is TemplateCacheRead.Available)
        reopened.clearFor(rotated)
        assertSame(TemplateCacheRead.Missing, reopened.read(credentials))
    }

    @Test fun staleOrConflictingDownloadCannotReplaceLastGoodCache() = withCache { store, _, _ ->
        val original = store.save(credentials, settings(3), 100L)
        assertTrue(runCatching { store.save(credentials, settings(2), 200L) }.isFailure)
        assertTrue(runCatching { store.save(credentials, settings(3, false), 201L) }.isFailure)
        assertEquals(original, (store.read(credentials) as TemplateCacheRead.Available).value)
        val configuredEmpty = TemplateSettings(TemplateProfile(4, true, emptyList()), listOf(bank))
        store.save(credentials, configuredEmpty, 300L)
        assertEquals(configuredEmpty, (store.read(credentials) as TemplateCacheRead.Available).value.settings)
    }

    @Test fun corruptedEnvelopeNeverReturnsSettingsAndValidDownloadCanRecover() = withCache { store, name, _ ->
        store.save(credentials, settings(), 100L)
        val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val envelope = JSONObject(prefs.getString("envelope", "")!!)
        val encrypted = android.util.Base64.decode(envelope.getString("payload"), android.util.Base64.NO_WRAP)
        encrypted[encrypted.lastIndex] = (encrypted.last().toInt() xor 1).toByte()
        envelope.put("payload", android.util.Base64.encodeToString(encrypted, android.util.Base64.NO_WRAP))
        assertTrue(prefs.edit().putString("envelope", envelope.toString()).commit())
        assertSame(TemplateCacheRead.Invalid, store.read(credentials))
        store.save(credentials, settings(2), 300L)
        assertEquals(2L, (store.read(credentials) as TemplateCacheRead.Available).value.settings.profile.revision)
    }
}
