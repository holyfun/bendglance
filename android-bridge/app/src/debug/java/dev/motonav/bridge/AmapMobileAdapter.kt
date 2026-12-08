package dev.motonav.bridge

import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode

data class MobileRootHealth(val rootSource: String, val packageName: String?, val status: String,
    val truncated: Boolean, val readErrors: List<String>, val screenInteractive: Boolean, val locked: Boolean,
    val activePackage: String? = null, val trigger: String? = null, val externalWindowPresent:Boolean=false)
data class MobileParseResult(val observationId: String, val marker: String, val accepted: Boolean,
    val reason: String, val navigation: Navigation?, val distanceKind: String, val distanceText: String?,
    val etaText: String?, val health: MobileRootHealth, val degradedReadErrors: List<String> = emptyList(),
    val partialNavigation: Navigation? = null, val semanticRegions:Map<String,List<VisualRect>> = emptyMap(),
    val windowDiagnostics:JSONObject? = null, val mode:NavigationMode = NavigationMode.MOTORCYCLE_REAL,
    val scene:NavigationSceneEvidence? = null, val semanticPaths:Map<String,List<String>> = emptyMap(),
    val capturedElapsedMs:Long? = null)

/** Debug-only text adapter. It does not publish wire snapshots or own BLE. */
object AmapMobileAdapter {
    private data class Node(val raw: JSONObject, val path: String) {
        val text = raw.nullString("text")
        val bounds = raw.optJSONArray("boundsInScreen")
        val left get() = bounds?.optInt(0) ?: 0
        val top get() = bounds?.optInt(1) ?: 0
        val right get() = bounds?.optInt(2) ?: 0
        val bottom get() = bounds?.optInt(3) ?: 0
        val height get() = bottom - top
        val located get() = bounds?.length() == 4 && right > left && height > 0
    }
    private data class Distance(val number: Node?, val anchor: Node, val meters: Int?, val text: String, val kind: String)
    fun parse(tree: JSONObject, mode: NavigationMode = NavigationRunContext.declared(),
              visualOwner: SourceToken? = null): MobileParseResult {
        val parsed = parseRaw(tree, mode, AidlVisualFusionRuntime.acceptsVisualOwner(visualOwner))
        return MobileSemanticWindowPolicy.apply(tree, parsed, parsed.mode)
    }

