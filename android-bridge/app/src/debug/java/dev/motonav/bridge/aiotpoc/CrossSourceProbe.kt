package dev.motonav.bridge.aiotpoc

import android.util.Log
import dev.motonav.bridge.BackgroundWriter
import dev.motonav.bridge.BuildConfig
import dev.motonav.bridge.SourceToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** Opt-in Debug evidence for finding a source of junction images or geometry. */
internal class CrossSourceProbe(
    private val directory: File,
    private val session: SourceToken,
    private val owner: SourceToken?,
    private val screenState: () -> JSONObject = { JSONObject() },
    private val enqueue: (() -> Unit) -> Boolean = { writer.submit(write = it) }
) {
    companion object {
        const val PREFS = "aiot-cross-probe"
        const val ENABLED = "enabled"
        private const val MAX_RECORDS = 60
        private const val MAX_TOTAL_BYTES = 20 * 1024 * 1024
        private const val MAX_STATE_BYTES = 10 * 1024 * 1024
        private const val MAX_CATEGORY_BYTES = 2 * 1024 * 1024
        private val writer by lazy { BackgroundWriter(4, "aiot-cross-evidence") }
    }

    private var records = 0
    private var nextSequence = 0
    private var totalBytes = 0
    private var callbackSeq = 0L
    private var latestNavigation: JSONObject? = null
    private val categoryCounts = mutableMapOf<String, Int>()
    private val categoryBytes = mutableMapOf<String, Int>()
    private val stateCounts = mutableMapOf<String, Int>()
    private val stateBytes = mutableMapOf<String, Int>()
    private val budgetLock = Any()
    private val lastValues = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun events(events: List<DirectEvent>, now: Long, observation: String = "CALLBACK_ACCEPTED") {
        val batch = ++callbackSeq
        for ((index, event) in events.withIndex()) {
            if (observation == "CALLBACK_ACCEPTED") {
                if (event.type == 7 || event.type == 100) latestNavigation = null
                if (event.type == 200 && event.stateJson?.let {
                        runCatching { JSONObject(it).optInt("naviState", -1) == 0 }.getOrDefault(false)
                    } == true) latestNavigation = null
            }
            if (event.type == 4) {
                if (observation == "CALLBACK_ACCEPTED") latestNavigation = navigationContext(event.type4Json, batch, now)
                continue
            }
            val data = event.stateJson ?: continue
            if (event.type == 16 || event.type == 200) continue
            val roadlinks = if (event.type == 21) roadlinks(data) else null
            val candidate = listOf("crossimage", "cross_image", "crossimg", "bitmap", "picbuf",
                "iVBORw0KGgo", "/9j/", "UklGR").any { data.contains(it, ignoreCase = true) }
            if (event.type !in setOf(2, 5) && roadlinks == null && !candidate) continue
            val key = when {
                event.type == 21 && roadlinks != null -> "event-21"
                event.type == 2 || event.type == 5 -> "event-${event.type}"
                else -> "event-image-candidate"
            }
            val identity = if (candidate) "${event.type}:$data" else roadlinks ?: data
            val display = captureScreen()
            val dedupKey = "$key-${powerBucket(display)}-$observation"
            if (lastValues[dedupKey] == identity) continue
            val bytes = data.toByteArray(Charsets.UTF_8)
            lastValues[dedupKey] = identity
            if (save(key, bytes, now, JSONObject().put("callbackSeq", batch)
                    .put("eventIndex", index).put("type", event.type).put("observation", observation), display,
                    onWriteFailure = { lastValues.remove(dedupKey, identity) })) continue
            lastValues.remove(dedupKey, identity)
        }
    }

    private fun navigationContext(raw: String?, batch: Long, now: Long): JSONObject? = try {
        val data = JSONObject(raw ?: return null)
        val result = JSONObject().put("callbackSeq", batch).put("elapsedRealtimeMs", now)
        for (key in listOf("pathID", "curSegIdx", "curLinkID", "curManeuverID", "segmentRemainDist",
                "maneuverIdForCrossImage", "sceneCode", "cardModelID")) {
            if (data.has(key)) result.put(key, data.opt(key))
        }
        result
    } catch (_: Exception) { null }

    private fun roadlinks(raw: String): String? = try {
        val data = JSONObject(raw).optJSONObject("reportNaviData") ?: JSONObject(raw)
        val direct = data.optString("roadlinks").takeIf { it.isNotBlank() && it != "null" }
        val entries = when (val value = data.opt("navi_structured_info")) {
            is JSONArray -> value
            is String -> JSONArray(value)
            else -> null
        }
        direct ?: entries?.let { array ->
            (0 until array.length()).asSequence().mapNotNull { array.optJSONObject(it) }
                .firstOrNull { it.optString("actionKey") == "roadlinks" }
                ?.optString("actionValue")?.takeIf { it.isNotBlank() && it != "null" }
        }
    } catch (_: Exception) { null }

    fun fd(metadata: String?, bytes: ByteArray, now: Long, complete: Boolean = true) {
        save("fd", bytes, now, JSONObject().put("metadata", metadata?.take(8192) ?: JSONObject.NULL)
            .put("metadataChars", metadata?.length ?: 0).put("metadataTruncated", (metadata?.length ?: 0) > 8192)
            .put("complete", complete))
    }

    private fun captureScreen() = runCatching { screenState() }.getOrElse { JSONObject().put("unavailable", true) }

    private fun powerBucket(display: JSONObject) =
        if (display.opt("interactive") == false && display.optInt("displayState", -1) == 1) "off" else "other"

    private fun save(kind: String, bytes: ByteArray, now: Long, extra: JSONObject,
                     display: JSONObject = captureScreen(), onWriteFailure: () -> Unit = {}): Boolean {
        val powerState = powerBucket(display)
        val category = "$kind-$powerState"
        val number = synchronized(budgetLock) {
            if (bytes.size > DirectAidlProtocol.MAX_BYTES || records >= MAX_RECORDS ||
                categoryCounts.getOrDefault(category, 0) >= 6 || stateCounts.getOrDefault(powerState, 0) >= 30 ||
                categoryBytes.getOrDefault(category, 0) + bytes.size > MAX_CATEGORY_BYTES ||
                stateBytes.getOrDefault(powerState, 0) + bytes.size > MAX_STATE_BYTES ||
                totalBytes + bytes.size > MAX_TOTAL_BYTES) {
                Log.i("MotoNavCrossProbe", "SAMPLE_LIMIT kind=$kind bytes=${bytes.size}")
                return false
            }
            records++
            categoryCounts[category] = categoryCounts.getOrDefault(category, 0) + 1
            categoryBytes[category] = categoryBytes.getOrDefault(category, 0) + bytes.size
            stateCounts[powerState] = stateCounts.getOrDefault(powerState, 0) + 1
            stateBytes[powerState] = stateBytes.getOrDefault(powerState, 0) + bytes.size
            totalBytes += bytes.size
            ++nextSequence
        }
        fun releaseBudget() = synchronized(budgetLock) {
            records--
            categoryCounts[category] = categoryCounts.getValue(category) - 1
            categoryBytes[category] = categoryBytes.getValue(category) - bytes.size
            stateCounts[powerState] = stateCounts.getValue(powerState) - 1
            stateBytes[powerState] = stateBytes.getValue(powerState) - bytes.size
            totalBytes -= bytes.size
        }
        val navigation = latestNavigation?.let { JSONObject(it.toString()) }
        val wallTime = System.currentTimeMillis()
        val screenObservedAt = android.os.SystemClock.elapsedRealtime()
        val accepted = enqueue {
            try {
                check(directory.isDirectory || directory.mkdirs())
                val name = "%03d-%s".format(number, kind)
                File(directory, "$name.bin").writeBytes(bytes)
                val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it.toInt() and 0xff) }
                val row = JSONObject().put("buildId", BuildConfig.EV1_BUILD_ID)
                    .put("clientSession", session.instanceId).put("clientGeneration", session.generation)
                    .put("ownerSession", owner?.instanceId ?: JSONObject.NULL)
                    .put("ownerGeneration", owner?.generation ?: JSONObject.NULL)
                    .put("ownerSource", owner?.source ?: JSONObject.NULL)
                    .put("elapsedRealtimeMs", now).put("wallTimeMs", wallTime)
                    .put("screenObservedAtElapsedMs", screenObservedAt)
                    .put("screen", display).put("latestNavigation", navigation ?: JSONObject.NULL)
                    .put("kind", kind).put("bytes", bytes.size)
                    .put("sha256", hash).put("payload", "$name.bin").put("detail", extra)
                File(directory, "$name.json").writeText(row.toString())
                Log.i("MotoNavCrossProbe", "SAVED kind=$kind sample=$number bytes=${bytes.size}")
            } catch (failure: Exception) {
                releaseBudget()
                onWriteFailure()
                Log.w("MotoNavCrossProbe", "WRITE_FAILED kind=$kind sample=$number", failure)
            }
        }
        if (!accepted) {
            releaseBudget()
            Log.w("MotoNavCrossProbe", "QUEUE_FULL kind=$kind sample=$number")
        }
        return accepted
    }
}
