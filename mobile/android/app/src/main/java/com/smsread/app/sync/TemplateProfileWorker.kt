package com.smsread.app.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Independent of transaction upload: receives configuration even when no events are pending. */
class TemplateProfileWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        TemplateProfileRefresh(applicationContext).refresh()
        Result.success()
    } catch (e: CancellationException) {
        throw e
    } catch (e: SyncHttpException) {
        if (e.status == 408 || e.status == 429 || e.status >= 500) Result.retry() else Result.failure()
    } catch (_: IOException) {
        Result.retry()
    } catch (_: Exception) {
        Result.failure()
    }

    companion object {
        fun enqueue(context: Context) {
            val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            val one = OneTimeWorkRequestBuilder<TemplateProfileWorker>()
                .setConstraints(network).setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
            val periodic = PeriodicWorkRequestBuilder<TemplateProfileWorker>(15, TimeUnit.MINUTES)
                .setConstraints(network).setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
            WorkManager.getInstance(context).enqueueUniqueWork("sms-template-refresh", ExistingWorkPolicy.KEEP, one)
            WorkManager.getInstance(context).enqueueUniquePeriodicWork("sms-template-periodic", ExistingPeriodicWorkPolicy.KEEP, periodic)
        }
    }
}
