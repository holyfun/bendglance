package dev.motonav.bridge

data class DisplayDecision(val mode: String, val reason: String, val currentMovementIntent: String? = null,
    val lights: List<Light> = emptyList(), val sourceLightAgeMs: Long? = null)

/** UI heuristic only: nextDistance describes the NEXT maneuver, never the light position. */
object DisplayPolicy {
    const val MANEUVER_NEAR_M = 200 // Experimental; keep normalized renderer threshold in sync via interop tests.
    const val MAX_SOURCE_AGE_MS = 3000L
    private val nonStraight = setOf("left", "right", "uturn", "slight_left", "slight_right",
        "sharp_left", "sharp_right", "keep_left", "keep_right", "roundabout")
    fun decide(nav: Navigation?, lights: List<Light>): DisplayDecision {
        if (lights.isEmpty()) return DisplayDecision("NAV", "NAV_NO_LIGHT")
        val fresh = lights.filter { it.ageMs in 0 until MAX_SOURCE_AGE_MS && it.color in setOf("red", "green", "yellow") }
        if (fresh.isEmpty()) return DisplayDecision("NAV",
            if (lights.any { it.ageMs >= MAX_SOURCE_AGE_MS }) "NAV_LIGHT_STALE" else "NAV_LIGHT_INVALID")
        if (nav == null) return DisplayDecision("NAV", "NAV_NO_NAV")
        val next = nav.nextDistance
        val near = next != null && next in 0..MANEUVER_NEAR_M
        val intent = when {
            nav.turn == "straight" -> "straight"
            nav.turn !in nonStraight || next == null || next < 0 -> return DisplayDecision("NAV", "NAV_INTENT_UNCERTAIN")
            !near -> "straight"
            nav.turn in setOf("left", "slight_left", "sharp_left") -> "left"
            nav.turn in setOf("right", "slight_right", "sharp_right") -> "right"
            nav.turn == "uturn" -> "uturn"
            else -> null // Keep/fork/ring do not prove a cardinal traffic-light movement.
        }
        val matched = fresh.filter { it.direction == intent }
        if (matched.isNotEmpty()) return DisplayDecision("LIGHT", when {
            nav.turn == "straight" -> "LIGHT_STRAIGHT_NAV"
            !near -> "LIGHT_FAR_NAV_STRAIGHT"
            else -> "LIGHT_MATCHED_MANEUVER"
        }, intent, matched)
        // A mismatch cannot establish whether the lamp is before or after one/many turns.
        // Auto has no validated lamp-to-maneuver association: do not promote uncertainty into COMBO.
        return DisplayDecision("NAV", if (near && nav.turn in nonStraight)
            "NAV_NEAR_MANEUVER_LIGHT_MISMATCH" else "NAV_LIGHT_IRRELEVANT_DIR", intent)
    }
}
