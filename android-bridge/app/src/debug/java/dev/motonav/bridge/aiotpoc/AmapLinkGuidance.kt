package dev.motonav.bridge.aiotpoc

import dev.motonav.bridge.LaneGuidance
import dev.motonav.bridge.Light
import dev.motonav.bridge.SignalInfo
import org.json.JSONArray
import org.json.JSONObject

/** Passive replays preserve age. A correlated lane query can establish a new navigation generation. */
internal class AmapLinkGuidance {
    companion object {
        const val LIGHT_TTL_MS = 5000L
        const val LANE_TTL_MS = 30000L
    }
    private data class Signal(val info: SignalInfo, val color: String, val seconds: Int?, val group: String)
    var signalReason = "NOT_OBSERVED"
        private set
    private var signal: Signal? = null
    private var lastSignal: Signal? = null
    private var signalAt = 0L
    private var lane: LaneGuidance? = null
    private var lastLane: LaneGuidance? = null
    private var laneAt = 0L
    var laneWithdrawn = false
        private set

    // Keep one prior valid payload per feature across hide/navigation boundaries. Without a
    // source measurement identity, an identical replay cannot prove new intersection evidence.
    fun clear() { signal = null; lane = null; laneWithdrawn = false; signalReason = "CLEARED" }

    fun hideLanes() { lane = null; laneWithdrawn = true }

    fun receive(events: List<DirectEvent>, now: Long, currentLaneSnapshot: Boolean = false): Boolean {
        var changed = false
        if (events.any { it.type == 13 }) { signal = null; changed = true; signalReason = "HIDE_TYPE13" }
        else events.lastOrNull { it.type == 12 }?.let {
            val next = parseSignal(it.stateJson)
            if (next == null) signal = null
            else if (next != lastSignal) { signal = next; lastSignal = next; signalAt = now }
            else signalReason = if (signal == null) "IDENTICAL_REPLAY_WITHDRAWN" else "IDENTICAL_REPLAY_RETAINED"
            changed = true
        }
        if (events.any { it.type == 15 }) { hideLanes(); changed = true }
        else {
            val updates = events.mapNotNull { event -> when (event.type) {
                14 -> event.stateJson ?: "{}"
                21 -> event.stateJson?.let { nextLane(it) }
                else -> null
            } }
            if (updates.isNotEmpty()) {
                // Conflicting direct/cache updates, including a withdrawal, cannot prove one
                // current recommendation. Preserve no old recommendation in that callback.
                val next = updates.map { parseLane(it) }.distinct().singleOrNull()
                if (next == null) hideLanes()
                else if (next != lastLane || (currentLaneSnapshot && lane == null)) {
                    lane = next
                    lastLane = next
                    laneAt = now
                    laneWithdrawn = false
                }
                changed = true
            }
        }
        return changed
    }

    fun light(now: Long): Light? {
        val value = signal ?: return null
        val age = now - signalAt
        if (age !in 0 until LIGHT_TTL_MS) return null
        val seconds = value.seconds?.minus((age / 1000).toInt())?.takeIf { it > 0 }
        return Light("unknown", value.color, seconds, age)
    }
    fun signalInfo(now: Long): SignalInfo? = signal?.info?.takeIf { light(now) != null }
    fun lanes(now: Long): LaneGuidance? {
        val age = now - laneAt
        return lane?.takeIf { age in 0 until LANE_TTL_MS }?.copy(ageMs = age)
    }

    private fun objectData(raw: String?): JSONObject? = try {
        raw?.takeIf { it.length <= 65536 }?.let { JSONObject(it) }
    } catch (_: Exception) { null }

    private fun rejectSignal(reason: String): Signal? { signalReason = reason; return null }

