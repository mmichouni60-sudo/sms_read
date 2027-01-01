package com.smsread.app.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URL
import android.content.Context
import java.util.UUID

class DeviceAuthClient(private val context: Context? = null) {
    suspend fun register(endpoint: String, deviceId: String, enrollmentToken: String, tlsFingerprint: String? = null): SyncCredentials =
        exchange(endpoint, deviceId, "register", "enrollment_token", enrollmentToken, tlsFingerprint?.let { TlsTransport.fingerprint(it) })

    suspend fun refresh(credentials: SyncCredentials): SyncCredentials =
        exchange(credentials.endpoint, credentials.deviceId, "refresh", "refresh_token",
            requireNotNull(credentials.refreshToken), credentials.tlsFingerprint)

    private suspend fun exchange(endpoint: String, deviceId: String, action: String,
                                 field: String, token: String, tlsFingerprint: String?): SyncCredentials = withContext(Dispatchers.IO) {
        UUID.fromString(deviceId)
        require(token.length in 32..256)
        val base = URL(endpoint.trimEnd('/'))
        require(base.protocol == "https" && base.host.isNotBlank() &&
            base.userInfo == null && base.query == null && base.ref == null)
        val connection = TlsTransport.open(URL(base.toString() + "/v1/auth/device/" + action), tlsFingerprint, context)
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15000
            connection.readTimeout = 30000
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            val body = JSONObject().put("device_id", deviceId).put(field, token)
                .toString().toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
            val status = connection.responseCode
            if (status !in 200..299) throw SyncHttpException(status)
            val bytes = connection.inputStream.use { stream ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    require(out.size() + n <= 65536)
                    out.write(buffer, 0, n)
                }
                out.toByteArray()
            }
            val json = JSONObject(String(bytes, Charsets.UTF_8))
            require(json.getString("token_type").equals("bearer", ignoreCase = true))
            val access = json.getString("access_token")
            val refresh = json.getString("refresh_token")
            require(access.isNotBlank() && refresh.length in 32..256)
            SyncCredentials(base.toString(), deviceId, access, refresh, tlsFingerprint)
        } finally {
            connection.disconnect()
        }
    }
}
