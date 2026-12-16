package com.smsread.app.sync
import android.content.Context
import androidx.work.*
import androidx.room.withTransaction
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import com.smsread.app.data.SmsDatabase
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.util.concurrent.TimeUnit

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = syncMutex.withLock { runSync() }

    private suspend fun runSync(): Result {
        val database = SmsDatabase.get(applicationContext)
        val dao = database.events()
        return try {
            val store = SyncCredentialStore(applicationContext)
            var credentials = store.load() ?: return Result.success()
            repeat(10) {
                val pending = dao.pending()
                if (pending.isEmpty()) return Result.success()
                val ids = pending.map { it.eventId }
                dao.recordAttempt(ids)
                val acks = try {
                    SyncApiClient(credentials).send(pending)
                } catch (e: SyncHttpException) {
                    if (e.status != 401 || credentials.refreshToken == null) throw e
                    credentials = withContext(NonCancellable + Dispatchers.IO) {
                        DeviceAuthClient().refresh(credentials).also { store.save(it) }
                    }
                    SyncApiClient(credentials).send(pending)
                }
                val confirmed = AckPolicy.confirmedIds(ids.toSet(), acks)
                val rejected = acks.filter { it.status == "rejected" }.map { it.eventId }
                database.withTransaction {
                    if (confirmed.isNotEmpty()) dao.acknowledge(confirmed)
                    if (rejected.isNotEmpty()) dao.markRejected(rejected)
                }
            }
            if (dao.pending().isEmpty()) Result.success() else Result.retry()
        } catch (e: CancellationException) {
            throw e
        } catch (e: SyncHttpException) {
            if (e.status == 408 || e.status == 429 || e.status >= 500) Result.retry() else Result.failure()
        } catch (e: IOException) {
            Result.retry()
        } catch (e: Exception) {
            Result.failure()
        }
    }
    companion object {
        private val syncMutex = Mutex()
        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "sms-sync", ExistingWorkPolicy.KEEP, request
            )
            val recovery = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "sms-sync-recovery", ExistingPeriodicWorkPolicy.KEEP, recovery
            )
        }
    }
}
