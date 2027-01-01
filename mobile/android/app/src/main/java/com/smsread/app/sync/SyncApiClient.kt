package com.smsread.app.sync

import com.smsread.app.data.SmsEvent
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import android.content.Context
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class SyncCredentials(val endpoint: String, val deviceId: String, val accessToken: String, val refreshToken: String? = null, val tlsFingerprint: String? = null) {
    override fun toString(): String = "SyncCredentials(redacted)"
}
class SyncHttpException(val status: Int) : Exception("Sync HTTP status: $status")

class SyncApiClient(private val credentials: SyncCredentials, private val context: Context? = null) {
    suspend fun send(events: List<SmsEvent>): List<ServerAck> = withContext(Dispatchers.IO) {
        require(events.size in 1..100)
        require(events.all { it.parseStatus == "PARSED" && it.bankCode != null && it.direction != null && (it.amountIrr ?: 0L) > 0L })
        require(events.map { it.eventId }.toSet().size == events.size)
        UUID.fromString(credentials.deviceId)
        require(credentials.accessToken.isNotBlank())
        val url = URL(credentials.endpoint.trimEnd('/') + "/v1/transactions/batch")
        require(url.protocol == "https" && url.userInfo == null && url.query == null && url.ref == null)
        val connection = TlsTransport.open(url, credentials.tlsFingerprint, context)
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15000
            connection.readTimeout = 30000
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Authorization", "Bearer " + credentials.accessToken)
            connection.setRequestProperty("X-Device-Id", credentials.deviceId)
            val items = JSONArray()
            events.forEach { event -> items.put(SyncPayload.transaction(event)) }
            val body = JSONObject().put("transactions", items).toString().toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
            val status = connection.responseCode
            if (status !in 200..299) throw SyncHttpException(status)
            val response = connection.inputStream.use { stream ->
                val buffer = ByteArray(4096)
                val output = java.io.ByteArrayOutputStream()
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    require(output.size() + count <= 262144)
                    output.write(buffer, 0, count)
                }
                output.toString("UTF-8")
            }
            val results = JSONObject(response).getJSONArray("results")
            val acks = (0 until results.length()).map { index ->
                val item = results.getJSONObject(index)
                ServerAck(item.getString("event_id"), item.getString("status"))
            }
            AckPolicy.confirmedIds(events.map { it.eventId }.toSet(), acks)
            acks
        } finally {
            connection.disconnect()
        }
    }
}
