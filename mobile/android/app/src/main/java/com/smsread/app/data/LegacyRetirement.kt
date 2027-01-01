package com.smsread.app.data

import android.content.Context
import android.database.Cursor
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest

internal data class RetirementResult(val rows: Long, val removedArtifacts: Int)

/**
 * Explicit retirement only. The encrypted destination holds an atomic authorization
 * manifest, including every legacy event and exact file fingerprint, before unlinking.
 * A partial cleanup can resume, but files modified since authorization are never removed.
 */
internal object LegacyRetirement {
    private const val COPY_MARKER = "legacy_copy_complete"
    private const val VERIFIED_MARKER = "legacy_retirement_verified_v1"
    private val suffixes = listOf("", "-wal", "-shm", "-journal")
    private val immutable = listOf("eventId", "sender", "rawText", "receivedAtMillis",
        "bankCode", "direction", "amountIrr", "balanceIrr", "accountHint", "dateText", "parseStatus")
    private val fields = immutable + listOf("syncStatus", "attemptCount")
    private val projection = fields.joinToString(",")

    fun hasArtifacts(context: Context): Boolean =
        matchingFiles(context.getDatabasePath("sms_read.db")).isNotEmpty()

    /**
     * Reopen with the current Keystore-wrapped key rather than trusting a cached
     * Room connection. Called on IO only after the user agrees to retire plaintext.
     */
    @Synchronized
    fun retire(context: Context): RetirementResult {
        val app = context.applicationContext
        val source = app.getDatabasePath("sms_read.db")
        if (matchingFiles(source).isEmpty()) return RetirementResult(0, 0)
        // Complete the normal non-destructive copy, if needed, before verification.
        SmsDatabase.get(app)
        val secret = DatabaseKey.loadOrCreate(app)
        try {
            val reopened = Room.databaseBuilder(app, SmsDatabase::class.java, "sms_read_encrypted.db")
                .openHelperFactory(SupportOpenHelperFactory(secret))
                .addMigrations(SmsDatabase.MIGRATION_1_2)
                .build()
            try {
                return retire(source, reopened.openHelper.writableDatabase)
            } finally { reopened.close() }
        } finally { secret.fill(0) }
    }

    private fun matchingFiles(source: File): List<File> {
        val parent = requireNotNull(source.parentFile)
        if (!parent.exists()) return emptyList()
        return checkNotNull(parent.listFiles()) { "Cannot inspect legacy storage" }.filter {
            it.name == source.name || it.name.startsWith(source.name + "-")
        }
    }

    private fun artifacts(source: File): Map<String, File> {
        val files = matchingFiles(source)
        return files.associate { file ->
            val suffix = file.name.removePrefix(source.name)
            check(suffix in suffixes && file.isFile && file.canonicalFile == File(requireNotNull(source.parentFile).canonicalFile, file.name)) {
                "Unexpected legacy artifact; original retained"
            }
            suffix to file
        }
    }

