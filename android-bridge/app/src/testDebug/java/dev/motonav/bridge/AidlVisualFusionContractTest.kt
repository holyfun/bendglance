package dev.motonav.bridge

import dev.motonav.bridge.aiotpoc.AidlVisualBoundary
import dev.motonav.bridge.aiotpoc.AidlVisualBoundaryTracker
import dev.motonav.bridge.aiotpoc.DirectEvent
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class AidlVisualFusionContractTest {
    private val owner = SourceToken("aidl", "amap_link", 7)

    @After fun resetFusion() {
        AidlVisualFusionRuntime.resetForTest()
    }

    @Test fun onlyTheExactRegisteredAidlGenerationMayUseTheVisualPath() {
        assertFalse(AidlVisualFusionRuntime.acceptsVisualOwner(owner))
        assertTrue(AidlVisualFusionRuntime.begin(owner))
        assertTrue(AidlVisualFusionRuntime.acceptsVisualOwner(owner))
        assertFalse(AidlVisualFusionRuntime.acceptsVisualOwner(owner.copy(generation = 8)))
        assertFalse(AidlVisualFusionRuntime.acceptsVisualOwner(owner.copy(source = "mobile")))
    }

    @Test fun everyNavigationBoundaryAdvancesAuthorityAndStopDeactivatesIt() {
        assertTrue(AidlVisualFusionRuntime.begin(owner))
        val first = AidlVisualFusionRuntime.updateNavigation(owner, true, null, 1_000)
        assertNotNull(first)
        assertEquals(true, first!!.navigationActive)

        val route = AidlVisualFusionRuntime.updateNavigation(
            owner, true, AidlVisualBoundary.ROUTE_CHANGED, 1_100)
        assertNotNull(route)
        assertTrue(route!!.epoch > first.epoch)
        assertEquals(AidlVisualBoundary.ROUTE_CHANGED, route.reason)
        assertFalse(AidlVisualFusionRuntime.isCurrent(owner, first.epoch))

        val stopped = AidlVisualFusionRuntime.updateNavigation(
            owner, false, AidlVisualBoundary.NAV_STOP, 1_200)
        assertNotNull(stopped)
        assertFalse(stopped!!.navigationActive)
        assertEquals(AidlVisualBoundary.NAV_STOP, stopped.reason)
        assertTrue(AidlVisualFusionRuntime.isCurrent(owner, stopped.epoch))
    }

    @Test fun framesMustBelongToCurrentEpochAndActuallyPostdateItsBoundary() {
        AidlVisualFusionRuntime.begin(owner)
        val old = AidlVisualFusionRuntime.updateNavigation(owner, true, null, 1000)!!
        assertFalse(AidlVisualFusionRuntime.frameAllowed(old, owner, 1000))
        assertTrue(AidlVisualFusionRuntime.frameAllowed(old, owner, 1001))
        val next = AidlVisualFusionRuntime.updateNavigation(owner, true, AidlVisualBoundary.ROUTE_CHANGED, 1100)!!
        assertFalse(AidlVisualFusionRuntime.frameAllowed(old, owner, 1050))
        assertFalse(AidlVisualFusionRuntime.frameAllowed(next, owner, 1050))
        assertTrue(AidlVisualFusionRuntime.frameAllowed(next, owner, 1101))
        assertFalse(AidlVisualFusionRuntime.frameAllowed(next, owner, null))
    }

    @Test fun sessionRouteAndStopEventsHaveDistinctBoundaries() {
        val tracker = AidlVisualBoundaryTracker()
        assertNull(tracker.observe(listOf(DirectEvent(4, "{\"pathID\":42}"))))
        assertEquals(AidlVisualBoundary.ROUTE_CHANGED,
            tracker.observe(listOf(DirectEvent(4, "{\"pathID\":43}"))))
        assertEquals(AidlVisualBoundary.ROUTE_SELECTED,
            tracker.observe(listOf(DirectEvent(20, null, "{\"routeId\":44}"))))
        assertEquals(AidlVisualBoundary.SESSION_STARTED,
            tracker.observe(listOf(DirectEvent(7, null))))
        assertEquals(AidlVisualBoundary.NAV_STOP,
            tracker.observe(listOf(DirectEvent(100, null))))
    }

    @Test fun restartedOwnerIsAcceptedAndLateOldCallbacksCannotTouchIt() {
        val nextOwner = SourceToken("aidl", "amap_link", 8)
        assertTrue(AidlVisualFusionRuntime.begin(owner))
        val old = AidlVisualFusionRuntime.updateNavigation(owner, true, null, 1_000)!!
        assertNotNull(AidlVisualFusionRuntime.end(owner, 1_100))
        assertFalse(AidlVisualFusionRuntime.acceptsVisualOwner(owner))

        assertTrue(AidlVisualFusionRuntime.begin(nextOwner))
        val next = AidlVisualFusionRuntime.updateNavigation(nextOwner, true, null, 1_200)!!
        assertFalse(AidlVisualFusionRuntime.acceptsVisualOwner(owner))
        assertNull(AidlVisualFusionRuntime.updateNavigation(
            owner, false, AidlVisualBoundary.NAV_STOP, 1_300))
        val stillCurrent = AidlVisualFusionRuntime.snapshot(nextOwner)!!
        assertEquals(next.epoch, stillCurrent.epoch)
        assertTrue(stillCurrent.navigationActive)
        assertTrue(stillCurrent.epoch > old.epoch)
    }

    @Test fun captureStartNeedsAccessibilityAndTheExactCurrentAidlOwner() {
        assertEquals("OWNER_MISSING", AidlVisualCaptureStartPolicy.blocker(null, owner, owner, true))
        assertEquals("SOURCE_NOT_AIDL", AidlVisualCaptureStartPolicy.blocker(
            owner.copy(source = "mobile"), owner.copy(source = "mobile"), owner.copy(source = "mobile"), true))
        assertEquals("EVIDENCE_OWNER_MISMATCH", AidlVisualCaptureStartPolicy.blocker(
            owner, owner.copy(generation = 8), owner, true))
        assertEquals("FUSION_OWNER_MISMATCH", AidlVisualCaptureStartPolicy.blocker(
            owner, owner, owner.copy(generation = 8), true))
        assertEquals("ACCESSIBILITY_UNAVAILABLE", AidlVisualCaptureStartPolicy.blocker(
            owner, owner, owner, false))
        assertNull(AidlVisualCaptureStartPolicy.blocker(owner, owner, owner, true))
    }
}
