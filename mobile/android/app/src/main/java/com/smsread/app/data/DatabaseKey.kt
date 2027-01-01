package com.smsread.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal object DatabaseKey {
    private const val ALIAS = "sms_read_database_key_v1"

    fun loadOrCreate(context: Context): ByteArray =
        loadOrCreate(context, ALIAS, "database_key", "sms_read_encrypted.db")

    @Synchronized
    internal fun loadOrCreate(context: Context, alias: String, preferenceName: String, databaseName: String): ByteArray {
        val prefs = context.getSharedPreferences(preferenceName, Context.MODE_PRIVATE)
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val payload = prefs.getString("wrapped", null)
        val iv = prefs.getString("iv", null)
        val existing = store.getKey(alias, null) as? SecretKey
        if (payload != null || iv != null) {
            check(payload != null && iv != null && existing != null) { "Database key unavailable" }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, existing, GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            return cipher.doFinal(Base64.decode(payload, Base64.NO_WRAP)).also { check(it.size == 32) }
        }
        val database = context.getDatabasePath(databaseName)
        check(listOf("", "-wal", "-shm", "-journal").none { suffix ->
            File(database.path + suffix).exists()
        }) { "Existing database key unavailable" }
        val key = existing ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
            generateKey()
        }
        val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val wrapped = cipher.doFinal(secret)
            check(prefs.edit().putString("wrapped", Base64.encodeToString(wrapped, Base64.NO_WRAP))
                .putString("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP)).commit())
            return secret
        } catch (e: Exception) {
            secret.fill(0)
            throw e
        }
    }
}
