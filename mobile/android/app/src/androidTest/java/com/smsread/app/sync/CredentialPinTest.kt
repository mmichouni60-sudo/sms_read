package com.smsread.app.sync

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CredentialPinTest {
    @Test fun encryptedStorePreservesPinAndCredentials() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = SyncCredentialStore(context)
        val previous = store.load()
        try {
            val credentials = SyncCredentials("https://10.23.45.67:8443",
                "00000000-0000-0000-0000-000000000001", "synthetic-access", "synthetic-refresh")
            store.save(credentials)
            assertEquals(credentials, store.load())
            val pinned = credentials.copy(tlsFingerprint = "ab".repeat(32))
            store.save(pinned)
            assertEquals(pinned, store.load())
            val rotated = pinned.copy(accessToken = "rotated-access", refreshToken = "rotated-refresh")
            store.save(rotated)
            assertEquals(rotated, store.load())
            val payload = context.getSharedPreferences("sync_credentials", Context.MODE_PRIVATE).getString("payload", "")!!
            assertFalse(payload.contains("rotated-access"))
            assertFalse(payload.contains("ab".repeat(32)))
        } finally {
            if (previous != null) store.save(previous) else store.clear()
        }
    }
}
