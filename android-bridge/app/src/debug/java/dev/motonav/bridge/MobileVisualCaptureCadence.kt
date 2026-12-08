package dev.motonav.bridge

/**
 * The general visual pipeline samples at 2 Hz. A newly allocated large card is
 * the one transition that cannot wait for that cadence: its phone-side lifetime
 * may itself be only a few seconds. Admit one capture on the layout candidate's
 * rising edge, then return to the ordinary bounded cadence.
 */
internal object MobileVisualCaptureCadence {
    const val ORDINARY_INTERVAL_MS = 500L

    fun admits(
        nowMs: Long,
        lastAttemptMs: Long,
        layoutCandidate: Boolean,
        previousLayoutCandidate: Boolean
    ): Boolean {
        val ordinaryDue =
            lastAttemptMs == Long.MIN_VALUE ||
                nowMs - lastAttemptMs >= ORDINARY_INTERVAL_MS
        val largeCardRisingEdge = layoutCandidate && !previousLayoutCandidate
        return ordinaryDue || largeCardRisingEdge
    }
}
