package dev.motonav.bridge

import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * One eligible frame in, at most one asset out, with every stage measured.
 *
 * This is the P3 half of WB07C: P0 built the encoder, P1 the crop, P2 the
 * stability decision. Here they are wired into one frame path that (a) refuses
 * before reading a pixel, (b) records what each stage cost, and (c) keeps the
 * three "did it happen" answers apart:
 *
 * | question | who answers | event |
 * |---|---|---|
 * | should this frame be offered? | [LargeCardStability] | `LARGE_CANDIDATE` |
 * | did the transport take it? | `observeLarge()` return value | `LARGE_ACCEPTED` / `LARGE_REJECTED` |
 * | is it on the panel? | receiver `status=1` | `LARGE_ON_PANEL` |
 *
 * `LARGE_ACCEPTED` is **not** a display event. Only `LARGE_ON_PANEL` carries
 * `changeToDisplayMs`, and only [onCommitted] can produce it; the runtime feeds
 * that from the sender's `LARGE_COMMITTED` log line.
 *
 * ## Two threads, on purpose
 *
 * The expensive half (read 1037x854, resample, quantise, signature) runs on the
 * capture worker via [prepare]. The decision half ([decide]) must run on the
 * main thread, because `VisualAssetSender` is a main-thread endpoint: its queues
 * and its `wake()` are not synchronised for a worker caller. Splitting the two
 * also gives an honest `mainWaitMs` (worker done -> main starts), which the P3
 * table needs to tell "our maths is slow" from "we waited for the main looper".
 *
 * All stability state is touched in [decide] only, so the split introduces no
 * shared mutable state between the two halves; the only hand-off is an immutable
 * [Frame].
 *
 * ## Cost
 *
 * Quantise + signature run on every open-gate frame (35,020 px into 442 cells);
 * PackBits only runs on a candidate. `cropMs` covers reading the core;
 * `resampleMs` is separate because it is the stage whose cost depends on the
 * device's viewport rather than on the card.
 *
 * ## Why the two-phase handshake lives here
 *
 * `send` returns whether the sender took ownership. A false result leaves the
 * structure un-sent (`markRejected`), so the next stable frame offers it again.
 * Nothing in this class assumes that a successful call means a pixel reached the
 * H569.
 */
