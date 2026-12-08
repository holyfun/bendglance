package dev.motonav.bridge

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.database.ContentObserver
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager

/**
 * App-glue for the low-power / hands-off display mode.
 *
 * The only thing this class actually owns is one 1x1 overlay window carrying
 * FLAG_KEEP_SCREEN_ON and a low screenBrightness. Both effects are window-scoped, so:
 *  - no global setting is written (nothing to un-write),
 *  - the state lives in the process, not in an Activity (survives Activity rebuild),
 *  - if the process is killed the window dies with it and the platform drops both overrides.
 *
 * It does not start a service, hold a wake lock, or talk to the navigation/BLE/visual code.
 */
// Holds the application context and this app's own overlay view on purpose: the mode must outlive
// any Activity, and the view is removed as soon as the mode is closed.
@SuppressLint("StaticFieldLeak")
object LowPowerHandsOff {
    private const val TAG = "LowPowerHandsOff"
    private const val PREFS = "low-power-hands-off"
    private const val KEY_RECORD = "record"
    private const val WINDOW_TITLE = "motonav-low-power-hands-off"

    private val main = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    private var initialized = false
    private var observer: ContentObserver? = null
    private val hold = OverlaySlot<View>()
    private var overlayParams: WindowManager.LayoutParams? = null

    var snapshot: HandsOffSnapshot = HandsOffSnapshot()
        private set

    fun initialize(context: Context) {
        appContext = context.applicationContext
        if (initialized) return
        initialized = true
        val persisted = HandsOffRecord.decode(prefs()?.getString(KEY_RECORD, null))
        // A window cannot outlive its process: anything recorded as ACTIVE is already gone,
        // so the honest state after a process restart is OFF plus a note saying so.
        if (persisted != null) feed(HandsOffEvent.Recovered(persisted.state))
    }

