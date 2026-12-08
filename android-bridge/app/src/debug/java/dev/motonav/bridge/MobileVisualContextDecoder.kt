package dev.motonav.bridge
import org.json.JSONObject
import org.json.JSONArray
object VisualContextDecoder {
    fun decode(m1:JSONObject?,owner:SourceToken?,tree:JSONObject,windows:JSONObject,minFrameMs:Long,nowMs:Long,
        bitmapExperience:Boolean=false):VisualContext {
        val evidenceTree=JSONObject(tree.toString()).put("windowContext",windows)
        val root=tree.optJSONObject("root");val m1Root=m1?.optJSONObject("root")
        val parsed=AmapMobileAdapter.parse(evidenceTree, visualOwner = owner)
        var detached=false;var scanned=0
        fun scan(n:JSONObject,depth:Int){
            if(depth>80 || ++scanned>10000)return
            if(n.optBoolean("visibleToUser") && n.layoutString("packageName")==AmapProbeCodec.PACKAGE &&
                (n.layoutString("text")=="继续导航" || n.layoutString("contentDescription")=="继续导航"))detached=true
            n.optJSONArray("children")?.let {a->for(i in 0 until a.length())a.optJSONObject(i)?.let {scan(it,depth+1)}}
        }
        root?.let {scan(it,0)}
        val display=visualRect(windows.optJSONArray("displayBounds"));val bounds=visualRect(root?.optJSONArray("boundsInScreen"))
        val arr=windows.optJSONArray("windows")
        val rows=arr?.let {(0 until it.length()).mapNotNull {i->it.optJSONObject(i)}}.orEmpty()
        val current=rows.singleOrNull {root?.has("windowId")==true && it.optInt("id",-1)==root.optInt("windowId",-2)}
        val present=bitmapExperience && MobileNavigationWindow.confirmed(evidenceTree)
        val trusted=present || windows.optString("status")=="COMPLETE" && arr!=null && current!=null &&
            current.optString("packageName")==AmapProbeCodec.PACKAGE && current.optBoolean("active") &&
            current.optBoolean("focused") && !current.optBoolean("pip") && current.optInt("type")==1 &&
            visualRect(current.optJSONArray("bounds"))==display
        var obstruction=false;var reason:String?=null;var evidence:JSONObject?=null
        if(windows.optString("status")!="COMPLETE" || arr==null)reason="WINDOW_CONTEXT_UNAVAILABLE"
        if(tree.optString("rootSource")!="activeWindow" && !present)reason="ROOT_NOT_ACTIVE"
        val navigationReason=reason
        if(display!=null && current!=null && reason==null) {
            val viewport=LayoutRect(display.left.toDouble(),display.top.toDouble(),display.right.toDouble(),display.bottom.toDouble())
            val critical=if(bitmapExperience)CriticalRegionResolver.m2c(tree,parsed,viewport,VisualPixelReader.rect(display.width,display.height))
                else CriticalRegionResolver.m2b(tree,parsed,viewport,VisualPixelReader.rect(display.width,display.height))
            if(critical==null)reason="CRITICAL_GEOMETRY_UNAVAILABLE"
            else {
                val result=WindowEligibility.evaluate(windows,root!!.optInt("windowId",-1),viewport,critical,requireFocus=!bitmapExperience)
                evidence=result.evidence;obstruction=!result.eligible
                if(!result.eligible)reason=result.reason
            }
        }
        val semanticReadable=bitmapExperience && parsed.marker in setOf("PRESENT","OCCLUDED") && !parsed.health.truncated &&
            (parsed.health.readErrors.isEmpty() || (parsed.accepted && parsed.health.readErrors==parsed.degradedReadErrors))
        val m1SemanticReadable=bitmapExperience && m1?.optString("marker") in setOf("PRESENT","OCCLUDED") && m1Root!=null &&
            !m1Root.optBoolean("truncated") && (m1Root.optJSONArray("readErrors")?.length()==0 ||
                (m1.optBoolean("accepted") && m1Root.optJSONArray("readErrors")?.toString()==m1.optJSONArray("degradedReadErrors")?.toString()))
        val guidanceRole=if(tree.has("windowContext"))parsed else AmapMobileAdapter.parse(tree, visualOwner = owner)
        return VisualContext(owner,visualOwner(m1?.optJSONObject("capturedOwner")),
            m1?.takeIf {it.has("elapsedRealtimeMs")}?.optLong("elapsedRealtimeMs"),m1?.optString("marker","INDETERMINATE") ?: "INDETERMINATE",
            m1Root!=null && (m1Root.optString("status")=="ok" || m1SemanticReadable) && (m1Root.optString("rootSource")=="activeWindow" || (present && m1Root.optString("rootSource")=="interactiveWindow:${root?.optInt("windowId",-1)}")) &&
                m1Root.optString("packageName")==AmapProbeCodec.PACKAGE && !m1Root.optBoolean("truncated") &&
                (m1Root.optJSONArray("readErrors")?.length()==0 || m1SemanticReadable),
            parsed.marker,parsed.reason=="NAV_CONFIRMATION_PENDING",tree.layoutString("activePackage"),root?.layoutString("packageName"),
            !tree.optBoolean("truncated") && ((tree.optString("status")=="ok" && tree.optJSONArray("readErrors")?.length()==0) || semanticReadable),
            tree.optBoolean("screenInteractive",false),tree.optBoolean("locked",true),display,bounds,trusted,obstruction,
            nowMs,minFrameMs,reason,m1?.layoutString("observationId"),evidence,detached,
            JSONObject(windows.toString()),root?.takeIf {it.has("windowId")}?.optInt("windowId"),
            bitmapExperience && guidanceRole.marker=="PRESENT" && guidanceRole.reason=="HUD_DISTANCE_MISSING" &&
                guidanceRole.partialNavigation?.road?.matches(Regex("^(?:请先行驶到|请行驶到|请驶向|驶向).+"))==true,
            present,navigationReason,bitmapExperience,m1?.optBoolean("navigationSessionActive")==true,
            // 到达语义只取「已过窗口策略」的那一份解析结果：present 要求导航窗口被确认，
            // parsed.navigation 的 road 已被 MobileSemanticWindowPolicy 的遮挡检查清空过。
            // 不从 guidanceRole 取，因为它在 tree 缺 windowContext 时会回退到未加策略的解析。
            guidanceRoad = if(bitmapExperience && present)
                parsed.navigation?.road?.trim()?.takeIf {it.isNotEmpty()} else null)
    }
}
internal fun visualOwner(j:JSONObject?):SourceToken?=j?.takeIf {it.has("instanceId") && it.has("source") && it.has("generation")}
    ?.let {SourceToken(it.optString("instanceId"),it.optString("source"),it.optLong("generation"))}
internal fun visualRect(a:JSONArray?):VisualRect? {
    if(a?.length()!=4)return null
    val v=(0..3).map {a.optDouble(it)}
    if(v.any {!it.isFinite() || it!=it.toInt().toDouble()})return null
    return VisualRect(v[0].toInt(),v[1].toInt(),v[2].toInt(),v[3].toInt()).takeIf {it.width>0 && it.height>0}
}
