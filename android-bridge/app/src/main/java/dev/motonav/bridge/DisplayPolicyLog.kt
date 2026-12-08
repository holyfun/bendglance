package dev.motonav.bridge

import org.json.JSONArray
import org.json.JSONObject

/** Debug metadata stays outside the wire snapshot; mode is a prediction for this input frame. */
object DisplayPolicyLog {
    fun encode(decision: DisplayDecision, state: UnifiedState, time: CaptureTime, origin: String): JSONObject =
        JSONObject().put("mode", if (state.context != "nav" && state.lights.isEmpty()) "IDLE" else decision.mode)
            .put("reason", decision.reason).put("currentMovementIntent", decision.currentMovementIntent ?: JSONObject.NULL)
            .put("maneuverNearThresholdM", DisplayPolicy.MANEUVER_NEAR_M)
            .put("navTurn", state.navigation?.turn ?: JSONObject.NULL)
            .put("nextDistance", state.navigation?.nextDistance ?: JSONObject.NULL)
            .put("activeLightDirs", JSONArray(decision.lights.map { it.direction }))
            .put("sourceLightAgeMs", decision.sourceLightAgeMs ?: JSONObject.NULL)
            .put("wallTimeMs", time.wallTimeMs).put("elapsedRealtimeMs", time.elapsedRealtimeMs)
            .put("session", state.session).put("seq", state.sequence).put("origin", origin)
}
