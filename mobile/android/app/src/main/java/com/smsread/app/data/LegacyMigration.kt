package com.smsread.app.data

import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.sqlite.db.SupportSQLiteDatabase
import java.io.File

internal object LegacyMigration {
    private const val TABLE = "sms_events"
    private const val MARKER = "legacy_copy_complete"
    private val columns = arrayOf("eventId", "sender", "rawText", "receivedAtMillis",
        "bankCode", "direction", "amountIrr", "balanceIrr", "accountHint", "dateText",
        "parseStatus", "syncStatus", "attemptCount")

    fun migrate(context: Context, target: SupportSQLiteDatabase) =
        migrate(context.getDatabasePath("sms_read.db"), target)

    internal fun migrate(file: File, target: SupportSQLiteDatabase) {
        if (!file.exists()) return
        target.beginTransaction()
        try {
            target.execSQL("CREATE TABLE IF NOT EXISTS storage_migration (name TEXT PRIMARY KEY NOT NULL)")
            val complete = target.query("SELECT name FROM storage_migration WHERE name = '$MARKER'").use { it.moveToFirst() }
            if (!complete) {
                check(target.query("SELECT COUNT(*) FROM sms_events").use {
                    it.moveToFirst() && it.getLong(0) == 0L
                }) { "Migration destination is not empty" }
                SQLiteDatabase.openDatabase(
                    file.path, null, SQLiteDatabase.OPEN_READONLY,
                    DatabaseErrorHandler { throw SQLiteException("Legacy database unreadable; original retained") }
                ).use { source ->
                    check(source.version == 1) { "Unsupported legacy schema" }
                    val projection = columns.joinToString(",")
                    val placeholders = columns.joinToString(",") { "?" }
                    var copied = 0L
                    source.rawQuery("SELECT $projection FROM $TABLE ORDER BY eventId", null).use { rows ->
                        while (rows.moveToNext()) {
                            val values = Array<Any?>(columns.size) { i ->
                                if (rows.isNull(i)) null else if (i in setOf(3, 6, 7, 12)) rows.getLong(i) else rows.getString(i)
                            }
                            target.execSQL("INSERT INTO $TABLE ($projection) VALUES ($placeholders)", values)
                            copied++
                        }
                    }
                    target.query("SELECT COUNT(*) FROM $TABLE").use {
                        check(it.moveToFirst() && it.getLong(0) == copied)
                    }
                    source.rawQuery("SELECT $projection FROM $TABLE ORDER BY eventId", null).use { original ->
                        target.query("SELECT $projection FROM $TABLE ORDER BY eventId").use { encrypted ->
                            while (original.moveToNext()) {
                                check(encrypted.moveToNext())
                                for (i in columns.indices) {
                                    check(original.isNull(i) == encrypted.isNull(i))
                                    if (!original.isNull(i)) {
                                        if (i in setOf(3, 6, 7, 12)) check(original.getLong(i) == encrypted.getLong(i))
                                        else check(original.getString(i) == encrypted.getString(i))
                                    }
                                }
                            }
                            check(!encrypted.moveToNext())
                        }
                    }
                }
                target.execSQL("INSERT INTO storage_migration(name) VALUES ('$MARKER')")
            }
            target.setTransactionSuccessful()
        } finally {
            target.endTransaction()
        }
        // Keep the original until device-level migration and recovery tests are approved.
    }
}
