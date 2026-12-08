package dev.motonav.bridge
import org.junit.Assert.*
import org.junit.Test

class ManeuverStabilityTest {
    private fun nav(icon: Int, road: String, distance: Int, segment: Int, speed: Int = 40) =
        mapOf("TYPE" to 0, "ICON" to icon, "NEW_ICON" to icon, "NEXT_ROAD_NAME" to road,
            "SEG_REMAIN_DIS" to distance, "CUR_SEG_NUM" to segment, "CUR_SPEED" to speed)
    @Test fun oldSegmentBounceNeverReplacesStableRightTurnOrItsRoadAndDistance() {
        val model = AmapNormalizer()
        model.onBroadcast(10001, nav(3, "新道路", 363, 5), 1000)
        model.onBroadcast(10001, nav(2, "旧道路", 0, 4, 41), 1024)
        val pending = model.snapshot("x", 1, 1024).navigation!!
        assertEquals("right", pending.turn); assertEquals("新道路", pending.road)
        assertEquals(363, pending.nextDistance); assertEquals(41, pending.speed)
        model.onBroadcast(10001, nav(3, "新道路", 341, 5), 1059)
        assertEquals("right", model.snapshot("x", 2, 1300).navigation!!.turn)
        assertEquals(341, model.snapshot("x", 3, 1300).navigation!!.nextDistance)
    }
    @Test fun genuineNewActionCommitsAfter250MsEvenBetweenBroadcasts() {
        val model = AmapNormalizer()
        model.onBroadcast(10001, nav(3, "甲路", 10, 1), 1000)
        model.onBroadcast(10001, nav(2, "乙路", 500, 2), 2000)
        assertEquals("right", model.snapshot("x", 1, 2249).navigation!!.turn)
        assertEquals("left", model.snapshot("x", 2, 2250).navigation!!.turn)
        assertEquals("乙路", model.snapshot("x", 3, 2250).navigation!!.road)
    }
    @Test fun navigationEndClearsPendingButCruiseExitCannotClearIt() {
        val model = AmapNormalizer()
        model.onBroadcast(10001, nav(3, "甲路", 10, 1), 1000)
        model.onBroadcast(10001, nav(2, "乙路", 500, 2), 2000)
        model.onBroadcast(10019, mapOf("EXTRA_STATE" to 25), 2100)
        assertEquals("nav", model.snapshot("x", 1, 2250).context)
        assertEquals("left", model.snapshot("x", 2, 2250).navigation!!.turn)
        model.onBroadcast(10001, nav(3, "丙路", 300, 3), 2300)
        model.onBroadcast(10019, mapOf("EXTRA_STATE" to 9), 2350)
        assertEquals("idle", model.snapshot("x", 3, 2700).context)
        assertNull(model.snapshot("x", 4, 2700).navigation)
    }
}
