package com.smsread.app.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URL
import android.content.Context
import java.util.UUID

/** Fetch profile first: a private bank is created before a profile can reference it. */
internal suspend fun downloadTemplateSettings(fetch: suspend (String) -> JSONObject): TemplateSettings {
    val profile = fetch("/v1/sms-template-profile")
    val catalog = fetch("/v1/sms-template-catalog")
    return TemplateSettingsJson.decode(profile, catalog)
}

/** Downloads only configuration. No SMS, account information or sample message is sent. */
internal class TemplateProfileApiClient(private val credentials: SyncCredentials, private val context: Context? = null) {
    suspend fun download(): TemplateSettings = withContext(Dispatchers.IO) {
        downloadTemplateSettings { path -> get(path) }
    }

    private fun get(path: String): JSONObject {
        val base = URL(credentials.endpoint.trimEnd('/'))
        require(base.protocol == "https" && base.host.isNotBlank() &&
            base.userInfo == null && base.query == null && base.ref == null)
        UUID.fromString(credentials.deviceId)
        require(credentials.accessToken.isNotBlank())
        val connection = TlsTransport.open(URL(base.toString() + path), credentials.tlsFingerprint, context)
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15000
            connection.readTimeout = 30000
            connection.requestMethod = "GET"
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Cache-Control", "no-store")
            connection.setRequestProperty("Authorization", "Bearer " + credentials.accessToken)
            connection.setRequestProperty("X-Device-Id", credentials.deviceId)
            val status = connection.responseCode
            if (status !in 200..299) throw SyncHttpException(status)
            val bytes = connection.inputStream.use { stream ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    require(out.size() + count <= 524288)
                    out.write(buffer, 0, count)
                }
                out.toByteArray()
            }
            return JSONObject(String(bytes, Charsets.UTF_8))
        } finally {
            connection.disconnect()
        }
    }
}
