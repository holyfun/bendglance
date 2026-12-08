package dev.motonav.bridge

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Separate Debug launcher keeps the existing Bridge page and flows unchanged. */
class AmapAccessibilityProbeActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private val refresh = object : Runnable {
        override fun run() {
            val next = AmapAccessibilityProbeService.latestStatus
            if (status.text.toString() != next) status.text = next
            handler.postDelayed(this, 500)
        }
    }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 28, 24, 24) }
        column.addView(TextView(this).apply { text = "高德手机版 Accessibility PoC"; textSize = 23f })
        column.addView(TextView(this).apply {
            text = "仅 Debug · 仅观察 com.autonavi.minimap\n先开启系统辅助功能中的树探针。所有操作只供停车/室内测试。\nDump 将本页移至后台，1.5 秒后读取当前高德树；请先让高德显示导航。"; textSize = 16f
        })
        fun button(label: String, action: () -> Unit) { column.addView(Button(this).apply { text = label; setOnClickListener { action() } }) }
        fun withProbe(action: (AmapAccessibilityProbeService) -> Unit) {
            val probe = AmapAccessibilityProbeService.active
            if (probe == null) Toast.makeText(this, "请先开启树探针辅助功能", Toast.LENGTH_LONG).show() else action(probe)
        }
        button("打开辅助功能设置") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        button("开始观察高德事件") { withProbe { it.setObserving(true); moveTaskToBack(true) } }
        button("停止观察") { withProbe { it.setObserving(false) } }
        button("Dump Amap Accessibility Tree") { withProbe { it.requestDump(); moveTaskToBack(true) } }
        button("关闭探针辅助功能") { withProbe { it.disableSelf() } }
        column.addView(TextView(this).apply {
            text = "原始 JSON 保存在应用私有 files/amap-a11y/，可通过 Debug ADB run-as 导出。\n未接入 UnifiedState/BLE。"; textSize = 15f
        })
        status = TextView(this).apply { textSize = 14f; setTextIsSelectable(true) }
        column.addView(status)
        setContentView(ScrollView(this).apply { addView(column) })
    }
    override fun onResume() { super.onResume(); handler.post(refresh) }
    override fun onPause() { handler.removeCallbacks(refresh); super.onPause() }
}
