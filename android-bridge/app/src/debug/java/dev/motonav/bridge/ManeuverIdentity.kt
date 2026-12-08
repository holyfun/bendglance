package dev.motonav.bridge

/**
 * Text-derived maneuver identity.
 *
 * The adapter has no maneuver id from 高德 (no wire field, no lane/maneuver token), so identity is
 * derived from the current approach: one id per (next road, turn) that survives the distance
 * counting down, and a new id when the road or turn changes or the distance jumps back up.
 *
 * This is evidence identity for the simulation harness. It is not a visual maneuver identity:
 * the 07D large-card pipeline does not exist yet, so nothing here may be used as a bitmap hash.
 */
class ManeuverIdentityTracker {
    private var sequence = 0
    private var road: String? = null
    private var distance: Int? = null
    private var turn: String? = null
    private var current: String? = null

    fun observe(navigation: Navigation?): String? {
        val nav = navigation ?: return current
        val replaced = current == null ||
            (nav.road != null && road != null && nav.road != road) ||
            (nav.turn != null && nav.turn != "unknown" && turn != null && nav.turn != turn) ||
            (nav.nextDistance != null && distance != null && nav.nextDistance > distance!!)
        if (replaced) {
            sequence += 1
            current = "M%03d-%s".format(sequence, fingerprint(nav.road, nav.turn))
        }
        nav.road?.let { road = it }
        nav.nextDistance?.let { distance = it }
        nav.turn?.let { if (it != "unknown") turn = it }
        return current
    }

    fun reset() {
        sequence = 0; road = null; distance = null; turn = null; current = null
    }

    /** Stable across processes and runs: only the road/turn text feeds the id. */
    private fun fingerprint(road: String?, turn: String?): String {
        val text = (road ?: "-") + "|" + (turn ?: "unknown")
        var hash = 7
        for (char in text) hash = (hash * 31 + char.code) and 0x7fffffff
        return hash.toString(16).padStart(8, '0').takeLast(8)
    }
}
