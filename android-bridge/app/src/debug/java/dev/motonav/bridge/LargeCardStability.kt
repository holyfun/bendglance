package dev.motonav.bridge

/**
 * Decides when a stable, new structure is worth a transfer -- and, importantly,
 * **does not decide that it was sent**.
 *
 * Three rules, in this order, and the order matters:
 *
 *  1. **Stability runs on every eligible frame**, at whatever rate frames
 *     arrive. It is not rate limited: throttling the observation would add the
 *     throttle to the latency.
 *  2. **Confirmation takes [confirmFrames] frames** of the same structure
 *     ([StructureSignature.sameStructure]). At the capture cadence that is one
 *     frame interval, not one rate-limit interval.
 *  3. **Sending is rate limited** to [sendIntervalMs], and a structure is sent
 *     once: a later frame of the *same* confirmed structure is ignored even
 *     though its asset hash has changed (the ego marker moves).
 *
 * ## Two-phase, because the transport can refuse
 *
 * [observe] returns `candidate = true` when a frame *should be offered*. It
 * does **not** update the last-sent signature or the send clock. The caller
 * encodes, hands the asset to the transport, and then reports the verdict:
 *
 * ```
 *   decision = observe(sig, t)
 *   if (decision.candidate) {
 *       asset = encode(...)
 *       if (transport.takes(asset)) markSent(t) else markRejected(reason)
 *   }
 * ```
 *
 * This exists because `VisualAssetSender.observeLarge()` genuinely drops assets
 * without telling anybody: `!enabled || !connected`, `mtu < 247` (which clears
 * the parked card), and `cap == CAP_UNSUPPORTED` all return without starting a
 * transfer. With the old one-phase design the sender believed a refused card
 * had gone out and never retried it. Now a refusal leaves the tracker untouched,
 * so the next stable frame offers the same structure again.
 *
 * A refused candidate is retried on the next stable frame, deliberately without
 * backoff: the refusal paths above are state changes (link dropped, MTU
 * renegotiated, capability withdrawn) that the producer cannot predict, and
 * waiting only makes the card staler. [consecutiveRejections] is exposed so P3
 * can see a pathological loop instead of it hiding.
 */
