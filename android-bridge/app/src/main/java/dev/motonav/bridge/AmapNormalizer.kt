package dev.motonav.bridge
class AmapNormalizer {
    var displayDecision = DisplayDecision("NAV", "NAV_INACTIVE")
        private set
    private var context = "idle"
    private var navigation: Navigation? = null
    private var navigationAt: Long? = null
    private var lights: List<Light> = emptyList()
    private var lightsAt: Long? = null
    private var theme = "day"
    private data class ActionKey(val icon: Int?, val road: String?, val segment: Int?)
    private var lightActionKey: ActionKey? = null
    private var snapshotSession: String? = null
    private var stableKey: ActionKey? = null
    private var pendingKey: ActionKey? = null
    private var pendingNavigation: Navigation? = null
    private var pendingAt = 0L
    private fun clearLights() { lights = emptyList(); lightsAt = null; lightActionKey = null }
    private fun resetAction() { stableKey = null; pendingKey = null; pendingNavigation = null }
    fun pendingDelayMs(now: Long): Long? = pendingKey?.let { (pendingAt + 250 - now).coerceAtLeast(0) }
    private fun commitAction(key: ActionKey, nav: Navigation) {
        if (stableKey != null && key != stableKey) clearLights()
        navigation = nav; stableKey = key; pendingKey = null; pendingNavigation = null
    }
    fun onBroadcast(type: Int, fields: Map<String, Any?>, now: Long) {
        when (type) {
            10001 -> {
                if (navigationAt?.let { now - it >= 6000 } == true) { resetAction(); clearLights() }
                val icon = AmapFields.integer(fields["NEW_ICON"])?.takeIf { it != 0 } ?: AmapFields.integer(fields["ICON"])
                context = when (AmapFields.integer(fields["TYPE"])) {
                    0, 1 -> "nav"; 2 -> "cruise"
                    else -> if (icon != null && icon != 0) "nav" else context
                    // REFERENCE_ONLY: icon!=0 fallback, for variants that omit TYPE.
                }
                if (context == "nav") {
                    val road = (fields["NEXT_ROAD_NAME"] as? String)?.take(96)
                    val candidate = Navigation(AmapFields.turn(icon),
                        AmapFields.distance(fields["SEG_REMAIN_DIS"], fields["SEG_REMAIN_DIS_AUTO"]), road,
                        AmapFields.nonnegative(fields["CUR_SPEED"], 400),
                        AmapFields.nonnegative(fields["LIMITED_SPEED"], 400)?.takeIf { it > 0 },
                        AmapFields.distance(fields["ROUTE_REMAIN_DIS"], fields["ROUTE_REMAIN_DIS_AUTO"]),
                        AmapFields.duration(fields["ROUTE_REMAIN_TIME"], fields["ROUTE_REMAIN_TIME_AUTO"]))
                    val key = ActionKey(icon, road, AmapFields.integer(fields["CUR_SEG_NUM"]))
                    if (stableKey == null || key == stableKey) commitAction(key, candidate)
                    else {
                        if (key != pendingKey) { pendingKey = key; pendingAt = now; clearLights() }
                        pendingNavigation = candidate
                        // Keep one coherent action while telemetry continues to update.
                        navigation = navigation?.copy(speed = candidate.speed, speedLimit = candidate.speedLimit,
                            remainDistance = candidate.remainDistance, remainTime = candidate.remainTime)
                    }
                } else { navigation = null; resetAction(); clearLights() }
                navigationAt = now
            }
            60073 -> {
                // Only proven navigation-shaped keys are mapped here; cruise lightsData is logged.
                // The array model already supports all directions. A raw cruise adapter is an enhancement.
                if (fields.containsKey("trafficLightStatus")) {
                    lights = listOf(Light(AmapFields.navigationDirection(AmapFields.integer(fields["dir"])),
                        AmapFields.navigationColor(AmapFields.integer(fields["trafficLightStatus"])),
                        AmapFields.nonnegative(fields["redLightCountDownSeconds"], 3600)))
                    lightsAt = now
                    lightActionKey = if (context == "nav" && pendingKey == null) stableKey else null
                } else if (fields.isEmpty() || fields["lightsData"] == "[]") clearLights()
                // Malformed/unrecognized payload never freshens an old light.
            }
            10019 -> when (AmapFields.integer(fields["EXTRA_STATE"])) {
                37 -> theme = "day"; 38 -> theme = "night"
                8, 10 -> {
                    // Lifecycle restart invalidates old light association even when NAV remains valid.
                    clearLights()
                    if (navigationAt == null || now - navigationAt!! >= 6000) {
                        navigation = null
                        resetAction()
                    }
                    context = "nav"; navigationAt = now
                }
                // REFERENCE_ONLY: Auto 2018 protocol p47 defines 25 as cruise announcement exit.
                // It is not navigation end and must not clear an active route. K40 transition pending.
                25 -> if (context == "cruise") clearRoute()
                9, 12, 39 -> clearRoute()
            }
        }
    }
    private fun clearRoute() {
        context = "idle"; navigation = null; clearLights(); navigationAt = null
        resetAction()
    }
    fun snapshot(session: String, seq: Long, now: Long): UnifiedState {
        if (snapshotSession != null && snapshotSession != session) clearLights()
        snapshotSession = session
        val navAge = navigationAt?.let { (now - it).coerceAtLeast(0) }
        val active = navAge != null && navAge < 6000
        if (active && context == "nav" && pendingKey != null && now - pendingAt >= 250)
            commitAction(pendingKey!!, pendingNavigation!!)
        val age = lightsAt?.let { (now - it).coerceAtLeast(0) }
        displayDecision = when {
            !active || context != "nav" -> DisplayDecision("NAV", "NAV_INACTIVE")
            pendingKey != null -> DisplayDecision("NAV", "NAV_MANEUVER_PENDING")
            lights.isEmpty() || age == null -> DisplayDecision("NAV", "NAV_NO_LIGHT")
            lightActionKey == null || lightActionKey != stableKey -> DisplayDecision("NAV", "NAV_LIGHT_UNBOUND_ACTION")
            else -> DisplayPolicy.decide(navigation, lights.map { it.copy(
                seconds = it.seconds?.minus((age / 1000).toInt())?.takeIf { sec -> sec >= 0 }, ageMs = age) })
        }
        displayDecision = displayDecision.copy(sourceLightAgeMs = age)
        val currentLights = displayDecision.lights
        return UnifiedState(session, seq, if (active) context else "idle",
            if (active && context == "nav") navigation else null, currentLights, theme)
    }
}
