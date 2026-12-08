package dev.motonav.bridge
import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.*
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.net.Uri
import android.provider.Settings
import android.widget.*
import java.io.File
import java.util.UUID

class MainActivity : Activity() {
    private lateinit var output: TextView
    private var desiredAction = BridgeService.ACTION_REAL
    private var registered = false
    private lateinit var captureOutput: TextView
    private var exportTicket = CaptureExportTicket()
    private var exportWorkerRunning = false
    private var resumed = false
    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == BridgeService.ACTION_EXPORT_READY) {
                if (exportTicket.requestId != null && intent.getStringExtra("requestId") == exportTicket.requestId) {
                    val id = intent.getStringExtra("captureId")
                    if (id != null) {
                        exportTicket = exportTicket.acknowledge(intent.getStringExtra("requestId"), id)
                        chooseExport(id)
                    } else {
                        exportTicket = CaptureExportTicket()
                        Toast.makeText(this@MainActivity, intent.getStringExtra("error") ?: "没有采集记录", Toast.LENGTH_LONG).show()
                    }
                }
                return
            }
            output.text = "${intent.getStringExtra("mode")}\n${intent.getStringExtra("status")}\n\n${intent.getStringExtra("snapshot")}"
            if (BuildConfig.DEBUG) {
                captureOutput.text = "${intent.getStringExtra("captureStatus")}\n${intent.getStringExtra("captureLatest")}"
            }
        }
    }
    private fun permissions(): Array<String> = buildList {
        if (Build.VERSION.SDK_INT >= 31) {
            add(Manifest.permission.BLUETOOTH_SCAN); add(Manifest.permission.BLUETOOTH_CONNECT)
        } else add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }.toTypedArray()
    private fun start(action: String) {
        desiredAction = action
        val missing = permissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) { requestPermissions(missing.toTypedArray(), 1); return }
        startForegroundService(serviceIntent(action))
    }
    private fun serviceIntent(action: String) = Intent(this, BridgeService::class.java).setAction(action)
        .putExtra("requestId", exportTicket.requestId)
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        state?.getString("exportTicket")?.let { exportTicket = CaptureExportTicket.decode(it) }
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 28, 24, 24) }
        column.addView(TextView(this).apply { text = "摩托导航辅屏 · ${BuildConfig.VERSION_NAME}"; textSize = 24f })
        column.addView(TextView(this).apply { text = "先启动 Bridge，再打开高德导航。原始广播自动记录。"; textSize = 15f })
        fun button(label: String, click: () -> Unit) { column.addView(Button(this).apply { text = label; setOnClickListener { click() } }) }
        button("启动真实广播 + BLE") { start(BridgeService.ACTION_REAL) }
        button("运行假数据 + BLE") { start(BridgeService.ACTION_DEMO) }
        button("停止 Bridge") { stopService(Intent(this, BridgeService::class.java)); output.text = "已停止" }
        if (BuildConfig.DEBUG) {
            column.addView(TextView(this).apply {
                text = "Blackbox Lite · 保留 EVT / MARK\n请录制整个屏幕；MARK 供停车或室内测试使用。"; textSize = 16f
            })
            button("开始记录") {
                if (!Settings.canDrawOverlays(this)) {
                    Toast.makeText(this, "请允许显示在其他应用上层，然后返回点击开始采集", Toast.LENGTH_LONG).show()
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                } else start(BridgeService.ACTION_CAPTURE_START)
            }
            button("MARK · 手动同步标记") {
                if (BridgeService.captureActive) start(BridgeService.ACTION_MARK)
                else Toast.makeText(this, "请先开始记录", Toast.LENGTH_SHORT).show()
            }
            button("停止记录") { start(BridgeService.ACTION_CAPTURE_STOP) }
            button("导出记录 ZIP") {
                if (exportTicket.requestId == null && exportTicket.captureId == null && !exportTicket.pickerPending) {
                    exportTicket = CaptureExportTicket(requestId = UUID.randomUUID().toString())
                    start(BridgeService.ACTION_CAPTURE_EXPORT)
                }
            }
            captureOutput = TextView(this).apply { text = "记录未开启"; textSize = 14f; setTextIsSelectable(true) }
            column.addView(captureOutput)
        }
        output = TextView(this).apply { textSize = 14f; setTextIsSelectable(true); text = "等待启动" }
        column.addView(output)
        setContentView(ScrollView(this).apply { addView(column) })
    }
    // Legacy overload is only used before Android 13; newer releases always use NOT_EXPORTED.
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(BridgeService.ACTION_STATUS).apply { addAction(BridgeService.ACTION_EXPORT_READY) }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(statusReceiver, filter, RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") registerReceiver(statusReceiver, filter)
        registered = true
        if (exportTicket.requestId != null) start(BridgeService.ACTION_CAPTURE_EXPORT)
        else exportTicket.captureId?.let { if (!exportWorkerRunning) chooseExport(it) }
    }
    override fun onResume() { super.onResume(); resumed = true; openExportPickerIfReady() }
    override fun onPause() { resumed = false; super.onPause() }
    override fun onStop() { if (registered) unregisterReceiver(statusReceiver); registered = false; super.onStop() }
    private fun chooseExport(id: String) {
        if (exportWorkerRunning) return
        exportWorkerRunning = true
        Thread {
            runCatching {
                val store = CaptureStore(File(filesDir, "debug-captures"))
                store.exportZip(id)
            }.onSuccess { file -> runOnUiThread {
                exportWorkerRunning = false
                if (!isDestroyed && !isFinishing) {
                    exportTicket = exportTicket.prepared(file.absolutePath)
                    openExportPickerIfReady()
                }
            } }.onFailure { error -> runOnUiThread {
                exportWorkerRunning = false
                if (!isDestroyed && !isFinishing) {
                    exportTicket = CaptureExportTicket()
                    Toast.makeText(this, "导出失败：${error.message}", Toast.LENGTH_LONG).show()
                }
            } }
        }.start()
    }
    private fun openExportPickerIfReady() {
        if (!resumed || !exportTicket.pickerPending) return
        val path = exportTicket.filePath ?: return
        exportTicket = exportTicket.pickerOpened()
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/zip").putExtra(Intent.EXTRA_TITLE, File(path).name), 2)
    }
    override fun onSaveInstanceState(state: Bundle) {
        state.putString("exportTicket", exportTicket.encode()); super.onSaveInstanceState(state)
    }
    @Deprecated("Uses platform Activity result for this minimal app")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code == 2) {
            val path = exportTicket.filePath; exportTicket = CaptureExportTicket()
            if (result != RESULT_OK) return
            val uri = data?.data ?: return; val file = path?.let { File(it) } ?: return
            Thread {
                runCatching {
                    checkNotNull(contentResolver.openOutputStream(uri, "wt")) { "无法写入所选文件" }.use { out ->
                        file.inputStream().use { it.copyTo(out) }
                    }
                }.onSuccess { runOnUiThread { Toast.makeText(this, "采集 ZIP 已导出", Toast.LENGTH_LONG).show() } }
                    .onFailure { e -> runOnUiThread { Toast.makeText(this, "导出失败：${e.message}", Toast.LENGTH_LONG).show() } }
            }.start()
        }
    }
    override fun onRequestPermissionsResult(code: Int, names: Array<out String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, names, grants)
        if (code == 1) {
            val needed = if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
                else listOf(Manifest.permission.ACCESS_FINE_LOCATION)
            if (needed.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED })
                startForegroundService(serviceIntent(desiredAction))
            else { exportTicket = CaptureExportTicket(); Toast.makeText(this, "需要蓝牙扫描与连接权限", Toast.LENGTH_LONG).show() }
        }
    }
}
