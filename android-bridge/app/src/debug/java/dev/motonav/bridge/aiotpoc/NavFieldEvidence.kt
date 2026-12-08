package dev.motonav.bridge.aiotpoc

import dev.motonav.bridge.BuildConfig
import dev.motonav.bridge.SourceToken
import org.json.JSONArray
import org.json.JSONObject

/** Small, local navigation-field sample. Never publishes query/cache contents as navigation. */
internal class NavFieldEvidence(private val token: SourceToken, private val write: (String) -> Unit) {
    private val samples = mutableMapOf<Int, Int>()
    private var callbackSeq = 0L
    private var queryRecorded = false
    private var decodeFailures = 0
    private val fields = listOf("curRouteName", "nextRouteName", "curManeuverID", "maneuverID",
        "segmentRemainDist", "routeRemainDist", "routeRemainTime", "laneCount", "backLane",
        "frontLane", "optimalLane", "nextRoadName", "nextAction", "currentRoadName",
        "maneuverIdForCrossImage", "sceneCode", "drivenTBTDist", "nextRouteNameForCrossImage", "requestId")
    private val structuredKeys = setOf("next_lane", "next_action", "next_road_name", "next_road",
        "current_road_name", "remain_dist", "remain_eta", "path_id", "navi_id")

    fun callback(events: List<DirectEvent>, now: Long) {
        callbackSeq++
        for (event in events) {
            if (event.type !in setOf(4, 5, 14, 21, 23) || samples.getOrDefault(event.type, 0) >= 2) continue
            samples[event.type] = samples.getOrDefault(event.type, 0) + 1
            val raw = event.type4Json ?: event.stateJson
            emit(base("CALLBACK", now).put("callbackSeq", callbackSeq).put("type", event.type)
                .put("fields", navigationFields(objectData(raw))))
        }
    }

    fun queryResult(raw: String?, requestId: Int, now: Long) {
        if (queryRecorded) return
        queryRecorded = true
        val data = objectData(raw)
        val row = base("QUERY_RESULT", now).put("command", 5).put("requestId", requestId)
        if (data == null) row.put("shape", "INVALID_JSON")
        else {
            row.put("status", data.optString("status").take(32)).put("keys", keys(data))
            (data.opt("errorCode") as? Number)?.let { row.put("errorCode", it) }
            row.put("fields", navigationFields(data))
            val resultData = data.optJSONObject("data") ?: objectData(data.opt("data") as? String)
            row.put("data", navigationFields(resultData))
        }
        emit(row)
    }

    fun decodeFailure(raw: String?, stage: AidlStage?, now: Long) {
        if (decodeFailures >= 2) return
        decodeFailures++
        val data = objectData(raw)
        val row = base("DECODE_FAILED", now).put("stage", stage?.name ?: "UNKNOWN")
            .put("chars", raw?.length ?: 0)
        if (data != null) {
            row.put("keys", keys(data)).put("encrypted", data.opt("encrypted") == true)
                .put("fields", navigationFields(data))
            val resultData = data.optJSONObject("data") ?: objectData(data.opt("data") as? String)
            row.put("data", navigationFields(resultData))
        }
        emit(row)
    }

    private fun base(kind: String, now: Long) = JSONObject().put("kind", kind)
        .put("buildId", BuildConfig.EV1_BUILD_ID).put("session", token.instanceId)
        .put("generation", token.generation).put("elapsedRealtimeMs", now)

    private fun navigationFields(data: JSONObject?): JSONObject {
        val out = JSONObject()
        if (data == null) return out.put("shape", "MISSING_OR_INVALID")
        out.put("keys", keys(data))
        for (key in fields) if (data.has(key)) out.put(key, boundedValue(data.opt(key)))
        val report = data.optJSONObject("reportNaviData") ?: data
        val entries = when (val value = report.opt("navi_structured_info")) {
            is JSONArray -> value
            is String -> try { boundedJsonText(value)?.let { JSONArray(it) } } catch (_: Exception) { null }
            else -> null
        }
        if (entries != null) {
            val selected = JSONArray()
            val actionKeys = JSONArray()
            for (index in 0 until minOf(entries.length(), 32)) {
                val entry = entries.optJSONObject(index) ?: continue
                val key = entry.optString("actionKey")
                actionKeys.put(key.take(48))
                if (key !in structuredKeys) continue
                val value = entry.opt("actionValue")
                val detail = if (key == "next_lane") {
                    val lane = value as? JSONObject ?: objectData(value as? String)
                    JSONObject().apply {
                        if (lane != null) for (field in listOf("laneCount", "backLane", "frontLane", "optimalLane")) {
                            if (lane.has(field)) put(field, boundedValue(lane.opt(field)))
                        }
                    }
                } else boundedValue(value)
                selected.put(JSONObject().put("key", key).put("value", detail))
            }
            out.put("structuredKeys", actionKeys).put("structured", selected)
        }
        return out
    }

    private fun keys(data: JSONObject) = JSONArray(data.keys().asSequence().take(24).map { it.take(48) }.toList())

    private fun boundedValue(value: Any?): Any = when (value) {
        is String -> value.take(80)
        is Number -> if (value.toDouble().isFinite()) value else JSONObject.NULL
        is Boolean -> value
        is JSONArray -> JSONArray((0 until minOf(value.length(), 8)).map { index ->
            val number = value.opt(index) as? Number
            number?.takeIf { it.toDouble().isFinite() } ?: JSONObject.NULL
        })
        else -> JSONObject.NULL
    }

    private fun objectData(raw: String?): JSONObject? = try {
        boundedJsonText(raw)?.let { JSONObject(it) }
    } catch (_: Exception) { null }

    // Diagnostic records need only shallow navigation objects. Also guard embedded JSON strings.
    private fun boundedJsonText(raw: String?): String? = raw?.takeIf {
        it.length <= 65536 && it.count { character -> character == '{' || character == '[' } <= 128
    }

    private fun emit(row: JSONObject) {
        try {
            val text = row.toString()
            if (text.toByteArray(Charsets.UTF_8).size <= 4096) write(text)
            else write(base("DETAIL_OMITTED", row.getLong("elapsedRealtimeMs"))
                .put("reason", "ROW_BYTE_LIMIT").put("originalKind", row.optString("kind")).toString())
        } catch (_: Exception) { }
    }
}
