package dev.motonav.bridge

import org.json.JSONArray
import org.json.JSONObject

internal data class LayoutRect(val left:Double,val top:Double,val right:Double,val bottom:Double) {
    val width get()=right-left; val height get()=bottom-top; val area get()=width*height
    val centerY get()=(top+bottom)/2
    fun intersects(other:LayoutRect)=left<other.right && right>other.left && top<other.bottom && bottom>other.top
    fun contains(other:LayoutRect)=left<=other.left && top<=other.top && right>=other.right && bottom>=other.bottom
    fun relative(viewport:LayoutRect)=JSONArray(listOf((left-viewport.left)/viewport.width,(top-viewport.top)/viewport.height,
        width/viewport.width,height/viewport.height))
    fun clip(viewport:LayoutRect)=LayoutRect(maxOf(left,viewport.left),maxOf(top,viewport.top),
        minOf(right,viewport.right),minOf(bottom,viewport.bottom)).takeIf { it.width>0 && it.height>0 }
    companion object {
        fun read(a:JSONArray?):LayoutRect? {
            if (a?.length()!=4) return null
            val v=(0..3).map { a.optDouble(it) }
            if (v.any { !it.isFinite() })return null
            return LayoutRect(v[0],v[1],v[2],v[3]).takeIf { it.width>0 && it.height>0 }
        }
    }
}

internal data class LayoutMeasurement(val values:JSONObject,val footer:LayoutRect?,val topWide:LayoutRect?,val packageConflict:Boolean,
    val footerBasis:String="NAVIGATION_EXIT_CONTROL")

/** Geometry observations only. No paths, fixed child indices, road/distance labels or bitmap access. */
internal object MobileLayoutFeatures {
    fun extract(root:JSONObject,viewport:LayoutRect,config:MobileLayoutConfig,
                mode:NavigationMode=NavigationMode.MOTORCYCLE_REAL):LayoutMeasurement {
        val nodes=mutableListOf<JSONObject>()
        fun walk(n:JSONObject) {
            nodes.add(n);val children=n.optJSONArray("children") ?: return
            for (i in 0 until children.length()) children.optJSONObject(i)?.let(::walk)
        }
        walk(root)
        val visible=nodes.filter { it.optBoolean("visibleToUser") }
        fun rect(n:JSONObject)=LayoutRect.read(n.optJSONArray("boundsInScreen"))?.clip(viewport)
        fun anonymous(n:JSONObject)=n.optBoolean("visibleToUser") && n.optString("className").endsWith("ImageView") &&
            listOf("text","contentDescription","viewIdResourceName").none { !n.layoutString(it).isNullOrBlank() }
        val images=visible.filter(::anonymous)
        val imageRects=images.mapNotNull(::rect)
        val max=imageRects.maxByOrNull { it.area }
        // Motorcycle keeps the production anchor. Simulation uses its own declared-mode footer,
        // verified by the combined scene contract; no threshold is relaxed for either branch.
        val footerBasis:String
        val footer=if(mode==NavigationMode.DRIVING_SIMULATION){
            val scene=NavigationSceneContract.evidence(mode,visible.map{it.let{n->NavigationSceneContract.project(n,"")}},viewport)
            footerBasis=if(scene.confirmed) "SIMULATION_EXIT_CONTROL" else "NONE"
            if(scene.confirmed) scene.exitRect()?.clip(viewport) else null
        } else {
            footerBasis="NAVIGATION_EXIT_CONTROL"
            visible.singleOrNull { it.layoutString("contentDescription")==NavigationSceneContract.EXIT_DESCRIPTION && it.optBoolean("clickable") }?.let(::rect)
        }
        val top=imageRects.filter { it.width/viewport.width>=config.minWideRatio &&
            (it.top-viewport.top)/viewport.height<=config.maxTopRatio && footer!=null && it.bottom<=footer.top }
            .maxByOrNull { it.area }
        // Only a repeated horizontal visual row candidate. A single composite lane image is unresolved,
        // and no lane validity/focus semantics are inferred. Wrapper depths can vary.
        var row:LayoutRect?=null;var rowCount=0
        if (top!=null) for (parent in visible) {
            val childArray=parent.optJSONArray("children") ?: continue
            fun oneImage(n:JSONObject):List<LayoutRect> {
                val own=if(anonymous(n)) listOfNotNull(rect(n)) else emptyList()
                val cs=n.optJSONArray("children") ?: return own
                return own+(0 until cs.length()).flatMap { cs.optJSONObject(it)?.let(::oneImage).orEmpty() }
            }
            val shapes=(0 until childArray.length()).mapNotNull { childArray.optJSONObject(it) }
                .mapNotNull { oneImage(it).singleOrNull() }.filter { top.contains(it) && it.width/it.height>.2 &&
                    it.width/top.width<.3 && it.top>top.top }
            for (anchor in shapes) {
                val group=shapes.filter { kotlin.math.abs(it.centerY-anchor.centerY)<minOf(it.height,anchor.height)*.05 &&
                    kotlin.math.abs(it.height/anchor.height-1)<.05 && kotlin.math.abs(it.width/anchor.width-1)<.05 }
                if (group.size>rowCount && group.size>=2) {
                    rowCount=group.size;row=LayoutRect(group.minOf { it.left },group.minOf { it.top },group.maxOf { it.right },group.maxOf { it.bottom })
                }
            }
        }
        val f=JSONObject().put("navigationMode",mode.id).put("footerBasis",footerBasis)
            .put("visibleNodeCount",visible.size).put("anonymousImageCount",images.size)
            .put("maxVisualAreaRatio",max?.let { it.area/viewport.area } ?: JSONObject.NULL)
            .put("maxVisualRelativeRect",max?.relative(viewport) ?: JSONObject.NULL)
            .put("topWideVisualBranchPresent",top!=null).put("topWideVisualAreaRatio",top?.let { it.area/viewport.area } ?: JSONObject.NULL)
            .put("topWideVisualRelativeRect",top?.relative(viewport) ?: JSONObject.NULL)
            .put("footerRelativePosition",footer?.let { JSONObject().put("basis",footerBasis)
                .put("relativeRect",it.relative(viewport)).put("centerY",(it.centerY-viewport.top)/viewport.height) } ?: JSONObject.NULL)
            .put("laneStripCandidate",JSONObject().put("presence",if(row!=null) true else JSONObject.NULL)
                .put("relativeRect",row?.relative(viewport) ?: JSONObject.NULL).put("repeatedVisualCount",rowCount)
                .put("basis",if(row!=null) "REPEATED_HORIZONTAL_VISUAL_ROW" else "UNRESOLVED_SINGLE_OR_ABSENT")
                .put("laneSemantics","UNKNOWN"))
        return LayoutMeasurement(f,footer,top,visible.any { it.layoutString("packageName")!=AmapProbeCodec.PACKAGE },footerBasis)
    }
}

internal fun JSONObject.layoutString(key:String):String? = if (!has(key) || isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }
