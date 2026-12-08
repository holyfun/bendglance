package dev.motonav.bridge

import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.Toast
import kotlin.math.roundToInt

/** A small, unfocusable entry point owned by the current visual capture. */
internal class RideModeShortcut(private val canEnter: () -> Boolean) {
    private var button: Button? = null
    private var manager: WindowManager? = null
    private var placedFor: VisualRect? = null
    private var provider: AmapAccessibilityProbeService? = null

    fun update(viewport: VisualRect) {
        val service = AmapAccessibilityProbeService.active
        if (service == null || viewport.width >= viewport.height || !canEnter()) {
            hide()
            return
        }
        if (button != null && placedFor == viewport && provider === service) return
        hide()
        if (button != null) return
        val windows = service.getSystemService(WindowManager::class.java) ?: return
        fun dp(value: Int) = (value * service.resources.displayMetrics.density).roundToInt()
        val top = (viewport.height * .72).roundToInt()
        if (top + dp(48) > viewport.height * .82) return
        val control = Button(service).apply {
            text = "低功耗"
            contentDescription = "进入低功耗触控锁"
            textSize = 14f
            isAllCaps = false
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 0)
            background = GradientDrawable().apply {
                setColor(0xed233346.toInt())
                cornerRadius = dp(12).toFloat()
            }
            stateListAnimator = null
            setOnClickListener { enter(service, this) }
        }
        val params = WindowManager.LayoutParams(dp(80), dp(48),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.RIGHT
            x = dp(16)
            y = top
            setTitle("motonav-ride-mode-shortcut")
        }
        try {
            windows.addView(control, params)
            button = control
            manager = windows
            provider = service
            placedFor = viewport
        } catch (error: RuntimeException) {
            Log.w("MotoNavTouchLock", "Shortcut attach failed", error)
        }
    }

    private fun enter(service: AmapAccessibilityProbeService, control: Button) {
        if (button !== control || AmapAccessibilityProbeService.active !== service || !canEnter()) return
        if (!TouchLockOverlay.canDrawOverlays(service)) {
            Toast.makeText(service, "首次使用需允许显示在其他应用上层", Toast.LENGTH_LONG).show()
            val settings = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${service.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { service.startActivity(settings) }
            return
        }
        hide()
        TouchLockOverlay.enable(service).onFailure {
            Toast.makeText(service, "触控锁未开启：${it.message.orEmpty()}", Toast.LENGTH_SHORT).show()
        }
    }

    fun hide() {
        val control = button ?: return
        control.visibility = View.GONE
        try {
            manager?.removeViewImmediate(control)
        } catch (error: RuntimeException) {
            if (control.isAttachedToWindow) {
                Log.w("MotoNavTouchLock", "Shortcut removal pending", error)
                return
            }
        }
        button = null
        manager = null
        placedFor = null
        provider = null
    }
}
