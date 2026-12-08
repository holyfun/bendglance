package dev.motonav.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ordering is the point of this class: each refusal must be attributed to the
 * cheapest true reason, and a closed session must win over everything else so a
 * stale frame cannot be blamed on the layout detector.
 */
class LargeCardGateTest {

    private fun layout(candidate: Boolean?, ageMs: Long? = 100L, reason: String = "CANDIDATE") =
        LargeCardLayoutEvidence.Snapshot(candidate, ageMs, reason, "inst#1")

    private fun input(
        session: Boolean = true,
        layout: LargeCardLayoutEvidence.Snapshot = layout(true),
        eligible: Boolean = true,
        eligibleReason: String = "ELIGIBLE",
        mtu: Int = 247,
        capability: Int = CAP_UNKNOWN,
        connected: Boolean = true,
        enabled: Boolean = true,
        navigationCurrent: Boolean = true
    ) = LargeCardGateInput(session, layout, VisualEligibilityDecision(eligible, eligibleReason),
        mtu, capability, connected, enabled, navigationCurrent)

    @Test
    fun everythingOpenIsOpen() {
        val gate = LargeCardGates.evaluate(input())
        assertTrue(gate.open)
        assertEquals(LargeCardGate.OPEN, gate.reason)
        assertEquals(247, gate.detail.getInt("mtu"))
    }

    @Test
    fun aStaleSessionWinsOverEverythingElse() {
        val gate = LargeCardGates.evaluate(input(
            session = false,
            layout = layout(null, null, LargeCardLayoutEvidence.NO_OBSERVATION),
            eligible = false, eligibleReason = "FRAME_STALE",
            mtu = 23, capability = CAP_UNSUPPORTED, connected = false, enabled = false))
        assertFalse(gate.open)
        assertEquals("SESSION_NOT_CURRENT", gate.reason)
    }

    @Test
    fun anAbsentLayoutDecisionIsNotTheSameAsNoCard() {
        val absent = LargeCardGates.evaluate(input(layout = layout(null, null, LargeCardLayoutEvidence.NO_OBSERVATION)))
        assertEquals("LAYOUT_UNAVAILABLE", absent.reason)

        val undecided = LargeCardGates.evaluate(input(layout = layout(null, null, "OBSERVATION_STALE")))
        assertEquals("LAYOUT_UNDECIDED", undecided.reason)
        assertEquals("OBSERVATION_STALE", undecided.detail.getString("reason"))

        val noCard = LargeCardGates.evaluate(input(layout = layout(false, 100L, "NO_TOP_WIDE_VISUAL")))
        assertEquals("LAYOUT_NOT_CANDIDATE", noCard.reason)
        assertTrue("an explicit no-card decision must retire the resident card", noCard.withdrawResident)
        assertFalse("missing evidence must not be treated as an explicit no-card decision", absent.withdrawResident)
        assertFalse("undecided evidence must not be treated as an explicit no-card decision", undecided.withdrawResident)
    }

    @Test
    fun oldOrDefaultEvidenceIsRefused() {
        assertEquals("LAYOUT_STALE",
            LargeCardGates.evaluate(input(layout = layout(true, LargeCardLayoutEvidence.MAX_AGE_MS + 1))).reason)
        assertEquals("LAYOUT_SESSION_MISMATCH",
            LargeCardGates.evaluate(input(layout = layout(true, null, "LAYOUT_SESSION_MISMATCH"))).reason)
        assertEquals("LAYOUT_CLOCK_REVERSED",
            LargeCardGates.evaluate(input(layout = layout(true, -5L, "LAYOUT_CLOCK_REVERSED"))).reason)
        // Exactly at the budget is still usable: the detector's own deadline test
        // uses the same comparison, so the two cannot disagree.
        assertTrue(LargeCardGates.evaluate(input(layout = layout(true, LargeCardLayoutEvidence.MAX_AGE_MS))).open)
    }

    @Test
    fun inactiveNavigationAuthorityClosesTheCardGateBeforeReadingLayoutOrPixels() {
        val gate = LargeCardGates.evaluate(input(navigationCurrent = false,
            layout = layout(true, 0, "CANDIDATE")))
        assertEquals("NAV_AUTHORITY_INACTIVE", gate.reason)
    }

    @Test
    fun eligibilityComesBeforeTheLinkChecks() {
        val gate = LargeCardGates.evaluate(input(eligible = false, eligibleReason = "FRAME_STALE", mtu = 23))
        assertEquals("NOT_ELIGIBLE", gate.reason)
        assertEquals("FRAME_STALE", gate.detail.getString("reason"))
    }

    @Test
    fun theMtuFloorIsInclusive() {
        assertEquals("MTU_BELOW_247", LargeCardGates.evaluate(input(mtu = 246)).reason)
        assertTrue(LargeCardGates.evaluate(input(mtu = 247)).open)
    }

    @Test
    fun onlyAnExplicitRefusalClosesTheCapability() {
        assertEquals("CAPABILITY_WITHDRAWN",
            LargeCardGates.evaluate(input(capability = CAP_UNSUPPORTED)).reason)
        // Unknown means "not probed yet": the first DEFINE is the probe, so the
        // gate must not block it.
        assertTrue(LargeCardGates.evaluate(input(capability = CAP_UNKNOWN)).open)
        assertTrue(LargeCardGates.evaluate(input(capability = CAP_SUPPORTED)).open)
    }

    @Test
    fun theTransportMustBeUpAndEnabled() {
        assertEquals("TRANSPORT_NOT_READY", LargeCardGates.evaluate(input(enabled = false)).reason)
        assertEquals("TRANSPORT_NOT_READY", LargeCardGates.evaluate(input(connected = false)).reason)
    }

    @Test
    fun anOpenGateCarriesTheInputsItSaw() {
        val detail = LargeCardGates.evaluate(input(mtu = 247, capability = CAP_SUPPORTED)).detail
        assertEquals(247, detail.getInt("mtu"))
        assertEquals(100L, detail.getLong("layoutAgeMs"))
        assertEquals("ELIGIBLE", detail.getString("eligibility"))
        assertEquals(CAP_SUPPORTED, detail.getInt("capability"))
    }
}
