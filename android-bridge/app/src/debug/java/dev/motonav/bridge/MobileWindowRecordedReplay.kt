package dev.motonav.bridge
import org.json.JSONObject
import org.json.JSONArray
import kotlin.math.round

/** Offline use only. Recorded features cannot reconstruct an absent original Accessibility tree. */
object MobileWindowRecordedReplay {
    fun row(r:JSONObject):JSONObject {
        val out=JSONObject().put("analysisKind","POST-CHANGE GATE REPLAY / RECORDED-FEATURES")
            .put("independentExternalValidation",false).put("runId",r.opt("runId") ?: JSONObject.NULL)
            .put("observationId",r.opt("observationId") ?: JSONObject.NULL).put("elapsedRealtimeMs",r.opt("elapsedRealtimeMs") ?: JSONObject.NULL)
            .put("wallTimeMs",r.opt("wallTimeMs") ?: JSONObject.NULL).put("originalReason",r.opt("reason") ?: JSONObject.NULL)
            .put("originalAvailability",r.opt("availability") ?: JSONObject.NULL)
            .put("originalCandidate",r.opt("largeGuidancePanelLayoutCandidate") ?: JSONObject.NULL)
            .put("replayable",false).put("replayCandidate",JSONObject.NULL).put("replayReason","INSUFFICIENT_RECORDED_INPUT")
        val f=r.optJSONObject("features") ?: return out
        val h=f.optJSONObject("rootHealth") ?: return out
        if(r.optString("kind")!="decision" || f.optString("markerState")!="PRESENT" || f.optString("viewportMode")!="FULL_PORTRAIT" ||
            h.optString("status")!="ok" || h.optBoolean("truncated") || h.optInt("readErrorCount",-1)!=0 ||
            h.optString("rootSource")!="activeWindow" || h.optString("activePackage")!=AmapProbeCodec.PACKAGE ||
            visualOwner(r.optJSONObject("capturedOwner"))?.source!="mobile" ||
            visualOwner(r.optJSONObject("capturedOwner"))!=visualOwner(r.optJSONObject("activeOwner")))return out
        if(r.optString("reason") !in setOf("WINDOW_OCCLUDED_OR_CONFLICT","ELIGIBLE_NO_LARGE_LAYOUT","LARGE_LAYOUT_ALLOCATED_CANDIDATE"))return out
        val cfg=f.optJSONObject("config") ?: return out
        if(listOf("areaThreshold" to .35,"minWideRatio" to .9,"maxTopRatio" to .12,"minFooterCenterRatio" to .75,"maxAgeMs" to 3000.0)
            .any {(k,v)->cfg.optDouble(k)!=v})return out.put("replayReason","CONFIG_NOT_FROZEN_BASELINE")
        if(f.optLong("observationAgeMs",-1) !in 0 until 3000)return out
        val windows=f.optJSONObject("windowEvidence") ?: return out
        val viewport=LayoutRect.read(windows.optJSONArray("displayBounds")) ?: return out
        val top=relative(f.optJSONArray("topWideVisualRelativeRect"),viewport) ?: return out
        val footer=relative(f.optJSONObject("footerRelativePosition")?.optJSONArray("relativeRect"),viewport) ?: return out
        val list=windows.optJSONArray("windows") ?: return out
        val current=(0 until list.length()).mapNotNull {list.optJSONObject(it)}.singleOrNull {
            it.optString("packageName")==AmapProbeCodec.PACKAGE && it.optBoolean("active") && it.optBoolean("focused")}
            ?: return out
        val critical=listOf(CriticalRegion("TOP_LAYOUT_BRANCH",top,"RECORDED_SELECTED_BRANCH_NATIVE_INTEGER_RECONSTRUCTION"),
            CriticalRegion("NAV_EXIT_MARKER",footer,"RECORDED_EXIT_MARKER_NATIVE_INTEGER_RECONSTRUCTION"))
        val gate=WindowEligibility.evaluate(windows,current.optInt("id",-1),viewport,critical)
        out.put("replayable",true).put("windowEligibility",gate.evidence)
        if(!gate.eligible)return out.put("replayReason",gate.reason).put("replayAvailability","unavailable")
        val area=f.optDouble("topWideVisualAreaRatio")
        if(!area.isFinite())return out.put("replayable",false)
        val candidate=area>.35 && top.bottom<=footer.top
        return out.put("replayCandidate",candidate).put("replayAvailability","available")
            .put("replayReason",if(candidate) "LARGE_LAYOUT_ALLOCATED_CANDIDATE" else "ELIGIBLE_NO_LARGE_LAYOUT")
    }
    private fun relative(a:JSONArray?,v:LayoutRect):LayoutRect? {
        if(a?.length()!=4)return null
        val x=(0..3).map {a.optDouble(it)};if(x.any {!it.isFinite()} || x[2]<=0 || x[3]<=0)return null
        // Original getBoundsInScreen values are integers; recover them instead of inventing subpixel overlap.
        return LayoutRect(round(v.left+x[0]*v.width),round(v.top+x[1]*v.height),
            round(v.left+(x[0]+x[2])*v.width),round(v.top+(x[1]+x[3])*v.height))
    }
}
