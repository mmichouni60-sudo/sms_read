package com.smsread.app.sync

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Fetch both resources in one authenticated session and commit only a complete valid snapshot. */
internal class TemplateProfileRefresh(context: Context) {
    private val app = context.applicationContext
    private val credentialStore = SyncCredentialStore(app)
    private val cache = TemplateProfileStore(app)

    suspend fun refresh(): CachedTemplateSettings? {
        val initial = withContext(Dispatchers.IO) { credentialStore.load() } ?: return null
        val scope = TemplateScope.from(initial)
        return AuthenticatedSession(app).request { credentials ->
            check(TemplateScope.from(credentials) == scope)
            try {
                val settings = TemplateProfileApiClient(credentials, app).download()
                withContext(Dispatchers.IO) {
                    val current = checkNotNull(credentialStore.load())
                    check(TemplateScope.from(current) == scope)
                    cache.save(credentials, settings)
                }
            } catch (e: SyncHttpException) {
                // A definite device denial clears the cache while the session lock is held.
                // A 401 can merely be token expiry; AuthenticatedSession handles rotation.
                if (e.status == 403) withContext(Dispatchers.IO) { cache.clearFor(credentials) }
                throw e
            }
        }
    }
}
