package dev.motonav.bridge.aiotpoc

import com.github.luben.zstd.ZstdInputStream
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64

data class RoutePoint(val longitude: Double, val latitude: Double)
data class RouteLink(val points: List<RoutePoint>)
data class RouteSegment(val links: List<RouteLink>)

internal data class RouteGeometryDecoders(
    val route: (String) -> RouteGeometry? = { RouteGeometry.parse(it) },
    val roadlinks: (String) -> RouteRoadlinks? = { RouteRoadlinks.parse(it) }
)

class RouteGeometry(val pathId: String, val version: String, val segments: List<RouteSegment>) {
    override fun toString() = "RouteGeometry(pathId=$pathId, version=$version, segments=${segments.size})"

    companion object {
        fun parse(raw: String): RouteGeometry? {
            return try {
            if (raw.toByteArray(Charsets.UTF_8).size > DirectAidlProtocol.MAX_BYTES) return null
            val root = JSONObject(raw)
            val id = decimalId(root.opt("highlightRoute")) ?: return null
            val route = root.optJSONObject("info")?.optJSONObject(id) ?: return null
            val segments = route.optJSONArray("segmentInfo") ?: return null
            if (segments.length() !in 1..4096) return null
            var totalLinks = 0
            var totalPoints = 0
            val result = (0 until segments.length()).map { segmentIndex ->
                val links = segments.getJSONObject(segmentIndex).getJSONArray("linkInfo")
                if (links.length() == 0 || (totalLinks + links.length()) > 20000) return null
                totalLinks += links.length()
                RouteSegment((0 until links.length()).map { linkIndex ->
                    val link = links.getJSONObject(linkIndex)
                    val longitude = link.getJSONArray("lon")
                    val latitude = link.getJSONArray("lat")
                    if (longitude.length() < 2 || longitude.length() != latitude.length() ||
                        totalPoints + longitude.length() > 100000) return null
                    totalPoints += longitude.length()
                    RouteLink((0 until longitude.length()).map { index ->
                        val lon = (longitude.opt(index) as? Number)?.toDouble() ?: return null
                        val lat = (latitude.opt(index) as? Number)?.toDouble() ?: return null
                        if (!lon.isFinite() || !lat.isFinite() || lon !in -180.0..180.0 || lat !in -90.0..90.0) return null
                        RoutePoint(lon, lat)
                    })
                })
            }
            val hash = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            RouteGeometry(id, hash, result)
            } catch (_: Exception) { null }
        }
    }
}

class RouteRoadlinks(val pathId: String, val rawEncoded: String, val decodedIds: List<Long>) {
    override fun toString() = "RouteRoadlinks(pathId=$pathId, count=${decodedIds.size})"

    companion object {
        fun parse(raw: String): RouteRoadlinks? {
            return try {
            if (raw.toByteArray(Charsets.UTF_8).size > DirectAidlProtocol.MAX_BYTES) return null
            val data = JSONObject(raw).optJSONObject("reportNaviData") ?: return null
            val entries = when (val value = data.opt("navi_structured_info")) {
                is JSONArray -> value
                is String -> JSONArray(value)
                else -> return null
            }
            if (entries.length() > 128) return null
            val values = (0 until entries.length()).mapNotNull { entries.optJSONObject(it) }
            val idEntries = values.filter { it.optString("actionKey") == "path_id" }
            val roadEntries = values.filter { it.optString("actionKey") == "roadlinks" }
            if (idEntries.size != 1 || roadEntries.size != 1) return null
            val id = decimalId(idEntries.single().opt("actionValue")) ?: return null
            val encoded = roadEntries.single().opt("actionValue") as? String ?: return null
            if (encoded.isEmpty() || encoded.length > DirectAidlProtocol.MAX_BYTES) return null
            val bytes = Base64.getDecoder().decode(encoded)
            val output = ByteArrayOutputStream()
            ZstdInputStream(ByteArrayInputStream(bytes)).use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > DirectAidlProtocol.MAX_BYTES) return null
                    output.write(buffer, 0, count)
                }
            }
            val text = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(output.toByteArray())).toString()
            val parts = text.split(';').filter { it.isNotEmpty() }
            if (parts.isEmpty() || parts.size > 20000) return null
            var previous = 0L
            val result = parts.map { part ->
                previous = Math.addExact(previous, part.toLong())
                previous
            }
            RouteRoadlinks(id, encoded, result)
            } catch (_: Exception) { null } catch (_: LinkageError) { null }
        }
    }
}

internal fun decimalId(value: Any?): String? = value?.toString()
    ?.takeIf { it.length in 1..20 && it.all(Char::isDigit) }?.trimStart('0')?.ifEmpty { "0" }

data class RouteProgress(val pathId: String, val segmentIndex: Int?, val linkId: Long?)

// A conservative prefilter only: actual decoding still checks the exact actionKey.
// Escaped Unicode may spell the key without the literal substring; clear on
// any Unicode escape rather than keeping potentially stale roadlinks.
internal fun mayUpdateRoadlinks(event: DirectEvent) =
    event.type == 21 && event.stateJson?.let { it.contains("roadlinks") || it.contains("\\u") } == true

