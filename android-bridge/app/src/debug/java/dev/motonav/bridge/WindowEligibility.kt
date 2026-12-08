package dev.motonav.bridge
import org.json.JSONObject
import org.json.JSONArray

internal data class CriticalRegion(val name:String,val rect:LayoutRect,val provenance:String)

/**
 * How much a full-width system bar may intrude into a critical region while still counting as an
 * edge bar. Default is the legacy 1 px rounding tolerance, so the motorcycle path is unchanged.
 * A declared simulation run may pass a wider overlap for small system bars only; the height guard
 * keeps a real covering overlay from being waved through.
 */
internal data class EdgeBarPolicy(val maxOverlapPx:Double=1.0,val maxHeightRatio:Double=.05) {
    val relaxed get()=maxOverlapPx>1.0
}
internal data class WindowEligibilityResult(val eligible:Boolean,val reason:String,val evidence:JSONObject)

/** Only a declared simulation run relaxes the system-bar overlap; every other mode keeps 1 px. */
internal fun edgeBarPolicyFor(mode:NavigationMode,viewport:LayoutRect?):EdgeBarPolicy =
    if(mode==NavigationMode.DRIVING_SIMULATION && viewport!=null)
        EdgeBarPolicy(maxOverlapPx=viewport.height*NavigationSceneContract.SYSTEM_BAR_OVERLAP_RATIO)
    else EdgeBarPolicy()

/** Shared Debug geometry contract. Package names are evidence, never exemptions. */
internal object WindowEligibility {
    /**
     * The Debug touch lock is transparent, capturable, and intentionally input-blocking. It may be
     * ignored only when the context carries the exact live instance observed by the collector and
     * every window identity field still matches. Package, title, type, or full-screen geometry on
     * their own are evidence and never exemptions.
     */
    internal fun ownedTouchLock(windowEvidence:JSONObject,row:JSONObject,viewport:LayoutRect):Boolean {
        val owned=windowEvidence.optJSONObject("ownedTouchLock") ?: return false
        if(owned.optString("status")!="IDENTIFIED" || owned.optString("instanceId").isBlank() ||
            !owned.optBoolean("transparent") || !owned.optBoolean("captureVisible") ||
            !owned.optBoolean("touchBlocking"))return false
        if(owned.optString("packageName")!=BuildConfig.APPLICATION_ID ||
            !owned.optBoolean("rootPresent") || !owned.optBoolean("rootVisible") ||
            !row.optBoolean("rootPresent") || !row.optBoolean("rootVisible"))return false
        if(owned.optString("packageName")!=row.optString("packageName"))return false
        val bounds=LayoutRect.read(owned.optJSONArray("bounds")) ?: return false
        if(!viewport.contains(bounds) || LayoutRect.read(row.optJSONArray("bounds"))!=bounds)return false
        if(owned.optInt("type",-1) !in setOf(1,3,4) ||
            !listOf("id","type","layer").all {owned.optInt(it,Int.MIN_VALUE)==row.optInt(it,Int.MAX_VALUE)})return false
        return when(owned.optString("identityProof","WINDOW_TITLE")) {
            "WINDOW_TITLE" -> owned.layoutString("title")=="motonav-touch-lock:${owned.optString("instanceId")}" &&
                owned.layoutString("title")==row.layoutString("title")
            "ROOT_DESCRIPTION" -> {
                val expected=TouchLockWindowLocator.rootDescription(owned.optString("instanceId"))
                val root=LayoutRect.read(owned.optJSONArray("rootBounds"))
                val observedView=LayoutRect.read(owned.optJSONArray("viewBounds"))
                owned.layoutString("title")==null && row.layoutString("title")==null &&
                    owned.layoutString("rootContentDescription")==expected &&
                    row.layoutString("rootContentDescription")==expected && root!=null &&
                    LayoutRect.read(row.optJSONArray("rootBounds"))==root &&
                    (observedView==root || (!owned.has("viewBounds") && root==bounds)) &&
                    TouchLockWindowLocator.compatibleRootWindow(root,bounds,viewport)
            }
            else -> false
        }
    }

