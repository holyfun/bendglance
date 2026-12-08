package dev.motonav.bridge

import org.json.JSONObject

/** Current, complete window evidence only. No package exemptions or cached node fallback. */
internal object MobileNavigationWindow {
    fun current(tree:JSONObject):JSONObject? {
        val root=tree.optJSONObject("root") ?: return null
        val context=tree.optJSONObject("windowContext") ?: return null
        if(context.optString("status")!="COMPLETE")return null
        val viewport=LayoutRect.read(context.optJSONArray("displayBounds")) ?: return null
        val rows=context.optJSONArray("windows") ?: return null
        val amap=(0 until rows.length()).mapNotNull {rows.optJSONObject(it)}.filter {
            it.layoutString("packageName")==AmapProbeCodec.PACKAGE && it.optInt("type",-1)==1 && !it.optBoolean("pip",true) &&
                LayoutRect.read(it.optJSONArray("bounds"))==viewport
        }
        val window=amap.singleOrNull() ?: return null
        if(!root.has("windowId") || root.optInt("windowId")!=window.optInt("id",-1))return null
        if(LayoutRect.read(root.optJSONArray("boundsInScreen"))!=viewport)return null
        val validation=WindowEligibility.evaluate(context,window.optInt("id"),viewport,
            listOf(CriticalRegion("NAVIGATION_WINDOW",viewport,"CURRENT_WINDOW")),requireFocus=false)
        if(validation.reason !in setOf("CRITICAL_REGIONS_CLEAR","WINDOW_CRITICAL_REGION_OCCLUDED"))return null
        val source=tree.optString("rootSource")
        if(source!="activeWindow" && source!="interactiveWindow:${window.optInt("id")}")return null
        return window
    }
    fun confirmed(tree:JSONObject)=current(tree)!=null
    fun check(tree:JSONObject,regions:List<CriticalRegion>,edgePolicy:EdgeBarPolicy=EdgeBarPolicy()):WindowEligibilityResult? {
        val current=current(tree) ?: return null
        val context=tree.getJSONObject("windowContext")
        val viewport=LayoutRect.read(context.optJSONArray("displayBounds")) ?: return null
        return WindowEligibility.evaluate(context,current.optInt("id"),viewport,regions,requireFocus=false,edgePolicy=edgePolicy)
    }
    fun viewport(tree:JSONObject):LayoutRect? =
        LayoutRect.read(tree.optJSONObject("windowContext")?.optJSONArray("displayBounds"))
    fun external(tree:JSONObject):Boolean {
        val w=current(tree) ?: return tree.has("windowContext") // Unknown impact cannot prove route end.
        val context=tree.getJSONObject("windowContext");val rows=context.optJSONArray("windows") ?: return true
        val viewport=LayoutRect.read(context.optJSONArray("displayBounds")) ?: return true
        return (0 until rows.length()).mapNotNull {rows.optJSONObject(it)}.any {
            if(it.optInt("id")==w.optInt("id"))false else {
                val b=LayoutRect.read(it.optJSONArray("bounds"))
                (it.optBoolean("active") || it.optBoolean("focused") || it.optInt("layer")>w.optInt("layer")) &&
                    !WindowEligibility.ownedTouchLock(context,it,viewport) &&
                    b!=null && b.intersects(viewport) && b.height>1 &&
                    !(it.optInt("type")==3 && (b.top<=viewport.top || b.bottom>=viewport.bottom) &&
                        b.width>=viewport.width && b.height<viewport.height*.05)
            }
        }
    }
}

/** Apply occlusion to current semantic fields independently; never restore previous values. */
internal object MobileSemanticWindowPolicy {
    fun apply(tree:JSONObject,parsed:MobileParseResult,mode:NavigationMode):MobileParseResult {
        if(!tree.has("windowContext"))return parsed
        val diagnostics=JSONObject().put("contract","e1-window-capabilities-v1")
        val health=parsed.health.copy(externalWindowPresent=MobileNavigationWindow.external(tree))
        if(!MobileNavigationWindow.confirmed(tree))return parsed.copy(marker="INDETERMINATE",accepted=false,navigation=null,partialNavigation=null,
            reason="NAVIGATION_WINDOW_UNCONFIRMED",health=health,windowDiagnostics=diagnostics)
        fun clear(key:String):Boolean {
            val regions=parsed.semanticRegions[key].orEmpty().map {CriticalRegion(key,LayoutRect(it.left.toDouble(),it.top.toDouble(),it.right.toDouble(),it.bottom.toDouble()),"CURRENT_SEMANTIC_FIELD")}
            val gate=if(regions.isNotEmpty())MobileNavigationWindow.check(tree,regions,
                edgeBarPolicyFor(mode,MobileNavigationWindow.viewport(tree))) else null
            diagnostics.put(key,gate?.evidence ?: JSONObject.NULL)
            return gate?.eligible==true
        }
        val nav=parsed.navigation ?: parsed.partialNavigation
        if(nav==null)return parsed.copy(health=health,windowDiagnostics=diagnostics)
        val masked=nav.copy(road=nav.road?.takeIf {clear("road")},nextDistance=nav.nextDistance?.takeIf {clear("nextDistance")},
            remainTime=nav.remainTime?.takeIf {clear("remainTime")},remainDistance=nav.remainDistance?.takeIf {clear("remainDistance")})
        val changed=masked!=nav
        return parsed.copy(health=health,navigation=if(parsed.accepted)masked else null,
            partialNavigation=if(parsed.accepted)null else masked,etaText=parsed.etaText?.takeIf {clear("eta")},
            reason=if(changed && parsed.accepted)"ACCEPTED_CURRENT_PARTIAL_WINDOW_OCCLUSION" else parsed.reason,windowDiagnostics=diagnostics)
    }
}
