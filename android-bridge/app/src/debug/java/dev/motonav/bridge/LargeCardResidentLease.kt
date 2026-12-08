package dev.motonav.bridge

import org.json.JSONObject

/**
 * Keeps a committed card visible only while two independent signals agree:
 * the sender still owns that exact resident, and the current capture frame
 * remains eligible for a large card.
 *
 * The commit ACK activates the card immediately. Later eligible frames renew
 * the receiver's bounded two-second lease. An explicit clear or disconnect disarms
 * the token before another frame can revive it.
 */
internal class LargeCardResidentLease(
    private val renew: (visualSession: Long, residentId: Int) -> Boolean
) {
    private data class Lease(val visualSession: Long, val residentId: Int)

    private var current: Lease? = null

    @Synchronized
    fun onSenderEvent(row: JSONObject) {
        when (row.optString("event")) {
            "LARGE_COMMITTED" -> {
                val visualSession = row.optLong("visualSession", 0L)
                val residentId = row.optInt("cardResidentId", 0)
                if (visualSession <= 0L || residentId <= 0) {
                    current = null
                    return
                }
                val lease = Lease(visualSession, residentId)
                current = lease
                if (!renew(lease.visualSession, lease.residentId)) current = null
            }

            "LARGE_CLEAR_REQUESTED", "DISCONNECTED" -> current = null
        }
    }

    /** Runs only after the current frame passed the authoritative large-card gate. */
    @Synchronized
    fun onEligibleFrame() {
        val lease = current ?: return
        if (!renew(lease.visualSession, lease.residentId)) current = null
    }

    @Synchronized
    fun reset() {
        current = null
    }
}
