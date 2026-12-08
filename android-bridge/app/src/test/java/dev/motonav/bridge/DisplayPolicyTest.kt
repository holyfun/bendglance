package dev.motonav.bridge

import org.junit.Assert.*
import org.junit.Test

class DisplayPolicyTest {
    private fun decision(turn: String, next: Int?, dir: String, age: Long = 0) =
        DisplayPolicy.decide(Navigation(turn = turn, nextDistance = next), listOf(Light(dir, "red", 32, age)))
    @Test fun productCasesHaveExplicitModesAndReasons() {
        val cases = listOf(
            Triple(decision("left", 800, "straight"), "LIGHT", "LIGHT_FAR_NAV_STRAIGHT"),
            Triple(decision("left", 140, "straight"), "NAV", "NAV_NEAR_MANEUVER_LIGHT_MISMATCH"),
            Triple(decision("left", 80, "left"), "LIGHT", "LIGHT_MATCHED_MANEUVER"),
            Triple(decision("left", 80, "right"), "NAV", "NAV_NEAR_MANEUVER_LIGHT_MISMATCH"),
            Triple(decision("straight", null, "straight"), "LIGHT", "LIGHT_STRAIGHT_NAV"),
            Triple(DisplayPolicy.decide(Navigation("left", 140), emptyList()), "NAV", "NAV_NO_LIGHT"),
            Triple(decision("left", 140, "straight", 3000), "NAV", "NAV_LIGHT_STALE")
        )
        for ((actual, mode, reason) in cases) { assertEquals(mode, actual.mode); assertEquals(reason, actual.reason) }
        assertEquals("straight", decision("left", 800, "straight").currentMovementIntent)
        assertEquals("left", decision("left", 80, "left").currentMovementIntent)
    }
    @Test fun boundaryIsManeuverNearNotLightProximity() {
        assertEquals("NAV", decision("right", 200, "straight").mode)
        assertEquals("LIGHT", decision("right", 201, "straight").mode)
        assertEquals("NAV", decision("right", 201, "right").mode)
        assertEquals("LIGHT", decision("right", 200, "right").mode)
    }
    @Test fun unknownIntentAndDirectionStayConservative() {
        for (turn in listOf("unknown", "arrive")) assertEquals("NAV", decision(turn, 80, "straight").mode)
        assertEquals("NAV", decision("left", null, "straight").mode)
        assertEquals("NAV", decision("left", 80, "route").mode)
        assertEquals("NAV", decision("left", 80, "unknown").mode)
    }
    @Test fun directionalFamiliesAndComplexManeuversAreExplicitHeuristics() {
        for (turn in listOf("left", "slight_left", "sharp_left")) assertEquals("LIGHT", decision(turn, 80, "left").mode)
        for (turn in listOf("right", "slight_right", "sharp_right")) assertEquals("LIGHT", decision(turn, 80, "right").mode)
        assertEquals("LIGHT", decision("uturn", 80, "uturn").mode)
        for (turn in listOf("keep_left", "keep_right", "roundabout")) {
            assertEquals("NAV", decision(turn, 80, "straight").mode)
            assertNull(decision(turn, 80, "straight").currentMovementIntent)
        }
    }
    @Test fun multiLightsPreferMatchedTaskAndNeverInventSingleCombo() {
        val nav = Navigation("left", 140)
        val lamps = listOf(Light("straight", "red", 32), Light("left", "green", 16))
        val d = DisplayPolicy.decide(nav, lamps)
        assertEquals("LIGHT", d.mode); assertEquals(listOf("left"), d.lights.map { it.direction })
        val multiple = DisplayPolicy.decide(nav, listOf(Light("straight", "red", 32), Light("straight", "green", 16)))
        assertEquals("NAV", multiple.mode); assertTrue(multiple.lights.isEmpty())
    }
}
