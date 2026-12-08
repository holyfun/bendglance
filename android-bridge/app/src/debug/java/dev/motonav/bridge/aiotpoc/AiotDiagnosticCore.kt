package dev.motonav.bridge.aiotpoc

import org.json.JSONArray
import org.json.JSONObject

enum class FieldStatus { PRESENT, MISSING, NULL, INVALID, WITHDRAWN }
enum class Freshness { UNKNOWN, CACHED }
enum class PocError { PARSE, PAYLOAD_LIMIT, UNSUPPORTED_TRANSFER }
data class DiagnosticField(val status: FieldStatus, val value: Any? = null) {
    override fun toString() = status.name
}
data class DiagnosticState(
    val fields: Map<String, DiagnosticField> = emptyMap(),
    val optimalIndices: List<Int> = emptyList(),
    val unknownKeyCount: Int = 0,
    val unknownType: Int? = null,
    val lastContentChangeMs: Long? = null,
    val lastReceiveMs: Long? = null,
    val measurementTimeMs: Long? = null,
    val freshness: Freshness = Freshness.UNKNOWN,
    val error: PocError? = null
) {
    // Allowlisted labels and counts only. No arbitrary keys, roads, candidates or payloads.
    fun safeSummary(): String = "JSON_EXTERNAL state=${fields.mapValues { it.value.status }} " +
        "unknownKeys=$unknownKeyCount unknownType=$unknownType freshness=$freshness " +
        "measurementTime=UNKNOWN error=$error"
    override fun toString() = safeSummary()
}

/** SOURCE_CONFIRMED field subset for the external JSON namespace, never PB or internal events.
 * Input is a single decoded event's data object. SDK decoding/envelope handling is still blocked.
 * Units and candidate ownership remain raw until independently confirmed.
 */
class AiotDiagnosticCore {
    var state = DiagnosticState()
        private set

    fun accept(type: Int, json: String, receivedMs: Long, cached: Boolean = false) {
        state = state.copy(lastReceiveMs = receivedMs, error = null, unknownType = null)
        if (json.length > 65536 || json.count { it == '{' || it == '[' } > 256) {
            invalidate(PocError.PAYLOAD_LIMIT)
            return
        }
        val data = try { JSONObject(json) } catch (_: Exception) {
            invalidate(PocError.PARSE)
            return
        }
        if (data.optString("event") in setOf("begin_transfer", "chunk_data", "end_transfer")) {
            invalidate(PocError.UNSUPPORTED_TRANSFER)
            return
        }
        val before = state.fields
        val fields = before.toMutableMap()
        val known = mutableSetOf<String>()
        fun number(input: String, output: String, integer: Boolean = false, decimal: Boolean = false) {
            known += input
            fields[output] = field(data, input) { value ->
                val number = value as? Number ?: return@field null
                val asDouble = number.toDouble()
                if (decimal) return@field if (asDouble.isFinite() && asDouble >= 0) number else null
                if (!asDouble.isFinite() || asDouble < 0 || asDouble % 1.0 != 0.0 ||
                    asDouble > Long.MAX_VALUE.toDouble()) return@field null
                if (integer) {
                    if (asDouble > Int.MAX_VALUE) null else number.toInt()
                } else number.toLong()
            }
        }
        fun text(input: String, output: String) {
            known += input
            fields[output] = field(data, input) { it as? String }
        }
        fun raw(input: String, output: String, array: Boolean) {
            known += input
            fields[output] = field(data, input) {
                if ((array && it is JSONArray) || (!array && it is JSONObject)) it.toString() else null
            }
        }
        fun lanes() {
            known += setOf("laneCount", "backLane", "frontLane", "optimalLane")
            number("laneCount", "laneCount", true)
            for (key in listOf("backLane", "frontLane", "optimalLane")) {
                fields[key] = field(data, key) { value ->
                    val array = value as? JSONArray ?: return@field null
                    if (array.length() > 128) return@field null
                    val codes = (0 until array.length()).map { array.opt(it) }
                    if (codes.any { it !is Int || it < 0 }) null else codes.map { it as Int }
                }
            }
            val count = fields["laneCount"]?.value as? Int
            if (count != null) {
                for (key in listOf("backLane", "frontLane", "optimalLane")) {
                    val codes = fields[key]?.value as? List<*>
                    if (codes != null && codes.size != count) {
                        fields[key] = DiagnosticField(FieldStatus.INVALID, codes)
                    }
                }
            }
        }
        fun withdraw(keys: Collection<String>) {
            keys.forEach { fields[it] = DiagnosticField(FieldStatus.WITHDRAWN) }
        }
        when (type) {
            4 -> {
                number("curManeuverID", "maneuver", true)
                number("segmentRemainDist", "distance")
                text("curRouteName", "currentRoad")
                text("nextRouteName", "nextRoad")
                text("nextRouteNameForCrossImage", "headerRoad")
                number("routeRemainDist", "remainingDistance")
                number("routeRemainTime", "remainingTime")
            }
            5 -> number("maneuverID", "maneuver", true)
            7 -> raw("data", "navigationContext", false)
            12 -> raw("commonInfos", "trafficCandidates", true)
            13 -> withdraw(listOf("trafficCandidates"))
            14 -> lanes()
            15 -> withdraw(listOf("laneCount", "backLane", "frontLane", "optimalLane"))
            16 -> number("speed", "rawSpeed", decimal = true)
            // The real type21 envelope and SDK decoder remain blocked. Count unknown keys
            // without treating an arbitrary flat object as a live navigation snapshot.
            21 -> Unit
            100, 200 -> withdraw(fields.keys.toList())
            else -> {
                state = state.copy(unknownType = type)
                return
            }
        }
        if (type == 7) fields["navigationStatus"] = DiagnosticField(FieldStatus.PRESENT, "STARTED")
        if (type == 100) fields["navigationStatus"] = DiagnosticField(FieldStatus.PRESENT, "STOPPED")
        if (type == 200) fields["navigationStatus"] = DiagnosticField(FieldStatus.PRESENT, "ARRIVED")
        val optimal = fields["optimalLane"]
            ?.takeIf { it.status == FieldStatus.PRESENT }
            ?.value as? List<*>
        state = state.copy(
            fields = fields.toMap(),
            optimalIndices = optimal?.indices?.filter { optimal[it] != 255 } ?: emptyList(),
            unknownKeyCount = data.keys().asSequence().count { it !in known },
            lastContentChangeMs = if (fields == before) state.lastContentChangeMs else receivedMs,
            freshness = if (cached) Freshness.CACHED else Freshness.UNKNOWN,
            measurementTimeMs = null
        )
    }

    fun withdrawAll() {
        state = DiagnosticState(fields = state.fields.mapValues { DiagnosticField(FieldStatus.WITHDRAWN) })
    }

    private fun invalidate(error: PocError) {
        state = state.copy(fields = state.fields.mapValues { DiagnosticField(FieldStatus.INVALID) },
            optimalIndices = emptyList(), measurementTimeMs = null, freshness = Freshness.UNKNOWN, error = error)
    }

    private fun field(data: JSONObject, key: String, decode: (Any) -> Any?): DiagnosticField {
        if (!data.has(key)) return DiagnosticField(FieldStatus.MISSING)
        if (data.isNull(key)) return DiagnosticField(FieldStatus.NULL)
        val raw = data.get(key)
        val value = decode(raw) ?: return DiagnosticField(FieldStatus.INVALID, raw)
        return DiagnosticField(FieldStatus.PRESENT, value)
    }
}
