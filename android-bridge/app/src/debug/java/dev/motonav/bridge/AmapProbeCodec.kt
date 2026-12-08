package dev.motonav.bridge

import org.json.JSONObject
import org.json.JSONArray
import java.time.Instant

/** Debug PoC raw serialization only. No navigation semantics or UnifiedState output. */
object AmapProbeCodec {
    const val PACKAGE = "com.autonavi.minimap"
    fun node(className: String?, text: String?, description: String?, viewId: String?, packageName: String?,
             bounds: List<Int>, clickable: Boolean, visible: Boolean, childCount: Int, children: List<Any>): JSONObject = JSONObject()
        .put("className", className ?: JSONObject.NULL).put("text", text ?: JSONObject.NULL)
        .put("contentDescription", description ?: JSONObject.NULL).put("viewIdResourceName", viewId ?: JSONObject.NULL)
        .put("packageName", packageName ?: JSONObject.NULL).put("boundsInScreen", JSONArray(bounds))
        .put("clickable", clickable).put("visibleToUser", visible).put("childCount", childCount)
        .put("children", JSONArray(children))
    fun snapshot(id: String, wallClockMs: Long, elapsedMs: Long, trigger: String, rootSource: String,
                 root: JSONObject?, errors: List<String>, truncated: Boolean): JSONObject {
        require(root == null || root.optString("packageName") == PACKAGE) { "Not an Amap Mobile root" }
        return JSONObject().put("schema", "amap-a11y-raw-v1").put("snapshotId", id)
            .put("wallClockMs", wallClockMs).put("wallClockUtc", Instant.ofEpochMilli(wallClockMs).toString())
            .put("elapsedRealtimeMs", elapsedMs).put("trigger", trigger).put("rootSource", rootSource)
            .put("status", if (root == null) "no_amap_root" else if (truncated || errors.isNotEmpty()) "partial" else "ok")
            .put("root", root ?: JSONObject.NULL).put("readErrors", JSONArray(errors)).put("truncated", truncated)
    }
}
