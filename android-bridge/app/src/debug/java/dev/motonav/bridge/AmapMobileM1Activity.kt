package dev.motonav.bridge
import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.*
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.*

/** Debug launcher; start only by explicit user action, independently of raw probe recording. */
class AmapMobileM1Activity : Activity() {
    private lateinit var output: TextView
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            output.text = "${intent.getStringExtra("mode")}\n${intent.getStringExtra("status")}\n" +
                "${intent.getStringExtra("sourceStatus")}\n树服务=${AmapAccessibilityProbeService.active != null}\n\n" +
                intent.getStringExtra("snapshot")
        }
    }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val column = LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(24,28,24,24) }
        column.addView(TextView(this).apply { text="高德手机版 M1 · 前台实验"; textSize=23f })
        column.addView(TextView(this).apply { text="仅停车/室内操作。先启用树探针，再开始 M1 并返回高德摩托导航。\n" +
            "箭头显示 ?；后台/锁屏清除 NAV；“现在”距离显示 --。不与 Auto Blackbox 同时记录。"; textSize=16f })
        fun button(label: String, action: () -> Unit) { column.addView(Button(this).apply { text=label; setOnClickListener { action() } }) }
        button("辅助功能设置 · 启用高德树探针") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        button("开始 Mobile M1 + BLE") { startMobile() }
        button("停止 M1 / Bridge") { stopService(Intent(this, BridgeService::class.java)); output.text="已停止" }
        button("返回 Auto 广播模式") { startForegroundService(Intent(this, BridgeService::class.java).setAction(BridgeService.ACTION_REAL)) }
        column.addView(TextView(this).apply { text="判定记录：files/amap-mobile-m1/decisions.jsonl\n前台闭环与息屏连续性分别验证；原始 Probe 开关独立。"; textSize=14f })
        output = TextView(this).apply { text="等待开始 · 树服务=${AmapAccessibilityProbeService.active != null}"; textSize=14f; setTextIsSelectable(true) }
        column.addView(output); setContentView(ScrollView(this).apply { addView(column) })
    }
    private fun permissions() = buildList {
        if (Build.VERSION.SDK_INT >= 31) { add(Manifest.permission.BLUETOOTH_SCAN); add(Manifest.permission.BLUETOOTH_CONNECT) }
        else add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }
    private fun startMobile() {
        val missing = permissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) { requestPermissions(missing.toTypedArray(), 1); return }
        if (AmapAccessibilityProbeService.active == null) {
            Toast.makeText(this, "请先启用高德树探针辅助功能", Toast.LENGTH_LONG).show(); return
        }
        startForegroundService(Intent(this, BridgeService::class.java).setAction(ExperimentalSources.ACTION_MOBILE))
        moveTaskToBack(true)
    }
    override fun onRequestPermissionsResult(code: Int, names: Array<out String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, names, grants)
        if (code == 1 && permissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) startMobile()
    }
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onStart() {
        super.onStart()
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, IntentFilter(BridgeService.ACTION_STATUS), RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") registerReceiver(receiver, IntentFilter(BridgeService.ACTION_STATUS))
    }
    override fun onStop() { unregisterReceiver(receiver); super.onStop() }
}
