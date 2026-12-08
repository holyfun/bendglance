package dev.motonav.bridge

import dev.motonav.bridge.aiotpoc.AidlVisualBoundary

/** Debug-only authority for the AIDL navigation and visual-card pairing. */
object AidlVisualFusionRuntime {
    data class Snapshot(
        val owner: SourceToken,
        val epoch: Long,
        val navigationActive: Boolean,
        val reason: AidlVisualBoundary?,
        val observedAtMs: Long,
        val epochStartedAtMs: Long
    )

    @Volatile private var current: Snapshot? = null
    private var epochSequence = 0L

    @Synchronized fun begin(owner: SourceToken): Boolean {
        if (owner.source != "amap_link") return false
        val existing = current
        if (existing != null) return existing.owner == owner
        current = Snapshot(owner, ++epochSequence, false, null, 0, 0)
        return true
    }

    @Synchronized fun updateNavigation(owner: SourceToken, active: Boolean,
                                       boundary: AidlVisualBoundary?, nowMs: Long): Snapshot? {
        val previous = current?.takeIf { it.owner == owner } ?: return null
        val changed = active != previous.navigationActive || boundary != null
        val next = Snapshot(owner, if (changed) ++epochSequence else previous.epoch, active,
            boundary ?: previous.reason, nowMs, if (changed) nowMs else previous.epochStartedAtMs)
        current = next
        return next
    }

    fun acceptsVisualOwner(owner: SourceToken?): Boolean =
        owner != null && owner.source == "amap_link" && current?.owner == owner

    fun snapshot(owner: SourceToken?): Snapshot? =
        current?.takeIf { owner != null && it.owner == owner }

    fun currentOwner(): SourceToken? = current?.owner

    fun isCurrent(owner: SourceToken, epoch: Long): Boolean =
        current?.let { it.owner == owner && it.epoch == epoch } == true

    /** A producer frame must actually postdate the authority epoch it was captured under. */
    fun frameAllowed(captured: Snapshot?, owner: SourceToken?, producerMs: Long?): Boolean =
        captured != null && owner != null && captured.owner == owner && captured.navigationActive &&
            producerMs != null && producerMs > captured.epochStartedAtMs && isCurrent(owner, captured.epoch)

    @Synchronized fun end(owner: SourceToken, nowMs: Long = 0): Snapshot? {
        val previous = current?.takeIf { it.owner == owner } ?: return null
        val ended = Snapshot(owner, ++epochSequence, false,
            AidlVisualBoundary.SOURCE_STOPPED, nowMs, nowMs)
        current = null
        return ended
    }

    @Synchronized fun resetForTest() {
        current = null
        epochSequence = 0
    }
}

/** Pure start-time gate used before creating any projection or capture resources. */
object AidlVisualCaptureStartPolicy {
    fun blocker(expected: SourceToken?, evidenceOwner: SourceToken?, runtimeOwner: SourceToken?,
                accessibilityReady: Boolean): String? {
        if (expected == null) return "OWNER_MISSING"
        if (expected.source != "amap_link") return "SOURCE_NOT_AIDL"
        if (evidenceOwner != expected) return "EVIDENCE_OWNER_MISMATCH"
        if (runtimeOwner != expected) return "FUSION_OWNER_MISMATCH"
        if (!accessibilityReady) return "ACCESSIBILITY_UNAVAILABLE"
        return null
    }
}
