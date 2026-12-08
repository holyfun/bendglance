package dev.motonav.bridge.aiotpoc

import dev.motonav.bridge.CaptureTime
import dev.motonav.bridge.NormalizedSource
import dev.motonav.bridge.SourceFrame
import dev.motonav.bridge.SourceToken

/** Subscription owns one captured SourceFence token. All commits and timers run on main. */
class AmapLinkSource(private val token: SourceToken, private val activeOwner: () -> SourceToken?,
    private val commit: (SourceToken, () -> Unit) -> Boolean, private val onChanged: () -> Unit,
    subscribe: ((List<DirectEvent>, Long) -> Unit, (DirectAidlStatus) -> Unit) -> (() -> Unit),
    private val clock: () -> Long, private val schedule: (Long, () -> Unit) -> (() -> Unit),
    trafficLog: (String) -> Unit = {},
    private val requestLaneSnapshot: ((LaneQueryContext) -> Unit)? = null,
    private val onVisualAuthority: ((AidlVisualBoundary?, Boolean, Long) -> Unit)? = null,
    private val onNavigationEnded: (() -> Unit)? = null) : NormalizedSource {
    private val state = AmapLinkState(requireLaneQueryIdentity = requestLaneSnapshot != null)
    internal val routeCache = RouteGeometryCache()
    private val trafficEvidence = TrafficEvidence(token, trafficLog)
    private val visualBoundary = AidlVisualBoundaryTracker()
    private var closed = false
    private var cancelExpiry: (() -> Unit)? = null
    private var phase = "BINDING"
    private var cancelLaneQuery: (() -> Unit)? = null
    private var laneQueryGeneration = -1L
    private var laneQueryAttempts = 0
    private var laneQueryFinished = false
    private var lastLaneQueryAt: Long? = null
    private val unsubscribe = subscribe({ events, receivedMs ->
        if (!closed && phase != "FAILED" && phase != "STOPPED") {
            var changed = false
            val boundary = visualBoundary.observe(events)
            val routeOnly = events.isNotEmpty() && events.all {
                it.stateJson == null && it.type4Json == null && (it.route != null || it.roadlinks != null)
            }
            val accepted = commit(token) {
                routeCache.receive(events)
                val wasActive = state.navigationActive
                if (!routeOnly) changed = state.receive(events, receivedMs)
                if (changed && state.reason in setOf("NAV_ENDED", "NAV_ARRIVED"))
                    onNavigationEnded?.invoke()
                val stateBoundary = when {
                    boundary != null -> boundary
                    wasActive && !state.navigationActive -> AidlVisualBoundary.NAV_STOP
                    !wasActive && state.navigationActive -> AidlVisualBoundary.SESSION_STARTED
                    else -> null
                }
                onVisualAuthority?.invoke(stateBoundary, state.navigationActive, receivedMs)
                if (changed) {
                    cancelExpiry?.invoke()
                    cancelExpiry = null
                    state.expiresAtMs?.let { deadline ->
                        cancelExpiry = schedule((deadline - clock()).coerceAtLeast(0)) {
                            if (!closed) {
                                var expired = false
                                val current = commit(token) { expired = expireAuthority(clock()) }
                                if (current && expired) { updateLaneQuery(clock()); onChanged() }
                            }
                        }
                    }
                }
            }
            if (!routeOnly) trafficEvidence.callback(events, receivedMs,
                if (accepted) state.trafficAdmission else "OWNER_REJECTED", state.trafficCallbackParseReason)
            if (accepted && changed) { updateLaneQuery(clock()); onChanged() }
        } else {
            trafficEvidence.callback(events, receivedMs, "SOURCE_PHASE_$phase", state.trafficParseReason)
        }
    }, { status ->
        if (!closed) {
            val accepted = commit(token) {
                phase = status.phase
                if (phase == "FAILED" || phase == "STOPPED") {
                    cancelExpiry?.invoke()
                    cancelExpiry = null
                    state.clear("AIDL_$phase")
                    routeCache.clear()
                    visualBoundary.observe(listOf(DirectEvent(100, null)))
                    onVisualAuthority?.invoke(AidlVisualBoundary.NAV_STOP, false, clock())
                }
            }
            if (accepted) {
                updateLaneQuery(clock())
                if (phase == "FAILED" || phase == "STOPPED") onChanged()
            }
        }
    })

    override fun frame(session: String, seq: Long, nowMs: Long): SourceFrame {
        if (closed || activeOwner() != token) {
            val wasActive = state.navigationActive
            state.clear("SOURCE_UNAVAILABLE")
            routeCache.clear()
            if (wasActive) onVisualAuthority?.invoke(AidlVisualBoundary.NAV_STOP, false, nowMs)
        }
        expireAuthority(nowMs)
        return state.frame(session, seq, nowMs)
    }

    override fun publication(frame: SourceFrame, time: CaptureTime, origin: String) {
        trafficEvidence.publication(frame, time.elapsedRealtimeMs, origin, state.trafficParseReason, state.reason)
    }

    override fun status() = "AIDL · $phase · ${state.reason} · generation=${token.generation}"

    private fun updateLaneQuery(now: Long) {
        val request = requestLaneSnapshot ?: return
        if (closed || activeOwner() != token || phase == "FAILED" || phase == "STOPPED") {
            cancelLaneQuery?.invoke()
            cancelLaneQuery = null
            return
        }
        if (laneQueryGeneration != state.navigationGeneration) {
            cancelLaneQuery?.invoke()
            cancelLaneQuery = null
            laneQueryGeneration = state.navigationGeneration
            laneQueryAttempts = 0
            laneQueryFinished = false
        }
        if (state.hasCurrentLanes(now)) laneQueryFinished = true
        if (laneQueryFinished || !state.laneQueryAllowed || laneQueryAttempts >= 3) {
            cancelLaneQuery?.invoke()
            cancelLaneQuery = null
            return
        }
        if (cancelLaneQuery != null) return
        val backoff = when (laneQueryAttempts) { 0 -> 500L; 1 -> 2000L; else -> 4000L }
        val minimumGap = lastLaneQueryAt?.let { (2000 - (now - it)).coerceAtLeast(0) } ?: 0
        cancelLaneQuery = schedule(maxOf(backoff, minimumGap)) {
            cancelLaneQuery = null
            if (!closed && activeOwner() == token) {
                val expired = expireAuthority(clock())
                if (expired) onChanged()
                if (laneQueryGeneration == state.navigationGeneration && state.laneQueryAllowed &&
                    !state.hasCurrentLanes(clock()) && laneQueryAttempts < 3) {
                    laneQueryAttempts++
                    lastLaneQueryAt = clock()
                    request(state.laneQueryContext)
                }
                updateLaneQuery(clock())
            }
        }
    }

    override fun close(reason: String) {
        if (closed) return
        closed = true
        cancelExpiry?.invoke()
        cancelExpiry = null
        cancelLaneQuery?.invoke()
        cancelLaneQuery = null
        state.clear(reason)
        routeCache.clear()
        visualBoundary.observe(listOf(DirectEvent(100, null)))
        onVisualAuthority?.invoke(AidlVisualBoundary.SOURCE_STOPPED, false, clock())
        trafficEvidence.close(clock(), reason)
        unsubscribe()
    }

    private fun expireAuthority(nowMs: Long): Boolean {
        val expired = state.expire(nowMs)
        if (expired) onVisualAuthority?.invoke(AidlVisualBoundary.NAV_STOP, false, nowMs)
        return expired
    }
}
