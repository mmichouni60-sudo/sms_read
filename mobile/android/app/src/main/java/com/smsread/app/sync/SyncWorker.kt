package com.smsread.app.sync
import android.content.Context
import androidx.work.*
import com.smsread.app.data.SmsDatabase
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.util.concurrent.TimeUnit

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val dao = SmsDatabase.get(applicationContext).events()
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
                    credentials = DeviceAuthClient().refresh(credentials)
                    store.save(credentials)
                    SyncApiClient(credentials).send(pending)
                }
                val confirmed = AckPolicy.confirmedIds(ids.toSet(), acks)
                if (confirmed.isNotEmpty()) dao.acknowledge(confirmed)
                val rejected = acks.filter { it.status == "rejected" }.map { it.eventId }
                if (rejected.isNotEmpty()) dao.markRejected(rejected)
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
        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "sms-sync", ExistingWorkPolicy.APPEND_OR_REPLACE, request
            )
        }
    }
}
