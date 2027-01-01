package com.smsread.app.sync
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class SyncCredentialStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("sync_credentials", Context.MODE_PRIVATE)
    private val alias = "sms_read_sync_v1"
    private fun key(create: Boolean): SecretKey = synchronized(Companion) {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return@synchronized it }
        check(create)
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
            generateKey()
        }
    }
    fun save(value: SyncCredentials) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        val json = JSONObject().put("endpoint", value.endpoint).put("deviceId", value.deviceId)
            .put("accessToken", value.accessToken).put("refreshToken", value.refreshToken ?: JSONObject.NULL)
            .put("tlsFingerprint", value.tlsFingerprint?.let { TlsTransport.fingerprint(it) } ?: JSONObject.NULL)
        val encrypted = cipher.doFinal(json.toString().toByteArray(Charsets.UTF_8))
        check(prefs.edit().putString("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString("payload", Base64.encodeToString(encrypted, Base64.NO_WRAP)).commit())
    }
    fun load(): SyncCredentials? {
        val payload = prefs.getString("payload", null) ?: return null
        val iv = prefs.getString("iv", null) ?: error("Missing credential IV")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
        val json = JSONObject(String(cipher.doFinal(Base64.decode(payload, Base64.NO_WRAP)), Charsets.UTF_8))
        return SyncCredentials(json.getString("endpoint"), json.getString("deviceId"), json.getString("accessToken"),
            if (json.isNull("refreshToken")) null else json.getString("refreshToken"),
            if (json.isNull("tlsFingerprint")) null else TlsTransport.fingerprint(json.getString("tlsFingerprint")))
    }
    fun clear() { check(prefs.edit().clear().commit()) }
    companion object
}
