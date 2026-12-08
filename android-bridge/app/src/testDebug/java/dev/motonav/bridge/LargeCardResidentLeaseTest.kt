package dev.motonav.bridge

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LargeCardResidentLeaseTest {
    @Test
    fun commitActivatesExactResidentAndEligibleFramesRenewIt() {
        val calls = mutableListOf<Pair<Long, Int>>()
        val lease = LargeCardResidentLease { session, id ->
            calls += session to id
            true
        }

        lease.onSenderEvent(JSONObject()
            .put("event", "LARGE_COMMITTED")
            .put("visualSession", 77L)
            .put("cardResidentId", 9))
        repeat(3) { lease.onEligibleFrame() }

        assertEquals(List(4) { 77L to 9 }, calls)
    }

    @Test
    fun explicitClearOrDisconnectCannotBeRevivedByALateFrame() {
        for (terminal in listOf("LARGE_CLEAR_REQUESTED", "DISCONNECTED")) {
            val calls = mutableListOf<Pair<Long, Int>>()
            val lease = LargeCardResidentLease { session, id ->
                calls += session to id
                true
            }
            lease.onSenderEvent(JSONObject()
                .put("event", "LARGE_COMMITTED")
                .put("visualSession", 88L)
                .put("cardResidentId", 12))
            lease.onSenderEvent(JSONObject().put("event", terminal))
            lease.onEligibleFrame()

            assertEquals(listOf(88L to 12), calls)
        }
    }

    @Test
    fun aNewCommitReplacesTheOldIdentity() {
        val calls = mutableListOf<Pair<Long, Int>>()
        val lease = LargeCardResidentLease { session, id ->
            calls += session to id
            true
        }
        lease.onSenderEvent(JSONObject()
            .put("event", "LARGE_COMMITTED")
            .put("visualSession", 90L)
            .put("cardResidentId", 14))
        lease.onSenderEvent(JSONObject()
            .put("event", "LARGE_COMMITTED")
            .put("visualSession", 90L)
            .put("cardResidentId", 16))
        lease.onEligibleFrame()

        assertEquals(listOf(90L to 14, 90L to 16, 90L to 16), calls)
    }

    @Test
    fun failedActivationDoesNotCreateARenewableLease() {
        var calls = 0
        val lease = LargeCardResidentLease { _, _ ->
            calls++
            false
        }
        lease.onSenderEvent(JSONObject()
            .put("event", "LARGE_COMMITTED")
            .put("visualSession", 91L)
            .put("cardResidentId", 15))
        lease.onEligibleFrame()

        assertTrue(calls == 1)
    }
}
