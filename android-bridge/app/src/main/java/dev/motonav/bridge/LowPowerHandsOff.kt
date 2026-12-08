package dev.motonav.bridge

/**
 * Low-power / hands-off display mode (WB-TRIAL-04).
 *
 * Scope is display state only. Nothing in this file touches the navigation session, the
 * visual pipeline, MediaProjection lifecycle, BLE/GATT scheduling or the H569 renderer.
 *
 * Mechanism is app-scoped: one overlay window owned by this process carries
 * FLAG_KEEP_SCREEN_ON and a low WindowManager.LayoutParams.screenBrightness.
 * No system setting is ever written, so leaving the mode is "remove our window".
 *
 * Both window effects are only adopted by the window manager when it runs a placement pass
 * *after* the window has been drawn; the pass triggered by addView() runs before the first
 * frame. The controller therefore forces exactly one more pass after that frame — without it
 * the window is visible with the low brightness request / FLAG_KEEP_SCREEN_ON and neither takes effect
 * (measured on the K40 / Android 13). No state here claims a measured panel value: no
 * app-visible API reports the brightness the display actually uses.
 *
 * This file stays free of android.* imports so the state machine is unit-testable on the JVM.
 */

/** OFF and the two transitional states are short-lived; ERROR still reports what is (not) held. */
enum class HandsOffState { OFF, ENTERING, ACTIVE, EXITING, ERROR }

/**
 * What this app owned *before* the mode started. Recorded so the operator can see the
 * restore target, not because we intend to write any of it back: brightness and keep-awake
 * are only ever expressed through our own window.
 */
data class DisplayBaseline(
    val systemBrightness: Int?,      // Settings.System.SCREEN_BRIGHTNESS at enter; null if unreadable
    val brightnessMode: Int?,        // Settings.System.SCREEN_BRIGHTNESS_MODE at enter; null if unreadable
    val appWindowBrightness: Float?, // this app's own activity override before enter; null = none
    val appKeepScreenOn: Boolean     // did this app already keep the screen on before enter
)

/** Everything the operator needs to answer "what do we hold right now, and can we undo it". */
data class HandsOffSnapshot(
    val state: HandsOffState = HandsOffState.OFF,
    val baseline: DisplayBaseline? = null,
    val overlayAttached: Boolean = false,
    /** Our window carries FLAG_KEEP_SCREEN_ON. A visible window holds the screen by contract. */
    val keepScreenOn: Boolean = false,
    val brightnessRequested: Float? = null,
    /**
     * Our window *parameters* carry [brightnessRequested]. This is a request, not an observation:
     * adoption needs a placement pass after the first frame (see the controller), and no
     * app-visible API reports the value the display actually uses. Nothing may treat this flag
     * as proof of a dimmed screen.
     */
    val brightnessRequestInWindow: Boolean = false,
    val brightnessYielded: Boolean = false,
    /**
     * A window we registered may still exist although we could not remove or confirm it.
     * While this is true the mode is not OFF from the system's point of view: re-entering is
     * blocked and the only allowed move is another close attempt.
     */
    val pendingCleanup: Boolean = false,
    val partial: Boolean = false,
    val note: String? = null
) {
    val active: Boolean get() = state == HandsOffState.ACTIVE
    /**
     * True only while we hold something that must be given back (the overlay window and the two
     * overrides it carries). A failed attach holds nothing, so it reports false; an unconfirmed
     * removal still counts as held until the platform confirms it.
     */
    val restoreAvailable: Boolean get() = state != HandsOffState.OFF && baseline != null &&
        (overlayAttached || keepScreenOn || brightnessRequestInWindow || brightnessYielded || pendingCleanup)
}

sealed interface HandsOffEvent {
    /** Baseline is read by the caller (it needs android APIs) and handed in explicitly. */
    data class Enable(val baseline: DisplayBaseline) : HandsOffEvent
    object OverlayShown : HandsOffEvent
    /**
     * @param windowMayRemain the platform did not confirm removal of a window we registered, so
     *   an override could still be in force (possibly after a late attach).
     */
    data class OverlayFailed(val reason: String, val windowMayRemain: Boolean = false) : HandsOffEvent
    object Disable : HandsOffEvent
    object ExitFinished : HandsOffEvent
    data class ExitFailed(val reason: String) : HandsOffEvent
    /** Settings.System.SCREEN_BRIGHTNESS / _MODE changed while we believe we are ACTIVE. */
    data class SystemBrightnessChanged(val brightness: Int?, val mode: Int?) : HandsOffEvent
    /** The window update that should have given brightness back was rejected. */
    object BrightnessYieldFailed : HandsOffEvent
    /** A previous process recorded ACTIVE but no window can exist any more. */
    data class Recovered(val persistedState: HandsOffState?) : HandsOffEvent
}

sealed interface HandsOffAction {
    data class AttachOverlay(val brightness: Float) : HandsOffAction
    /** null = stop forcing brightness, keep the window (and keep-screen-on) alive. */
    data class SetOverlayBrightness(val brightness: Float?) : HandsOffAction
    object DetachOverlay : HandsOffAction
    data class ObserveBrightness(val enabled: Boolean) : HandsOffAction
    data class Persist(val snapshot: HandsOffSnapshot) : HandsOffAction
    object ClearPersisted : HandsOffAction
}

