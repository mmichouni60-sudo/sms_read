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

    private fun migrated() {
        legacy().use {
            it.execSQL(insertSql, full)
            it.execSQL(insertSql, nullable)
        }
        LegacyMigration.migrate(source, target())
    }

    private fun retirementMarkerExists(): Boolean =
        target().query("SELECT name FROM storage_migration WHERE name='legacy_retirement_verified_v1'")
            .use { it.moveToFirst() }

    @Test fun retirementRetainsEncryptedRowsAndAdvancedSyncState() {
        migrated()
        target().execSQL("UPDATE sms_events SET syncStatus='ACKED',attemptCount=5 WHERE eventId='a'")
        target().execSQL(insertSql, arrayOf<Any?>("c", "BANK", "new", 1760000000002L,
            "MELLI", "DEPOSIT", 100L, null, null, null, "PARSED", "PENDING", 0))
        val result = LegacyRetirement.retire(source, target())
        assertEquals(2L, result.rows)
        assertTrue(result.removedArtifacts >= 1)
        assertFalse(source.exists())
        assertTrue(retirementMarkerExists())
        assertEquals(3L, count(target()))
        database?.close()
        database = null
        target().query("SELECT syncStatus,attemptCount FROM sms_events WHERE eventId='a'").use {
            assertTrue(it.moveToFirst())
            assertEquals("ACKED", it.getString(0))
            assertEquals(5, it.getInt(1))
        }
        assertEquals(0, LegacyRetirement.retire(source, target()).removedArtifacts)
    }

    @Test fun retirementRequiresCompletedMigration() {
        legacy().use { it.execSQL(insertSql, full) }
        val original = source.readBytes()
        expectFailure { LegacyRetirement.retire(source, target()) }
        assertArrayEquals(original, source.readBytes())
        assertEquals(0L, count(target()))
    }

    @Test fun retirementRejectsMissingOrTamperedEncryptedRecord() {
        migrated()
        target().execSQL("UPDATE sms_events SET rawText='changed' WHERE eventId='a'")
        expectFailure { LegacyRetirement.retire(source, target()) }
        assertTrue(source.exists())
        assertFalse(retirementMarkerExists())
        target().execSQL("DELETE FROM sms_events WHERE eventId='a'")
        expectFailure { LegacyRetirement.retire(source, target()) }
        assertTrue(source.exists())
        assertFalse(retirementMarkerExists())
    }

    @Test fun retirementRejectsUnpreservedSyncProgress() {
        migrated()
        target().execSQL("UPDATE sms_events SET attemptCount=1 WHERE eventId='a'")
        expectFailure { LegacyRetirement.retire(source, target()) }
        assertTrue(source.exists())
        assertFalse(retirementMarkerExists())
        target().execSQL("UPDATE sms_events SET attemptCount=3,syncStatus='PENDING' WHERE eventId='b'")
        target().execSQL("UPDATE sms_events SET attemptCount=3 WHERE eventId='a'")
        expectFailure { LegacyRetirement.retire(source, target()) }
        assertTrue(source.exists())
    }

    @Test fun retirementBlocksNewLegacyRowsAfterCopy() {
        migrated()
        SQLiteDatabase.openDatabase(source.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL(insertSql, arrayOf<Any?>("d", "BANK", "new legacy", 1760000000003L,
                "MELLAT", "DEPOSIT", 42L, null, null, null, "PARSED", "PENDING", 0))
        }
        expectFailure { LegacyRetirement.retire(source, target()) }
        assertTrue(source.exists())
        assertEquals(2L, count(target()))
        assertFalse(retirementMarkerExists())
    }

    @Test fun retirementDoesNotRemoveUnexpectedLegacyTablesOrFiles() {
        migrated()
        val extra = File(source.path + "-unexpected")
        try {
            extra.writeText("synthetic")
            expectFailure { LegacyRetirement.retire(source, target()) }
            assertTrue(extra.exists())
            assertTrue(source.exists())
            assertTrue(extra.delete())
            SQLiteDatabase.openDatabase(source.path, null, SQLiteDatabase.OPEN_READWRITE).use {
                it.execSQL("CREATE TABLE unexpected_data (value TEXT)")
            }
            expectFailure { LegacyRetirement.retire(source, target()) }
            assertTrue(source.exists())
            assertFalse(retirementMarkerExists())
        } finally { extra.delete() }
    }

    @Test fun interruptedRetirementCanResumeAfterReopen() {
        migrated()
        expectFailure { LegacyRetirement.retire(source, target()) { false } }
        assertTrue(source.exists())
        assertTrue(retirementMarkerExists())
        assertEquals(2L, count(target()))
        database?.close()
        database = null
        assertTrue(retirementMarkerExists())
        val result = LegacyRetirement.retire(source, target())
        assertEquals(2L, result.rows)
        assertFalse(source.exists())
        assertEquals(2L, count(target()))
    }

    @Test fun resumedRetirementRechecksEncryptedRows() {
        migrated()
        expectFailure { LegacyRetirement.retire(source, target()) { false } }
        target().execSQL("DELETE FROM sms_events WHERE eventId='a'")
        expectFailure { LegacyRetirement.retire(source, target()) }
        assertTrue(source.exists())
        assertTrue(retirementMarkerExists())
    }

    @Test fun resumedRetirementRejectsChangedSourceEvenIfTargetStillMatches() {
        migrated()
        expectFailure { LegacyRetirement.retire(source, target()) { false } }
        assertTrue(retirementMarkerExists())
        SQLiteDatabase.openDatabase(source.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("UPDATE sms_events SET rawText='modified' WHERE eventId='a'")
        }
        expectFailure { LegacyRetirement.retire(source, target()) }
        assertTrue(source.exists())
        assertEquals(2L, count(target()))
    }

    @Test fun orphanSidecarWithoutAuthorizationIsRetained() {
        migrated()
        assertTrue(source.delete())
        val wal = File(source.path + "-wal")
        try {
            wal.writeText("synthetic orphan")
            expectFailure { LegacyRetirement.retire(source, target()) }
            assertEquals("synthetic orphan", wal.readText())
            assertFalse(retirementMarkerExists())
        } finally { wal.delete() }
    }

    @Test fun retirementHandlesOfflineWalSnapshotAndPartialFileDeletion() {
        // Simulate process interruption with committed WAL content copied to an
        // offline fixture. No live writer ever accesses the retirement source.
        val writerFile = File(source.path + ".writer")
        try {
            SQLiteDatabase.openOrCreateDatabase(writerFile, null).use { writer ->
                writer.execSQL("""CREATE TABLE sms_events (
                    eventId TEXT NOT NULL PRIMARY KEY, sender TEXT NOT NULL, rawText TEXT NOT NULL,
                    receivedAtMillis INTEGER NOT NULL, bankCode TEXT, direction TEXT, amountIrr INTEGER,
                    balanceIrr INTEGER, accountHint TEXT, dateText TEXT, parseStatus TEXT NOT NULL,
                    syncStatus TEXT NOT NULL, attemptCount INTEGER NOT NULL)""".trimIndent())
                writer.version = 1
                assertTrue(writer.enableWriteAheadLogging())
                writer.execSQL(insertSql, full)
                writerFile.copyTo(source)
                File(writerFile.path + "-wal").copyTo(File(source.path + "-wal"))
            }
            LegacyMigration.migrate(source, target())
            assertEquals(1L, count(target()))
            // Fail after main-file unlink if auxiliary files remain. If the
            // SQLite reader already removed them, the verified cleanup is complete.
            var failedSidecar = false
            try {
                LegacyRetirement.retire(source, target()) { file ->
                    if (file == source) file.delete() else {
                        failedSidecar = true
                        false
                    }
                }
            } catch (e: Exception) {
                if (!failedSidecar) throw e
            }
            assertFalse(source.exists())
            assertTrue(retirementMarkerExists())
            val result = LegacyRetirement.retire(source, target())
            if (failedSidecar) assertEquals(1L, result.rows)
            assertFalse(File(source.path + "-wal").exists())
            assertFalse(File(source.path + "-shm").exists())
            assertEquals(1L, count(target()))
        } finally { SQLiteDatabase.deleteDatabase(writerFile) }
    }
}