/** Match AmapLinkState: a valid current Type4 wins over a stale Type200. */
internal fun routeBatchHasActiveType4(events: List<DirectEvent>): Boolean {
    if (events.none { it.type == 200 }) return false
    val raw = events.lastOrNull { it.type == 4 && it.type4Json != null }?.type4Json ?: return false
    val parser = AiotDiagnosticCore()
    parser.accept(4, raw, 0)
    if (parser.state.error != null || parser.state.fields.values.none { it.status == FieldStatus.PRESENT }) return false
    fun number(name: String, max: Int = 100_000_000): Int? =
        parser.state.fields[name]?.takeIf { it.status == FieldStatus.PRESENT }?.value
            ?.let { dev.motonav.bridge.AmapFields.nonnegative(it, max) }
    val arrived = dev.motonav.bridge.AmapManeuvers.lookup(number("maneuver", Int.MAX_VALUE)).turn == "arrive" &&
        number("remainingDistance") == 0 && number("remainingTime", 604800) == 0
    return !arrived
}

/** Lives with one AIDL source. No ID-to-link-index mapping is inferred. */
class RouteGeometryCache {
    var route: RouteGeometry? = null; private set
    var roadlinks: RouteRoadlinks? = null; private set
    var progress: RouteProgress? = null; private set
    var progressVersion = 0L; private set
    val routeMatchesProgress get() = route != null && progress?.pathId == route?.pathId
    private var awaitingStart = false
    private var pendingRoute: RouteGeometry? = null
    private var pendingRoadlinks: RouteRoadlinks? = null

    fun receive(events: List<DirectEvent>) {
        val lastEnd = events.indexOfLast { it.type == 100 }
        val lastStart = events.indexOfLast { it.type == 7 }
        if (lastEnd >= 0) { clear(); awaitingStart = true; return }
        if (lastStart >= 0) clear()
        if (awaitingStart) return
        val activeEvents = if (lastStart >= 0) events.drop(lastStart + 1) else events
        // A path ID can be reused by a route update or highlight change. Do
        // not pair the replacement with progress from before that boundary.
        val routeBoundary = activeEvents.indexOfLast { it.type == 20 || (it.type == 2 && it.route == null) }
        if (routeBoundary >= 0) {
            route = null
            roadlinks = null
            progress = null
            pendingRoute = null
            pendingRoadlinks = null
            progressVersion++
        }
        if (activeEvents.any(::mayUpdateRoadlinks)) {
            roadlinks = null
            pendingRoadlinks = null
        }
        val progressEvents = if (routeBoundary >= 0) activeEvents.drop(routeBoundary + 1) else activeEvents
        val snapshot = progressEvents.lastOrNull { it.type == 4 }?.type4Json
        val lifecycle = activeEvents.lastOrNull { it.type == 200 }?.stateJson
        if (!routeBatchHasActiveType4(activeEvents) && lifecycle != null) {
            val ended = runCatching { JSONObject(lifecycle).let { it.optBoolean("isArrived") || it.opt("naviState") == 0 } }.getOrDefault(false)
            if (ended) { clear(); awaitingStart = true; return }
        }
        if (snapshot != null) {
            val update = runCatching {
                val data = JSONObject(snapshot)
                val id = decimalId(data.opt("pathID")) ?: return@runCatching null
                val segment = (data.opt("curSegIdx") as? Number)?.toDouble()?.takeIf {
                    it.isFinite() && it >= 0 && it <= Int.MAX_VALUE && it % 1.0 == 0.0
                }?.toInt()
                val link = data.opt("curLinkID")?.toString()?.toLongOrNull()
                RouteProgress(id, segment, link)
            }.getOrNull()
            if (update != null) {
                if (route?.pathId != null && route?.pathId != update.pathId) {
                    route = null
                    roadlinks = null
                    if (pendingRoadlinks?.pathId != update.pathId) pendingRoadlinks = null
                }
                if (progress != update) { progress = update; progressVersion++ }
                pendingRoute?.takeIf { it.pathId == update.pathId }?.let {
                    route = it
                    pendingRoute = null
                    roadlinks = pendingRoadlinks?.takeIf { links -> links.pathId == update.pathId }
                    pendingRoadlinks = null
                }
            } else if (progress != null) {
                progress = null
                progressVersion++
            }
        }
        activeEvents.lastOrNull { it.type == 20 }?.stateJson?.let { raw ->
            val selected = runCatching { decimalId(JSONObject(raw).opt("routeId")) }.getOrNull()
            if (selected != null && progress?.pathId != null && selected != progress?.pathId) {
                route = null
                roadlinks = null
                progress = null
                if (pendingRoadlinks?.pathId != selected) pendingRoadlinks = null
                if (pendingRoute?.pathId != selected) pendingRoute = null
                progressVersion++
            }
        }
        activeEvents.mapNotNull { it.route }.lastOrNull()?.let { next ->
            if (progress == null || progress?.pathId == next.pathId) {
                if (route?.version != next.version) {
                    val firstRoute = route == null
                    route = next
                    roadlinks = if (firstRoute) pendingRoadlinks?.takeIf { it.pathId == next.pathId } else null
                    pendingRoadlinks = null
                }
                pendingRoute = null
            } else pendingRoute = next
        }
        activeEvents.mapNotNull { it.roadlinks }.lastOrNull()?.let { next ->
            if (route?.pathId == next.pathId && (progress == null || progress?.pathId == next.pathId)) {
                roadlinks = next
            } else {
                pendingRoadlinks = next
            }
        }
    }

    /** Index in the decoded ID sequence only. Mapping to a geometry link is unverified. */
    fun roadlinkIndexForCurrentId(): Int? {
        if (!routeMatchesProgress) return null
        val linkId = progress?.linkId ?: return null
        val ids = roadlinks?.decodedIds ?: return null
        val index = ids.indexOf(linkId)
        return index.takeIf { it >= 0 && ids.lastIndexOf(linkId) == it }
    }

    fun clear() { route = null; roadlinks = null; progress = null; pendingRoute = null; pendingRoadlinks = null; awaitingStart = false; progressVersion++ }
}