    fun canDrawOverlays(context: Context): Boolean =
        runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)

    fun enable(context: Context) = onMain {
        initialize(context)
        feed(HandsOffEvent.Enable(readBaseline(context)))
    }

    fun disable() = onMain { if (initialized) feed(HandsOffEvent.Disable) }

    // ---- operator-facing text (kept here so the product and debug pages agree) ----

    /** Engaged means "a window is (or is being) held", so the next tap must be a disable. */
    fun isEngaged(): Boolean = snapshot.state == HandsOffState.ACTIVE ||
        snapshot.state == HandsOffState.ENTERING || snapshot.overlayAttached || snapshot.pendingCleanup

    fun actionLabel(): String = if (isEngaged()) "关闭低功耗导航" else "开启低功耗导航"

    fun productDetail(): String = when (snapshot.state) {
        // ACTIVE now means the post-first-frame pass was accepted, so both window effects are
        // actually in force. The copy still names the scope and never claims a measured panel
        // value, and it has a separate line for "the user took brightness back and we could not
        // hand it over", which used to be silently reported as success.
        HandsOffState.ACTIVE -> HandsOffPolicy.activeDetail(snapshot)
        HandsOffState.ENTERING -> "正在开启低功耗导航…"
        HandsOffState.EXITING -> "正在关闭低功耗导航…"
        HandsOffState.ERROR -> "低功耗导航未生效：${reasonText(snapshot.note)}" +
            if (snapshot.pendingCleanup) "；旧窗口可能仍在，请再点一次“关闭低功耗导航”" else ""
        HandsOffState.OFF -> "未开启时屏幕会按系统超时自动锁定"
    }

    fun debugLines(): List<String> = listOf(
        "低功耗：${snapshot.state.name}${if (snapshot.partial) " · PARTIAL" else ""}",
        "窗口引用：${if (hold.hasWindow) "持有" else "无"}",
        "亮度请求：${snapshot.brightnessRequested?.let { format(it) } ?: "无"}（仅窗口参数）" +
            if (snapshot.brightnessYielded) "（已让出）" else "",
        "亮度采用：${adoptionText()}",
        "保持常亮：${yesNo(snapshot.keepScreenOn)}",
        "可恢复基线：${yesNo(snapshot.restoreAvailable)}",
        "待清理窗口：${yesNo(snapshot.pendingCleanup)}",
        "基线：亮度=${snapshot.baseline?.systemBrightness ?: "?"} 模式=${snapshot.baseline?.brightnessMode ?: "?"} " +
            "本应用常亮=${yesNo(snapshot.baseline?.appKeepScreenOn == true)}",
        "备注：${snapshot.note ?: "无"}")

    /** Only ever states what was observed: the update call, not the panel value. */
    private fun adoptionText(): String = when (snapshot.state) {
        HandsOffState.ACTIVE -> "首帧后重排已提交；系统最终值应用内不可读"
        HandsOffState.ENTERING -> "等待首帧后重排"
        HandsOffState.ERROR -> "未确认（${snapshot.note ?: "无备注"}）"
        else -> "无"
    }

    private fun reasonText(note: String?): String = when {
        note == null -> "原因未记录"
        note.startsWith("NO_OVERLAY_PERMISSION") -> "系统未授予“显示在其他应用上层”权限"
        note.startsWith("ATTACH_FAILED") -> "系统拒绝添加上层窗口（$note）"
        note.startsWith("WINDOW_NOT_ATTACHED") -> "上层窗口未真正显示"
        note.startsWith("WINDOW_NOT_DRAWN") -> "上层窗口已挂载但未绘制出首帧，无法确认生效"
        note.startsWith("WINDOW_DETACHED") -> "上层窗口已被系统移除"
        note.startsWith("WINDOW_GONE") -> "上层窗口已不存在"
        note.startsWith("REFRESH_FAILED") -> "窗口已显示但重排未被接受，亮度与常亮都未生效"
        note.startsWith("BRIGHTNESS_YIELD_FAILED") -> "亮度未能交回，仍在请求最低亮度"
        note.startsWith("STALE_WINDOW_REMAINS") -> "旧的上层窗口未能撤销，请再点一次关闭"
        note.startsWith("DETACH_FAILED") -> "撤销上层窗口失败，可再点一次关闭（$note）"
        else -> note
    }

    private fun yesNo(value: Boolean) = if (value) "是" else "否"
    private fun format(value: Float) = String.format(java.util.Locale.US, "%.3f", value)

    // ---- state machine pumping ----

    private fun feed(event: HandsOffEvent) {
        val transition = HandsOffPolicy.decide(snapshot, event)
        snapshot = transition.snapshot
        val deferred = run(transition.actions)
        deferred?.let { feed(it) }
        // A brightness change made while we were still ENTERING was not actionable yet.
        // Re-sample once the window is live so the change is not silently lost.
        if (event is HandsOffEvent.OverlayShown && snapshot.active) reconcileBrightness()
        // One line per transition so a PC-side capture can be aligned with dumpsys timestamps.
        Log.i(TAG, "event=${event.javaClass.simpleName} state=${snapshot.state} " +
            "note=${snapshot.note} attached=${snapshot.overlayAttached} keep=${snapshot.keepScreenOn} " +
            "sbrt=${snapshot.brightnessRequested} yield=${snapshot.brightnessYielded} " +
            "pending=${snapshot.pendingCleanup}")
    }

    /**
     * Applies actions in order; returns at most one event that must be fed back.
     *
     * A rejected brightness update stops the list before Persist runs: persisting a state the
     * window never accepted is exactly how a failed yield used to be reported as a success.
     */
    private fun run(actions: List<HandsOffAction>): HandsOffEvent? {
        var deferred: HandsOffEvent? = null
        for (action in actions) when (action) {
            is HandsOffAction.AttachOverlay -> deferred = attach(action.brightness)
            is HandsOffAction.SetOverlayBrightness -> when (setBrightness(action.brightness)) {
                BrightnessApply.OK -> Unit
                BrightnessApply.NO_WINDOW -> return HandsOffEvent.OverlayFailed("WINDOW_GONE")
                BrightnessApply.REJECTED -> return HandsOffEvent.BrightnessYieldFailed
            }
            HandsOffAction.DetachOverlay -> deferred = detach()
            is HandsOffAction.ObserveBrightness -> observe(action.enabled)
            is HandsOffAction.Persist -> persist(action.snapshot)
            HandsOffAction.ClearPersisted -> clearPersisted()
        }
        return deferred
    }

    private fun readBaseline(context: Context): DisplayBaseline {
        val resolver = context.contentResolver
        val brightness = runCatching {
            Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS)
        }.getOrNull()
        val mode = runCatching {
            Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE)
        }.getOrNull()
        val attributes = (context as? Activity)?.window?.attributes
        return DisplayBaseline(
            systemBrightness = brightness, brightnessMode = mode,
            appWindowBrightness = attributes?.screenBrightness?.takeIf { it >= 0f },
            appKeepScreenOn = attributes != null &&
                (attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0)
    }

    private fun attach(brightness: Float): HandsOffEvent? {
        val context = appContext ?: return HandsOffEvent.OverlayFailed("NO_CONTEXT")
        val manager = context.getSystemService(WindowManager::class.java)
            ?: return HandsOffEvent.OverlayFailed("NO_WINDOW_MANAGER")
        // A reference that survives without a live window is the leftover of a failed attempt.
        // Returning "shown" for it is what made a retry report ACTIVE with nothing on screen,
        // so unwind it here and attach a fresh window instead.
        hold.current()?.let { stale ->
            if (stale.isAttachedToWindow) {
                // Attached is not the same as adopted. Run the same post-first-frame pass instead
                // of promoting an existing window to ACTIVE on attachment alone; invalidate() only
                // asks our own window for a fresh frame, since an idle view will not draw again.
                stale.invalidate()
                startPolicyRefresh(stale)
                return null
            }
            if (!discardWindow(stale, manager))
                return HandsOffEvent.OverlayFailed("STALE_WINDOW_REMAINS", windowMayRemain = true)
        }
        if (!canDrawOverlays(context)) return HandsOffEvent.OverlayFailed("NO_OVERLAY_PERMISSION")
        val params = WindowManager.LayoutParams(1, 1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            screenBrightness = brightness
            title = WINDOW_TITLE
        }
        val view = View(context)
        return try {
            manager.addView(view, params)
            hold.adopt(view)
            overlayParams = params
            watchWindow(view)
            // addView() only registers the window: it is neither drawn nor able to carry its two
            // effects yet. Stay ENTERING until the post-first-frame pass below is accepted.
            startPolicyRefresh(view)
            null
        } catch (error: Exception) {
            Log.w(TAG, "overlay attach rejected", error)
            // A rejected addView can still have registered the window. Only forget it once the
            // platform confirms removal; otherwise keep ownership so a close can retry.
            if (removeWindow(view, manager) is Removal.Failed) {
                hold.adopt(view)
                overlayParams = params
                HandsOffEvent.OverlayFailed("ATTACH_FAILED:${error.javaClass.simpleName}",
                    windowMayRemain = true)
            } else {
                hold.clearIfCurrent(view)
                overlayParams = null
                HandsOffEvent.OverlayFailed("ATTACH_FAILED:${error.javaClass.simpleName}")
            }
        }
    }

    /**
     * Drives the one layout pass that makes the platform adopt this window's brightness and
     * FLAG_KEEP_SCREEN_ON, and promotes to ACTIVE only when that pass was accepted.
     *
     * Why the pass is needed (measured on the Redmi K40 / MIUI, Android 13): WindowManager reads
     * both values in its placement pass, and that pass only considers windows where
     * `isDisplayed()` is true, i.e. already drawn. The pass triggered by addView() runs before our
     * first frame, so both window-scoped effects are skipped and nothing recomputes them — the
     * window is visible with the low brightness request / FLAG_KEEP_SCREEN_ON while the screen keeps its old
     * brightness and still times out. A later placement (another app coming to the foreground) is
     * what makes the platform adopt them, which is exactly the "works after switching to the map"
     * behaviour we saw. One updateViewLayout() after the first frame produces that placement
     * without touching navigation, input, power keys or global settings.
     *
     * The old version marked the pass "done" before checking whether the window could take it, so
     * a fallback tick that fired while the window was still attaching burned the only chance and
     * the mode reported ACTIVE with zero window updates. [PolicyRefresh] keeps trying until the
     * pass is accepted, and reports a failure when it never is.
     */
    private fun startPolicyRefresh(view: View) {
        val manager = appContext?.getSystemService(WindowManager::class.java)
        PolicyRefresh(
            view = view,
            handler = main,
            isOwned = { hold.isCurrent(view) },
            applyLayout = { applyLayout(view) },
            onApplied = { feed(HandsOffEvent.OverlayShown) },
            onFailed = { reason ->
                // The window is visible but does not carry its two effects. Drop it instead of
                // leaving something on screen we cannot vouch for; if the platform will not
                // confirm the removal, keep ownership so "close" can retry.
                val removed = discardWindow(view, manager)
                feed(HandsOffEvent.OverlayFailed(reason, windowMayRemain = !removed))
            }).start()
    }

    /** @return true only when the platform accepted the update call. */
    private fun applyLayout(view: View): Boolean {
        val params = overlayParams ?: return false
        val manager = appContext?.getSystemService(WindowManager::class.java) ?: return false
        return try {
            manager.updateViewLayout(view, params)
            Log.i(TAG, "window re-applied after first frame")
            true
        } catch (error: Exception) {
            Log.w(TAG, "window re-apply rejected", error)
            false
        }
    }

    /**
     * The window can disappear for reasons outside this mode (permission revoked, OEM cleanup,
     * display change). Losing it drops both overrides with it, so report that instead of leaving
     * the UI claiming a dimmed, always-on screen. The callback is bound to this exact instance,
     * so a late detach from an abandoned window cannot touch its successor.
     */
    private fun watchWindow(view: View) {
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(attached: View) = Unit
            override fun onViewDetachedFromWindow(detached: View) {
                main.post { reportWindowLost(detached) }
            }
        })
    }

    private fun reportWindowLost(view: View) {
        if (!hold.isCurrent(view)) return // our own removeView, or an abandoned window
        if (snapshot.state != HandsOffState.ACTIVE && snapshot.state != HandsOffState.ENTERING) return
        hold.clearIfCurrent(view)
        overlayParams = null
        feed(HandsOffEvent.OverlayFailed("WINDOW_DETACHED"))
    }

    private sealed interface Removal {
        object Removed : Removal
        data class Failed(val reason: String) : Removal
    }

    /**
     * Asks the platform to drop [view]. Built on the fact that addView() registers the window
     * before the first traversal, so "not attached yet" must still be removed — skipping it
     * leaves a window that can attach later with both overrides still in force.
     */
    private fun removeWindow(view: View, manager: WindowManager?): Removal {
        if (manager == null) return Removal.Failed("NO_WINDOW_MANAGER")
        return try {
            manager.removeView(view)
            Removal.Removed
        } catch (error: IllegalArgumentException) {
            // Not registered with this WindowManager, so it can never attach later.
            if (view.isAttachedToWindow) Removal.Failed("ILLEGAL_ARGUMENT") else Removal.Removed
        } catch (error: Exception) {
            Log.w(TAG, "window removal rejected", error)
            Removal.Failed(error.javaClass.simpleName)
        }
    }

    /**
     * Drops an unusable window. The reference is kept until removal is *confirmed*: a failed
     * cleanup must stay retryable instead of being forgotten while the window may live on.
     */
    private fun discardWindow(view: View, manager: WindowManager?): Boolean {
        val removed = hold.discard(view) { removeWindow(view, manager) is Removal.Removed }
        if (removed) overlayParams = null
        else Log.w(TAG, "window cleanup failed; keeping ownership for retry")
        return removed
    }

    private enum class BrightnessApply { OK, NO_WINDOW, REJECTED }

    private fun setBrightness(brightness: Float?): BrightnessApply {
        val view = hold.current() ?: return BrightnessApply.NO_WINDOW
        val params = overlayParams ?: return BrightnessApply.NO_WINDOW
        val manager = appContext?.getSystemService(WindowManager::class.java)
            ?: return BrightnessApply.NO_WINDOW
        val previous = params.screenBrightness
        params.screenBrightness = brightness ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        return try {
            manager.updateViewLayout(view, params)
            BrightnessApply.OK
        } catch (error: Exception) {
            // Keep our params in step with the override the window actually still carries.
            params.screenBrightness = previous
            Log.w(TAG, "brightness update rejected", error)
            BrightnessApply.REJECTED
        }
    }

    private fun detach(): HandsOffEvent {
        // Take the reference before removeView so the detach listener sees our own removal as
        // intentional instead of reporting the window as lost.
        val view = hold.take() ?: return HandsOffEvent.ExitFinished
        val params = overlayParams
        overlayParams = null
        val manager = appContext?.getSystemService(WindowManager::class.java)
        // Always ask, even when the view has not attached yet: addView() already registered it,
        // and a window that attaches after this point would keep the low request + keep-screen-on forever.
        return when (val removal = removeWindow(view, manager)) {
            Removal.Removed -> HandsOffEvent.ExitFinished
            is Removal.Failed -> {
                // Keep the reference so a second "close" can retry; the state machine keeps the
                // cleanup obligation and blocks re-entering until it succeeds.
                hold.restore(view)
                overlayParams = params
                HandsOffEvent.ExitFailed("DETACH_FAILED:${removal.reason}")
            }
        }
    }

    private fun observe(enabled: Boolean) {
        val context = appContext ?: return
        observer?.let { runCatching { context.contentResolver.unregisterContentObserver(it) } }
        observer = null
        if (!enabled) return
        val listener = object : ContentObserver(main) {
            override fun onChange(selfChange: Boolean, uri: Uri?) { reportBrightnessChange() }
        }
        val resolver = context.contentResolver
        runCatching {
            resolver.registerContentObserver(
                Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS), false, listener)
            resolver.registerContentObserver(
                Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS_MODE), false, listener)
        }.onFailure { Log.w(TAG, "brightness observer unavailable", it) }
        observer = listener
    }

    /**
     * Any change to the system brightness value or auto/manual mode while we are ACTIVE is
     * treated as an explicit user (or system) action: we stop forcing brightness and keep only
     * keep-screen-on. We never write these settings ourselves, so a change can only come from
     * outside this mode.
     */
    private fun reportBrightnessChange() {
        if (snapshot.state != HandsOffState.ACTIVE) return
        reconcileBrightness()
    }

    /** Reads the live brightness settings and feeds them in, so a change can never be assumed. */
    private fun reconcileBrightness() {
        val resolver = appContext?.contentResolver ?: return
        val brightness = runCatching {
            Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS)
        }.getOrNull()
        val mode = runCatching {
            Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE)
        }.getOrNull()
        feed(HandsOffEvent.SystemBrightnessChanged(brightness, mode))
    }

    private fun prefs() = appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun persist(current: HandsOffSnapshot) {
        prefs()?.edit()?.putString(KEY_RECORD, HandsOffRecord.encode(current))?.apply()
    }

    private fun clearPersisted() {
        prefs()?.edit()?.remove(KEY_RECORD)?.apply()
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }
}

