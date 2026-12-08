package dev.motonav.bridge

/**
 * One eligible frame in, at most one asset out -- and only when the transport
 * says it took it.
 *
 * Cost profile per frame: quantise (35,020 px x 4 palette entries) + signature
 * (35,020 px into 442 cells). Encoding (PackBits over 8,755 bytes) only happens
 * on a frame that is offered, so the steady-state cost is the signature, not
 * the codec.
 *
 * The producer never decides *whether* the transport may write: [send] is the
 * caller's `observeLarge()`, which keeps its own MTU, capability, session and
 * preemption rules. That is exactly why [send] must return whether the sender
 * took ownership: `observeLarge()` refuses silently in several states
 * (not connected, MTU < 247, capability withdrawn), and a refusal must leave
 * the structure un-sent so the next stable frame can try again.
 */
class LargeCardProducer(
    /** Returns true iff the transport has taken ownership of this asset. */
    private val send: (LargeGuidanceAsset) -> Boolean
) {
    private val stability = LargeCardStability()

    var framesSeen = 0L; private set
    /** Assets the transport accepted. */
    var assetsSent = 0L; private set
    /** Assets offered and refused; retried on the next stable frame. */
    var assetsRejected = 0L; private set
    /** Hash of the last **accepted** asset; null before the first. */
    var lastSentHash: String? = null; private set
    /** Set when the last offered frame could not be encoded or was refused. */
    var lastError: String? = null; private set

    class Outcome(
        val decision: LargeCardStability.Decision,
        /** Non-null only when the transport accepted the asset. */
        val asset: LargeGuidanceAsset?,
        /** Hash of the asset that was offered, accepted or not. */
        val offeredHash: String?,
        val error: String?
    )

    fun reset() {
        stability.reset()
        framesSeen = 0
        assetsSent = 0
        assetsRejected = 0
        lastSentHash = null
        lastError = null
    }

    fun sentSignature(): ByteArray? = stability.sentSignature()
    fun awaitingVerdict(): Boolean = stability.awaitingVerdict

    /** @see LargeCardStability.invalidateResident */
    fun invalidateResident(): Boolean = stability.invalidateResident()

    /** `rgb` is `206*170` 0xRRGGBB, row major. */
    fun onFrame(rgb: IntArray, nowMs: Long): Outcome {
        framesSeen++
        val indices = LargeGuidanceEncoder.nearestIndex(rgb)
        val signature = StructureSignature.of(indices)
        val decision = stability.observe(signature, nowMs)
        if (!decision.candidate) return Outcome(decision, null, null, null)

        val asset = try {
            LargeGuidanceEncoder.encodeIndices(indices)
        } catch (e: IllegalArgumentException) {
            // A four-colour card that will not fit 8 KB is not a card we want on
            // the panel. Clear the candidate so the next stable frame can try
            // again instead of the tracker waiting for a verdict that never comes.
            lastError = "LARGE_ENCODE_REJECTED:${e.message}"
            stability.markRejected()
            return Outcome(decision, null, null, lastError)
        }

        if (!send(asset)) {
            // The transport refused (MTU gate / capability / link). Nothing is
            // marked sent, so this structure will be offered again.
            lastError = "LARGE_TRANSPORT_REJECTED"
            assetsRejected++
            stability.markRejected()
            return Outcome(decision, null, asset.hash, lastError)
        }

        stability.markSent(nowMs)
        lastError = null
        lastSentHash = asset.hash
        assetsSent++
        return Outcome(decision, asset, asset.hash, null)
    }
}
