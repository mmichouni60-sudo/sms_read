package com.smsread.app.sync

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.net.URL
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class TemplateScope(val endpoint: String, val deviceId: String) {
    companion object {
        fun from(credentials: SyncCredentials): TemplateScope {
            val url = URL(credentials.endpoint.trimEnd('/'))
            require(url.protocol == "https" && url.host.isNotBlank() &&
                url.userInfo == null && url.query == null && url.ref == null)
            return TemplateScope(url.toString(), UUID.fromString(credentials.deviceId).toString())
        }
    }
    override fun toString() = "TemplateScope(redacted)"
}

internal data class CachedTemplateSettings(val settings: TemplateSettings, val fetchedAtMillis: Long) {
    override fun toString() = "CachedTemplateSettings(redacted)"
}

internal sealed class TemplateCacheRead {
    object Missing : TemplateCacheRead()
    object Foreign : TemplateCacheRead()
    object Invalid : TemplateCacheRead()
    data class Available(val value: CachedTemplateSettings) : TemplateCacheRead()
}

/** One atomic encrypted envelope. Binding survives token rotation, not device re-enrollment. */
internal class TemplateProfileStore(
    context: Context,
    prefsName: String = "managed_templates_v1",
    private val alias: String = "sms_read_managed_templates_v1"
) {
    private val prefs = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
            generateKey()
        }
    }

    private fun decode(credentials: SyncCredentials): TemplateCacheRead {
        val scope = TemplateScope.from(credentials)
        val envelope = prefs.getString("envelope", null) ?: return TemplateCacheRead.Missing
        require(envelope.length <= 1_500_000)
        val encrypted = JSONObject(envelope)
        val iv = Base64.decode(encrypted.getString("iv"), Base64.NO_WRAP)
        require(iv.size == 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, iv))
        val data = JSONObject(String(cipher.doFinal(Base64.decode(encrypted.getString("payload"), Base64.NO_WRAP)), Charsets.UTF_8))
        require(data.getInt("format") == 1)
        if (data.getString("endpoint") != scope.endpoint || data.getString("device_id") != scope.deviceId)
            return TemplateCacheRead.Foreign
        val time = data.getLong("fetched_at_millis")
        require(time > 0)
        val settings = TemplateSettingsJson.decode(data.getJSONObject("profile"), data.getJSONObject("catalog"))
        return TemplateCacheRead.Available(CachedTemplateSettings(settings, time))
    }

    fun read(credentials: SyncCredentials): TemplateCacheRead = synchronized(lock) {
        try { decode(credentials) }
        catch (_: Exception) { TemplateCacheRead.Invalid }
    }

    fun save(credentials: SyncCredentials, settings: TemplateSettings,
             fetchedAtMillis: Long = System.currentTimeMillis()): CachedTemplateSettings = synchronized(lock) {
        val scope = TemplateScope.from(credentials)
        require(fetchedAtMillis > 0)
        val previous = read(credentials)
        if (previous is TemplateCacheRead.Available) settings.requireSuccessorOf(previous.value.settings)
        // Only a fully validated authenticated download is allowed to recover an invalid envelope.
        val data = JSONObject().put("format", 1).put("endpoint", scope.endpoint)
            .put("device_id", scope.deviceId).put("fetched_at_millis", fetchedAtMillis)
            .put("profile", TemplateSettingsJson.encodeProfile(settings))
            .put("catalog", TemplateSettingsJson.encodeCatalog(settings))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        val payload = cipher.doFinal(data.toString().toByteArray(Charsets.UTF_8))
        val envelope = JSONObject().put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .put("payload", Base64.encodeToString(payload, Base64.NO_WRAP)).toString()
        require(envelope.length <= 1_500_000)
        check(prefs.edit().putString("envelope", envelope).commit())
        CachedTemplateSettings(settings, fetchedAtMillis)
    }

    /** Explicit auth denial invalidates this scope's cache; never clear another device's envelope. */
    fun clearFor(credentials: SyncCredentials) = synchronized(lock) {
        if (read(credentials) is TemplateCacheRead.Available) check(prefs.edit().remove("envelope").commit())
    }

    fun addListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.registerOnSharedPreferenceChangeListener(listener)
    fun removeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.unregisterOnSharedPreferenceChangeListener(listener)

    companion object { private val lock = Any() }
}
