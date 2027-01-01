package com.smsread.app.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URL
import android.content.Context
import java.time.OffsetDateTime
import java.time.Instant
import java.util.UUID

data class AccountSummary(val id: UUID, val bank: String, val label: String?,
                          val status: String, val balance: Long?, val asOf: String?)
data class ReviewTransaction(val id: UUID, val bank: String?, val direction: String?,
                             val amount: Long?, val balance: Long?, val hint: String?,
                             val receivedAt: String, val bankTime: String?, val jalali: String?,
                             val timestampSource: String, val parseStatus: String, val accountId: UUID?,
                             val confirmedTime: String?, val assignmentRevision: Long, val accountConfirmed: Boolean)
data class AccountPage<T>(val items: List<T>, val nextCursor: UUID?)

internal object AccountJson {
    private fun JSONObject.optionalString(key: String) = if (isNull(key)) null else getString(key)
    private fun JSONObject.optionalLong(key: String) = if (isNull(key)) null else getLong(key)

    fun accounts(json: JSONObject): AccountPage<AccountSummary> {
        val items = json.getJSONArray("accounts")
        return AccountPage((0 until items.length()).map {
            val item = items.getJSONObject(it)
            val status = item.getString("balance_status")
            AccountSummary(UUID.fromString(item.getString("account_id")), item.getString("bank_code"),
                item.optionalString("label"), status,
                if (status == "CONFIRMED_SMS") item.optionalLong("balance_irr") else null,
                item.optionalString("as_of_utc"))
        }, json.optionalString("next_cursor")?.let(UUID::fromString))
    }

    fun transactions(json: JSONObject): AccountPage<ReviewTransaction> {
        val items = json.getJSONArray("transactions")
        return AccountPage((0 until items.length()).map {
            val item = items.getJSONObject(it)
            ReviewTransaction(UUID.fromString(item.getString("event_id")), item.optionalString("bank_code"),
                item.optionalString("direction"), item.optionalLong("amount_irr"), item.optionalLong("balance_irr"),
                item.optionalString("account_hint"), item.getString("received_at_utc"),
                item.optionalString("occurred_at_utc"), item.optionalString("occurred_at_jalali"),
                item.getString("timestamp_source"), item.getString("parse_status"),
                item.optionalString("account_id")?.let(UUID::fromString),
                item.optionalString("confirmed_occurred_at_utc"), item.getLong("assignment_revision").also { revision -> require(revision >= 0) },
                item.getBoolean("account_confirmed"))
        }, json.optionalString("next_cursor")?.let(UUID::fromString))
    }

    fun confirmation(time: String, revision: Long? = null): JSONObject {
        val payload = JSONObject()
        if (revision != null) { require(revision >= 0); payload.put("expected_revision", revision) }
        val trimmed = time.trim()
        if (trimmed.isEmpty()) return payload
        val instant = OffsetDateTime.parse(trimmed).toInstant()
        require(!instant.isAfter(Instant.now().plusSeconds(300))) { "Future timestamp" }
        return payload.put("confirmed_occurred_at_utc", instant.toString())
    }

    fun correction(source: UUID, target: UUID?, revision: Long): JSONObject {
        require(source != target && revision >= 0)
        return JSONObject().put("expected_account_id", source.toString())
            .put("destination_account_id", target?.toString() ?: JSONObject.NULL)
            .put("expected_revision", revision)
    }

    fun create(id: UUID, bank: String, label: String): JSONObject {
        val clean = label.trim()
        require(clean.isNotEmpty() && clean.codePointCount(0, clean.length) <= 32)
        require(bank.matches(Regex("^[A-Z]{2,32}$")))
        return JSONObject().put("account_id", id.toString()).put("bank_code", bank).put("label", clean)
    }
}

class AccountApiClient(private val credentials: SyncCredentials, private val context: Context? = null) {
    suspend fun accounts(after: UUID? = null): AccountPage<AccountSummary> =
        AccountJson.accounts(request("/v1/accounts?limit=100" + (after?.let { "&after=$it" } ?: "")))

    suspend fun transactions(before: UUID? = null, unassignedOnly: Boolean = true): AccountPage<ReviewTransaction> =
        AccountJson.transactions(request("/v1/transactions?limit=50&unassigned_only=$unassignedOnly" +
            (before?.let { "&before=$it" } ?: "")))

    suspend fun create(id: UUID, bank: String, label: String) {
        val result = request("/v1/accounts", AccountJson.create(id, bank, label))
        check(UUID.fromString(result.getString("account_id")) == id)
        check(result.getString("status") in setOf("created", "existing"))
    }

    suspend fun confirm(account: UUID, event: UUID, time: String, revision: Long): String {
        val result = request("/v1/accounts/$account/transactions/$event/confirm", AccountJson.confirmation(time, revision))
        check(UUID.fromString(result.getString("account_id")) == account)
        check(UUID.fromString(result.getString("event_id")) == event && result.getString("status") == "confirmed")
        return result.getString("balance_action")
    }

    suspend fun correct(event: UUID, source: UUID, target: UUID?, revision: Long) {
        val result = request("/v1/transactions/$event/correct-account", AccountJson.correction(source, target, revision))
        val returned = if (result.isNull("account_id")) null else UUID.fromString(result.getString("account_id"))
        check(result.has("account_id") && returned == target)
        check(UUID.fromString(result.getString("event_id")) == event && result.getString("status") == "corrected")
        check(result.getLong("assignment_revision") == revision + 1)
    }

    private suspend fun request(path: String, body: JSONObject? = null): JSONObject = withContext(Dispatchers.IO) {
        UUID.fromString(credentials.deviceId)
        require(credentials.accessToken.isNotBlank())
        val base = URL(credentials.endpoint.trimEnd('/'))
        require(base.protocol == "https" && base.host.isNotBlank() && base.userInfo == null &&
            base.query == null && base.ref == null)
        val connection = TlsTransport.open(URL(base.toString() + path), credentials.tlsFingerprint, context)
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15000
            connection.readTimeout = 30000
            connection.requestMethod = if (body == null) "GET" else "POST"
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Authorization", "Bearer " + credentials.accessToken)
            connection.setRequestProperty("X-Device-Id", credentials.deviceId)
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val status = connection.responseCode
            if (status !in 200..299) throw SyncHttpException(status)
            val response = connection.inputStream.use { stream ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    require(out.size() + n <= 262144)
                    out.write(buffer, 0, n)
                }
                out.toString("UTF-8")
            }
            JSONObject(response)
        } finally {
            connection.disconnect()
        }
    }
}