data class HandsOffTransition(val snapshot: HandsOffSnapshot, val actions: List<HandsOffAction>)

object HandsOffPolicy {
    /**
     * Lowest practical window brightness. The platform clamps this to the panel minimum;
     * the value is a *request*, never proof of a measured power win.
     */
    const val LOW_POWER_BRIGHTNESS = 0.01f

    fun targetBrightness(baseline: DisplayBaseline?): Float {
        val current = baseline?.systemBrightness?.let { (it / 255f).coerceIn(0f, 1f) }
        // Never raise brightness: if the user was already darker than our target, keep theirs.
        return if (current == null) LOW_POWER_BRIGHTNESS else minOf(LOW_POWER_BRIGHTNESS, current)
    }

    fun decide(current: HandsOffSnapshot, event: HandsOffEvent): HandsOffTransition = when (event) {
        is HandsOffEvent.Enable -> when (current.state) {
            HandsOffState.OFF -> enter(current, event.baseline)
            // Re-entry must not overwrite the baseline we recorded the first time.
            HandsOffState.ENTERING -> idle(current, "ALREADY_ENTERING")
            HandsOffState.ACTIVE -> idle(current, "ALREADY_ACTIVE")
            HandsOffState.EXITING -> idle(current, "EXIT_IN_PROGRESS")
            // A failed attempt that still holds a window must be closed before retrying;
            // a failed attempt that holds nothing may retry with a freshly read baseline.
            // An unconfirmed removal counts as still holding: the old window could attach late.
            HandsOffState.ERROR -> if (current.overlayAttached || current.pendingCleanup)
                idle(current, "MODE_ERROR") else enter(current, event.baseline)
        }

        HandsOffEvent.OverlayShown -> when (current.state) {
            HandsOffState.ENTERING -> {
                val active = current.copy(state = HandsOffState.ACTIVE, overlayAttached = true,
                    keepScreenOn = true, brightnessRequestInWindow = true,
                    brightnessRequested = targetBrightness(current.baseline),
                    pendingCleanup = false, note = "ACTIVE")
                HandsOffTransition(active, listOf(HandsOffAction.Persist(active)))
            }
            else -> idle(current, current.note)
        }

        is HandsOffEvent.OverlayFailed -> when (current.state) {
            HandsOffState.ENTERING -> {
                // Nothing is confirmed attached. If the platform could not confirm removal of
                // what we registered, keep the cleanup obligation instead of claiming it is gone.
                val failed = current.copy(state = HandsOffState.ERROR, overlayAttached = false,
                    keepScreenOn = false, brightnessRequestInWindow = false, brightnessRequested = null,
                    pendingCleanup = event.windowMayRemain, partial = event.windowMayRemain,
                    note = event.reason)
                HandsOffTransition(failed, listOf(HandsOffAction.ObserveBrightness(false),
                    HandsOffAction.ClearPersisted))
            }
            HandsOffState.ACTIVE -> {
                // The window died under us; the platform already dropped both overrides.
                val lost = current.copy(state = HandsOffState.ERROR, overlayAttached = false,
                    keepScreenOn = false, brightnessRequestInWindow = false, brightnessRequested = null,
                    pendingCleanup = false, partial = true, note = event.reason)
                HandsOffTransition(lost, listOf(HandsOffAction.ObserveBrightness(false),
                    HandsOffAction.ClearPersisted))
            }
            else -> idle(current, current.note)
        }

        HandsOffEvent.Disable -> when (current.state) {
            // Disabling an already-off mode is a no-op with no actions at all.
            HandsOffState.OFF -> HandsOffTransition(current, emptyList())
            HandsOffState.EXITING -> idle(current, "EXIT_IN_PROGRESS")
            else -> HandsOffTransition(current.copy(state = HandsOffState.EXITING, note = "EXITING"),
                listOf(HandsOffAction.DetachOverlay))
        }

        HandsOffEvent.ExitFinished -> when (current.state) {
            HandsOffState.EXITING -> HandsOffTransition(HandsOffSnapshot(state = HandsOffState.OFF,
                note = "RESTORED"), listOf(HandsOffAction.ObserveBrightness(false),
                HandsOffAction.ClearPersisted))
            else -> idle(current, current.note)
        }

        is HandsOffEvent.ExitFailed -> when (current.state) {
            // The window is still there as far as we can tell: keep the reference (controller)
            // and the cleanup obligation so another close can retry and enable stays blocked.
            HandsOffState.EXITING -> HandsOffTransition(current.copy(state = HandsOffState.ERROR,
                pendingCleanup = true, partial = true, note = event.reason), emptyList())
            else -> idle(current, current.note)
        }

        is HandsOffEvent.SystemBrightnessChanged -> {
            val baseline = current.baseline
            val changed = baseline != null &&
                (event.brightness != baseline.systemBrightness || event.mode != baseline.brightnessMode)
            if (current.state == HandsOffState.ACTIVE && !current.brightnessYielded && changed) {
                // Explicit user/system brightness action wins over the automatic low-power policy.
                val yielded = current.copy(brightnessYielded = true, brightnessRequestInWindow = false,
                    brightnessRequested = null, note = "USER_BRIGHTNESS_WINS")
                HandsOffTransition(yielded, listOf(HandsOffAction.SetOverlayBrightness(null),
                    HandsOffAction.Persist(yielded)))
            } else idle(current, current.note)
        }

        // The yield was committed optimistically before the window update ran. If the platform
        // rejected it the override is still in force, so take the commit back rather than claim
        // the brightness was handed over; the next brightness change may retry.
        HandsOffEvent.BrightnessYieldFailed -> {
            val yieldPending = current.state == HandsOffState.ACTIVE && current.brightnessYielded
            if (yieldPending) {
                val stillForced = current.copy(brightnessYielded = false, brightnessRequestInWindow = true,
                    brightnessRequested = targetBrightness(current.baseline),
                    note = "BRIGHTNESS_YIELD_FAILED")
                HandsOffTransition(stillForced, listOf(HandsOffAction.Persist(stillForced)))
            } else idle(current, current.note)
        }

        is HandsOffEvent.Recovered -> {
            val stale = event.persistedState == HandsOffState.ACTIVE || event.persistedState == HandsOffState.ENTERING
            if (stale) HandsOffTransition(HandsOffSnapshot(state = HandsOffState.OFF,
                note = "PREVIOUS_MODE_ENDED_WITH_PROCESS"), listOf(HandsOffAction.ClearPersisted))
            else HandsOffTransition(HandsOffSnapshot(), emptyList())
        }
    }

