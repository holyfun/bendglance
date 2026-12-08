package dev.motonav.bridge
import org.json.JSONObject

/** Only current-tree geometry. No lifecycle, visual class, fixed semantic path or publication. */
internal object CriticalRegionResolver {
    fun m2c(tree:JSONObject,parsed:MobileParseResult,viewport:LayoutRect,roi:VisualRect):List<CriticalRegion>? {
        if(parsed.marker !in setOf("PRESENT","OCCLUDED") || tree.optBoolean("truncated"))return null
        if(parsed.reason in setOf("HUD_TARGET_AMBIGUOUS","HUD_DISTANCE_AMBIGUOUS"))return null
        val errors=parsed.health.readErrors
        if(errors.isNotEmpty() && (!parsed.accepted || errors!=parsed.degradedReadErrors))return null
        val r=LayoutRect(roi.left.toDouble(),roi.top.toDouble(),roi.right.toDouble(),roi.bottom.toDouble())
        if(!viewport.contains(r))return null
        return listOf(CriticalRegion("MANEUVER_ROI",r,"FROZEN_NATIVE_ROI"))
    }
    fun m2a(measured:LayoutMeasurement):List<CriticalRegion>? {
        val top=measured.topWide ?: return null;val footer=measured.footer ?: return null
        return listOf(CriticalRegion("TOP_LAYOUT_BRANCH",top,"CURRENT_SELECTED_VISUAL_BRANCH"),
            CriticalRegion("NAV_EXIT_MARKER",footer,"CURRENT_UNIQUE_EXIT_CONTROL"))
    }
    private data class Node(val raw:JSONObject,val rect:LayoutRect,val path:String) {
        val text get()=raw.layoutString("text")
    }
    fun m2b(tree:JSONObject,parsed:MobileParseResult,viewport:LayoutRect,roi:VisualRect):List<CriticalRegion>? {
        if(!parsed.accepted || parsed.marker!="PRESENT" || tree.optString("status")!="ok" || tree.optBoolean("truncated") ||
            tree.optJSONArray("readErrors")?.length()!=0)return null
        val root=tree.optJSONObject("root") ?: return null
        val nodes=mutableListOf<Node>();var invalid=false;var visited=0
        fun walk(n:JSONObject,path:String,depth:Int) {
            if(depth>80 || ++visited>10000) {invalid=true;return}
            if(n.optBoolean("visibleToUser") && n.layoutString("packageName")==AmapProbeCodec.PACKAGE)
                LayoutRect.read(n.optJSONArray("boundsInScreen"))?.clip(viewport)?.let {nodes.add(Node(n,it,path))}
            val children=n.optJSONArray("children") ?: return
            for(i in 0 until children.length())children.optJSONObject(i)?.let {walk(it,"$path/$i",depth+1)}
        }
        walk(root,"0",0);if(invalid)return null
        val marker=nodes.singleOrNull {it.raw.layoutString("contentDescription")=="退出导航按钮" && it.raw.optBoolean("clickable")} ?: return null
        fun overlap(a:Node,b:Node)=(minOf(a.rect.bottom,b.rect.bottom)-maxOf(a.rect.top,b.rect.top)).coerceAtLeast(0.0)/minOf(a.rect.height,b.rect.height)
        fun common(a:String,b:String)=a.split('/').zip(b.split('/')).takeWhile {it.first==it.second}.joinToString("/") {it.first}
        val following=nodes.filter {it.text=="随后"}
        val distance=mutableListOf<List<Node>>()
        if(parsed.distanceKind=="NOW")nodes.filter {it.text=="现在"}.forEach {distance.add(listOf(it))}
        else {
            val match=Regex("^(\\d+(?:\\.\\d+)?)(km|m|公里|米)$").matchEntire(parsed.distanceText.orEmpty()) ?: return null
            for(u in nodes.filter {it.text==match.groupValues[2]})for(n in nodes.filter {it.text==match.groupValues[1]}) {
                if(n.rect.right<=u.rect.left && u.rect.left-n.rect.right<=maxOf(n.rect.height,u.rect.height) && overlap(n,u)>=.45 &&
                    following.none {it.rect.left<=n.rect.left && overlap(it,n)>=.45})distance.add(listOf(n,u))
            }
        }
        val pair=distance.singleOrNull() ?: return null;val anchor=pair.last()
        val target=nodes.filter {n->n.text==parsed.navigation?.road && n.rect.left>=anchor.rect.right && overlap(n,anchor)>=.45 &&
            following.none {tag->overlap(tag,anchor)>=.45 && common(n.path,tag.path).length>common(anchor.path,tag.path).length}}
            .singleOrNull() ?: return null
        val textNodes=pair+target
        val hud=LayoutRect(textNodes.minOf {it.rect.left},textNodes.minOf {it.rect.top},textNodes.maxOf {it.rect.right},textNodes.maxOf {it.rect.bottom})
        val r=LayoutRect(roi.left.toDouble(),roi.top.toDouble(),roi.right.toDouble(),roi.bottom.toDouble())
        if(!viewport.contains(r))return null
        return listOf(CriticalRegion("MANEUVER_ROI",r,"FROZEN_NATIVE_ROI"),CriticalRegion("HUD_DISTANCE_TARGET",hud,"CURRENT_UNIQUE_PRIMARY_TEXT_PAIR"),
            CriticalRegion("NAV_EXIT_MARKER",marker.rect,"CURRENT_UNIQUE_EXIT_CONTROL"))
    }
}
