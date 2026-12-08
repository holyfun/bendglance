package dev.motonav.bridge.aiotpoc

import dev.motonav.bridge.BuildConfig
import dev.motonav.bridge.SourceFrame
import dev.motonav.bridge.SourceToken
import org.json.JSONArray
import org.json.JSONObject

/** Debug-only Type12 evidence. Counts every decoded event and emits at most 64 rows + one summary.
 * Separate budgets reserve traffic samples even if ordinary callback logging fills first.
 */
internal class TrafficEvidence(private val token: SourceToken, private val write: (String) -> Unit) {
    private var callbacks = 0L
    private var type12 = 0L
    private var type13 = 0L
    private var lastTrafficCallback = 0L
    private val types = linkedMapOf<Int, Long>()
    private var otherTypes = 0L
    private val emitted = IntArray(3)
    private val lastAt = LongArray(3) { Long.MIN_VALUE }
    private val lastKey = arrayOfNulls<String>(3)
    private var suppressed = 0L
    private var closed = false
    private var publicationSession: String? = null
    private var publicationSeq: Long? = null
    var sinkFailures = 0
        private set

    fun callback(events: List<DirectEvent>, now: Long, admission: String, parseReason: String) {
        if (closed) return
        callbacks++
        for (event in events) {
            if (event.type in types || types.size < 32) types[event.type] = (types[event.type] ?: 0) + 1
            else otherTypes++
        }
        type12 += events.count { it.type == 12 }
        type13 += events.count { it.type == 13 }
        val traffic = events.any { it.type == 12 || it.type == 13 }
        if (traffic) lastTrafficCallback = callbacks
        val category = if (traffic) 1 else 0
        if (!admit(category, now, if (traffic) "$admission/$parseReason" else "heartbeat")) return
        val row = base("CALLBACK", now).put("admission", admission).put("parseReason", parseReason)
            .put("parserAttempted", admission == "EVALUATED" && events.any { it.type == 12 } && events.none { it.type == 13 })
            .put("batchTypes", JSONArray(events.map { it.type }))
        if (traffic) events.lastOrNull { it.type == 12 }?.let { row.put("type12", detail(it.stateJson)) }
        safeWrite(row)
    }

    fun publication(frame: SourceFrame, now: Long, origin: String, parseReason: String, stateReason: String? = null) {
        if (closed) return
        publicationSession = frame.state.session
        publicationSeq = frame.state.sequence
        if (type12 == 0L && type13 == 0L) return
        val key = frame.state.context + "/" + parseReason + "/" + frame.state.lights.map { it.color }
        if (!admit(2, now, key)) return
        val row = base("PUBLICATION", now).put("origin", origin).put("parseReason", parseReason)
            .put("stateReason", stateReason ?: JSONObject.NULL).put("context", frame.state.context).put("lightCount", frame.state.lights.size)
            .put("lights", JSONArray().apply { frame.state.lights.forEach {
                put(JSONObject().put("color", it.color).put("seconds", it.seconds ?: JSONObject.NULL).put("ageMs", it.ageMs))
            } })
        safeWrite(row)
    }

    fun close(now: Long, reason: String) {
        if (closed) return
        closed = true
        safeWrite(base("SUMMARY", now).put("closeReason", reason))
    }

    private fun base(kind: String, now: Long): JSONObject {
        val counts = JSONObject().apply { types.forEach { (type, count) -> put(type.toString(), count) } }
        return JSONObject().put("kind", kind).put("buildId", BuildConfig.EV1_BUILD_ID)
            .put("owner", token.instanceId).put("source", token.source).put("generation", token.generation)
            .put("elapsedRealtimeMs", now).put("callbackSeq", callbacks)
            .put("lastTrafficCallbackSeq", lastTrafficCallback).put("decodedCallbacks", callbacks)
            .put("type12Count", type12).put("type13Count", type13).put("decodedTypes", counts)
            .put("otherTypeCount", otherTypes).put("suppressedRows", suppressed).put("sinkFailures", sinkFailures)
            .put("publicationSession", publicationSession ?: JSONObject.NULL)
            .put("publicationSeq", publicationSeq ?: JSONObject.NULL)
    }

    private fun admit(category: Int, now: Long, key: String): Boolean {
        val limit = if (category == 1) 40 else 12
        if (emitted[category] >= limit ||
            (lastKey[category] == key && now >= lastAt[category] && now - lastAt[category] < 5000)) {
            suppressed++
            return false
        }
        emitted[category]++
        lastAt[category] = now
        lastKey[category] = key
        return true
    }

    private fun safeWrite(row: JSONObject) {
        try {
            if (row.toString().toByteArray(Charsets.UTF_8).size > 3500) {
                row.optJSONObject("type12")?.let { detail ->
                    detail.remove("groups")
                    detail.put("detailsOmitted", "ROW_BYTE_LIMIT")
                }
            }
            val text = row.toString()
            if (text.toByteArray(Charsets.UTF_8).size <= 3500) write(text) else suppressed++
        } catch (_: Exception) { sinkFailures++ }
    }

    private fun detail(raw: String?): JSONObject {
        val out = JSONObject().put("payloadChars", raw?.length ?: 0)
        if (raw == null || raw.length > 65536) return out.put("payloadKind", "MISSING_OR_TOO_LARGE")
        val data = try { JSONObject(raw) } catch (_: Exception) { return out.put("payloadKind", "INVALID_JSON") }
        out.put("payloadKind", "OBJECT").put("commonInfos", field(data, "commonInfos"))
        val groups = data.optJSONArray("commonInfos") ?: return out
        out.put("groupCount", groups.length()).put("groupsTruncated", groups.length() > 4)
        val sampled = JSONArray()
        for (i in 0 until minOf(groups.length(), 4)) {
            val group = groups.optJSONObject(i)
            val g = JSONObject().put("index", i).put("object", group != null)
            if (group != null) {
                g.put("remainDis", field(group, "remainDis")).put("statusInfos", field(group, "statusInfos"))
                val statuses = group.optJSONArray("statusInfos")
                if (statuses != null) {
                    g.put("statusCount", statuses.length()).put("statusesTruncated", statuses.length() > 4)
                    val sampledStatuses = JSONArray()
                    for (j in 0 until minOf(statuses.length(), 4)) {
                        val status = statuses.optJSONObject(j)
                        val s = JSONObject().put("index", j).put("object", status != null)
                        if (status != null) for (key in listOf("showType", "status", "remainTime", "mainAction")) s.put(key, field(status, key))
                        sampledStatuses.put(s)
                    }
                    g.put("statuses", sampledStatuses)
                }
            }
            sampled.put(g)
        }
        return out.put("groups", sampled)
    }

    private fun field(data: JSONObject, key: String): JSONObject {
        val out = JSONObject()
        val value = data.opt(key)
        val kind = when {
            !data.has(key) -> "MISSING"
            data.isNull(key) -> "NULL"
            value is Number -> "NUMBER"
            value is String -> "STRING"
            value is Boolean -> "BOOLEAN"
            value is JSONArray -> "ARRAY"
            value is JSONObject -> "OBJECT"
            else -> "UNKNOWN"
        }
        out.put("kind", kind)
        when (value) {
            is Number -> {
                if (value.toDouble().isFinite()) out.put("value", value)
                else out.put("value", value.toString().take(64)).put("nonFinite", true)
            }
            is Boolean -> out.put("value", value)
            is String -> out.put("value", value.take(64)).put("chars", value.length)
            is JSONArray -> out.put("length", value.length())
            is JSONObject -> out.put("keys", value.length())
        }
        return out
    }
}