    private fun enter(current: HandsOffSnapshot, baseline: DisplayBaseline): HandsOffTransition {
        val entering = current.copy(state = HandsOffState.ENTERING, baseline = baseline,
            overlayAttached = false, keepScreenOn = false, brightnessRequestInWindow = false,
            brightnessRequested = null, brightnessYielded = false, pendingCleanup = false,
            partial = false, note = "ENTERING")
        return HandsOffTransition(entering, listOf(
            HandsOffAction.Persist(entering),
            HandsOffAction.AttachOverlay(targetBrightness(baseline)),
            HandsOffAction.ObserveBrightness(true)))
    }

    private fun idle(current: HandsOffSnapshot, note: String?) =
        HandsOffTransition(if (note == current.note) current else current.copy(note = note), emptyList())

    /**
     * Copy for ACTIVE, kept here (next to the state it describes) so the wording can be asserted
     * in tests. It names the *request* and the scope, never a measured panel value, and a failed
     * hand-back is its own line: reusing the success line there is what silently reported a
     * rejected brightness yield as "lowest brightness".
     */
    fun activeDetail(snapshot: HandsOffSnapshot): String = when {
        snapshot.note == "BRIGHTNESS_YIELD_FAILED" ->
            "屏幕保持常亮；亮度交回失败，仍在请求最低亮度（仅本应用窗口）"
        snapshot.brightnessYielded -> "屏幕保持常亮；亮度已交回系统或你手动设置"
        else -> "屏幕保持常亮；亮度按最低值请求（仅本应用窗口，不改系统设置）"
    }
}

/**
 * Bookkeeping for the one window pass that makes the platform adopt this window's brightness and
 * FLAG_KEEP_SCREEN_ON.
 *
 * Four things must not happen, and each is a state the caller used to get wrong:
 *  - a tick that fires while the window cannot accept the pass must not spend it ("done" was set
 *    before checking attachment, so a window that attached later never got the pass at all);
 *  - attachment alone must not count as ready. WindowManager only reads both values from windows
 *    it already sees as displayed, so a pass that succeeds between attach and the first frame is
 *    wasted: by the time the frame is drawn there is nothing left to trigger a placement;
 *  - a pass the platform rejected must not be recorded as done (it was only logged);
 *  - the pass must not run twice, because the second run is a real placement the mode never needs.
 *
 * Keeping the decision here (no android imports) makes those rules testable off-device.
 */
class RefreshAttempts(private val maxAttempts: Int = 4) {
    enum class Step { APPLY, WAIT_ATTACH, WAIT_DRAW, RETRY, DONE, FAILED }

    var attempts = 0
        private set
    var done = false
        private set

    /**
     * @param attached the view is attached to a window (a traversal has run for it);
     * @param drawn its first frame has actually been drawn — a later stage than attachment, and
     *   the only state in which the platform's placement pass can pick the window up.
     */
    fun onTick(attached: Boolean, drawn: Boolean): Step = when {
        done -> Step.DONE
        !attached -> Step.WAIT_ATTACH
        !drawn -> Step.WAIT_DRAW
        attempts >= maxAttempts -> Step.FAILED
        else -> { attempts++; Step.APPLY }
    }

    fun onApplied(): Step {
        done = true
        return Step.DONE
    }

    fun onRejected(): Step = if (attempts >= maxAttempts) Step.FAILED else Step.RETRY
}
