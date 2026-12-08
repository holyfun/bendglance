package dev.motonav.bridge.aiotpoc

import dev.motonav.bridge.AmapFields
import dev.motonav.bridge.AmapManeuvers
import dev.motonav.bridge.DisplayPolicy
import dev.motonav.bridge.Navigation
import dev.motonav.bridge.SourceFrame
import dev.motonav.bridge.StructuredGuidance
import dev.motonav.bridge.UnifiedState
import org.json.JSONObject

/** Type4 owns guidance. Current navigation location events can renew its bounded session lease. */
class AmapLinkState(private val requireLaneQueryIdentity: Boolean = false) {
    companion object {
        const val TTL_MS = 6000L
        // P0E stationary Type4 deliveries were about 59 seconds apart. Allow two such intervals.
        const val MAX_SNAPSHOT_AGE_MS = 120000L
    }
    private val parser = AiotDiagnosticCore()
    private val guidance = AmapLinkGuidance()
    private var navigation: Navigation? = null
    private var visible = false
    private var requiresStart = false
    private var requiresActivityAfterStart = false
    var navigationGeneration = 0L
        private set
    val navigationActive get() = visible
    private var laneRevision = 0L
    val laneQueryContext get() = LaneQueryContext(navigationGeneration, laneRevision)
    val laneQueryAllowed get() = visible && navigation != null && !guidance.laneWithdrawn
    fun hasCurrentLanes(now: Long) = visible && guidance.lanes(now) != null
    var receivedAtMs: Long? = null
        private set
    var contentChangedAtMs: Long? = null
        private set
    var navigationActivityAtMs: Long? = null
        private set
    val expiresAtMs: Long?
        get() {
            if (!visible) return null
            val received = receivedAtMs ?: return null
            val activity = navigationActivityAtMs ?: return null
            return minOf(received + MAX_SNAPSHOT_AGE_MS, activity + TTL_MS)
        }
    val trafficParseReason: String get() = guidance.signalReason
    var trafficCallbackParseReason = "NOT_ATTEMPTED"
        private set
    var trafficAdmission = "NOT_OBSERVED"
        private set
    var reason = "WAITING_TYPE4"
        private set

