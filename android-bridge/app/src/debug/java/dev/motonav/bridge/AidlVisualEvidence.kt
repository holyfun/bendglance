package dev.motonav.bridge

import org.json.JSONObject

/** Records the tree as observed; a missing capture clock never inherits the callback clock. */
internal fun recordAidlVisualEvidence(tree: JSONObject, token: SourceToken,
                                      activeOwner: SourceToken?, log: MobileDecisionLog) {
    if (!tree.has("wallClockMs") || tree.isNull("wallClockMs") ||
        !tree.has("elapsedRealtimeMs") || tree.isNull("elapsedRealtimeMs")) return
    val wall = tree.optLong("wallClockMs", -1)
    val elapsed = tree.optLong("elapsedRealtimeMs", -1)
    if (wall < 0 || elapsed < 0) return
    log.recordObservation(token, activeOwner, AmapMobileAdapter.parse(tree, visualOwner = token),
        CaptureTime(wall, elapsed), null, "VISUAL_EVIDENCE_ONLY")
}
