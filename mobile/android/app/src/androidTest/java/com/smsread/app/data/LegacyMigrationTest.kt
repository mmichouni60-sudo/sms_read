package com.smsread.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.SecureRandom
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class LegacyMigrationTest {
    private lateinit var context: Context
    private lateinit var source: File
    private lateinit var targetName: String
    private lateinit var key: ByteArray
    private var database: SmsDatabase? = null

    @Before fun setUp() {
        System.loadLibrary("sqlcipher")
        context = InstrumentationRegistry.getInstrumentation().targetContext
        val id = UUID.randomUUID().toString()
        source = File(context.cacheDir, "migration-source-$id.db")
        targetName = "migration-target-$id.db"
        key = ByteArray(32).also { SecureRandom().nextBytes(it) }
    }

    @After fun tearDown() {
        database?.close()
        context.deleteDatabase(targetName)
        SQLiteDatabase.deleteDatabase(source)
        key.fill(0)
    }

    private fun target(): SupportSQLiteDatabase {
        val db = database ?: Room.databaseBuilder(context, SmsDatabase::class.java, targetName)
            .openHelperFactory(SupportOpenHelperFactory(key.copyOf()))
            .build().also { database = it }
        return db.openHelper.writableDatabase
    }

    private fun legacy(version: Int = 1): SQLiteDatabase =
        SQLiteDatabase.openOrCreateDatabase(source, null).apply {
            execSQL("""CREATE TABLE sms_events (
                eventId TEXT NOT NULL PRIMARY KEY, sender TEXT NOT NULL, rawText TEXT NOT NULL,
                receivedAtMillis INTEGER NOT NULL, bankCode TEXT, direction TEXT, amountIrr INTEGER,
                balanceIrr INTEGER, accountHint TEXT, dateText TEXT, parseStatus TEXT NOT NULL,
                syncStatus TEXT NOT NULL, attemptCount INTEGER NOT NULL)""".trimIndent())
            this.version = version
        }

    private val full = arrayOf<Any?>("a", "BANK", "پیام آزمایشی", 1760000000000L,
        "MELLI", "DEPOSIT", Long.MAX_VALUE, 900000L, "****1234", "1405/08/25 10:30",
        "PARSED", "PENDING", 3)
    private val nullable = arrayOf<Any?>("b", "BANK", "unknown", 1760000000001L,
        null, null, null, null, null, null, "UNPARSED", "REJECTED", 0)
    private val insertSql = "INSERT INTO sms_events (eventId,sender,rawText,receivedAtMillis,bankCode,direction,amountIrr,balanceIrr,accountHint,dateText,parseStatus,syncStatus,attemptCount) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)"

    private fun count(db: SupportSQLiteDatabase): Long =
        db.query("SELECT COUNT(*) FROM sms_events").use {
            assertTrue(it.moveToFirst())
            it.getLong(0)
        }

    private fun markerExists(db: SupportSQLiteDatabase): Boolean =
        db.query("SELECT name FROM sqlite_master WHERE type='table' AND name='storage_migration'")
            .use { it.moveToFirst() } &&
            db.query("SELECT name FROM storage_migration WHERE name='legacy_copy_complete'")
                .use { it.moveToFirst() }

    private fun expectFailure(action: () -> Unit) {
        try {
            action()
            fail("Expected migration to fail")
        } catch (_: Exception) {
            // Expected failure, with destination assertions in each test.
        }
    }

    @Test fun copiesAllFieldsAndReopensEncryptedDatabase() {
        legacy().use {
            it.execSQL(insertSql, full)
            it.execSQL(insertSql, nullable)
        }
        LegacyMigration.migrate(source, target())
        assertEquals(2L, count(target()))
        assertTrue(markerExists(target()))
        target().query("SELECT DISTINCT parserVersion FROM sms_events").use {
            assertTrue(it.moveToFirst()); assertEquals("1", it.getString(0)); assertFalse(it.moveToNext())
        }
        assertTrue(source.exists())
        database?.close()
        database = null
        val header = ByteArray(16)
        context.getDatabasePath(targetName).inputStream().use {
            assertEquals(16, it.read(header))
        }
        assertFalse(header.contentEquals("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)))
        target().query("SELECT eventId,sender,rawText,receivedAtMillis,bankCode,direction,amountIrr,balanceIrr,accountHint,dateText,parseStatus,syncStatus,attemptCount FROM sms_events ORDER BY eventId").use { rows ->
            for (expected in listOf(full, nullable)) {
                assertTrue(rows.moveToNext())
                for (i in expected.indices) {
                    when (val value = expected[i]) {
                        null -> assertTrue(rows.isNull(i))
                        is Long -> assertEquals(value, rows.getLong(i))
                        is Int -> assertEquals(value, rows.getInt(i))
                        else -> assertEquals(value, rows.getString(i))
                    }
                }
            }
            assertFalse(rows.moveToNext())
        }
        assertTrue(markerExists(target()))
    }

    @Test fun completedMigrationNeverOverwritesNewTargetState() {
        legacy().use { it.execSQL(insertSql, full) }
        LegacyMigration.migrate(source, target())
        target().execSQL("UPDATE sms_events SET syncStatus='ACKED' WHERE eventId='a'")
        database?.close()
        database = null
        LegacyMigration.migrate(source, target())
        assertEquals(1L, count(target()))
        target().query("SELECT syncStatus FROM sms_events WHERE eventId='a'").use {
            assertTrue(it.moveToFirst())
            assertEquals("ACKED", it.getString(0))
        }
    }

    @Test fun insertFailureRollsBackEntireCopyAndAllowsRetry() {
        legacy().use {
            it.execSQL(insertSql, full)
            it.execSQL(insertSql, nullable)
        }
        target().execSQL("""CREATE TRIGGER reject_second BEFORE INSERT ON sms_events
            WHEN NEW.eventId='b' BEGIN SELECT RAISE(ABORT, 'forced test failure'); END""")
        expectFailure { LegacyMigration.migrate(source, target()) }
        assertEquals(0L, count(target()))
        assertFalse(markerExists(target()))
        assertTrue(source.exists())
        target().execSQL("DROP TRIGGER reject_second")
        LegacyMigration.migrate(source, target())
        assertEquals(2L, count(target()))
        assertTrue(markerExists(target()))
    }

    @Test fun unsupportedSourceSchemaDoesNotModifyTarget() {
        legacy(version = 2).use { it.execSQL(insertSql, full) }
        expectFailure { LegacyMigration.migrate(source, target()) }
        assertEquals(0L, count(target()))
        assertFalse(markerExists(target()))
        assertTrue(source.exists())
    }

    @Test fun rejectsNonemptyDestinationWithoutMarker() {
        legacy().use { it.execSQL(insertSql, full) }
        target().execSQL(insertSql, nullable)
        expectFailure { LegacyMigration.migrate(source, target()) }
        assertEquals(1L, count(target()))
        assertFalse(markerExists(target()))
        target().query("SELECT eventId FROM sms_events").use {
            assertTrue(it.moveToFirst())
            assertEquals("b", it.getString(0))
        }
    }

    @Test fun copiesCommittedRowFromLegacyWal() {
        legacy().use {
            assertTrue(it.enableWriteAheadLogging())
            it.execSQL(insertSql, full)
            assertTrue(File(source.path + "-wal").exists())
            LegacyMigration.migrate(source, target())
            assertEquals(1L, count(target()))
            assertTrue(markerExists(target()))
        }
    }

    @Test fun corruptLegacyFileIsRetainedAndCopyRollsBack() {
        val original = ByteArray(4096) { 0x5a.toByte() }
        source.writeBytes(original)
        expectFailure { LegacyMigration.migrate(source, target()) }
        assertTrue(source.exists())
        assertArrayEquals(original, source.readBytes())
        assertEquals(0L, count(target()))
        assertFalse(markerExists(target()))
    }

    @Test fun missingLegacyFileLeavesNewDatabaseUntouched() {
        LegacyMigration.migrate(source, target())
        assertEquals(0L, count(target()))
        assertFalse(markerExists(target()))
    }
}