    fun receive(events: List<DirectEvent>, nowMs: Long): Boolean {
        trafficAdmission = "NO_STATE_CHANGE"
        trafficCallbackParseReason = "NOT_ATTEMPTED"
        if (events.any { it.type == 100 }) {
            clear("NAV_ENDED")
            return true
        }
        if (requiresStart) {
            if (events.none { it.type == 7 }) { trafficAdmission = "AWAITING_START"; return false }
            requiresStart = false
            requiresActivityAfterStart = true
        }
        val started = events.any { it.type == 7 }
        var adjunctBoundary = started && navigation != null
        if (started) { advanceNavigationGeneration(); guidance.clear() }
        val activity = events.any { it.type == 16 && it.stateJson != null }
        if (requiresActivityAfterStart) {
            // A cmd7 replay can contain a cached start and Type4. Require live navigation activity
            // before admitting a subsequent snapshot after an explicit exit/arrival.
            if (!activity) { trafficAdmission = "AWAITING_ACTIVITY"; return false }
            requiresActivityAfterStart = false
        }
        val snapshot = events.lastOrNull { it.type == 4 && it.type4Json != null }
        val lifecycle = events.lastOrNull { it.type == 200 && it.stateJson != null }
        val adjunct = events.any { it.type in setOf(7, 12, 13, 14, 15, 21) }
        if (snapshot == null && lifecycle == null && !activity && !adjunct) return false
        var candidate: Navigation? = null
        if (snapshot != null) {
            parser.accept(4, snapshot.type4Json!!, nowMs)
            if (parser.state.error != null) { clear("TYPE4_INVALID"); return true }
            fun value(name: String) = parser.state.fields[name]
                ?.takeIf { it.status == FieldStatus.PRESENT }?.value
            fun number(name: String, max: Int = 100_000_000) = AmapFields.nonnegative(value(name), max)
            val road = ((value("headerRoad") as? String)?.takeIf { it.isNotBlank() }
                ?: (value("nextRoad") as? String)?.takeIf { it.isNotBlank() }
                ?: (value("currentRoad") as? String)?.takeIf { it.isNotBlank() })?.take(96)
            if (parser.state.fields.values.none { it.status == FieldStatus.PRESENT }) {
                clear("TYPE4_EMPTY")
                return true
            }
            val maneuver = number("maneuver", Int.MAX_VALUE)
            candidate = Navigation(
                turn = when (maneuver) {
                    10 -> "waypoint"
                    11, 17 -> "roundabout_enter"
                    12, 18 -> "roundabout_exit"
                    13 -> "service_area"
                    14 -> "toll_gate"
                    16 -> "tunnel"
                    19 -> "uturn_right"
                    20 -> "follow"
                    // Provisional start-to-exit cue for AIDL, pending a matched phone sample.
                    55 -> "route_exit"
                    else -> AmapManeuvers.lookup(maneuver).turn
                },
                nextDistance = number("distance"), road = road,
                remainDistance = number("remainingDistance"), remainTime = number("remainingTime", 604800))
        }
        val status = lifecycle?.stateJson?.let { raw ->
            try { JSONObject(raw) } catch (_: Exception) { null }
        }
        val arrived = status?.opt("isArrived") == true
        val idle = status?.opt("naviState") == 0
        val atDestination = candidate?.turn == "arrive" && candidate.remainDistance == 0 && candidate.remainTime == 0
        // An active snapshot in the same batch can accompany stale state from the previous route.
        if (atDestination || (candidate == null && (arrived || idle))) {
            clear(if (arrived || atDestination) "NAV_ARRIVED" else "NAV_ENDED")
        } else if (candidate != null) {
            val previous = navigation
            val boundary = previous != null && (candidate.turn != previous.turn || candidate.road != previous.road ||
                (candidate.nextDistance != null && previous.nextDistance != null && candidate.nextDistance > previous.nextDistance))
            if (previous == null || boundary) {
                if (!started) advanceNavigationGeneration()
                guidance.clear()
            }
            adjunctBoundary = adjunctBoundary || boundary
            val changed = candidate != navigation
            navigation = candidate
            receivedAtMs = nowMs
            if (changed) {
                contentChangedAtMs = nowMs
                navigationActivityAtMs = nowMs
            }
            visible = true
            reason = if (changed) "TYPE4_CURRENT" else "TYPE4_UNCHANGED"
        }
        if (activity) {
            navigationActivityAtMs = nowMs
            visible = navigation != null
        }
        if (events.any { it.type == 14 || it.type == 15 }) laneRevision++
        if (events.any { it.type == 15 }) guidance.hideLanes()
        // A merged cache can share a callback with a new maneuver. That callback cannot
        // establish ownership of its adjuncts at the boundary, even if their values differ.
        trafficAdmission = when {
            !visible -> "NAV_NOT_VISIBLE"
            adjunctBoundary -> "NAV_BOUNDARY"
            else -> "EVALUATED"
        }
        if (visible && !adjunctBoundary) {
            val currentEvents = if (requireLaneQueryIdentity) events.filter {
                it.type != 21 || it.queryContext == laneQueryContext
            } else events
            val currentSnapshot = requireLaneQueryIdentity && currentEvents.any { it.type == 21 }
            guidance.receive(currentEvents, nowMs, currentSnapshot)
            // Expiry may clear display state in this same receive. Keep the observed branch
            // result for this callback separately from the resulting publication state.
            trafficCallbackParseReason = guidance.signalReason
        }
        expire(nowMs)
        return true
    }

    fun clear(cause: String) {
        advanceNavigationGeneration()
        trafficAdmission = cause
        navigation = null
        guidance.clear()
        visible = false
        requiresStart = cause == "NAV_ENDED" || cause == "NAV_ARRIVED"
        requiresActivityAfterStart = false
        receivedAtMs = null
        contentChangedAtMs = null
        navigationActivityAtMs = null
        parser.withdrawAll()
        reason = cause
    }

    fun expire(nowMs: Long): Boolean {
        if (!visible) return false
        val received = receivedAtMs ?: return false
        val activity = navigationActivityAtMs ?: return false
        val snapshotAge = nowMs - received
        val activityAge = nowMs - activity
        reason = when {
            snapshotAge < 0 || activityAge < 0 -> "CLOCK_REVERSED"
            snapshotAge >= MAX_SNAPSHOT_AGE_MS -> "TYPE4_STALE"
            activityAge >= TTL_MS -> "NAV_ACTIVITY_STALE"
            else -> return false
        }
        // Keep the last content only for comparison. An identical cache replay cannot create a
        // new activity lease or be counted as a real content change after withdrawal.
        visible = false
        guidance.clear()
        advanceNavigationGeneration()
        return true
    }

    private fun advanceNavigationGeneration() {
        navigationGeneration++
        laneRevision = 0
    }

    fun frame(session: String, seq: Long, nowMs: Long): SourceFrame {
        expire(nowMs)
        val current = navigation.takeIf { visible }
        val lights = if (current == null) emptyList() else listOfNotNull(guidance.light(nowMs))
        val guide = if (current == null) null else StructuredGuidance(guidance.lanes(nowMs), guidance.signalInfo(nowMs))
        val state = UnifiedState(session, seq, if (current == null) "idle" else "nav", current, lights, guidance = guide)
        return SourceFrame(state, DisplayPolicy.decide(current, lights).copy(mode = if (current == null) "IDLE" else "NAV"))
    }
}
