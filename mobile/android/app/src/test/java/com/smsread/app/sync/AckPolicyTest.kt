package com.smsread.app.sync

import org.junit.Assert.assertEquals
import org.junit.Test

class AckPolicyTest {
    @Test fun onlyConfirmedAreAcknowledged() {
        assertEquals(listOf("a", "b"), AckPolicy.confirmedIds(setOf("a", "b", "c"),
            listOf(ServerAck("a", "accepted"), ServerAck("b", "duplicate"), ServerAck("c", "rejected"))))
    }
    @Test(expected = IllegalArgumentException::class)
    fun missingAck() { AckPolicy.confirmedIds(setOf("a", "b"), listOf(ServerAck("a", "accepted"))) }
    @Test(expected = IllegalArgumentException::class)
    fun foreignAck() { AckPolicy.confirmedIds(setOf("a"), listOf(ServerAck("b", "accepted"))) }
    @Test(expected = IllegalArgumentException::class)
    fun repeatedAck() { AckPolicy.confirmedIds(setOf("a", "b"), listOf(ServerAck("a", "accepted"), ServerAck("a", "duplicate"))) }
    @Test(expected = IllegalArgumentException::class)
    fun unknownStatus() { AckPolicy.confirmedIds(setOf("a"), listOf(ServerAck("a", "unknown"))) }
}