/**
 * Runs the post-first-frame layout pass and reports one of two outcomes: applied, or failed.
 *
 * Three rules follow from the bugs this replaces:
 *  - a tick that fires before the window can accept the pass must not consume it. The window is
 *    registered by addView() long before it is attached, so an early fallback tick is waited out
 *    (bounded, so a window that never appears is still reported) instead of being marked "done";
 *  - attachment is not readiness. WindowManager only reads brightness / keep-screen-on from
 *    windows it already considers displayed, so a pass accepted between attach and the first
 *    frame is wasted — the frame lands afterwards with nothing left to re-place the window. The
 *    pass therefore waits for an observed first frame, not for `isAttachedToWindow`;
 *  - a rejected updateViewLayout() is retried a bounded number of times and then reported through
 *    [onFailed]. Logging it and staying ACTIVE is how the UI ended up claiming an effect that was
 *    never applied.
 */
private class PolicyRefresh(
    private val view: View,
    private val handler: Handler,
    private val isOwned: () -> Boolean,
    private val applyLayout: () -> Boolean,
    private val onApplied: () -> Unit,
    private val onFailed: (String) -> Unit
) {
    private val tree = view.viewTreeObserver
    private val attempts = RefreshAttempts(MAX_REFRESH_ATTEMPTS)
    private var attachTicks = 0
    private var drawTicks = 0
    private var frameDrawn = false
    private var queued = false
    private var finished = false
    private var listener: ViewTreeObserver.OnDrawListener? = null

    fun start() {
        val onDraw = object : ViewTreeObserver.OnDrawListener {
            override fun onDraw() {
                // dispatchOnDraw() runs before the frame is actually drawn, so record readiness and
                // take a message turn: by then the traversal — and the platform's finishDrawing
                // call that marks the window displayed — has completed.
                if (!frameDrawn) Log.i(REFRESH_LOG_TAG, "window drew its first frame")
                frameDrawn = true
                schedule(0)
            }
        }
        listener = onDraw
        runCatching { tree.addOnDrawListener(onDraw) }
        // Fallback polling for the case where the draw callback is delayed by a busy main thread:
        // each tick re-checks attachment and first-frame readiness, so a tick that lands too early
        // leaves the pass intact instead of spending it.
        schedule(REFRESH_RETRY_MS)
    }

    private fun schedule(delay: Long) {
        if (finished || queued) return
        queued = true
        handler.postDelayed({
            queued = false
            attempt()
        }, delay)
    }

    private fun attempt() {
        if (finished) return
        // Closed by us, or the window was abandoned: there is nothing left to fix here.
        if (!isOwned()) { finish(); return }
        // The pass may only run after a frame was actually drawn. `frameDrawn` is set from
        // dispatchOnDraw() and the pass itself runs on a later message turn, i.e. after that
        // traversal — including the platform's finishDrawing call — has completed. If no draw is
        // ever observed there is nothing to prove the window is displayed, so the attempt fails
        // instead of reporting ACTIVE (which is what the attachment-only check used to do).
        val drawn = frameDrawn
        when (attempts.onTick(view.isAttachedToWindow, drawn)) {
            RefreshAttempts.Step.DONE -> finish()
            RefreshAttempts.Step.WAIT_ATTACH -> {
                // addView() has registered the window but no traversal has run yet. Waiting keeps
                // the pass available for the first frame; the bound still catches a window that
                // never appears (it would otherwise sit in ENTERING forever).
                drawTicks = 0
                if (++attachTicks > MAX_ATTACH_TICKS) fail("WINDOW_NOT_ATTACHED")
                else schedule(REFRESH_RETRY_MS)
            }
            RefreshAttempts.Step.WAIT_DRAW -> {
                // Attached but no frame yet: the exact window in which the pass used to be spent.
                attachTicks = 0
                if (++drawTicks > MAX_DRAW_TICKS) fail("WINDOW_NOT_DRAWN")
                else schedule(REFRESH_RETRY_MS)
            }
            RefreshAttempts.Step.FAILED -> fail("REFRESH_FAILED")
            RefreshAttempts.Step.RETRY -> schedule(REFRESH_RETRY_MS)
            RefreshAttempts.Step.APPLY -> {
                attachTicks = 0
                drawTicks = 0
                if (applyLayout()) {
                    attempts.onApplied()
                    finish()
                    onApplied()
                } else if (attempts.onRejected() == RefreshAttempts.Step.FAILED) {
                    fail("REFRESH_FAILED")
                } else {
                    schedule(REFRESH_RETRY_MS)
                }
            }
        }
    }

    private fun fail(reason: String) {
        finish()
        onFailed(reason)
    }

    private fun finish() {
        finished = true
        val pending = listener ?: return
        listener = null
        // Removing a listener while onDraw() is dispatching throws, so defer it a turn.
        handler.post { runCatching { tree.removeOnDrawListener(pending) } }
    }
}

/** Same tag as the controller, so one logcat filter shows the whole enable sequence. */
private const val REFRESH_LOG_TAG = "LowPowerHandsOff"

/** Bounded retry budget; a pass that needs more than this is reported as failed. */
private const val REFRESH_RETRY_MS = 500L
private const val MAX_REFRESH_ATTEMPTS = 4

/** How long the window may stay unregistered before the attach itself is considered failed. */
private const val MAX_ATTACH_TICKS = 2

/**
 * How long an attached window may take to draw its first frame. Frames normally land within a
 * vsync or two; this only tolerates a main thread that is briefly busy. Exhausting it fails the
 * attempt instead of reporting ACTIVE for a window the platform never adopted.
 */
private const val MAX_DRAW_TICKS = 6
