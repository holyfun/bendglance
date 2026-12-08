package dev.motonav.bridge

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView

/** Whole-screen recording can capture this ordinary application overlay; never set FLAG_SECURE. */
class CaptureOverlay(context: Context, private val report: (String, String, CaptureTime, String?) -> Unit) {
    private val windows = context.getSystemService(WindowManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val queue = MarkerQueue()
    private val labels = mutableMapOf<String, String>()
    private var view: TextView? = null
    private val app = context.applicationContext
    private fun now() = CaptureTime(System.currentTimeMillis(), SystemClock.elapsedRealtime())
    private fun dp(n: Int) = (n * app.resources.displayMetrics.density).toInt()
    private val advance = object : Runnable {
        override fun run() {
            if (queue.current != null && queue.remaining(SystemClock.elapsedRealtime()) > 1) {
                handler.postDelayed(this, queue.remaining(SystemClock.elapsedRealtime())); return
            }
            queue.current?.let { labels.remove(it) }; removeView()
            queue.advance(SystemClock.elapsedRealtime())?.let { show(it) }
        }
    }
    fun enqueue(event: CaptureEvent) {
        labels[event.eventId] = event.label
        queue.enqueue(event.eventId, SystemClock.elapsedRealtime())?.let { show(it) }
    }
    private fun show(id: String) {
        try {
            val text = TextView(app).apply {
                text = labels[id]; textSize = 20f; setTextColor(Color.YELLOW); setBackgroundColor(Color.BLACK)
                typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; setPadding(dp(14), dp(10), dp(14), dp(10))
                maxWidth = app.resources.displayMetrics.widthPixels - dp(32)
            }
            val params = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = dp(72); alpha = 0.8f }
            windows.addView(text, params); view = text
            report(id, "shown", now(), null) // Actual addView time, distinct from broadcast receipt time.
        } catch (error: Exception) { report(id, "failed", now(), error.javaClass.simpleName + ": " + error.message) }
        handler.postDelayed(advance, queue.remaining(SystemClock.elapsedRealtime()))
    }
    private fun removeView() { view?.let { runCatching { windows.removeView(it) } }; view = null }
    fun close() {
        handler.removeCallbacks(advance)
        queue.clear().forEach { report(it, "cancelled", now(), "capture stopped") }
        labels.clear(); removeView()
    }
}
