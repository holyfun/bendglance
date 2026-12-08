package dev.motonav.bridge

/** Each fresh tree replaces every field. UI availability is distinct from route lifecycle. */
class MobileNavigationState {
    var cause = "WAITING_OBSERVATION"; private set
    var metadata: MobileParseResult? = null; private set
    val observationId get() = metadata?.observationId
    private var navigation: Navigation? = null
    var navigationSessionActive = false; private set
    private var observedAt = Long.MIN_VALUE
    fun ageMs(nowMs: Long): Long? = if (observedAt == Long.MIN_VALUE) null else nowMs - observedAt
    fun observe(result: MobileParseResult, observedAtMs: Long): Boolean {
        if (result.observationId == observationId || observedAtMs <= observedAt) return false
        observedAt = observedAtMs; metadata = result
        if (result.marker == "PRESENT") navigationSessionActive = true
        // Absence is lifecycle evidence only in a complete current foreground tree.
        val h=result.health
        if (result.marker == "ABSENT" && h.rootSource == "activeWindow" && h.packageName == AmapProbeCodec.PACKAGE &&
            !h.externalWindowPresent && h.status == "ok" && !h.truncated && h.readErrors.isEmpty() && h.screenInteractive && !h.locked)
            navigationSessionActive = false
        if (h.trigger == "m1_service_disconnected") navigationSessionActive = false
        navigation = if (navigationSessionActive) {
            if (result.accepted) result.navigation else result.partialNavigation
        } else null
        cause = result.reason
        return true
    }
    fun clear(reason: String) { navigationSessionActive = false; navigation = null; cause = reason }
    fun expireGuidance(reason: String) { navigation = null; cause = reason }
    fun frame(session: String, seq: Long, nowMs: Long): SourceFrame {
        if (navigation != null && (nowMs < observedAt || nowMs - observedAt >= 3000))
            if(nowMs < observedAt)clear("CLOCK_REVERSED") else expireGuidance("OBSERVATION_STALE")
        val state = UnifiedState(session, seq, if (navigationSessionActive) "nav" else "idle",
            if(navigationSessionActive)navigation ?: Navigation() else null)
        return SourceFrame(state, DisplayPolicy.decide(navigation, emptyList()))
    }
}
