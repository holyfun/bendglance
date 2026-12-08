package dev.motonav.bridge
import org.json.JSONObject
import org.json.JSONArray
/** 只读serialize现有检测结果，不重新检测、不保存像素。 */
internal fun trafficDiagnosticJson(v:TrafficVisual):JSONObject {
    fun rect(r:VisualRect?)=r?.let {JSONArray(listOf(it.left,it.top,it.right,it.bottom))} ?: JSONObject.NULL
    return JSONObject().put("phase",v.phase).put("seconds",v.seconds ?: JSONObject.NULL).put("reason",v.reason)
        .put("marker",rect(v.marker)).put("primary",rect(v.primary)).put("phaseRegion",rect(v.phaseRegion)).put("digits",rect(v.digitRegion))
        .put("candidates",JSONArray(v.candidates.map {x->JSONObject().put("phase",x.phase).put("seconds",x.seconds ?: JSONObject.NULL)
            .put("reason",x.reason).put("bounds",rect(x.bounds))}))
}
