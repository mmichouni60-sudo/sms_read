package com.smsread.app.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStore
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class DatabaseKeyTest {
    private lateinit var context: Context
    private lateinit var alias: String
    private lateinit var preferenceName: String
    private lateinit var databaseName: String

    @Before fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        val id = UUID.randomUUID().toString()
        alias = "sms-read-test-$id"
        preferenceName = "sms-read-test-$id"
        databaseName = "sms-read-test-$id.db"
    }

    @After fun tearDown() {
        // Only UUID-namespaced test fixtures may be removed.
        context.deleteDatabase(databaseName)
        for (suffix in listOf("", "-wal", "-shm", "-journal")) file(suffix).delete()
        context.deleteSharedPreferences(preferenceName)
        keyStore().deleteEntry(alias)
    }

    private fun prefs(): SharedPreferences = context.getSharedPreferences(preferenceName, Context.MODE_PRIVATE)
    private fun file(suffix: String = "") = File(context.getDatabasePath(databaseName).path + suffix)
    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun loadKey(): ByteArray = DatabaseKey.loadOrCreate(context, alias, preferenceName, databaseName)
    private fun marker(suffix: String = ""): ByteArray = "test-database-artifact".toByteArray().also {
        file(suffix).parentFile!!.mkdirs()
        file(suffix).writeBytes(it)
    }

    private fun expectFailure(action: () -> Unit) {
        try {
            action()
            fail("Expected key access to fail closed")
        } catch (_: Exception) {
            // Validate that state and files remain intact in each test.
        }
    }

    @Test fun generatedKeyCanBeUnwrappedWithoutStoringRawSecret() {
        val original = loadKey()
        val second = loadKey()
        try {
            assertEquals(32, original.size)
            assertArrayEquals(original, second)
            val wrapped = prefs().getString("wrapped", null)
            assertNotNull(wrapped)
            assertNotEquals(Base64.encodeToString(original, Base64.NO_WRAP), wrapped)
            assertTrue(keyStore().containsAlias(alias))
        } finally {
            original.fill(0)
            second.fill(0)
        }
    }

    @Test fun lostKeystoreAliasPreservesEncryptedDatabaseAndWrappedKey() {
        System.loadLibrary("sqlcipher")
        val key = loadKey()
        val database = Room.databaseBuilder(context, SmsDatabase::class.java, databaseName)
            .openHelperFactory(SupportOpenHelperFactory(key))
            .build()
        try {
            database.openHelper.writableDatabase.execSQL(
                "INSERT INTO sms_events (eventId,sender,rawText,receivedAtMillis,parseStatus,syncStatus,attemptCount) VALUES ('test','BANK','synthetic',1,'UNPARSED','PENDING',0)"
            )
        } finally {
            database.close()
            key.fill(0)
        }
        val original = file().readBytes()
        assertTrue(original.isNotEmpty())
        val wrapped = prefs().getString("wrapped", null)
        val iv = prefs().getString("iv", null)
        keyStore().deleteEntry(alias)
        expectFailure { loadKey().fill(0) }
        assertFalse(keyStore().containsAlias(alias))
        assertEquals(wrapped, prefs().getString("wrapped", null))
        assertEquals(iv, prefs().getString("iv", null))
        assertArrayEquals(original, file().readBytes())
    }

    @Test fun missingMetadataCannotReplaceKeyWhenDatabaseExists() {
        loadKey().fill(0)
        val original = marker()
        assertTrue(prefs().edit().clear().commit())
        expectFailure { loadKey().fill(0) }
        assertTrue(prefs().all.isEmpty())
        assertArrayEquals(original, file().readBytes())
    }

    @Test fun orphanedDatabaseSidecarsPreventFreshKeyCreation() {
        for (suffix in listOf("-wal", "-shm", "-journal")) {
            val original = marker(suffix)
            expectFailure { loadKey().fill(0) }
            assertFalse(keyStore().containsAlias(alias))
            assertTrue(prefs().all.isEmpty())
            assertArrayEquals(original, file(suffix).readBytes())
            assertTrue(file(suffix).delete())
        }
    }

    @Test fun partialMetadataDoesNotRegenerateKey() {
        loadKey().fill(0)
        val wrapped = prefs().getString("wrapped", null)
        assertTrue(prefs().edit().remove("iv").commit())
        expectFailure { loadKey().fill(0) }
        assertTrue(keyStore().containsAlias(alias))
        assertEquals(wrapped, prefs().getString("wrapped", null))
        assertFalse(prefs().contains("iv"))
    }

    @Test fun tamperedWrappedKeyFailsAuthenticationWithoutReplacement() {
        val originalKey = loadKey()
        try {
            val wrapped = prefs().getString("wrapped", null)!!
            val corrupted = Base64.decode(wrapped, Base64.NO_WRAP)
            corrupted[0] = (corrupted[0].toInt() xor 1).toByte()
            val modified = Base64.encodeToString(corrupted, Base64.NO_WRAP)
            assertTrue(prefs().edit().putString("wrapped", modified).commit())
            expectFailure { loadKey().fill(0) }
            assertEquals(modified, prefs().getString("wrapped", null))
            assertTrue(prefs().edit().putString("wrapped", wrapped).commit())
            val recovered = loadKey()
            try { assertArrayEquals(originalKey, recovered) } finally { recovered.fill(0) }
        } finally {
            originalKey.fill(0)
        }
    }
}