    private fun parseSignal(raw: String?): Signal? {
        val data = objectData(raw) ?: return rejectSignal("PAYLOAD_INVALID")
        val groups = data.optJSONArray("commonInfos") ?: return rejectSignal("COMMON_INFOS_NOT_ARRAY")
        // Match the current AMap display consumer's primary commonInfo slot. Other groups can
        // describe other junctions. Keep source order and require an unambiguous primary status.
        // mainAction remains raw: this neutral lamp does not claim a maneuver association.
        if (groups.length() == 0) return rejectSignal("GROUPS_EMPTY")
        val group = groups.optJSONObject(0) ?: return rejectSignal("GROUP_NOT_OBJECT")
        val statuses = group.optJSONArray("statusInfos") ?: return rejectSignal("STATUS_INFOS_NOT_ARRAY")
        if (statuses.length() != 1) return rejectSignal("STATUS_COUNT_NOT_ONE")
        val status = statuses.optJSONObject(0) ?: return rejectSignal("STATUS_NOT_OBJECT")
        val show = integer(status, "showType", 2)?.takeIf { it in 1..2 } ?: return rejectSignal("SHOW_TYPE_INVALID")
        val code = integer(status, "status", 9) ?: return rejectSignal("STATUS_INVALID")
        val color = when (code) { 2, 3 -> "red"; 4, 5 -> "green"; 8 -> "yellow"; else -> return rejectSignal("STATUS_UNSUPPORTED") }
        val distance = (group.opt("remainDis") as? Number)?.toDouble()
        val seconds = integer(status, "remainTime", 3600)?.takeIf {
            show == 2 && it > 0 && distance != null && distance.isFinite() && distance >= 0 && distance < 100000
        }
        signalReason = when {
            seconds != null -> "ACCEPTED_COUNTDOWN"
            show == 1 -> "ACCEPTED_COLOR_ONLY_SHOW_TYPE1"
            integer(status, "remainTime", 3600)?.takeIf { it > 0 } == null -> "ACCEPTED_COLOR_ONLY_TIME_INVALID"
            else -> "ACCEPTED_COLOR_ONLY_DISTANCE_INVALID"
        }
        val ownership = JSONObject(group.toString()).apply { remove("statusInfos") }
        return Signal(SignalInfo(show, code, integer(status, "mainAction", Int.MAX_VALUE)), color, seconds,
            canonical(ownership))
    }

    private fun parseLane(raw: String?): LaneGuidance? {
        val data = objectData(raw) ?: return null
        val count = integer(data, "laneCount", 8)?.takeIf { it > 0 } ?: return null
        fun codes(key: String): List<Int>? {
            val values = data.optJSONArray(key) ?: return null
            if (values.length() != count) return null
            return (0 until count).map { index ->
                integer(values.opt(index), 255) ?: return null
            }
        }
        val back = codes("backLane") ?: return null
        val front = codes("frontLane")
        val optimal = codes("optimalLane")
        if ((data.has("frontLane") && !data.isNull("frontLane") && front == null) ||
            (data.has("optimalLane") && !data.isNull("optimalLane") && optimal == null)) return null
        return LaneGuidance(back, front, optimal, 0)
    }

    private fun nextLane(raw: String): String? = try {
        val info = JSONObject(raw).optJSONObject("reportNaviData")?.opt("navi_structured_info")
        val entries = when (info) {
            is String -> JSONArray(info)
            is JSONArray -> info
            else -> null
        }
        if (entries == null) null else if (entries.length() > 128) "{}" else {
            val matches = (0 until entries.length()).mapNotNull { entries.optJSONObject(it) }
                .filter { it.opt("actionKey") == "next_lane" }
            if (matches.isEmpty()) null else if (matches.size > 1) "{}" else when (val value = matches.single().opt("actionValue")) {
                is String -> value
                is JSONObject -> value.toString()
                else -> "{}"
            }
        }
    } catch (_: Exception) { "{}" }

    private fun integer(data: JSONObject, key: String, max: Int) = integer(data.opt(key), max)
    private fun integer(value: Any?, max: Int): Int? {
        val n = (value as? Number)?.toDouble() ?: return null
        return n.takeIf { it.isFinite() && it >= 0 && it <= max && it % 1.0 == 0.0 }?.toInt()
    }
    private fun canonical(value: Any?): String = when (value) {
        is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",", "{", "}") {
            JSONObject.quote(it) + ":" + canonical(value.opt(it))
        }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.opt(it)) }
        null, JSONObject.NULL -> "null"
        is String -> JSONObject.quote(value)
        else -> value.toString()
    }
}
