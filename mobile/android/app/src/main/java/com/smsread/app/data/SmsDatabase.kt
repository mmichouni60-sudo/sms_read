package com.smsread.app.data

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

@Entity(tableName = "sms_events", indices = [Index(value = ["receivedAtMillis"])])
data class SmsEvent(
    @PrimaryKey val eventId: String,
    val sender: String,
    val rawText: String,
    val receivedAtMillis: Long,
    val bankCode: String?,
    val direction: String?,
    val amountIrr: Long?,
    val balanceIrr: Long?,
    val accountHint: String?,
    val dateText: String?,
    val parseStatus: String,
    val syncStatus: String = "PENDING",
    val attemptCount: Int = 0,
    @ColumnInfo(defaultValue = "'1'") val parserVersion: String = "1"
)

/** Read-only projection. Raw SMS and sender are intentionally not loaded by the list. */
data class LocalSmsSummary(
    val eventId: String,
    val receivedAtMillis: Long,
    val bankCode: String?,
    val direction: String?,
    val amountIrr: Long?,
    val balanceIrr: Long?,
    val accountHint: String?,
    val dateText: String?,
    val parseStatus: String,
    val syncStatus: String,
    val attemptCount: Int
)

data class LocalSmsStats(
    val total: Long,
    val parsed: Long,
    val pending: Long,
    val acknowledged: Long,
    val rejected: Long
)

@Dao
interface SmsEventDao {
    @Query("""SELECT COUNT(*) AS total,
        COUNT(CASE WHEN parseStatus = 'PARSED' THEN 1 END) AS parsed,
        COUNT(CASE WHEN syncStatus = 'PENDING' THEN 1 END) AS pending,
        COUNT(CASE WHEN syncStatus = 'ACKED' THEN 1 END) AS acknowledged,
        COUNT(CASE WHEN syncStatus = 'REJECTED' THEN 1 END) AS rejected
        FROM sms_events""")
    fun observeLocalStats(): kotlinx.coroutines.flow.Flow<LocalSmsStats>

    @Query("""SELECT eventId, receivedAtMillis, bankCode, direction, amountIrr, balanceIrr,
        accountHint, dateText, parseStatus, syncStatus, attemptCount
        FROM sms_events
        WHERE (:bankCode IS NULL OR bankCode = :bankCode)
            AND (:direction IS NULL OR direction = :direction)
            AND (:beforeMillis IS NULL OR receivedAtMillis < :beforeMillis
                OR (receivedAtMillis = :beforeMillis AND eventId < :beforeId))
        ORDER BY receivedAtMillis DESC, eventId DESC LIMIT :limit""")
    fun observeLocalPage(beforeMillis: Long?, beforeId: String?, limit: Int,
                         bankCode: String? = null, direction: String? = null):
        kotlinx.coroutines.flow.Flow<List<LocalSmsSummary>>

    @Query("""SELECT COUNT(*) FROM sms_events
        WHERE (:bankCode IS NULL OR bankCode = :bankCode)
            AND (:direction IS NULL OR direction = :direction)""")
    fun observeLocalFilteredCount(bankCode: String?, direction: String?): kotlinx.coroutines.flow.Flow<Long>

    @Query("SELECT DISTINCT bankCode FROM sms_events WHERE bankCode IS NOT NULL ORDER BY bankCode")
    fun observeLocalBankCodes(): kotlinx.coroutines.flow.Flow<List<String>>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(event: SmsEvent)

    @Query("SELECT * FROM sms_events WHERE syncStatus = 'PENDING' AND parseStatus = 'PARSED' AND bankCode IS NOT NULL AND direction IS NOT NULL AND amountIrr > 0 ORDER BY receivedAtMillis ASC LIMIT :limit")
    suspend fun pending(limit: Int = 50): List<SmsEvent>

    @Query("UPDATE sms_events SET syncStatus = 'ACKED' WHERE eventId IN (:ids) AND syncStatus = 'PENDING'")
    suspend fun acknowledge(ids: List<String>)

    @Query("UPDATE sms_events SET syncStatus = 'REJECTED' WHERE eventId IN (:ids) AND syncStatus = 'PENDING'")
    suspend fun markRejected(ids: List<String>)

    @Query("UPDATE sms_events SET attemptCount = attemptCount + 1 WHERE eventId IN (:ids)")
    suspend fun recordAttempt(ids: List<String>)
}

@Database(entities = [SmsEvent::class], version = 2, exportSchema = true)
abstract class SmsDatabase : RoomDatabase() {
    abstract fun events(): SmsEventDao
    companion object {
        internal val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Preserve the exact old wire payload for pending/previously sent events.
                db.execSQL("ALTER TABLE sms_events ADD COLUMN parserVersion TEXT NOT NULL DEFAULT '1'")
            }
        }
        @Volatile private var instance: SmsDatabase? = null
        fun get(context: Context): SmsDatabase =
            instance ?: synchronized(this) {
                instance ?: run {
                    val app = context.applicationContext
                    System.loadLibrary("sqlcipher")
                    val secret = DatabaseKey.loadOrCreate(app)
                    Room.databaseBuilder(app, SmsDatabase::class.java, "sms_read_encrypted.db")
                        .openHelperFactory(SupportOpenHelperFactory(secret))
                        .addMigrations(MIGRATION_1_2)
                        .build().also { database ->
                            try {
                                LegacyMigration.migrate(app, database.openHelper.writableDatabase)
                                instance = database
                            } catch (e: Exception) {
                                database.close()
                                throw e
                            }
                        }
                }
            }
    }
}
