package dev.motonav.bridge

import org.json.JSONObject

/**
 * Everything the producer is allowed to know before it touches a pixel.
 *
 * The order is not cosmetic. Each step is cheaper than the next and some of them
 * are prerequisites for the others making sense:
 *
 *  1. **session** -- a token from a previous capture must not write anything.
 *  2. **layout** -- if the accessibility tree says there is no card, the
 *     guidance core rect holds map, so quantising it would be pure cost.
 *  3. **eligibility** -- the frame-accurate EV1 gate (owner, viewport, staleness).
 *  4. **MTU** -- below 247 the frozen protocol emits no v2 wire at all, so even a
 *     perfect card cannot leave the phone.
 *  5. **capability** -- a receiver that answered 13/14 will not take one either.
 *  6. **transport** -- not connected or not enabled yet.
 *
 * Only after all six does `LargeCardPipeline` call its `read` lambda, which is
 * what makes "no pixels are read when a gate is closed" a property of the code
 * rather than of the caller's discipline.
 */
class LargeCardGate private constructor(
    val open: Boolean,
    val reason: String,
    val detail: JSONObject,
    /**
     * True only when the source authoritatively says that no large card is
     * present. A receiver lease must not outlive that source state.
     */
    val withdrawResident: Boolean
) {
    fun json(): JSONObject = JSONObject().put("open", open).put("reason", reason).put("detail", JSONObject(detail.toString()))

    override fun toString(): String = if (open) "OPEN" else "CLOSED:$reason"

    companion object {
        const val OPEN = "OPEN"
        fun open(detail: JSONObject = JSONObject()): LargeCardGate =
            LargeCardGate(true, OPEN, detail, withdrawResident = false)
        fun closed(reason: String, detail: JSONObject = JSONObject()): LargeCardGate =
            LargeCardGate(false, reason, detail, withdrawResident = reason == "LAYOUT_NOT_CANDIDATE")
    }
}

class LargeCardGateInput(
    val sessionCurrent: Boolean,
    val layout: LargeCardLayoutEvidence.Snapshot,
    val eligibility: VisualEligibilityDecision,
    val mtu: Int,
    val capability: Int,
    val transportConnected: Boolean,
    val transportEnabled: Boolean,
    val navigationCurrent: Boolean = true
)

object LargeCardGates {
    /** Frozen protocol floor: below this MTU the sender emits no v2 frame. */
    const val MTU_FLOOR = 247

    fun evaluate(input: LargeCardGateInput): LargeCardGate {
        val layout = input.layout
        val layoutDetail = JSONObject()
            .put("candidate", layout.candidate ?: JSONObject.NULL)
            .put("ageMs", layout.ageMs ?: JSONObject.NULL)
            .put("reason", layout.reason)
            .put("session", layout.session ?: JSONObject.NULL)

        if (!input.sessionCurrent) {
            return LargeCardGate.closed("SESSION_NOT_CURRENT")
        }
        if (!input.navigationCurrent) {
            return LargeCardGate.closed("NAV_AUTHORITY_INACTIVE")
        }
        if (layout.candidate == null) {
            return LargeCardGate.closed(
                if (layout.reason == LargeCardLayoutEvidence.NO_OBSERVATION) "LAYOUT_UNAVAILABLE" else "LAYOUT_UNDECIDED",
                layoutDetail
            )
        }
        if (layout.ageMs == null) {
            // Either the decision came from another M1 generation or its clock ran
            // backwards; both mean "cannot place this evidence in time".
            return LargeCardGate.closed(
                if (layout.reason.startsWith("LAYOUT_")) layout.reason else "LAYOUT_SESSION_MISMATCH",
                layoutDetail
            )
        }
        if (layout.ageMs < 0) {
            // Evidence from the future is not fresh evidence: a backwards clock
            // would otherwise pass every age test below.
            return LargeCardGate.closed("LAYOUT_CLOCK_REVERSED", layoutDetail)
        }
        if (layout.ageMs > LargeCardLayoutEvidence.MAX_AGE_MS) {
            return LargeCardGate.closed("LAYOUT_STALE", layoutDetail)
        }
        if (!layout.candidate) {
            return LargeCardGate.closed("LAYOUT_NOT_CANDIDATE", layoutDetail)
        }
        if (!input.eligibility.eligible) {
            return LargeCardGate.closed("NOT_ELIGIBLE", JSONObject()
                .put("reason", input.eligibility.reason).put("layout", layoutDetail))
        }
        if (input.mtu < MTU_FLOOR) {
            return LargeCardGate.closed("MTU_BELOW_247", JSONObject().put("mtu", input.mtu).put("floor", MTU_FLOOR))
        }
        if (input.capability == CAP_UNSUPPORTED) {
            return LargeCardGate.closed("CAPABILITY_WITHDRAWN", JSONObject().put("capability", input.capability))
        }
        if (!input.transportConnected || !input.transportEnabled) {
            return LargeCardGate.closed("TRANSPORT_NOT_READY", JSONObject()
                .put("connected", input.transportConnected).put("enabled", input.transportEnabled))
        }
        return LargeCardGate.open(JSONObject()
            .put("layoutAgeMs", layout.ageMs)
            .put("layoutReason", layout.reason)
            .put("eligibility", input.eligibility.reason)
            .put("mtu", input.mtu)
            .put("capability", input.capability))
    }
}
