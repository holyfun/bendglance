package dev.motonav.bridge

import org.json.JSONObject

/**
 * The latest layout decision, kept where the large-card producer can read it
 * without touching the accessibility tree.
 *
 * Why this exists: `MobileLayoutObserver` already answers "is the full-portrait
 * guidance card laid out?" on every tree delivery, but it only publishes to the
 * M2a log. The producer runs on the capture worker and must answer that question
 * **before** reading 886k pixels; re-evaluating the tree there would mean a
 * second, unsynchronised copy of the detector. So the observer's decision is
 * mirrored here and the producer treats it as evidence with an age.
 *
 * Boundaries:
 * - Only `kind=decision` rows are recorded. A `lifecycle` row carries a null
 *   candidate and would look like "layout gone" instead of "observer closed".
 * - Evidence is stamped with the publishing session (`instanceId#generation`).
 *   A decision taken under a previous M1 generation never opens the gate for the
 *   current capture.
 * - A null candidate is **not** false: it means the detector could not answer
 *   (stale tree, truncated tree, no Amap root). The producer refuses in both
 *   cases, but the reason it logs must not conflate them.
 */
object LargeCardLayoutEvidence {
    /**
     * Same budget the detector itself uses (`MobileLayoutConfig.maxAgeMs`): a
     * decision older than this says nothing about the frame in front of us.
     */
    const val MAX_AGE_MS = 3000L
    const val NO_OBSERVATION = "NO_LAYOUT_OBSERVATION"

    class Snapshot(
        /** null = the detector could not answer; false = it answered "no card". */
        val candidate: Boolean?,
        /** null when the evidence belongs to another session or its clock is bad. */
        val ageMs: Long?,
        val reason: String,
        val session: String?
    )

    @Volatile private var candidate: Boolean? = null
    @Volatile private var observedAtMs = Long.MIN_VALUE
    @Volatile private var reason = NO_OBSERVATION
    @Volatile private var session: String? = null

    private fun key(token: SourceToken) = "${token.instanceId}#${token.generation}"

    /** Called from the M2a observer's emit path; ignores everything but decisions. */
    fun record(token: SourceToken, row: JSONObject) {
        if (row.optString("kind") != "decision") return
        val at = row.optLong("elapsedRealtimeMs", Long.MIN_VALUE)
        if (at == Long.MIN_VALUE || at < 0) return
        candidate = if (row.isNull("largeGuidancePanelLayoutCandidate")) null
                    else row.optBoolean("largeGuidancePanelLayoutCandidate")
        observedAtMs = at
        reason = row.optString("reason", "UNKNOWN")
        session = key(token)
    }

    fun snapshot(owner: SourceToken?, nowMs: Long): Snapshot {
        val current = owner?.let { key(it) }
        val known = candidate
        val recorded = session
        if (known == null) return Snapshot(null, null, reason, recorded)
        if (current == null || current != recorded) {
            return Snapshot(known, null, "LAYOUT_SESSION_MISMATCH", recorded)
        }
        val age = nowMs - observedAtMs
        if (age < 0) return Snapshot(known, age, "LAYOUT_CLOCK_REVERSED", recorded)
        return Snapshot(known, age, reason, recorded)
    }

    /** Test seam and capture-session boundary: forget the last tree's verdict. */
    @Synchronized fun reset() {
        candidate = null
        observedAtMs = Long.MIN_VALUE
        reason = NO_OBSERVATION
        session = null
    }
}
