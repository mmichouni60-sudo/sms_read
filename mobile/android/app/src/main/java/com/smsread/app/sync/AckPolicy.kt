package com.smsread.app.sync

data class ServerAck(val eventId: String, val status: String)

object AckPolicy {
    fun confirmedIds(sent: Set<String>, results: List<ServerAck>): List<String> {
        require(results.size == sent.size)
        require(results.map { it.eventId }.toSet() == sent)
        require(results.all { it.status in setOf("accepted", "duplicate", "rejected") })
        return results.filter { it.status == "accepted" || it.status == "duplicate" }
            .map { it.eventId }
    }
}
