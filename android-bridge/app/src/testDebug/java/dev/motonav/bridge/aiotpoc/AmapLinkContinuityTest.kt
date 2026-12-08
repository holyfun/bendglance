package dev.motonav.bridge.aiotpoc

import org.junit.Assert.*
import org.junit.Test

class AmapLinkContinuityTest {
    private val guidance = """{"curManeuverID":55,"segmentRemainDist":18,"nextRouteName":"road"}"""

    private fun event(type: Int, data: String = "null") =
        DirectAidlProtocol.callbacks("""{"datas":[{"type":$type,"data":$data}]}""")

    private fun activity() = event(16, """{"speed":0}""")

    @Test fun stationaryNavigationStaysVisibleBetweenMinuteApartType4Snapshots() {
        val state = AmapLinkState()
        state.receive(event(4, guidance), 1000)
        for (now in 2000L..181000L step 1000) {
            state.receive(activity(), now)
            if ((now - 1000) % 60000 == 0L) state.receive(event(4, guidance), now)
            val nav = state.frame("ble", now, now).state.navigation
            assertNotNull("navigation disappeared at $now", nav)
            assertEquals("route_exit", nav!!.turn)
            assertEquals(18, nav.nextDistance)
        }
    }

    @Test fun liveActivityHasItsOwnBoundedExpiry() {
        val state = AmapLinkState()
        state.receive(event(4, guidance), 1000)
        state.receive(activity(), 6000)
        assertNotNull(state.frame("ble", 1, 11999).state.navigation)
        assertNull(state.frame("ble", 2, 12000).state.navigation)
    }

    @Test fun locationActivityCannotHoldAnUnrefreshedSnapshotForever() {
        val state = AmapLinkState()
        state.receive(event(4, guidance), 1000)
        for (now in 2000L..120000L step 1000) state.receive(activity(), now)
        assertNotNull(state.frame("ble", 1, 120000).state.navigation)
        state.receive(activity(), 121000)
        assertNull(state.frame("ble", 2, 121000).state.navigation)
    }

    @Test fun unchangedCacheReplaysAloneCannotKeepNavigationAlive() {
        val state = AmapLinkState()
        state.receive(event(4, guidance), 1000)
        for (now in 2000L..20000L step 1000) {
            state.receive(event(4, guidance), now)
        }
        assertNull(state.frame("ble", 1, 20000).state.navigation)
    }

    @Test fun receptionActivityAndRealContentChangeHaveSeparateTimestamps() {
        val state = AmapLinkState()
        state.receive(event(4, guidance), 1000)
        state.receive(activity(), 2000)
        state.receive(event(4, guidance), 3000)
        assertEquals(3000L, state.receivedAtMs)
        assertEquals(1000L, state.contentChangedAtMs)
        assertEquals(2000L, state.navigationActivityAtMs)
        state.receive(event(4, """{"curManeuverID":55,"segmentRemainDist":17,"nextRouteName":"road"}"""), 4000)
        assertEquals(4000L, state.contentChangedAtMs)
        assertEquals(17, state.frame("ble", 1, 4000).state.navigation!!.nextDistance)
    }

    @Test fun reversedClockWithdrawsGuidance() {
        val state = AmapLinkState()
        state.receive(event(4, guidance), 1000)
        state.receive(activity(), 2000)
        assertNull(state.frame("ble", 1, 999).state.navigation)
        assertEquals("CLOCK_REVERSED", state.reason)
    }

    @Test fun explicitStopWinsEvenWhenOldGuidanceIsInTheSameBatch() {
        val state = AmapLinkState()
        state.receive(event(4, guidance), 1000)
        state.receive(activity(), 2000)
        state.receive(event(4, guidance) + event(100), 3000)
        assertNull(state.frame("ble", 1, 3000).state.navigation)
        state.receive(event(4, guidance) + activity(), 4000)
        assertNull(state.frame("ble", 2, 4000).state.navigation)
    }

    @Test fun cachedStartAndGuidanceCannotUndoStopWithoutNavigationActivity() {
        val state = AmapLinkState()
        state.receive(event(4, guidance), 1000)
        state.receive(event(100), 2000)
        state.receive(event(7, """{"naviMode":1}""") + event(4, guidance), 3000)
        assertNull(state.frame("ble", 1, 3000).state.navigation)
        state.receive(activity(), 4000)
        assertNull(state.frame("ble", 2, 4000).state.navigation)
        state.receive(event(4, """{"curManeuverID":3,"segmentRemainDist":80}"""), 5000)
        assertEquals("right", state.frame("ble", 3, 5000).state.navigation!!.turn)
    }

    @Test fun arrivalClearsAndLateCacheCannotRestoreOldNavigation() {
        val state = AmapLinkState()
        state.receive(event(4, guidance), 1000)
        state.receive(activity(), 2000)
        state.receive(event(200, """{"isArrived":true}"""), 3000)
        state.receive(event(4, guidance), 4000)
        assertNull(state.frame("ble", 1, 4000).state.navigation)
    }

    @Test fun unrelatedCallbacksAndMalformedLocationDoNotRenewLiveness() {
        val state = AmapLinkState()
        state.receive(event(4, guidance), 1000)
        state.receive(event(12, "{}") + event(16) + event(16, "{}"), 6000)
        assertNull(state.frame("ble", 1, 7000).state.navigation)
    }

    @Test fun navigationActivityNeverCreatesGuidanceOrFillsMissingFields() {
        val state = AmapLinkState()
        state.receive(activity(), 1000)
        assertNull(state.frame("ble", 1, 1000).state.navigation)
        state.receive(event(4, guidance), 2000)
        state.receive(activity(), 3000)
        state.receive(event(4, """{"curManeuverID":2}"""), 4000)
        val nav = state.frame("ble", 2, 4000).state.navigation!!
        assertEquals("left", nav.turn)
        assertNull(nav.road)
        assertNull(nav.nextDistance)
    }

    @Test fun reconnectReadsCurrentSourceAndDoesNotRestoreExpiredNavigation() {
        val state = AmapLinkState()
        state.receive(event(4, guidance), 1000)
        state.receive(activity(), 5000)
        assertNotNull(state.frame("ble-before", 1, 10000).state.navigation)
        assertNull(state.frame("ble-reconnected", 1, 11000).state.navigation)
        state.receive(event(100), 12000)
        state.receive(event(4, guidance), 13000)
        assertNull(state.frame("ble-reconnected", 2, 13000).state.navigation)
    }
}
