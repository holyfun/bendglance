package dev.motonav.bridge

import org.json.JSONArray
import org.json.JSONObject

/** Experimental values for the reviewed full-portrait samples, not navigation semantics. */
data class MobileLayoutConfig(val areaThreshold: Double = .35, val minWideRatio: Double = .9,
    val maxTopRatio: Double = .12, val minFooterCenterRatio: Double = .75, val maxAgeMs: Long = 3000) {
    init {
        require(listOf(areaThreshold,minWideRatio,maxTopRatio,minFooterCenterRatio).all { it.isFinite() && it>0 && it<1 })
        require(maxAgeMs>0)
    }
    fun json()=JSONObject().put("areaThreshold",areaThreshold).put("minWideRatio",minWideRatio)
        .put("maxTopRatio",maxTopRatio).put("minFooterCenterRatio",minFooterCenterRatio).put("maxAgeMs",maxAgeMs)
}
data class MobileLayoutDecision(val candidate: Boolean?, val reason: String, val features: JSONObject,
                              val visualContentVisible: String = "UNKNOWN")

/** Debug-only allocation candidate. It has no normalized state or transport dependency. */
object MobileLayoutDetector {
    fun evaluate(tree: JSONObject, capturedOwner: SourceToken?, activeOwner: SourceToken?,
                 nowMs: Long, config: MobileLayoutConfig = MobileLayoutConfig(),
                 mode: NavigationMode = NavigationRunContext.declared()): MobileLayoutDecision {
        val root=tree.optJSONObject("root")
        val f=JSONObject().put("navigationMode",mode.id).put("markerState","NOT_EVALUATED").put("viewportMode","UNCONFIRMED")
            .put("viewportAspect",JSONObject.NULL).put("visibleNodeCount",JSONObject.NULL)
            .put("anonymousImageCount",JSONObject.NULL).put("maxVisualAreaRatio",JSONObject.NULL)
            .put("maxVisualRelativeRect",JSONObject.NULL).put("topWideVisualBranchPresent",JSONObject.NULL)
            .put("topWideVisualAreaRatio",JSONObject.NULL).put("topWideVisualRelativeRect",JSONObject.NULL)
            .put("footerRelativePosition",JSONObject.NULL).put("laneStripCandidate",JSONObject.NULL)
            .put("config",config.json()).put("rootHealth",JSONObject().put("rootSource",tree.optString("rootSource","none"))
                .put("packageName",root?.layoutString("packageName") ?: JSONObject.NULL)
                .put("activePackage",tree.layoutString("activePackage") ?: JSONObject.NULL)
                .put("status",tree.optString("status","unknown")).put("truncated",tree.optBoolean("truncated"))
                .put("readErrorCount",tree.optJSONArray("readErrors")?.length() ?: 0))
        fun unavailable(reason:String)=MobileLayoutDecision(null,reason,f)
        if (capturedOwner==null || capturedOwner!=activeOwner) return unavailable("SOURCE_GENERATION_MISMATCH")
        if (capturedOwner.source!="mobile" && !AidlVisualFusionRuntime.acceptsVisualOwner(capturedOwner))
            return unavailable("SOURCE_NOT_MOBILE")
        if (!tree.has("elapsedRealtimeMs")) return unavailable("OBSERVATION_CLOCK_MISSING")
        val age=nowMs-tree.optLong("elapsedRealtimeMs")
        f.put("observationAgeMs",age)
        if (age<0) return unavailable("CLOCK_REVERSED")
        if (age>=config.maxAgeMs) return unavailable("OBSERVATION_STALE")
        if (root==null) return unavailable("NO_AMAP_ROOT")
        if (root.layoutString("packageName")!=AmapProbeCodec.PACKAGE) return unavailable("ROOT_PACKAGE_MISMATCH")
        if (tree.optString("rootSource")!="activeWindow") return unavailable("ROOT_NOT_ACTIVE")
        if (!tree.has("screenInteractive") || !tree.has("locked")) return unavailable("UI_CONTEXT_UNCONFIRMED")
        if (!tree.optBoolean("screenInteractive") || tree.optBoolean("locked")) return unavailable("UI_UNAVAILABLE")
        if (tree.layoutString("activePackage")!=AmapProbeCodec.PACKAGE) return unavailable("ACTIVE_PACKAGE_CONFLICT")
        if (tree.optBoolean("truncated")) return unavailable("TREE_TRUNCATED")
        if (tree.optString("status")!="ok" || (tree.optJSONArray("readErrors")?.length() ?: 0)>0) return unavailable("TREE_PARTIAL")
        // Reuse M1's independent marker/confirmation contract; HUD acceptance is NOT a lifecycle marker.
        val marker=AmapMobileAdapter.parse(tree, mode, capturedOwner)
        f.put("markerState",marker.marker).put("navigationMode",marker.mode.id)
        // Occluded is presence under a proven overlay, not a missing scene; keep it distinguishable.
        if (marker.marker!="PRESENT") return unavailable(
            if(marker.marker=="OCCLUDED") "NAV_MARKER_OCCLUDED" else marker.reason)
        val context=tree.optJSONObject("m2aWindowContext")
        f.put("windowEvidence",context ?: JSONObject.NULL)
        if (context?.optString("status")!="COMPLETE") return unavailable("WINDOW_CONTEXT_UNAVAILABLE")
        f.put("contextProvenance",context.layoutString("provenance") ?: "DEVICE_WINDOW_READ")
        val display=LayoutRect.read(context.optJSONArray("displayBounds")) ?: return unavailable("VIEWPORT_UNTRUSTED")
        val viewport=LayoutRect.read(root.optJSONArray("boundsInScreen")) ?: return unavailable("VIEWPORT_UNTRUSTED")
        f.put("viewportAspect",viewport.width/viewport.height)
        if (viewport!=display || viewport.width>=viewport.height) {
            f.put("viewportMode","UNSUPPORTED_FLOATING_LANDSCAPE_OR_LETTERBOX")
            return unavailable("VIEWPORT_UNSUPPORTED")
        }
        val windows=context.optJSONArray("windows") ?: return unavailable("WINDOW_CONTEXT_UNAVAILABLE")
        val rows=(0 until windows.length()).mapNotNull { windows.optJSONObject(it) }
        val current=rows.singleOrNull { root.has("windowId") && it.optInt("id",-1)==root.optInt("windowId",-2) }
            ?: return unavailable("ACTIVE_WINDOW_UNCONFIRMED")
        if (current.layoutString("packageName")!=AmapProbeCodec.PACKAGE || !current.optBoolean("active") ||
            !current.optBoolean("focused") || current.optBoolean("pip") || current.optInt("type")!=1)
            return unavailable("ACTIVE_WINDOW_UNCONFIRMED")
        if (LayoutRect.read(current.optJSONArray("bounds"))!=display) return unavailable("VIEWPORT_UNSUPPORTED")
        f.put("viewportMode","FULL_PORTRAIT")
        val measured=MobileLayoutFeatures.extract(root,viewport,config,marker.mode)
        measured.values.keys().forEach { f.put(it,measured.values.get(it)) }
        if (measured.packageConflict) return unavailable("NODE_PACKAGE_CONFLICT")
        val footer=measured.footer ?: return unavailable("FOOTER_UNLOCATED")
        if ((footer.centerY-viewport.top)/viewport.height<config.minFooterCenterRatio) return unavailable("FOOTER_RELATION_UNTRUSTED")
        val critical=CriticalRegionResolver.m2a(measured) ?: return unavailable("CRITICAL_GEOMETRY_UNAVAILABLE")
        // Same mode-scoped system-bar policy as the marker gate; thresholds stay untouched.
        val occlusion=WindowEligibility.evaluate(context,root.optInt("windowId",-1),viewport,critical,
            edgePolicy=edgeBarPolicyFor(marker.mode,viewport))
        f.put("windowEligibility",occlusion.evidence).put("edgeBarRoundingTolerancePx",1)
        if(!occlusion.eligible)return unavailable(occlusion.reason)
        val top=measured.topWide
        val candidate=top!=null && top.area/viewport.area>config.areaThreshold && top.bottom<=footer.top
        return MobileLayoutDecision(candidate,if(candidate) "LARGE_LAYOUT_ALLOCATED_CANDIDATE" else "ELIGIBLE_NO_LARGE_LAYOUT",f)
    }
}
