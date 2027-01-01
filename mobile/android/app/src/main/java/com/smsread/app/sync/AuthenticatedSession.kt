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
    private val app = context.applicationContext
    private val store = SyncCredentialStore(app)

    suspend fun <T> request(operation: suspend (SyncCredentials) -> T): T = mutex.withLock {
        val credentials = withContext(Dispatchers.IO) { store.load() }
            ?: throw IllegalStateException("Device not enrolled")
        try {
            operation(credentials)
        } catch (e: SyncHttpException) {
            if (e.status != 401 || credentials.refreshToken == null) throw e
            val refreshed = withContext(NonCancellable + Dispatchers.IO) {
                DeviceAuthClient(app).refresh(credentials).also { store.save(it) }
            }
            operation(refreshed)
        }
    }

    /** Same enrolled endpoint; serialized with all token exchanges and API requests. */
    suspend fun renewPrivateCertificate(input: String): SyncCredentials = mutex.withLock {
        val pin = TlsTransport.fingerprint(input)
        withContext(Dispatchers.IO) {
            val current = checkNotNull(store.load())
            TlsTransport.verifyHealth(current.endpoint, pin, app)
            current.copy(tlsFingerprint = pin).also { store.save(it) }
        }
    }

    companion object {
        private val mutex = Mutex()
    }
}