    private fun parseRaw(tree: JSONObject, declared: NavigationMode, fusedCard: Boolean): MobileParseResult {
        var mode = declared
        val root = tree.optJSONObject("root")
        val errors = tree.optJSONArray("readErrors")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()
        val health = MobileRootHealth(tree.optString("rootSource", "none"), root?.nullString("packageName"),
            tree.optString("status", "partial"), tree.optBoolean("truncated"), errors,
            tree.optBoolean("screenInteractive", false), tree.optBoolean("locked", true),
            tree.nullString("activePackage"), tree.nullString("trigger"))
        var markerOccluded=false
        var scene:NavigationSceneEvidence?=null
        var startingGuidance: Navigation? = null
        val regions=linkedMapOf<String,List<VisualRect>>()
        val paths=linkedMapOf<String,List<String>>()
        fun region(key:String,items:List<Node>) {
            val bounds=items.mapNotNull {visualRect(it.bounds)}
            if(bounds.size==items.size && bounds.isNotEmpty()){regions[key]=bounds;paths[key]=items.map{it.path}}
        }
        fun result(marker: String, reason: String, nav: Navigation? = null, distance: Distance? = null,
            eta: String? = null, degraded: List<String> = emptyList()) =
            MobileParseResult(tree.optString("snapshotId"), if(marker=="PRESENT" && markerOccluded)"OCCLUDED" else marker,
                reason in setOf("ACCEPTED", "ACCEPTED_DEGRADED_NONCRITICAL_GRAPHICS_READ_ERROR"), reason, nav,
                distance?.kind ?: "UNKNOWN", distance?.text, eta, health, degraded,
                if (marker == "PRESENT" && reason in setOf("HUD_DISTANCE_MISSING", "HUD_TARGET_MISSING", "HUD_TARGET_AMBIGUOUS"))
                    startingGuidance?.copy(nextDistance=distance?.meters) ?: distance?.let { Navigation(nextDistance=it.meters) }
                else null, regions.toMap(), null, mode, scene, paths.toMap(),
                tree.optLong("elapsedRealtimeMs").takeIf { it > 0 })
        if (root == null) return result("INDETERMINATE", "NO_AMAP_ROOT")
        if (health.packageName != AmapProbeCodec.PACKAGE) return result("INDETERMINATE", "ROOT_PACKAGE_MISMATCH")
        if (health.rootSource != "activeWindow" && !MobileNavigationWindow.confirmed(tree)) return result("INDETERMINATE", "ROOT_NOT_ACTIVE")
        if (!tree.has("screenInteractive") || !tree.has("locked")) return result("INDETERMINATE", "UI_CONTEXT_UNCONFIRMED")
        if (!health.screenInteractive || health.locked) return result("INDETERMINATE", "UI_UNAVAILABLE")
        if (health.truncated) return result("INDETERMINATE", "TREE_TRUNCATED")
        val nodes = mutableListOf<Node>()
        var limit = false
        fun walk(raw: JSONObject, path: String, depth: Int) {
            if (depth > 80 || nodes.size >= 10000) { limit = true; return }
            nodes.add(Node(raw, path))
            val children = raw.optJSONArray("children") ?: return
            for (i in 0 until children.length()) children.optJSONObject(i)?.let { walk(it, "$path/$i", depth + 1) }
        }
        walk(root, "0", 0)
        if (limit) return result("INDETERMINATE", "TREE_TRAVERSAL_LIMIT")
        val visible = nodes.filter { it.raw.optBoolean("visibleToUser") && it.raw.nullString("packageName") == AmapProbeCodec.PACKAGE }
        val texts = visible.filter { !it.text.isNullOrBlank() }
        val viewport=LayoutRect.read(tree.optJSONObject("windowContext")?.optJSONArray("displayBounds"))
            ?: LayoutRect.read(root.optJSONArray("boundsInScreen"))
        val sceneNodes=visible.map { NavigationSceneContract.project(it.raw,it.path) }
        if (viewport != null) {
            scene = if (fusedCard) NavigationSceneContract.cardEvidence(declared, sceneNodes, viewport)
                else NavigationSceneContract.evidence(declared, sceneNodes, viewport)
            mode = scene.mode
        }
        val edgePolicy=edgeBarPolicyFor(mode,viewport)
        val visibleMarkers=if(mode==NavigationMode.DRIVING_SIMULATION && scene!=null){
            val paths=scene.exitPaths()
            visible.filter { it.path in paths }
        } else visible.filter {it.raw.nullString("contentDescription")=="退出导航按钮" && it.raw.optBoolean("clickable")}
        // A currently readable exit control hidden by a geometrically proven overlay is presence
        // evidence for capabilities, never sufficient evidence to START a navigation session.
        val coveredMarkers=if(visibleMarkers.isEmpty() && mode!=NavigationMode.DRIVING_SIMULATION)nodes.filter {n->
            n.raw.nullString("packageName")==AmapProbeCodec.PACKAGE && n.raw.nullString("contentDescription")=="退出导航按钮" &&
                n.raw.optBoolean("clickable") && LayoutRect.read(n.bounds)?.let {r->
                    MobileNavigationWindow.check(tree,listOf(CriticalRegion("NAV_EXIT_MARKER",r,"CURRENT_CONTROL")),edgePolicy)
                        ?.reason=="WINDOW_CRITICAL_REGION_OCCLUDED"
                }==true
        } else emptyList()
        markerOccluded=visibleMarkers.isEmpty() && coveredMarkers.size==1
        val markers=if(markerOccluded)coveredMarkers else visibleMarkers
        if(markers.size==1) {
            val gate=LayoutRect.read(markers.single().bounds)?.let {r->
                MobileNavigationWindow.check(tree,listOf(CriticalRegion("NAV_EXIT_MARKER",r,"CURRENT_CONTROL")),edgePolicy)}
            if(gate?.reason=="WINDOW_CRITICAL_REGION_OCCLUDED")markerOccluded=true
            else if(gate!=null && !gate.eligible)return result("INDETERMINATE","NAV_MARKER_WINDOW_UNCONFIRMED")
        }
        fun actionable(n: Node) = visible.any { a -> a.raw.optBoolean("clickable") &&
            (n.path == a.path || n.path.startsWith("${a.path}/")) }
        if (texts.any { it.text == "退出导航" && actionable(it) } &&
            texts.any { it.text == "取消" && actionable(it) }) return result("INDETERMINATE", "NAV_CONFIRMATION_PENDING")
        // A footer 退出 alone is not a navigation scene: report the missing family, never claim
        // route end and never start a session on partial evidence.
        if (mode==NavigationMode.DRIVING_SIMULATION && scene!=null && !scene.confirmed && scene.exits.isNotEmpty())
            return result("INDETERMINATE", scene.reason)
        if (markers.isEmpty()) return result("ABSENT", "NAV_MARKER_MISSING")
        if (markers.size != 1 || unreadable(markers.single().path, errors)) return result("INDETERMINATE", "NAV_MARKER_UNREADABLE")

        // Startup target is explicit current guidance text, never a guessed road from the map/footer.
        val startup = texts.filter { n -> n.located && n.top >= nodes.first().top &&
            n.bottom <= nodes.first().top + nodes.first().height * .20 &&
            n.text.orEmpty().matches(Regex("^(?:请先行驶到|请行驶到|请驶向|驶向).+")) }
        startup.singleOrNull()?.takeUnless { unreadable(it.path, errors) }?.let {
            startingGuidance = Navigation(road=it.text);region("road",listOf(it))
        }

        val following = texts.filter { it.text == "随后" && it.located }
        fun secondary(n: Node, anchor: Node): Boolean = following.any { tag ->
            overlap(tag, anchor) >= 0.45 && common(n.path, tag.path).length > common(anchor.path, tag.path).length
        }
        val distances = mutableListOf<Distance>()
        for (unit in texts.filter { it.text in setOf("m", "km", "米", "公里") && it.located }) {
            val numbers = texts.filter { n -> n.text?.matches(Regex("\\d+(?:\\.\\d+)?")) == true && n.located &&
                n.right <= unit.left && unit.left - n.right <= maxOf(n.height, unit.height) && overlap(n, unit) >= .45 }
            for (number in numbers) {
                val base = common(number.path, unit.path)
                if (base == "0" || unreadable(base, errors)) continue
                if (following.any { it.left <= number.left && overlap(it, number) >= .45 }) continue
                val raw = number.text + unit.text
                val meters = meters(raw) ?: continue
                distances.add(Distance(number, unit, meters, raw, "NUMERIC"))
            }
        }
        texts.filter { it.text == "现在" && it.located && !unreadable(it.path, errors) }.forEach {
            distances.add(Distance(null, it, null, "现在", "NOW"))
        }
        if (distances.isEmpty()) return result("PRESENT", "HUD_DISTANCE_MISSING")
        if (distances.size != 1) return result("PRESENT", "HUD_DISTANCE_AMBIGUOUS")
        val distance = distances.single()
        region("nextDistance",listOfNotNull(distance.number,distance.anchor))
        val anchor = distance.anchor
        val excluded = setOf("随后", "现在", "北斗车道级", "隧道车道定位中", "m", "km", "米", "公里")
        val targets = texts.filter { n -> n.located && n.text !in excluded &&
            n.text?.matches(Regex("\\d+(?:\\.\\d+)?")) != true && !n.text.orEmpty().contains('<') &&
            n.left >= anchor.right && overlap(n, anchor) >= .45 && !secondary(n, anchor) &&
            common(n.path, anchor.path) != "0" }
        val firstLeft = targets.minOfOrNull { it.left } ?: return result("PRESENT", "HUD_TARGET_MISSING", distance = distance)
        val nearest = targets.filter { it.left == firstLeft }
        if (nearest.size != 1) return result("PRESENT", "HUD_TARGET_AMBIGUOUS", distance = distance)
        val target = nearest.single()
        if (targets.any { it !== target && it.left < target.right && it.right > target.left })
            return result("PRESENT", "HUD_TARGET_AMBIGUOUS", distance = distance)
        region("road",listOf(target))
        val hudPath = common(target.path, anchor.path)
        val hudErrors = errors.filter { unreadable(hudPath, listOf(it)) }
        val required = listOfNotNull(markers.single(), distance.number, anchor, target)
        if (hudErrors.any { !provenGraphicsError(it, hudPath, required, nodes) })
            return result("PRESENT", "HUD_BRANCH_UNREADABLE", distance = distance)

        val rich = texts.filter { it.text.orEmpty().contains("<font", ignoreCase = true) }
        val times = rich.mapNotNull { seconds(plain(it.text!!)) }
        val remains = rich.mapNotNull { meters(plain(it.text!!)) }
        val etaNodes = texts.filter { it.text?.matches(Regex("(?:[01]?\\d|2[0-3]):[0-5]\\d")) == true }
        val eta = etaNodes.singleOrNull()?.let { clock ->
            val row = texts.filter { n -> overlap(n, clock) >= .45 && common(n.path, clock.path) != "0" &&
                (n === clock || n.text in setOf("上午", "下午", "晚上", "凌晨", "次日", "到达")) }
            if (row.none { it.text == "到达" }) null else row.sortedBy { it.left }.joinToString("") { it.text!! }
        }
        if(times.size==1)region("remainTime",rich.filter {seconds(plain(it.text!!))!=null})
        if(remains.size==1)region("remainDistance",rich.filter {meters(plain(it.text!!))!=null})
        if(eta!=null)region("eta",etaNodes)
        scene=scene?.copy(guidanceFamilies=buildList {
            if(distance.meters!=null)add("HUD_DISTANCE")
            add("HUD_TARGET")
            if(times.size==1)add("HUD_REMAIN_TIME")
            if(remains.size==1)add("HUD_REMAIN_DISTANCE")
            if(eta!=null)add("HUD_ETA")
        })
        val nav = Navigation(turn = "unknown", nextDistance = distance.meters, road = target.text,
            remainTime = times.singleOrNull(), remainDistance = remains.singleOrNull())
        return result("PRESENT", if (hudErrors.isEmpty()) "ACCEPTED" else
            "ACCEPTED_DEGRADED_NONCRITICAL_GRAPHICS_READ_ERROR", nav, distance, eta, hudErrors)
    }
    /** Current-tree role proof for the two-slot HUD graphics container observed on K40.
     * Paths describe ancestry only; neither child order nor a stored screenshot path identifies the role.
     * An unknown missing branch cannot establish this proof and still rejects the observation.
     */
    private fun provenGraphicsError(message: String, hudPath: String, required: List<Node>, nodes: List<Node>): Boolean {
        val errorPath = Regex("^(0(?:/\\d+)*)(?=\\s|:|$)").find(message)?.groupValues?.get(1) ?: return false
        val parentPath = errorPath.substringBeforeLast('/', "")
        val parent = nodes.firstOrNull { it.path == parentPath } ?: return false
        if (parentPath.substringBeforeLast('/', "") != hudPath) return false
        if (required.any { it.path == parentPath || it.path.startsWith("$parentPath/") || parentPath.startsWith("${it.path}/") }) return false
        fun nonsemantic(raw: JSONObject) = raw.nullString("packageName") == AmapProbeCodec.PACKAGE &&
            raw.optBoolean("visibleToUser") && !raw.optBoolean("clickable", true) &&
            raw.nullString("text").isNullOrBlank() && raw.nullString("contentDescription").isNullOrBlank() &&
            raw.nullString("viewIdResourceName").isNullOrBlank()
        if (parent.raw.nullString("className") != "android.widget.FrameLayout" || !nonsemantic(parent.raw) || !parent.located) return false
        val fields = required.filter { it.path.startsWith("$hudPath/") }
        if (fields.isEmpty() || fields.any { !it.located || it.left < parent.left || it.top < parent.top ||
                it.right > parent.right || it.bottom > parent.bottom }) return false
        val children = parent.raw.optJSONArray("children") ?: return false
        if (parent.raw.optInt("childCount", -1) != 2 || children.length() != 2) return false
        val missing = (0 until children.length()).filter { children.isNull(it) }
        if (missing.size != 1 || errorPath != "$parentPath/${missing.single()}") return false
        return (0 until children.length()).filter { !children.isNull(it) }.all { index ->
            val raw = children.optJSONObject(index) ?: return@all false
            val child = Node(raw, "$parentPath/$index")
            raw.nullString("className") == "android.widget.ImageView" && nonsemantic(raw) &&
                raw.optInt("childCount", -1) == 0 && raw.optJSONArray("children")?.length() == 0 &&
                child.located && child.left >= parent.left && child.top >= parent.top &&
                child.right <= parent.right && child.bottom <= parent.bottom
        }
    }
    private fun overlap(a: Node, b: Node): Double = if (!a.located || !b.located) 0.0 else
        (minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)).coerceAtLeast(0).toDouble() / minOf(a.height, b.height)
    private fun common(a: String, b: String): String = a.split('/').zip(b.split('/')).takeWhile { it.first == it.second }.joinToString("/") { it.first }
    private fun unreadable(path: String, errors: List<String>): Boolean = errors.any { message ->
        val errorPath = Regex("^(0(?:/\\d+)*)").find(message)?.value
        errorPath == null || errorPath == path || errorPath.startsWith("$path/") || path.startsWith("$errorPath/")
    }
    private fun plain(raw: String): String = raw.replace("&apos;", "'").replace("&quot;", "\"")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&").replace("&nbsp;", " ")
        .replace(Regex("<[^>]*>"), "").trim()
    private fun meters(raw: String): Int? {
        val m = Regex("^(\\d+(?:\\.\\d+)?)\\s*(km|m|公里|千米|米)$").matchEntire(raw) ?: return null
        return runCatching { BigDecimal(m.groupValues[1]).multiply(if (m.groupValues[2] in setOf("km", "公里", "千米")) BigDecimal(1000) else BigDecimal.ONE)
            .setScale(0, RoundingMode.HALF_UP).intValueExact().takeIf { it in 0..100000000 } }.getOrNull()
    }
    private fun seconds(raw: String): Int? {
        val m = Regex("^(?:(\\d+)\\s*(?:小时|时))?(?:(\\d+)\\s*(?:分钟|分))?(?:(\\d+)\\s*秒)?$").matchEntire(raw) ?: return null
        if (m.groupValues.drop(1).all { it.isEmpty() }) return null
        return runCatching { (m.groupValues[1].ifEmpty { "0" }.toLong() * 3600 +
            m.groupValues[2].ifEmpty { "0" }.toLong() * 60 + m.groupValues[3].ifEmpty { "0" }.toLong())
            .takeIf { it in 0..604800 }?.toInt() }.getOrNull()
    }
    private fun JSONObject.nullString(key: String): String? = if (isNull(key) || !has(key)) null else optString(key).takeIf { it.isNotEmpty() }
}
