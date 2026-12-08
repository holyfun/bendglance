package dev.motonav.bridge

import org.json.JSONArray
import org.json.JSONObject

/** One visible node projected to the fields a scene contract may use. No package exemption. */
internal data class SceneNode(val text: String?, val description: String?, val clickable: Boolean,
    val rect: LayoutRect?, val path: String)

internal enum class SceneControlRole(val id: String) {
    EXIT_NAVIGATION("EXIT_NAVIGATION"),
    SIMULATION_PAUSE("SIMULATION_PAUSE"),
    SIMULATION_SPEED("SIMULATION_SPEED"),
    OVERVIEW("OVERVIEW")
}

data class SceneControl(val role: String, val identity: String, val text: String?, val description: String?,
    private val bounds: List<Double>?, val path: String) {
    internal fun rect(): LayoutRect? = bounds?.takeIf { it.size == 4 }?.let { LayoutRect(it[0], it[1], it[2], it[3]) }
    fun json(): JSONObject = JSONObject().put("role", role).put("identity", identity)
        .put("text", text ?: JSONObject.NULL).put("contentDescription", description ?: JSONObject.NULL)
        .put("path", path).put("bounds", bounds?.let { JSONArray(it) } ?: JSONObject.NULL)
}

/**
 * Candidate evidence for "is a navigation scene on screen", per declared mode.
 *
 * Motorcycle keeps the production contract untouched: one clickable exit control whose
 * `contentDescription` is `退出导航按钮`. Its evidence is descriptive only, because the existing
 * adapter logic (covered marker, unique marker, unreadable branch) stays authoritative.
 *
 * Driving simulation first uses its transport-bar contract: the exit control carries
 * `text="退出"` and must share the physical bottom row with pause/resume or speed. A single
 * `text="退出"` is never enough. Some Amap builds keep the ordinary navigation footer instead;
 * only when that transport bar is absent, simulation may use the same unique, bottom-positioned
 * current exit control as motorcycle mode. Its evidence keeps the declared simulation mode.
 */
internal object NavigationSceneContract {
    const val EXIT_DESCRIPTION = "退出导航按钮"
    val EXIT_TEXTS = setOf("退出")
    val PAUSE_TEXTS = setOf("暂停", "继续")
    val SPEED_TEXTS = setOf("低速", "中速", "高速", "慢速")
    val OVERVIEW_TEXTS = setOf("全览")
    /** Footer band measured on K40: the exit control centre sits at 0.926 of viewport height in both modes. */
    const val FOOTER_BAND_MIN_RATIO = .85
    /** Two controls share one physical bar only when their bounds agree within 2% of viewport height. */
    const val ROW_TOLERANCE_RATIO = .02
    /** A footer button, not a full-width banner whose text happens to be 退出. */
    const val MAX_EXIT_WIDTH_RATIO = .40
    /**
     * K40 measurement: the simulation transport bar reports bounds down to 2334 while the system
     * gesture bar starts at 2332, so a 2 px sliver crosses the legacy 1 px edge-bar tolerance.
     * 2% of viewport height (48 px) bounds the allowance for a small system bar only.
     */
    const val SYSTEM_BAR_OVERLAP_RATIO = .02

    fun project(node: JSONObject, path: String = ""): SceneNode = SceneNode(node.layoutString("text"),
        node.layoutString("contentDescription"), node.optBoolean("clickable"),
        LayoutRect.read(node.optJSONArray("boundsInScreen")), node.layoutString("path") ?: path)

    fun exitControls(mode: NavigationMode, nodes: List<SceneNode>, viewport: LayoutRect): List<SceneControl> =
        when (mode) {
            NavigationMode.MOTORCYCLE_REAL, NavigationMode.DRIVING_REAL ->
                nodes.filter { it.description == EXIT_DESCRIPTION && it.clickable }
                    .map { control(SceneControlRole.EXIT_NAVIGATION, "CONTENT_DESCRIPTION", it) }
            NavigationMode.DRIVING_SIMULATION -> simulationDecision(nodes, viewport).exits
            NavigationMode.UNKNOWN -> emptyList()
        }

