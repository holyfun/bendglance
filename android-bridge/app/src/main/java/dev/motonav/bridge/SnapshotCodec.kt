package dev.motonav.bridge
import org.json.JSONArray
import org.json.JSONObject
object SnapshotCodec {
    fun encode(state: UnifiedState): String {
        require(state.sequence in 0..0xffff_ffffL && state.session.length in 1..64 && state.lights.size <= 6)
        val nav = state.navigation?.let { n ->
            // Keep the base turn readable by firmware that predates these structured NAV glyphs.
            val wireTurn = if (state.guidance == null) n.turn else when (n.turn) {
                "waypoint", "service_area", "toll_gate", "tunnel", "uturn_right", "route_exit" -> "unknown"
                "roundabout_enter", "roundabout_exit" -> "roundabout"
                "follow" -> "straight"
                else -> n.turn
            }
            JSONObject().put("turn", wireTurn)
                .put("next", n.nextDistance ?: JSONObject.NULL).put("road", n.road ?: JSONObject.NULL)
                .put("spd", n.speed ?: JSONObject.NULL).put("lim", n.speedLimit ?: JSONObject.NULL)
                .put("remain", n.remainDistance ?: JSONObject.NULL).put("time", n.remainTime ?: JSONObject.NULL)
                .apply { if (wireTurn != n.turn) put("iconHint", n.turn) }
        }
        val lamps = JSONArray().apply { state.lights.forEach { l -> put(JSONObject()
            .put("dir", l.direction).put("color", l.color).put("sec", l.seconds ?: JSONObject.NULL).put("ageMs", l.ageMs)) } }
        val root = JSONObject().put("v", 1).put("session", state.session).put("seq", state.sequence)
            .put("ctx", state.context).put("nav", nav ?: JSONObject.NULL)
            .put("lights", if (state.guidance == null) lamps else JSONArray())
            .put("theme", state.theme).put("alerts", JSONArray())
        state.guidance?.let { guide ->
            val signal = guide.signal?.let { JSONObject().put("showType", it.showType)
                .put("status", it.status).put("mainAction", it.mainAction ?: JSONObject.NULL) }
            val lane = guide.lanes?.let { lane ->
                require(lane.count in 1..8 && lane.back.all { it in 0..255 } && lane.ageMs >= 0)
                require(listOfNotNull(lane.front, lane.optimal).all { codes ->
                    codes.size == lane.count && codes.all { it in 0..255 }
                })
                JSONObject().put("count", lane.count).put("back", JSONArray(lane.back))
                    .put("front", lane.front?.let { JSONArray(it) } ?: JSONObject.NULL)
                    .put("optimal", lane.optimal?.let { JSONArray(it) } ?: JSONObject.NULL)
                    .put("ageMs", lane.ageMs)
            }
            root.put("guide", JSONObject().put("source", "amap_link")
                .put("lights", lamps).put("lanes", lane ?: JSONObject.NULL).put("signal", signal ?: JSONObject.NULL))
        }
        val result = root.toString()
        require(result.toByteArray(Charsets.UTF_8).size <= 4096)
        return result + "\n"
    }
    fun chunks(bytes: ByteArray, mtu: Int): List<ByteArray> {
        require(mtu >= 23)
        val capacity = (mtu - 3).coerceAtMost(512)
        return bytes.indices.step(capacity).map { offset -> bytes.copyOfRange(offset, minOf(offset + capacity, bytes.size)) }
    }
}