class LargeCardStability(
    private val confirmFrames: Int = 2,
    private val sendIntervalMs: Long = 500,
    private val stableDistance: Double = StructureSignature.STABLE_DISTANCE,
    /**
     * Hysteresis: a confirmed structure must be this far from the last sent one
     * to count as a change. Without it, a slow pan (each frame 0.04 away, 0.06
     * from the sent card) looks "stable yet changed" and re-sends forever.
     *
     * **Provisional** -- see [StructureSignature.CHANGE_DISTANCE]. Frames that
     * land in the gap are counted in [changeGapPlateaus] so P3 can review them.
     */
    private val changeDistance: Double = StructureSignature.CHANGE_DISTANCE
) {
    init {
        require(confirmFrames >= 1) { "confirmFrames" }
        require(sendIntervalMs >= 0) { "sendIntervalMs" }
        require(changeDistance > stableDistance) { "changeDistance must exceed stableDistance" }
    }

    class Decision(
        /** This frame completes a stable run. */
        val confirmed: Boolean,
        /** The confirmed structure differs from the one last sent (or nothing sent yet). */
        val changed: Boolean,
        /** The caller should encode this frame and offer it to the transport. */
        val candidate: Boolean,
        /**
         * Confirmed, not a change, but far enough from what was sent to sit in
         * the hysteresis gap (0.05 < d <= 0.15). P3 logs these.
         */
        val inChangeGap: Boolean,
        val stableCount: Int,
        /** Distance to the last **accepted** structure; 1.0 before the first. */
        val distanceToSent: Double
    )

    private var pending: ByteArray? = null
    private var stableCount = 0
    private var sent: ByteArray? = null
    private var lastSentAt = Long.MIN_VALUE
    private var candidate: ByteArray? = null
    private var candidates = 0
    private var rateLimited = 0
    private var gapPlateaus = 0
    private var rejections = 0
    private var rejectionStreak = 0

    /** Candidates confirmed but held back by the interval. */
    val suppressedByRateLimit get() = rateLimited
    /** Confirmed frames in (stableDistance, changeDistance]; P3 reviews these. */
    val changeGapPlateaus get() = gapPlateaus
    /** Candidates whose asset the transport refused. */
    val rejected get() = rejections
    /** Refusals since the last accepted send; a stuck loop shows up here. */
    val consecutiveRejections get() = rejectionStreak
    /** Total candidates offered (accepted + rejected + still outstanding). */
    val candidatesOffered get() = candidates

    fun reset() {
        pending = null
        stableCount = 0
        sent = null
        lastSentAt = Long.MIN_VALUE
        candidate = null
        candidates = 0
        rateLimited = 0
        gapPlateaus = 0
        rejections = 0
        rejectionStreak = 0
    }

    /** A blocked old-route frame breaks the run of consecutive confirmations. */
    fun forgetPending() {
        pending = null
        stableCount = 0
        candidate = null
    }

    /** Signature of the last structure the transport accepted, or null. */
    fun sentSignature(): ByteArray? = sent?.copyOf()

    /** True while a candidate is waiting for [markSent] / [markRejected]. */
    val awaitingVerdict get() = candidate != null

    fun observe(signature: ByteArray, nowMs: Long): Decision {
        val previous = pending
        if (previous != null && StructureSignature.distance(previous, signature) <= stableDistance) {
            stableCount++
        } else {
            pending = signature.copyOf()
            stableCount = 1
        }
        val reference = sent
        val distanceToSent = reference?.let { StructureSignature.distance(it, signature) } ?: 1.0

        if (stableCount < confirmFrames) {
            return Decision(false, false, false, false, stableCount, distanceToSent)
        }
        pending = signature.copyOf()

        // One candidate at a time: while the transport is deciding, further
        // frames must not pile up more encodes.
        if (candidate != null) {
            return Decision(true, false, false, false, stableCount, distanceToSent)
        }

        val changed = reference == null || distanceToSent > changeDistance
        if (!changed) {
            // Confirmed but the same structure as what is on the panel. A gap
            // plateau is worth counting: it is exactly the case where a small
            // semantic change could be hiding. (`reference` is non-null here:
            // a null reference makes `changed` true.)
            val inGap = distanceToSent > stableDistance
            if (inGap) gapPlateaus++
            return Decision(true, false, false, inGap, stableCount, distanceToSent)
        }
        if (lastSentAt != Long.MIN_VALUE && nowMs - lastSentAt < sendIntervalMs) {
            rateLimited++
            return Decision(true, true, false, false, stableCount, distanceToSent)
        }
        candidate = signature.copyOf()
        candidates++
        return Decision(true, true, true, false, stableCount, distanceToSent)
    }

    /**
     * The transport has taken ownership of the asset offered by the last
     * [observe] that returned `candidate = true`. Only now does the structure
     * become "sent": this is what makes the rate limit and the one-card-per-
     * structure rule mean what they say.
     *
     * @return false if there was no outstanding candidate (double commit).
     */
    fun markSent(nowMs: Long): Boolean {
        val committed = candidate ?: return false
        sent = committed
        lastSentAt = nowMs
        candidate = null
        rejectionStreak = 0
        return true
    }

    /**
     * The card [sent] describes is no longer on the panel, so the reference that
     * suppresses re-offers is no longer true.
     *
     * `sent` was documented as "the structure the panel is showing", and the
     * one-card-per-structure rule is only correct while that holds. A CLEAR, a
     * disconnect, a new epoch -- anything that ends the resident -- makes the
     * sentence false: keeping the reference then makes `changed` read false for a
     * structure the H569 no longer holds, and the panel stays blank until the map
     * itself changes. On a device that is not a rare race: the same junction comes
     * back every time the route is redrawn, and the card never returns.
     *
     * The rate limit restarts with it. Its 500 ms exists to stop re-offering the
     * *same resident* structure, not to make a card the panel has dropped wait.
     *
     * This is deliberately not time-based and not distance-based: residency ends
     * when the resident lifecycle says so, never because enough time passed.
     *
     * @return true if there was a reference to invalidate.
     */
    fun invalidateResident(): Boolean {
        if (sent == null) return false
        sent = null
        lastSentAt = Long.MIN_VALUE
        return true
    }

    /**
     * The transport refused the candidate (MTU gate, capability withdrawn,
     * link down, ...). Nothing becomes "sent"; the next stable frame offers the
     * same structure again.
     */
    fun markRejected(): Boolean {
        if (candidate == null) return false
        candidate = null
        rejections++
        rejectionStreak++
        return true
    }
}