    fun evidence(mode: NavigationMode, nodes: List<SceneNode>, viewport: LayoutRect): NavigationSceneEvidence {
        val families = mutableListOf<String>()
        val required = mutableListOf<String>()
        val bounds = listOf(viewport.left, viewport.top, viewport.right, viewport.bottom)
        when (mode) {
            NavigationMode.MOTORCYCLE_REAL, NavigationMode.DRIVING_REAL -> {
                val exits = exitControls(mode, nodes, viewport)
                families.add("EXIT_CONTROL_CURRENT_CONTENT_DESCRIPTION")
                required.add("EXIT_CONTROL_CURRENT_CONTENT_DESCRIPTION")
                return NavigationSceneEvidence(mode, "exit-control-content-description-v1", "DESCRIPTIVE_ONLY",
                    if (exits.size == 1) "EXIT_CONTROL_UNIQUE" else if (exits.isEmpty()) "EXIT_CONTROL_MISSING" else "EXIT_CONTROL_AMBIGUOUS",
                    families, required, exits, emptyList(), emptyList(), emptyList(), bounds)
            }
            NavigationMode.DRIVING_SIMULATION -> {
                val evidence = simulationDecision(nodes, viewport)
                return NavigationSceneEvidence(mode, evidence.contract, evidence.decision, evidence.reason,
                    evidence.families, evidence.required, evidence.exits, evidence.pauses, evidence.speeds,
                    evidence.overviews, bounds)
            }
            NavigationMode.UNKNOWN -> {
                required.add("DECLARED_MODE")
                return NavigationSceneEvidence(mode, "none", "NAV_SCENE_REJECTED", "MODE_UNDECLARED",
                    families, required, emptyList(), emptyList(), emptyList(), emptyList(), bounds)
            }
        }
    }

    /** A live transport bar selects its own contract for the paired card producer only. */
    fun cardEvidence(declared: NavigationMode, nodes: List<SceneNode>, viewport: LayoutRect): NavigationSceneEvidence {
        if (declared == NavigationMode.UNKNOWN || nodes.none { it.clickable && it.text in EXIT_TEXTS }) {
            return evidence(declared, nodes, viewport)
        }
        val simulation = evidence(NavigationMode.DRIVING_SIMULATION, nodes, viewport)
        if (simulation.exits.any { it.identity == "FOOTER_TEXT" }) {
            val exits = simulation.exitPaths()
            if (nodes.any { it.clickable && it.description == EXIT_DESCRIPTION && it.path !in exits }) {
                return simulation.copy(decision = "NAV_SCENE_REJECTED", reason = "NAV_EXIT_CONTROLS_CONFLICT")
            }
            // An ambiguous bar must not fall through to a different exit contract.
            if (simulation.confirmed || simulation.exits.size > 1) return simulation
        }
        return if (declared == NavigationMode.DRIVING_SIMULATION) simulation else evidence(declared, nodes, viewport)
    }

    private data class Bar(val exits: List<SceneControl>, val pauses: List<SceneControl>,
        val speeds: List<SceneControl>, val overviews: List<SceneControl>)

    private data class SimulationDecision(val contract: String, val decision: String, val reason: String,
        val families: List<String>, val required: List<String>, val exits: List<SceneControl>,
        val pauses: List<SceneControl>, val speeds: List<SceneControl>, val overviews: List<SceneControl>)

    /**
     * A transport bar is the strongest simulation signal. Some Amap builds expose the ordinary
     * navigation footer during simulation instead, with the same unique current exit control as
     * motorcycle mode. Accept that bounded footer only when the transport bar is absent.
     */
    private fun simulationDecision(nodes: List<SceneNode>, viewport: LayoutRect): SimulationDecision {
        val bar = simulatedBar(nodes, viewport)
        if (bar.exits.isNotEmpty()) {
            val families = buildList {
                add("EXIT_CONTROL_FOOTER_TEXT")
                if (bar.pauses.isNotEmpty()) add("SIMULATION_PAUSE_CONTROL")
                if (bar.speeds.isNotEmpty()) add("SIMULATION_SPEED_CONTROL")
                if (bar.overviews.isNotEmpty()) add("OVERVIEW_CONTROL")
            }
            val required = listOf("EXIT_CONTROL_FOOTER_TEXT", "SIMULATION_TRANSPORT_CONTROL")
            val transport = bar.pauses.isNotEmpty() || bar.speeds.isNotEmpty()
            val decision: Pair<String, String> = when {
                bar.exits.size > 1 -> "NAV_SCENE_REJECTED" to "SIMULATION_EXIT_CONTROL_AMBIGUOUS"
                !transport -> "NAV_SCENE_REJECTED" to "SIMULATION_TRANSPORT_CONTROL_MISSING"
                else -> "NAV_SCENE_CONFIRMED" to "SIMULATION_BAR_COMBINED_EVIDENCE"
            }
            return SimulationDecision("driving-simulation-combined-v1", decision.first, decision.second,
                families, required, bar.exits, bar.pauses, bar.speeds, bar.overviews)
        }

        val footerBand = viewport.top + viewport.height * FOOTER_BAND_MIN_RATIO
        val maxExitWidth = viewport.width * MAX_EXIT_WIDTH_RATIO
        val exits = nodes.filter { node ->
            node.description == EXIT_DESCRIPTION && node.clickable && node.rect != null &&
                node.rect.centerY >= footerBand && node.rect.width <= maxExitWidth
        }.map { control(SceneControlRole.EXIT_NAVIGATION, "CONTENT_DESCRIPTION", it) }
        val families = if (exits.isEmpty()) emptyList()
            else listOf("EXIT_CONTROL_CURRENT_CONTENT_DESCRIPTION")
        val required = listOf("EXIT_CONTROL_CURRENT_CONTENT_DESCRIPTION")
        val decision: Pair<String, String> = when {
            exits.isEmpty() -> "NAV_SCENE_REJECTED" to "SIMULATION_EXIT_CONTROL_MISSING"
            exits.size > 1 -> "NAV_SCENE_REJECTED" to "SIMULATION_EXIT_CONTROL_AMBIGUOUS"
            else -> "NAV_SCENE_CONFIRMED" to "SIMULATION_CONTENT_DESCRIPTION_FALLBACK"
        }
        return SimulationDecision("driving-simulation-content-description-fallback-v1",
            decision.first, decision.second, families, required, exits,
            bar.pauses, bar.speeds, bar.overviews)
    }