    private fun sha256(): MessageDigest = MessageDigest.getInstance("SHA-256")
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun fingerprint(file: File): String {
        val digest = sha256()
        val before = file.length()
        var bytesRead = 0L
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
                bytesRead += n
            }
        }
        check(bytesRead == before && file.length() == before) { "Legacy artifact changed" }
        return before.toString() + ":" + hex(digest.digest())
    }

    private fun fingerprints(source: File) = artifacts(source).mapValues { fingerprint(it.value) }

    private fun marker(target: SupportSQLiteDatabase, name: String): Boolean =
        target.query("SELECT name FROM sqlite_master WHERE type='table' AND name='storage_migration'")
            .use { it.moveToFirst() } &&
            target.query("SELECT name FROM storage_migration WHERE name=?", arrayOf(name))
                .use { it.moveToFirst() }

    private fun checkIntegrity(cursor: Cursor) = cursor.use {
        check(it.moveToFirst() && it.getString(0) == "ok" && !it.moveToNext()) { "Database integrity check failed" }
    }

    private fun schema(source: SQLiteDatabase) {
        check(source.version == 1) { "Unsupported legacy schema" }
        val allowed = setOf("sms_events", "android_metadata", "room_master_table")
        source.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name NOT GLOB 'sqlite_*'", null).use {
            while (it.moveToNext()) check(it.getString(0) in allowed) { "Unexpected legacy table" }
        }
        val columns = mutableSetOf<String>()
        source.rawQuery("PRAGMA table_info(sms_events)", null).use {
            while (it.moveToNext()) columns.add(it.getString(1))
        }
        check(columns == fields.toSet()) { "Unexpected legacy columns" }
    }

    // Length-prefixed values (including a distinct NULL marker) avoid ambiguous concatenation.
    // The digest covers all immutable legacy payload fields and is stored only in SQLCipher.
    private fun rowDigest(cursor: Cursor): String {
        val digest = sha256()
        for (i in immutable.indices) {
            val bytes = if (cursor.isNull(i)) null else {
                if (i in setOf(3, 6, 7)) {
                    check(cursor.getType(i) == Cursor.FIELD_TYPE_INTEGER) { "Invalid legacy integer" }
                    cursor.getLong(i).toString().toByteArray(Charsets.UTF_8)
                } else {
                    check(cursor.getType(i) == Cursor.FIELD_TYPE_STRING) { "Invalid legacy text" }
                    cursor.getString(i).toByteArray(Charsets.UTF_8)
                }
            }
            digest.update(ByteBuffer.allocate(4).putInt(bytes?.size ?: -1).array())
            if (bytes != null) digest.update(bytes)
        }
        return hex(digest.digest())
    }

    private fun checkRow(target: SupportSQLiteDatabase, id: String, digest: String, status: String, attempts: Long) {
        check(attempts in 0..Int.MAX_VALUE.toLong()) { "Invalid legacy attempt count" }
        target.query("SELECT $projection,parserVersion FROM sms_events WHERE eventId=?", arrayOf(id)).use {
            check(it.moveToFirst() && rowDigest(it) == digest && it.getString(13) == "1") {
                "Legacy event missing or changed in encrypted database"
            }
            val current = it.getString(11)
            check(current == status || (status == "PENDING" && current in setOf("ACKED", "REJECTED"))) {
                "Legacy sync state not preserved"
            }
            check(it.getType(12) == Cursor.FIELD_TYPE_INTEGER && it.getLong(12) >= attempts && !it.moveToNext()) {
                "Legacy attempt count not preserved"
            }
        }
    }

    private fun authorize(source: File, target: SupportSQLiteDatabase) {
        // SHM is transient SQLite lock/index state and may legitimately change on read.
        // File, WAL and rollback journal must remain byte-for-byte unchanged during verification.
        val before = fingerprints(source).filterKeys { it != "-shm" }
        check("" in before) { "Legacy main database missing; cannot authorize orphan cleanup" }
        target.execSQL("""CREATE TABLE legacy_retirement_rows (
            eventId TEXT NOT NULL PRIMARY KEY, digest TEXT NOT NULL, syncStatus TEXT NOT NULL,
            attemptCount INTEGER NOT NULL
        )""")
        target.execSQL("CREATE TABLE legacy_retirement_artifacts (suffix TEXT NOT NULL PRIMARY KEY, fingerprint TEXT NOT NULL)")
        target.execSQL("CREATE TABLE legacy_retirement_meta (rowCount INTEGER NOT NULL, artifactCount INTEGER NOT NULL)")
        var rowCount = 0L
        SQLiteDatabase.openDatabase(source.path, null, SQLiteDatabase.OPEN_READONLY,
            DatabaseErrorHandler { throw SQLiteException("Legacy database unreadable; original retained") }).use { legacy ->
            schema(legacy)
            checkIntegrity(legacy.rawQuery("PRAGMA quick_check", null))
            legacy.rawQuery("SELECT $projection FROM sms_events ORDER BY eventId", null).use { rows ->
                while (rows.moveToNext()) {
                    val id = rows.getString(0)
                    val digest = rowDigest(rows)
                    val status = rows.getString(11)
                    check(rows.getType(12) == Cursor.FIELD_TYPE_INTEGER)
                    val attempts = rows.getLong(12)
                    checkRow(target, id, digest, status, attempts)
                    target.execSQL("INSERT INTO legacy_retirement_rows VALUES (?,?,?,?)",
                        arrayOf(id, digest, status, attempts))
                    rowCount++
                }
            }
        }
        val after = fingerprints(source)
        check(before == after.filterKeys { it != "-shm" }) { "Legacy database changed during verification" }
        after.forEach { (suffix, digest) ->
            target.execSQL("INSERT INTO legacy_retirement_artifacts VALUES (?,?)", arrayOf(suffix, digest))
        }
        target.execSQL("INSERT INTO legacy_retirement_meta VALUES (?,?)", arrayOf(rowCount, after.size))
        target.execSQL("INSERT INTO storage_migration(name) VALUES (?)", arrayOf(VERIFIED_MARKER))
    }

    private fun verifyManifest(source: File, target: SupportSQLiteDatabase): Pair<Map<String, String>, Long> {
        val allowed = mutableMapOf<String, String>()
        target.query("SELECT suffix,fingerprint FROM legacy_retirement_artifacts").use {
            while (it.moveToNext()) allowed[it.getString(0)] = it.getString(1)
        }
        check("" in allowed && allowed.keys.all { it in suffixes }) { "Invalid retirement authorization" }
        val current = fingerprints(source)
        check(current.all { (suffix, digest) -> allowed[suffix] == digest }) { "Legacy files changed; cleanup blocked" }
        var rows = 0L
        target.query("SELECT eventId,digest,syncStatus,attemptCount FROM legacy_retirement_rows ORDER BY eventId").use {
            while (it.moveToNext()) {
                checkRow(target, it.getString(0), it.getString(1), it.getString(2), it.getLong(3))
                rows++
            }
        }
        target.query("SELECT rowCount,artifactCount FROM legacy_retirement_meta").use {
            check(it.moveToFirst() && it.getLong(0) == rows && it.getInt(1) == allowed.size && !it.moveToNext()) {
                "Retirement manifest incomplete"
            }
        }
        return allowed to rows
    }

    @Synchronized
    internal fun retire(source: File, target: SupportSQLiteDatabase,
                        deleteArtifact: (File) -> Boolean = { it.delete() }): RetirementResult {
        if (matchingFiles(source).isEmpty()) return RetirementResult(0, 0)
        val authorization: Pair<Map<String, String>, Long>
        target.beginTransaction()
        try {
            check(marker(target, COPY_MARKER)) { "Legacy migration is not complete" }
            checkIntegrity(target.query("PRAGMA quick_check"))
            if (!marker(target, VERIFIED_MARKER)) authorize(source, target)
            authorization = verifyManifest(source, target)
            target.setTransactionSuccessful()
        } finally {
            target.endTransaction()
        }
        // The authorization has committed durably before any file is unlinked.
        // This app has no legacy writers; a downgrade is unsupported.
        val (allowed, rows) = authorization
        val current = artifacts(source)
        check(current.all { (suffix, file) -> allowed[suffix] == fingerprint(file) }) { "Legacy files changed" }
        var removed = 0
        for (suffix in suffixes) {
            val file = artifacts(source)[suffix] ?: continue
            check(allowed[suffix] == fingerprint(file)) { "Legacy artifact changed" }
            check(deleteArtifact(file) && !file.exists()) { "Legacy cleanup incomplete; retry from app" }
            removed++
        }
        check(matchingFiles(source).isEmpty()) { "Legacy cleanup incomplete" }
        return RetirementResult(rows, removed)
    }
}
