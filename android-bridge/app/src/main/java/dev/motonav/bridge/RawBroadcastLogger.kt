package dev.motonav.bridge
import android.content.Context
import android.os.Bundle
import android.util.Log
import org.json.JSONObject
import java.io.File

/** Called only by BackgroundWriter. Rotating legacy log remains available outside a blackbox session. */
class RawBroadcastLogger(context: Context) {
    private val current = File(context.filesDir, "raw-broadcasts.ndjson")
    private val previous = File(context.filesDir, "raw-broadcasts.previous.ndjson")
    @Suppress("DEPRECATION")
    private fun jsonValue(value: Any?): Any = if (value is Bundle) JSONObject().apply {
        value.keySet().forEach { put(it, jsonValue(value.get(it))) }
    } else RawBroadcastCodec.jsonValue(value, ::jsonValue)
    fun record(type: Int?, fields: Map<String, Any?>, now: Long, source: String = "amap",
               wallTimeMs: Long = System.currentTimeMillis(), saveRotating: Boolean = true,
               readErrors: Map<String, String> = emptyMap()): String {
        val line = RawBroadcastCodec.encode(type, fields, CaptureTime(wallTimeMs, now), source, readErrors, ::jsonValue)
        line.chunked(3000).forEachIndexed { part, chunk -> Log.d("MotoNavRaw", "t=$now part=$part $chunk") }
        if (saveRotating) {
            if (current.length() >= 2 * 1024 * 1024) { previous.delete(); check(current.renameTo(previous)) }
            current.appendText(line + "\n", Charsets.UTF_8)
        }
        return line
    }
}
