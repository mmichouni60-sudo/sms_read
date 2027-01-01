package com.smsread.app.data

import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.security.SecureRandom
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ParserVersionMigrationTest {
    @Test fun encryptedV1UpgradePreservesOriginalRowsAndSyncState() {
        System.loadLibrary("sqlcipher")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "parser-version-test-" + UUID.randomUUID() + ".db"
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        try {
            val helper = SupportOpenHelperFactory(key.copyOf()).create(
                SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                    .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                        override fun onCreate(db: SupportSQLiteDatabase) {
                            db.execSQL("""CREATE TABLE sms_events (
                                eventId TEXT NOT NULL PRIMARY KEY, sender TEXT NOT NULL, rawText TEXT NOT NULL,
                                receivedAtMillis INTEGER NOT NULL, bankCode TEXT, direction TEXT, amountIrr INTEGER,
                                balanceIrr INTEGER, accountHint TEXT, dateText TEXT, parseStatus TEXT NOT NULL,
                                syncStatus TEXT NOT NULL, attemptCount INTEGER NOT NULL)""".trimIndent())
                            db.execSQL("CREATE INDEX index_sms_events_receivedAtMillis ON sms_events(receivedAtMillis)")
                            db.execSQL("CREATE TABLE storage_migration (name TEXT NOT NULL PRIMARY KEY)")
                            db.execSQL("INSERT INTO storage_migration VALUES ('legacy_copy_complete')")
                        }
                        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                            error("Fixture must remain version 1")
                        }
                    }).build())
            try {
                helper.writableDatabase.execSQL("""
                    INSERT INTO sms_events VALUES
                    ('a','BANK','synthetic',1,'MELLI','DEPOSIT',100,200,'****1234','1404/1/1 10:30','PARSED','PENDING',3),
                    ('b','BANK','synthetic',2,'MELLAT','WITHDRAWAL',50,NULL,NULL,NULL,'PARSED','ACKED',1)
                """.trimIndent())
                assertEquals(1, helper.writableDatabase.version)
            } finally { helper.close() }
            val database = Room.databaseBuilder(context, SmsDatabase::class.java, name)
                .openHelperFactory(SupportOpenHelperFactory(key.copyOf()))
                .addMigrations(SmsDatabase.MIGRATION_1_2).build()
            try {
                val db = database.openHelper.writableDatabase
                assertEquals(2, db.version)
                db.query("SELECT eventId,dateText,syncStatus,attemptCount,parserVersion,amountIrr FROM sms_events ORDER BY eventId").use {
                    assertTrue(it.moveToFirst())
                    assertEquals("a", it.getString(0))
                    assertEquals("1404/1/1 10:30", it.getString(1))
                    assertEquals("PENDING", it.getString(2))
                    assertEquals(3, it.getInt(3))
                    assertEquals("1", it.getString(4))
                    assertEquals(100L, it.getLong(5))
                    assertTrue(it.moveToNext())
                    assertEquals("b", it.getString(0))
                    assertTrue(it.isNull(1))
                    assertEquals("ACKED", it.getString(2))
                    assertEquals(1, it.getInt(3))
                    assertEquals("1", it.getString(4))
                    assertFalse(it.moveToNext())
                }
                db.query("SELECT name FROM storage_migration WHERE name='legacy_copy_complete'").use {
                    assertTrue(it.moveToFirst())
                }
            } finally { database.close() }
        } finally {
            context.deleteDatabase(name)
            key.fill(0)
        }
    }
}
