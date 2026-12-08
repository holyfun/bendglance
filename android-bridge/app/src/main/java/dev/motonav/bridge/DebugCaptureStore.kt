package dev.motonav.bridge

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.util.UUID
import java.io.BufferedWriter
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** App-private JSONL sessions. Only stopped sessions are exportable. Counters survive service/process restarts. */
class CaptureStore(private val root: File) {
    private var active: File? = null
    val activeId: String? get() = active?.name
    private var blackbox = false
    private val syncEvents = mutableMapOf<String, CaptureEvent>()
    private val streams = mutableMapOf<String, BufferedWriter>()
    private var flushedAt = System.nanoTime()
    private var evt = 0L
    private var mark = 0L
    private var captureOrder = 0L
    init {
        check(root.isDirectory || root.mkdirs()) { "Cannot create capture directory" }
        val counters = File(root, "counters.json")
        if (counters.exists()) {
            val json = readJson(counters) ?: JSONObject()
            evt = json.optLong("evt", 0); mark = json.optLong("mark", 0)
            captureOrder = json.optLong("captureOrder", 0)
            check(evt >= 0 && mark >= 0) { "Invalid capture counters" }
        }
        // Recover missing/stale counters from existing sessions; never silently reuse an exported ID.
        root.listFiles()?.filter { it.isDirectory }?.forEach { dir ->
            File(dir, "session.json").takeIf { it.exists() }?.let {
                captureOrder = maxOf(captureOrder, readJson(it)?.optLong("captureOrder", 0) ?: 0)
            }
            File(dir, "events.jsonl").takeIf { it.exists() }?.useLines(Charsets.UTF_8) { lines ->
                lines.forEach { line ->
                    runCatching {
                        val id = JSONObject(line).optString("eventId")
                        val prefix = id.substringBefore('_')
                        if (prefix == "EVT" || prefix == "MARK") {
                            val n = id.substringAfter('_').toLong()
                            if (prefix == "EVT") evt = maxOf(evt, n) else mark = maxOf(mark, n)
                        }
                    } // A process kill may leave a partial final JSONL line. Recovery reports it.

                }
            }
        }
    }
    fun startBlackbox(time: CaptureTime): String = begin(time, true)
    fun start(time: CaptureTime): String = begin(time, false)
    private fun begin(time: CaptureTime, useBlackbox: Boolean): String {
        check(active == null) { "Capture already active" }
        val base = if (useBlackbox) DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")
            .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(time.wallTimeMs))
            else "CAP_${time.wallTimeMs}_${UUID.randomUUID()}"
        var name = base; var suffix = 0
        while (File(root, name).exists()) { suffix++; name = "${base}_$suffix" }
        val dir = File(root, name)
        ++captureOrder; persistCounters()
        check(dir.mkdir()) { "Cannot create session" }
        atomicText(File(dir, "session.json"), timeJson(time).put("captureId", dir.name).put("sessionId", dir.name)
            .put("formatVersion", if (useBlackbox) 2 else 1).put("captureOrder", captureOrder)
            .put("source", "amap").put("iconMapping", "raw; ICON=55 remains unknown").toString())
        files(useBlackbox).filter { it.endsWith("jsonl") }.forEach { File(dir, it).createNewFile() }
        active = dir; blackbox = useBlackbox; syncEvents.clear()
        return dir.name
    }
    fun sync(kind: String, time: CaptureTime): CaptureEvent {
        require(kind == "SYNC_START" || kind == "SYNC_END")
        syncEvents[kind]?.let { return it }
        val id = checkNotNull(activeId)
        val event = CaptureEvent(id, "${kind}_$id", CaptureCandidate(kind, "session", time, CaptureFields()))
        append("events.jsonl", encode(event)); syncEvents[kind] = event; return event
    }
    fun snapshot(encoded: String, time: CaptureTime, origin: String, displayPolicy: JSONObject? = null) {
        if (blackbox) {
            val row = timeJson(time).put("origin", origin).put("snapshot", JSONObject(encoded))
            displayPolicy?.let { row.put("displayPolicy", it) }
            append("normalized-snapshots.jsonl", row.toString())
        }
    }
    fun event(candidate: CaptureCandidate): CaptureEvent {
        val dir = checkNotNull(active) { "No active capture" }
        val n = when (candidate.kind) { "EVT" -> ++evt; "MARK" -> ++mark; else -> error("Invalid marker kind") }
        persistCounters() // Reserve ID before appending/logging/showing. A failure may leave a gap, never a duplicate.
        val event = CaptureEvent(dir.name, "${candidate.kind}_${n.toString().padStart(3, '0')}", candidate)
        append("events.jsonl", encode(event))
        return event
    }
    fun broadcast(encodedRaw: String) { append(if (blackbox) "raw-broadcasts.jsonl" else "broadcasts.jsonl", encodedRaw) }
    fun overlay(id: String, status: String, time: CaptureTime, detail: String? = null) {
        append("overlays.jsonl", timeJson(time).put("eventId", id).put("status", status)
            .put("detail", detail ?: JSONObject.NULL).toString())
    }
    fun stop(time: CaptureTime, dropped: Long = 0, failures: Long = 0, lastError: String? = null) {
        val dir = active ?: return
        val closeErrors = closeStreams()
        val end = timeJson(time).put("captureId", dir.name).put("dropped", dropped)
            .put("writeFailures", failures + closeErrors.size)
            .put("lastError", (closeErrors.lastOrNull()?.message ?: lastError) ?: JSONObject.NULL).put("closureVersion", 2)
        if (blackbox) writeSummary(dir, end)
        atomicText(File(dir, "end.json"), end.toString()) // Commit closure only after streams and summary are complete.
        rememberClosed(dir.name); active = null
    }
    fun freezeForExport(time: CaptureTime): String? {
        val id = activeId; stop(time); return id ?: latestClosedId()
    }
    fun flush() { streams.values.forEach { it.flush() }; flushedAt = System.nanoTime() }
    private fun closeStreams(): List<Exception> = buildList {
        streams.values.forEach { try { it.close() } catch (e: Exception) { add(e) } }; streams.clear()
    }
    private fun append(name: String, json: String) {
        val dir = checkNotNull(active) { "No active capture" }
        if (!blackbox) dir.resolve(name).appendText(json + "\n", Charsets.UTF_8)
        else {
            val stream = streams.getOrPut(name) { FileOutputStream(dir.resolve(name), true).bufferedWriter(Charsets.UTF_8) }
            stream.write(json); stream.newLine()
            if (System.nanoTime() - flushedAt >= 1_000_000_000L) {
                streams.values.forEach { it.flush() }; flushedAt = System.nanoTime()
            }
        }
    }
    private fun files(format2: Boolean) = if (format2)
        listOf("session.json", "raw-broadcasts.jsonl", "events.jsonl", "normalized-snapshots.jsonl", "overlays.jsonl", "end.json", "summary.txt")
        else listOf("session.json", "events.jsonl", "broadcasts.jsonl", "overlays.jsonl", "end.json")
    private fun writeSummary(dir: File, end: JSONObject) {
        val start = JSONObject(File(dir, "session.json").readText())
        val counts = sortedMapOf<String, Long>(); val icons = sortedSetOf<Int>(); val newIcons = sortedSetOf<Int>()
        val unknown = sortedSetOf<String>(); var malformed = 0L; var readFailures = 0L
        File(dir, "raw-broadcasts.jsonl").useLines { lines -> lines.forEach { line ->
            try {
                val obj = JSONObject(line); readFailures += (obj.optJSONObject("readErrors")?.length() ?: 0)
                val type = AmapFields.integer(obj.opt("keyType"))
                val key = type?.toString() ?: "missing-or-invalid"
                counts[key] = (counts[key] ?: 0) + 1
                if (type !in listOf(10001, 60073, 10019, 13012)) unknown.add(key)
                val f = obj.optJSONObject("fields")
                AmapFields.integer(f?.optJSONObject("ICON")?.opt("value"))?.let(icons::add)
                AmapFields.integer(f?.optJSONObject("NEW_ICON")?.opt("value"))?.let(newIcons::add)
            } catch (_: Exception) { malformed++ }
        } }
        val interrupted = end.optString("reason") == "interrupted"
        atomicText(File(dir, "summary.txt"), buildString {
            appendLine("sessionId: ${dir.name}")
            appendLine("start: ${if (start.optBoolean("recoveredMissingMetadata")) "unknown" else start.getString("wallTimeIso")}"); appendLine("end: ${end.getString("wallTimeIso")}")
            appendLine("durationMs: ${if (start.optBoolean("recoveredMissingMetadata")) "unknown" else (end.getLong("elapsedRealtimeMs") - start.getLong("elapsedRealtimeMs")).coerceAtLeast(0)}")
            appendLine("reason: ${if (interrupted) "interrupted; end is recovery time, duration is not exact" else "stopped"}")
            appendLine("KEY_TYPE counts (readable persisted records):")
            counts.forEach { (key, n) -> appendLine("$key: $n") }
            if ("60073" !in counts) appendLine("60073: 0")
            if ("13012" !in counts) appendLine("13012: 0")
            appendLine("ICON: ${icons.joinToString(",")}"); appendLine("NEW_ICON: ${newIcons.joinToString(",")}")
            appendLine("unknown KEY_TYPE: ${unknown.joinToString(",")}")
            appendLine("dropped: ${if (interrupted) "unknown-after-interruption" else end.optLong("dropped")}")
            appendLine("writeFailures: ${if (interrupted) "unknown-after-interruption" else end.optLong("writeFailures")}")
            appendLine("malformedRawLines: $malformed"); appendLine("extraReadFailures: $readFailures")
            appendLine("lastError: ${end.opt("lastError")}")
            if (interrupted) appendLine("Buffered tail may be lost; SYNC_END display is not guaranteed.")
        })
    }
    private fun persistCounters() {
        val tmp = File(root, "counters.tmp")
        FileOutputStream(tmp).use { stream ->
            stream.write(JSONObject().put("evt", evt).put("mark", mark).put("captureOrder", captureOrder)
                .toString().toByteArray(Charsets.UTF_8)); stream.fd.sync()
        }
        check(tmp.renameTo(File(root, "counters.json"))) { "Cannot persist capture counters" }
    }
    private fun rememberClosed(id: String) {
        val tmp = File(root, "latest-closed.tmp")
        tmp.writeText(id, Charsets.UTF_8)
        check(tmp.renameTo(File(root, "latest-closed.txt"))) { "Cannot persist closed capture" }
    }
    fun latestClosedId(): String? {
        val remembered = File(root, "latest-closed.txt").takeIf { it.exists() }?.readText(Charsets.UTF_8)
        if (remembered != null && File(root, "$remembered/end.json").exists()) return remembered
        return root.listFiles()?.filter { it.isDirectory && File(it, "end.json").exists() }
            ?.maxByOrNull { readJson(File(it, "session.json"))?.optLong("captureOrder", 0) ?: 0 }?.name
    }
    /** Call only when creating a new service, before starting any capture. Never recover a live writer. */
    fun recoverInterrupted(time: CaptureTime) {
        check(active == null) { "Cannot recover while capture is active" }
        root.listFiles()?.filter { it.isDirectory && validId(it.name) }
            ?.sortedBy { readJson(File(it, "session.json"))?.optLong("captureOrder", 0) ?: 0 }
            ?.forEach { dir ->
                var meta = readJson(File(dir, "session.json"))
                if (meta == null) {
                    meta = readJson(File(dir, "session.json.tmp")) ?: timeJson(time)
                        .put("recoveredMissingMetadata", true).put("captureOrder", 0)
                        .put("captureId", dir.name).put("sessionId", dir.name)
                        .put("formatVersion", if (dir.name.startsWith("CAP_")) 1 else 2)
                    atomicText(File(dir, "session.json"), meta.toString())
                }
                val format2 = meta.optInt("formatVersion") == 2
                val end = readJson(File(dir, "end.json"))
                if (end != null && (!format2 || (end.optInt("closureVersion") == 2 && File(dir, "summary.txt").isFile))) return@forEach
                files(format2).filter { it.endsWith("jsonl") }.forEach { File(dir, it).createNewFile() }
                val recovered = timeJson(time).put("captureId", dir.name).put("reason", "interrupted")
                    .put("closureVersion", 2).put("note", "End time is recovery time; loss/exception counts and buffered tail are unknown.")
                if (format2) writeSummary(dir, recovered)
                atomicText(File(dir, "end.json"), recovered.toString())
            }
        // Repairing an older session must not displace a newer completed one.
        root.listFiles()?.filter { it.isDirectory && validId(it.name) && readJson(File(it, "end.json")) != null }
            ?.maxByOrNull { readJson(File(it, "session.json"))?.optLong("captureOrder", 0) ?: 0 }
            ?.let { rememberClosed(it.name) }
    }
    private fun readJson(file: File): JSONObject? = runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull()
    private fun validId(id: String) = Regex("(?:CAP_[0-9]+_[a-f0-9-]+|[0-9]{8}_[0-9]{6}(?:_[0-9]+)?)").matches(id)
    private fun atomicText(file: File, text: String) {
        val temp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(temp).use { it.write(text.toByteArray(Charsets.UTF_8)); it.fd.sync() }
        if (!temp.renameTo(file)) throw java.io.IOException("Cannot finalize ${file.name}")
    }
    fun exportZip(captureId: String): File {
        require(validId(captureId)) { "Invalid capture ID" }
        val dir = File(root, captureId)
        check(captureId != activeId && File(dir, "end.json").exists()) { "Stop capture before export" }
        val exports = File(root, "exports").apply { check(isDirectory || mkdir()) }
        val format2 = JSONObject(File(dir, "session.json").readText()).optInt("formatVersion") == 2
        val target = File(exports, if (format2) "moto-blackbox_$captureId.zip" else "$captureId.zip")
        if (target.exists()) return target // Frozen byte-for-byte after first export.
        // An old Activity's worker may still finish while a recreated Activity retries the same frozen session.
        val temp = File(exports, "$captureId-${UUID.randomUUID()}.tmp")
        ZipOutputStream(FileOutputStream(temp)).use { zip ->
            files(format2).forEach { name ->
                zip.putNextEntry(ZipEntry(name).apply { time = 0 }); File(dir, name).inputStream().use { it.copyTo(zip) }; zip.closeEntry()
            }
        }
        check(temp.renameTo(target)) { "Cannot finalize export" }
        return target
    }
    companion object {
        fun timeJson(time: CaptureTime) = JSONObject().put("wallTimeMs", time.wallTimeMs)
            .put("wallTimeIso", Instant.ofEpochMilli(time.wallTimeMs).toString()).put("elapsedRealtimeMs", time.elapsedRealtimeMs)
        fun encode(event: CaptureEvent): String {
            val c = event.candidate; val f = c.fields
            return timeJson(c.time).put("captureId", event.captureId).put("eventId", event.eventId)
                .put("kind", c.kind).put("reason", c.reason).put("icon", f.icon ?: JSONObject.NULL)
                .put("newIcon", f.newIcon ?: JSONObject.NULL).put("road", f.road ?: JSONObject.NULL)
                .put("currentRoad", f.currentRoad ?: JSONObject.NULL).put("distance", f.distanceM ?: JSONObject.NULL)
                .put("distanceText", f.distanceText ?: JSONObject.NULL).put("segment", f.segment ?: JSONObject.NULL)
                .put("type", f.type ?: JSONObject.NULL).put("nextNextRoad", f.nextNextRoad ?: JSONObject.NULL).toString()
        }
    }
}