class LargeCardPipeline(
    /** True iff the transport has taken ownership of this asset. Must be called on main. */
    private val send: (LargeGuidanceAsset) -> Boolean,
    private val emit: (JSONObject) -> Unit = {},
    /** Called for each new confirmed plateau in (stable, change]; the runtime dumps it. */
    private val onPlateau: (Plateau) -> Unit = {},
    /** Duration source only; logical time always comes from the caller's `nowMs`. */
    private val nanoTime: () -> Long = { System.nanoTime() },
    private val stability: LargeCardStability = LargeCardStability(),
    private val skipLogIntervalMs: Long = 2000
) {
    init {
        require(skipLogIntervalMs >= 0) { "skipLogIntervalMs" }
    }

    /** A confirmed structure that differs from the last sent one only inside the hysteresis gap. */
    class Plateau(val distance: Double, val stableCount: Int, val atMs: Long, val rgb: IntArray)

    enum class Outcome { GATED, READ_FAILED, OBSERVED, ACCEPTED, REJECTED, ENCODE_REJECTED }

    /** Immutable output of [prepare]; carries everything [decide] needs. */
    class Frame internal constructor(
        val nowMs: Long,
        val rect: VisualRect,
        val signature: ByteArray,
        val indices: ByteArray,
        val card: IntArray,
        val gate: LargeCardGate,
        internal val startedNano: Long,
        internal val preparedNano: Long,
        val cropMs: Double,
        val resampleMs: Double,
        val quantiseMs: Double,
        val signatureMs: Double
    )

    private class Offer(val id: Long, val hash: String, val atMs: Long, val firstSeenAtMs: Long, val distance: Double) {
        var acceptedAtMs = 0L
    }

    private companion object {
        const val MAX_PENDING_OFFERS = 16
    }

    private val offers = ConcurrentHashMap<String, Offer>()
    private val gateReasons = HashMap<String, Int>()

    private var frameSeq = 0L
    private var offerSeq = 0L
    private var structureFirstSeenMs = Long.MIN_VALUE
    private var lastPlateauSignature: ByteArray? = null
    private var lastSkipReason: String? = null
    private var lastSkipAtMs = Long.MIN_VALUE
    private var skippedSinceLog = 0

    var frames = 0L; private set
    var gated = 0L; private set
    var readFailed = 0L; private set
    var accepted = 0L; private set
    var rejected = 0L; private set
    var encodeRejected = 0L; private set
    var commits = 0L; private set
    var unmatchedCommits = 0L; private set
    var plateauDumps = 0L; private set
    var lastError: String? = null; private set
    var lastCommit: JSONObject? = null; private set
    var lastOutcome: Outcome? = null; private set

    val candidates: Int get() = stability.candidatesOffered
    val consecutiveRejections: Int get() = stability.consecutiveRejections
    val rateLimited: Int get() = stability.suppressedByRateLimit
    val gapPlateaus: Int get() = stability.changeGapPlateaus
    val sentSignature: ByteArray? get() = stability.sentSignature()

    fun forgetPending() = stability.forgetPending()

    fun reset() {
        stability.reset()
        offers.clear()
        gateReasons.clear()
        frameSeq = 0; offerSeq = 0
        structureFirstSeenMs = Long.MIN_VALUE
        lastPlateauSignature = null
        lastSkipReason = null; lastSkipAtMs = Long.MIN_VALUE; skippedSinceLog = 0
        frames = 0; gated = 0; readFailed = 0
        accepted = 0; rejected = 0; encodeRejected = 0
        commits = 0; unmatchedCommits = 0; plateauDumps = 0
        lastError = null; lastCommit = null; lastOutcome = null
    }

    /**
     * The panel no longer holds the card last offered here, so the structure it
     * carried must be allowed to become a candidate again even if the signature
     * is identical.
     *
     * Called when the sender withdraws an uncommitted offer, clears the resident,
     * or disconnects. The next eligible observation may offer the same pixels again.
     *
     * `structureFirstSeenMs` is deliberately left alone. It timestamps the
     * plateau currently being observed, not the resident, and resetting it would
     * make the next `changeToDisplayMs` look shorter than the wait the user saw.
     *
     * @return true if a reference was actually dropped.
     */
    fun invalidateResident(reason: String, atMs: Long): Boolean {
        if (!stability.invalidateResident()) return false
        emit(JSONObject().put("event", "LARGE_RESIDENT_REFERENCE_INVALIDATED")
            .put("reason", reason)
            .put("elapsedRealtimeMs", atMs))
        return true
    }

    /**
     * Worker half. Returns null when the frame was refused or could not be read;
     * [lastOutcome] then holds [Outcome.GATED] or [Outcome.READ_FAILED].
     *
     * [read] is invoked only after every gate passed, and only for the core rect
     * the geometry computed. Null means the plane could not be read.
     */
    fun prepare(viewport: VisualRect, nowMs: Long, gate: LargeCardGate,
                read: (VisualRect) -> IntArray?): Frame? {
        frames++
        if (!gate.open) {
            gated++
            gateReasons[gate.reason] = (gateReasons[gate.reason] ?: 0) + 1
            logSkip(gate.reason, gate.detail, nowMs)
            lastOutcome = Outcome.GATED
            return null
        }

        val rect = try {
            LargeCardGeometry.coreRect(viewport)
        } catch (e: IllegalArgumentException) {
            // A viewport the geometry refuses is a capture-shape problem, not a
            // pixel problem: refuse before touching the plane, and say so.
            gated++
            gateReasons["CORE_RECT_INVALID"] = (gateReasons["CORE_RECT_INVALID"] ?: 0) + 1
            logSkip("CORE_RECT_INVALID", JSONObject()
                .put("viewport", JSONObject().put("w", viewport.width).put("h", viewport.height))
                .put("error", e.message), nowMs)
            lastOutcome = Outcome.GATED
            return null
        }

        val t0 = nanoTime()
        val core = read(rect)
        if (core == null || core.size != rect.width * rect.height) {
            readFailed++
            logSkip("CORE_READ_FAILED", JSONObject()
                .put("rect", rectJson(rect))
                .put("pixels", core?.size ?: JSONObject.NULL), nowMs)
            lastOutcome = Outcome.READ_FAILED
            return null
        }
        val t1 = nanoTime()
        val card = LargeCardResampler.resample(core, rect.width, rect.height,
            LargeCardResampler.OUT_WIDTH, LargeCardResampler.OUT_HEIGHT)
        val t2 = nanoTime()
        val indices = LargeGuidanceEncoder.nearestIndex(card)
        val t3 = nanoTime()
        val signature = StructureSignature.of(indices)
        val t4 = nanoTime()
        lastOutcome = Outcome.OBSERVED
        return Frame(nowMs, rect, signature, indices, card, gate, t0, t4,
            ms(t0, t1), ms(t1, t2), ms(t2, t3), ms(t3, t4))
    }

    /** Main-thread half: stability decision, encode, transport offer, verdict. */
    fun decide(frame: Frame): Outcome {
        val decision = stability.observe(frame.signature, frame.nowMs)
        // stableCount == 1 means the pending structure was just replaced: this is
        // the first frame of the structure a later candidate would carry.
        if (decision.stableCount == 1) structureFirstSeenMs = frame.nowMs

        emit(JSONObject()
            .put("event", "LARGE_FRAME")
            .put("frameSeq", ++frameSeq)
            .put("elapsedRealtimeMs", frame.nowMs)
            .put("rect", rectJson(frame.rect))
            .put("cropMs", frame.cropMs)
            .put("resampleMs", frame.resampleMs)
            .put("quantiseMs", frame.quantiseMs)
            .put("signatureMs", frame.signatureMs)
            .put("workerMs", frame.cropMs + frame.resampleMs + frame.quantiseMs + frame.signatureMs)
            .put("mainWaitMs", ms(frame.preparedNano, nanoTime()))
            .put("distanceToSent", round(decision.distanceToSent))
            .put("stableCount", decision.stableCount)
            .put("confirmed", decision.confirmed)
            .put("changed", decision.changed)
            .put("candidate", decision.candidate)
            .put("inChangeGap", decision.inChangeGap)
            .put("structureFirstSeenMs", structureFirstSeenMs)
            .put("gate", frame.gate.detail))

        if (decision.inChangeGap) maybePlateau(decision, frame)

        if (!decision.candidate) {
            lastOutcome = Outcome.OBSERVED
            return Outcome.OBSERVED
        }

        val e0 = nanoTime()
        val asset = try {
            LargeGuidanceEncoder.encodeIndices(frame.indices)
        } catch (e: IllegalArgumentException) {
            // A four-colour card that will not fit 8 KB is not a card we want on
            // the panel (noise compresses badly). Clear the candidate so the next
            // stable frame can try again instead of waiting for a verdict that
            // will never come.
            encodeRejected++
            lastError = "LARGE_ENCODE_REJECTED:${e.message}"
            stability.markRejected()
            emit(JSONObject().put("event", "LARGE_ENCODE_REJECTED").put("frameSeq", frameSeq)
                .put("elapsedRealtimeMs", frame.nowMs).put("error", e.message)
                .put("distanceToSent", round(decision.distanceToSent)))
            lastOutcome = Outcome.ENCODE_REJECTED
            return Outcome.ENCODE_REJECTED
        }
        val e1 = nanoTime()

        val offer = Offer(++offerSeq, asset.hash, frame.nowMs, structureFirstSeenMs, decision.distanceToSent)
        emit(JSONObject().put("event", "LARGE_CANDIDATE").put("offerId", offer.id)
            .put("elapsedRealtimeMs", frame.nowMs).put("hash", offer.hash)
            .put("distanceToSent", round(decision.distanceToSent))
            .put("stableCount", decision.stableCount)
            .put("encodeMs", ms(e0, e1))
            .put("payloadBytes", asset.bytes.size).put("crc", asset.crc)
            .put("structureFirstSeenMs", offer.firstSeenAtMs)
            .put("frameSeq", frameSeq))

        val took = send(asset)
        // Frame time plus everything this frame has cost so far: spans worker,
        // main hand-off and the offer itself, all in the caller's clock domain.
        offer.acceptedAtMs = frame.nowMs + Math.round(ms(frame.startedNano, nanoTime()))
        if (!took) {
            rejected++
            lastError = "LARGE_TRANSPORT_REJECTED"
            stability.markRejected()
            emit(JSONObject().put("event", "LARGE_REJECTED").put("offerId", offer.id)
                .put("elapsedRealtimeMs", frame.nowMs).put("hash", offer.hash)
                .put("reason", lastError)
                .put("consecutiveRejections", stability.consecutiveRejections))
            lastOutcome = Outcome.REJECTED
            return Outcome.REJECTED
        }
        accepted++
        stability.markSent(frame.nowMs)
        lastError = null
        remember(offer)
        emit(JSONObject().put("event", "LARGE_ACCEPTED").put("offerId", offer.id)
            .put("elapsedRealtimeMs", frame.nowMs).put("hash", offer.hash)
            .put("acceptedElapsedRealtimeMs", offer.acceptedAtMs)
            .put("acceptAfterOfferMs", offer.acceptedAtMs - offer.atMs)
            .put("payloadBytes", asset.bytes.size))
        lastOutcome = Outcome.ACCEPTED
        return Outcome.ACCEPTED
    }

    /** Single-thread convenience: [prepare] immediately followed by [decide]. */
    fun onFrame(viewport: VisualRect, nowMs: Long, gate: LargeCardGate,
                read: (VisualRect) -> IntArray?): Outcome {
        val frame = prepare(viewport, nowMs, gate, read) ?: return lastOutcome ?: Outcome.GATED
        return decide(frame)
    }

    /**
     * The receiver committed `hash` at `atMs` (`status=1`). Returns the row that
     * should be logged, or null when no offer with that hash is pending -- which
     * the runtime must count, because an unmatched commit means the table lost
     * the offer and `changeToDisplayMs` for that card is unrecoverable.
     *
     * [transportStartedAtMs] is the absolute time of the first card frame that
     * reached the wire (the sender's `writeStartElapsedRealtimeMs`). Passing it
     * in keeps the two transport segments -- "accepted, waiting for the stage"
     * and "on the wire" -- separable; -1 means the sender did not report one and
     * the segments are then omitted rather than guessed.
     */
    fun onCommitted(hash: String, atMs: Long, transportStartedAtMs: Long = -1L): JSONObject? {
        val offer = offers.remove(hash)
        if (offer == null) {
            unmatchedCommits++
            return null
        }
        commits++
        val row = JSONObject()
            .put("event", "LARGE_ON_PANEL")
            .put("offerId", offer.id)
            .put("hash", hash)
            .put("committedElapsedRealtimeMs", atMs)
            .put("offeredElapsedRealtimeMs", offer.atMs)
            .put("acceptedElapsedRealtimeMs", offer.acceptedAtMs)
            .put("transportStartedElapsedRealtimeMs", transportStartedAtMs)
            .put("structureFirstSeenMs", offer.firstSeenAtMs)
            .put("distanceToSent", round(offer.distance))
            // Confirmed frame -> status=1: "decided to send" to "on the panel".
            .put("pipelineE2eMs", (atMs - offer.atMs).coerceAtLeast(0))
            // Transport ownership -> status=1.
            .put("acceptToCommitMs", (atMs - offer.acceptedAtMs).coerceAtLeast(0))
            // First frame of the new structure -> status=1. This is the only
            // number that answers "how long after the picture changed did the
            // panel change", and it includes the stability window on purpose.
            .put("changeToDisplayMs", (atMs - offer.firstSeenAtMs).coerceAtLeast(0))
        if (transportStartedAtMs > 0) {
            // Ownership -> first byte on the wire: time spent waiting for the
            // shared stage (a maneuver in flight, a busy queue).
            row.put("acceptToTransportStartMs", (transportStartedAtMs - offer.acceptedAtMs).coerceAtLeast(0))
            // First byte -> terminal ACK: the BLE transfer itself.
            row.put("transportStartToCommitMs", (atMs - transportStartedAtMs).coerceAtLeast(0))
        }
        lastCommit = row
        return row
    }

    fun summary(): JSONObject {
        val reasons = JSONObject()
        gateReasons.entries.sortedByDescending { it.value }.forEach { reasons.put(it.key, it.value) }
        return JSONObject()
            .put("frames", frames)
            .put("gated", gated)
            .put("readFailed", readFailed)
            .put("candidates", candidates)
            .put("accepted", accepted)
            .put("rejected", rejected)
            .put("consecutiveRejections", consecutiveRejections)
            .put("rateLimited", rateLimited)
            .put("gapPlateaus", gapPlateaus)
            .put("plateauDumps", plateauDumps)
            .put("encodeRejected", encodeRejected)
            .put("commits", commits)
            .put("unmatchedCommits", unmatchedCommits)
            .put("pendingOffers", offers.size)
            .put("gateReasons", reasons)
            .put("lastError", lastError ?: JSONObject.NULL)
    }

    private fun maybePlateau(decision: LargeCardStability.Decision, frame: Frame) {
        // Dedupe by structure, not by time: a slow pan produces a new plateau
        // every few frames that is only ~0.03 from the previous one, and dumping
        // each of those would bury the one that actually matters.
        val previous = lastPlateauSignature
        if (previous != null && StructureSignature.distance(previous, frame.signature) <= StructureSignature.STABLE_DISTANCE) return
        lastPlateauSignature = frame.signature.copyOf()
        plateauDumps++
        onPlateau(Plateau(decision.distanceToSent, decision.stableCount, frame.nowMs, frame.card.copyOf()))
    }

    private fun remember(offer: Offer) {
        if (offers.size >= MAX_PENDING_OFFERS) {
            offers.entries.minByOrNull { it.value.id }?.let { offers.remove(it.key) }
        }
        offers[offer.hash] = offer
    }

    private fun logSkip(reason: String, detail: JSONObject, nowMs: Long) {
        // A closed gate repeats every frame. Log the transition and then one
        // sample per interval, with the count that was folded in, so a 10-minute
        // "no card" stretch costs ~300 rows instead of ~1,200 and still shows
        // that it was continuous.
        val changed = reason != lastSkipReason
        val due = lastSkipAtMs == Long.MIN_VALUE || nowMs < lastSkipAtMs || nowMs - lastSkipAtMs >= skipLogIntervalMs
        if (!changed && !due) {
            skippedSinceLog++
            return
        }
        emit(JSONObject().put("event", "LARGE_SKIP").put("reason", reason)
            .put("elapsedRealtimeMs", nowMs).put("detail", detail)
            .put("suppressed", skippedSinceLog))
        lastSkipReason = reason
        lastSkipAtMs = nowMs
        skippedSinceLog = 0
    }

    private fun ms(from: Long, to: Long): Double = round((to - from) / 1e6)

    private fun round(v: Double): Double = Math.round(v * 1000.0) / 1000.0

    private fun rectJson(r: VisualRect) = JSONObject()
        .put("left", r.left).put("top", r.top).put("right", r.right).put("bottom", r.bottom)
        .put("w", r.width).put("h", r.height)
}