    /** Simulation transport bar: exit plus at least one transport control on the same bottom row. */
    private fun simulatedBar(nodes: List<SceneNode>, viewport: LayoutRect): Bar {
        val band = viewport.top + viewport.height * FOOTER_BAND_MIN_RATIO
        val tolerance = viewport.height * ROW_TOLERANCE_RATIO
        val maxWidth = viewport.width * MAX_EXIT_WIDTH_RATIO
        val located = nodes.filter { it.clickable && it.rect != null && it.rect.centerY >= band }
        val exits = located.filter { it.text in EXIT_TEXTS && it.rect!!.width <= maxWidth }
            .map { control(SceneControlRole.EXIT_NAVIGATION, "FOOTER_TEXT", it) }
        fun sameBar(candidate: SceneControl): Boolean = exits.any { exit ->
            val a = exit.rect() ?: return@any false
            val b = candidate.rect() ?: return@any false
            kotlin.math.abs(a.top - b.top) <= tolerance && kotlin.math.abs(a.bottom - b.bottom) <= tolerance &&
                b.left >= a.right && kotlin.math.abs(a.centerY - b.centerY) <= tolerance
        }
        fun role(texts: Set<String>, role: SceneControlRole) = located
            .filter { it.text in texts }.map { control(role, "FOOTER_TEXT", it) }.filter(::sameBar)
        return Bar(exits, role(PAUSE_TEXTS, SceneControlRole.SIMULATION_PAUSE),
            role(SPEED_TEXTS, SceneControlRole.SIMULATION_SPEED),
            role(OVERVIEW_TEXTS, SceneControlRole.OVERVIEW))
    }

    private fun control(role: SceneControlRole, identity: String, node: SceneNode) =
        SceneControl(role.id, identity, node.text, node.description,
            node.rect?.let { listOf(it.left, it.top, it.right, it.bottom) }, node.path)
}

data class NavigationSceneEvidence(val mode: NavigationMode, val contract: String, val decision: String,
    val reason: String, val families: List<String>, val required: List<String>,
    val exits: List<SceneControl>, val pauses: List<SceneControl>, val speeds: List<SceneControl>,
    val overviews: List<SceneControl>, private val viewportBounds: List<Double>,
    val guidanceFamilies: List<String> = emptyList()) {

    val confirmed get() = decision == "NAV_SCENE_CONFIRMED"
    fun exitPaths(): Set<String> = exits.map { it.path }.toSet()
    internal fun exitRect(): LayoutRect? = exits.firstOrNull()?.rect()

    fun json(): JSONObject {
        fun list(items: List<SceneControl>) = JSONArray().also { array -> items.forEach { array.put(it.json()) } }
        val rect = exitRect()
        val height = viewportBounds[3] - viewportBounds[1]
        return JSONObject().put("schema", "navigation-scene-evidence-v1")
            .put("navigationMode", mode.id).put("testEnv", mode.testEnv ?: JSONObject.NULL)
            .put("contract", contract).put("decision", decision).put("reason", reason)
            .put("families", JSONArray(families)).put("requiredFamilies", JSONArray(required))
            .put("guidanceFamilies", JSONArray(guidanceFamilies))
            .put("exitControls", list(exits)).put("pauseControls", list(pauses))
            .put("speedControls", list(speeds)).put("overviewControls", list(overviews))
            .put("viewport", JSONArray(viewportBounds))
            .put("footerCenterRatio", if (rect != null && height > 0) (rect.centerY - viewportBounds[1]) / height else JSONObject.NULL)
            .put("combinedEvidenceFamilyCount", if (mode == NavigationMode.DRIVING_SIMULATION)
                listOf(exits.isNotEmpty(), pauses.isNotEmpty() || speeds.isNotEmpty()).count { it } else JSONObject.NULL)
    }
}
