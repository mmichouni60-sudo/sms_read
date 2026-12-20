package com.smsread.app.sync

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Serialize credential use across foreground requests and the background worker.
 * A rotated refresh token must be saved before releasing this process-wide lock.
 */
class AuthenticatedSession(context: Context) {
    private val store = SyncCredentialStore(context.applicationContext)

    suspend fun <T> request(operation: suspend (SyncCredentials) -> T): T = mutex.withLock {
        val credentials = withContext(Dispatchers.IO) { store.load() }
            ?: throw IllegalStateException("Device not enrolled")
        try {
            operation(credentials)
        } catch (e: SyncHttpException) {
            if (e.status != 401 || credentials.refreshToken == null) throw e
            val refreshed = withContext(NonCancellable + Dispatchers.IO) {
                DeviceAuthClient().refresh(credentials).also { store.save(it) }
            }
            operation(refreshed)
        }
    }

    companion object {
        private val mutex = Mutex()
    }
}