    fun evaluate(windowEvidence:JSONObject,currentWindowId:Int,viewport:LayoutRect,
                 critical:List<CriticalRegion>,requireFocus:Boolean=true,
                 edgePolicy:EdgeBarPolicy=EdgeBarPolicy()):WindowEligibilityResult {
        val regions=JSONArray();val decisions=JSONArray()
        val evidence=JSONObject().put("contract","critical-region-v1").put("criticalRegions",regions).put("windows",decisions)
        fun result(ok:Boolean,reason:String)=WindowEligibilityResult(ok,reason,evidence.put("eligible",ok).put("reason",reason))
        fun valid(r:LayoutRect)=listOf(r.left,r.top,r.right,r.bottom).all {it.isFinite()} && r.width>0 && r.height>0
        if(!valid(viewport) || critical.isEmpty() || critical.any {!valid(it.rect) || !viewport.contains(it.rect)})
            return result(false,"CRITICAL_GEOMETRY_UNAVAILABLE")
        critical.forEach {regions.put(JSONObject().put("name",it.name).put("rect",rect(it.rect)).put("provenance",it.provenance))}
        val array=windowEvidence.optJSONArray("windows")
        if(windowEvidence.optString("status")!="COMPLETE" || array==null ||
            (0 until array.length()).any {array.optJSONObject(it)==null})return result(false,"WINDOW_CONTEXT_UNAVAILABLE")
        val windows=(0 until array.length()).map {array.getJSONObject(it)}
        fun integer(w:JSONObject,key:String):Boolean {
            val n=(w.opt(key) as? Number)?.toDouble() ?: return false
            return n.isFinite() && n>=Int.MIN_VALUE && n<=Int.MAX_VALUE && n==n.toInt().toDouble()
        }
        if(windows.any {w->listOf("id","type","layer").any {!integer(w,it)} ||
                w.opt("active") !is Boolean || w.opt("focused") !is Boolean || w.optJSONArray("bounds")==null})
            return result(false,"WINDOW_CONTEXT_UNAVAILABLE")
        val current=windows.singleOrNull {it.optInt("id",-1)==currentWindowId}
            ?: return result(false,"ACTIVE_WINDOW_UNCONFIRMED")
        if(current.layoutString("packageName")!=AmapProbeCodec.PACKAGE ||
            (requireFocus && (!current.optBoolean("active") || !current.optBoolean("focused"))) || current.optBoolean("pip") || current.optInt("type")!=1 ||
            LayoutRect.read(current.optJSONArray("bounds"))!=viewport)return result(false,"ACTIVE_WINDOW_UNCONFIRMED")
        val top=critical.minOf {it.rect.top};val bottom=critical.maxOf {it.rect.bottom}
        var blocked=false;var conflict=false
        for(w in windows.filter {it!==current}) {
            val b=LayoutRect.read(w.optJSONArray("bounds")) ?: return result(false,"WINDOW_CONTEXT_UNAVAILABLE")
            val row=JSONObject().put("id",w.optInt("id")).put("packageName",w.opt("packageName") ?: JSONObject.NULL)
                .put("type",w.optInt("type")).put("layer",w.optInt("layer")).put("active",w.optBoolean("active"))
                .put("focused",w.optBoolean("focused")).put("bounds",rect(b))
            val overlaps=JSONArray();val names=JSONArray();row.put("overlaps",overlaps).put("overlapRegionNames",names)
            if(ownedTouchLock(windowEvidence,w,viewport)) {
                row.put("effect","OWNED_TOUCH_LOCK")
                decisions.put(row)
                continue
            }
            // Keep the pre-existing one-pixel tolerance ONLY for full-width outside-content edge bars.
            // A relaxed policy still only accepts a small system bar hugging the display edge.
            val smallSystemBar=!edgePolicy.relaxed || b.height<=viewport.height*edgePolicy.maxHeightRatio
            val edge=w.optInt("type")==3 && b.left<=viewport.left && b.right>=viewport.right && smallSystemBar &&
                ((b.top<=viewport.top && b.bottom<=top+edgePolicy.maxOverlapPx) ||
                    (b.bottom>=viewport.bottom && b.top>=bottom-edgePolicy.maxOverlapPx))
            val higher=w.optInt("layer")>current.optInt("layer")
            if(requireFocus && (w.optBoolean("active") || w.optBoolean("focused"))) {conflict=true;row.put("effect","FOCUS_CONFLICT")}
            else if(!higher && !w.optBoolean("active") && !w.optBoolean("focused"))row.put("effect","LOWER_LAYER")
            else if(edge)row.put("effect","EDGE_BAR")
            else {
                for(r in critical)r.rect.clip(b)?.let {intersection->
                    names.put(r.name);overlaps.put(JSONObject().put("name",r.name).put("intersection",rect(intersection)).put("areaPx",intersection.area))
                }
                if(names.length()>0) {blocked=true;row.put("effect","CRITICAL")}
                else row.put("effect",if(b.intersects(viewport)) "NONCRITICAL" else "OUTSIDE_VIEWPORT")
            }
            decisions.put(row)
        }
        return when {conflict->result(false,"WINDOW_FOCUS_CONFLICT");blocked->result(false,"WINDOW_CRITICAL_REGION_OCCLUDED")
            else->result(true,"CRITICAL_REGIONS_CLEAR")}
    }
    private fun rect(r:LayoutRect)=JSONArray(listOf(r.left,r.top,r.right,r.bottom))
}
