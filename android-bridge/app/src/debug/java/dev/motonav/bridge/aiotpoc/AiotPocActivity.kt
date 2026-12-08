package dev.motonav.bridge.aiotpoc

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.ScrollView
import android.widget.Toast
import dev.motonav.bridge.BridgeService
import dev.motonav.bridge.ExperimentalSources
import android.os.Bundle
import android.provider.Settings
import android.graphics.Typeface
import android.text.InputType
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import dev.motonav.bridge.AidlVisualCaptureStartPolicy
import dev.motonav.bridge.AidlVisualFusionRuntime
import dev.motonav.bridge.AmapAccessibilityProbeService
import dev.motonav.bridge.BuildConfig
import dev.motonav.bridge.MobileEv1Evidence
import dev.motonav.bridge.MobileEv1Runtime
import dev.motonav.bridge.MobileVisualCaptureService
import dev.motonav.bridge.SourceToken
import dev.motonav.bridge.layoutOwner
import dev.motonav.bridge.visualOwner
import java.util.UUID

/** Explicitly enabled Debug entry. Opening it alone performs no IPC. */
class AiotPocActivity : Activity() {
    private lateinit var client: DirectAidlClient
    private lateinit var status: TextView
    private val main = Handler(Looper.getMainLooper())
    private var waitingForFusionOwner = false
    private var fusionOwnerDeadline = 0L
    private var fusionOwner: SourceToken? = null
    private var fusionNonce: String? = null
    private val awaitFusionOwner = object : Runnable {
        override fun run() {
            if (!waitingForFusionOwner) return
            val owner = AidlVisualFusionRuntime.currentOwner()
            if (owner != null) {
                waitingForFusionOwner = false
                requestFusionConsent(owner)
            } else if (SystemClock.elapsedRealtime() >= fusionOwnerDeadline) {
                waitingForFusionOwner = false
                status.text = "AIDL 基础导航仍在等待高德；视觉采集未启动。"
                openAmap()
            } else main.postDelayed(this, 100)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fusionOwner = savedInstanceState?.getString("fusionOwner")?.let {
            runCatching { visualOwner(org.json.JSONObject(it)) }.getOrNull()
        }
        fusionNonce = savedInstanceState?.getString("fusionNonce")
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (20 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
        }
        content.addView(TextView(this).apply {
            text = "高德独立 AIDL 诊断\n${BuildConfig.EV1_BUILD_ID}"
            textSize = 20f
        })
        val key = EditText(this).apply {
            hint = "已有 API Key（可留空）"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
            isSaveEnabled = false
        }
        content.addView(key)
        status = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 14f
            setPadding(0, 24, 0, 24)
        }
        content.addView(status)
        val probePreferences = getSharedPreferences(CrossSourceProbe.PREFS, MODE_PRIVATE)
        content.addView(CheckBox(this).apply {
            text = "保存路口数据样本（含路线信息，下次连接生效）"
            isChecked = probePreferences.getBoolean(CrossSourceProbe.ENABLED, false)
            setOnCheckedChangeListener { _, checked ->
                probePreferences.edit().putBoolean(CrossSourceProbe.ENABLED, checked).apply()
            }
        })
        client = DirectAidlClient(this) { current ->
            fun field(name: String): String {
                val value = current.navigation.fields[name]
                return if (value?.status == FieldStatus.PRESENT) value.value?.toString()?.take(60) ?: "-" else "-"
            }
            status.text = current.safeSummary() + "\n高德版本 ${current.serverVersion ?: "UNKNOWN"}" +
                "\n回调类型 ${current.lastTypes}\n原始动作 ${field("maneuver")}" +
                "\n路口距离 ${field("distance")}\n当前道路 ${field("currentRoad")}" +
                "\n下一道路 ${field("nextRoad")}\n测量新鲜度 UNKNOWN"
        }
        content.addView(Button(this).apply {
            text = "连接并监听"
            setOnClickListener { client.start(key.text.toString()) }
        })
        content.addView(Button(this).apply {
            text = "请求刷新"
            setOnClickListener { client.refresh() }
        })
        content.addView(Button(this).apply {
            text = "读取当前导航字段（cmd5，仅诊断一次）"
            setOnClickListener { client.readNavigationSnapshot() }
        })
        content.addView(Button(this).apply {
            text = "停止本地监听"
            setOnClickListener { client.stop() }
        })
        content.addView(Button(this).apply {
            text = "连接辅屏（AIDL 基础导航）"
            setOnClickListener { startBasicNavigation() }
        })
        content.addView(Button(this).apply {
            text = "连接辅屏（AIDL + 视觉大卡）"
            setOnClickListener { startVisualFusion() }
        })
        content.addView(Button(this).apply {
            text = "返回高德导航"
            setOnClickListener { openAmap() }
        })
        setContentView(ScrollView(this).apply { addView(content) })
        status.text = "尚未连接\n${BuildConfig.APPLICATION_ID}"
        if (savedInstanceState == null && intent.getBooleanExtra("startVisualFusion", false)) {
            intent.removeExtra("startVisualFusion")
            startVisualFusion()
        } else if (savedInstanceState == null && intent.getBooleanExtra("startBasicNavigation", false)) {
            intent.removeExtra("startBasicNavigation")
            startBasicNavigation()
        }
    }

    private fun bluetoothPermissions() = if (Build.VERSION.SDK_INT >= 31)
        listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    else listOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun startBasicNavigation() {
        val required = bluetoothPermissions() + if (Build.VERSION.SDK_INT >= 33)
            listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()
        val missing = required.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 83)
            return
        }
        launchBasicNavigation()
    }

    private fun startVisualFusion() {
        if (MobileEv1Runtime.exclusiveCapture()) {
            status.text = "请先结束当前诊断采集，再启动视觉大卡。"
            return
        }
        if (AmapAccessibilityProbeService.active == null) {
            status.text = "视觉大卡需要先启用现有高德辅助功能探针；AIDL 基础导航不受影响。"
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        val required = bluetoothPermissions() + if (Build.VERSION.SDK_INT >= 33)
            listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()
        val missing = required.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 84)
            return
        }
        launchVisualFusionNavigation()
    }

    private fun launchVisualFusionNavigation() {
        if (MobileEv1Runtime.exclusiveCapture()) {
            status.text = "请先结束当前诊断采集，再启动视觉大卡。"
            return
        }
        client.stop()
        startForegroundService(Intent(this, BridgeService::class.java)
            .setAction(ExperimentalSources.ACTION_AIDL_VISUAL_CARD))
        waitingForFusionOwner = true
        fusionOwnerDeadline = SystemClock.elapsedRealtime() + 5000
        status.text = "正在启动 AIDL 导航，随后请求一次性画面授权。"
        main.removeCallbacks(awaitFusionOwner)
        main.post(awaitFusionOwner)
    }

    private fun requestFusionConsent(owner: SourceToken) {
        if (AmapAccessibilityProbeService.active == null) {
            status.text = "辅助功能探针已断开；保留 AIDL 导航，视觉大卡不启动。"
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        fusionOwner = owner
        fusionNonce = UUID.randomUUID().toString()
        val manager = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        val consent = if (Build.VERSION.SDK_INT >= 34)
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        else manager.createScreenCaptureIntent()
        startActivityForResult(consent, 85)
    }

    private fun launchBasicNavigation() {
        client.stop()
        startForegroundService(Intent(this, BridgeService::class.java).setAction(ExperimentalSources.ACTION_AIDL))
        status.text = "辅屏连接已启动，等待高德导航数据。\n请在高德开始或继续摩托导航。"
        openAmap()
    }

    private fun openAmap() {
        val launcher = packageManager.getLaunchIntentForPackage("com.autonavi.minimap")
            ?.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val opened = try {
            if (launcher == null) false else {
                startActivity(launcher)
                true
            }
        } catch (_: android.content.ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
        if (!opened) Toast.makeText(this, "请手动打开高德，开始或继续摩托导航", Toast.LENGTH_LONG).show()
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<out String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, names, grants)
        if (code == 83) {
            if (bluetoothPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED })
                launchBasicNavigation()
            else Toast.makeText(this, "需要蓝牙扫描与连接权限", Toast.LENGTH_LONG).show()
        } else if (code == 84) {
            if (bluetoothPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED })
                launchVisualFusionNavigation()
            else Toast.makeText(this, "需要蓝牙扫描与连接权限", Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Platform Activity result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 85) return
        val owner = fusionOwner
        val nonce = fusionNonce
        fusionOwner = null
        fusionNonce = null
        if (resultCode != RESULT_OK || data == null) {
            status.text = "未授权画面；AIDL 基础导航继续，视觉大卡不启动。"
            openAmap()
            return
        }
        val blocker = AidlVisualCaptureStartPolicy.blocker(owner, MobileEv1Evidence.shared.owner(),
            AidlVisualFusionRuntime.currentOwner(), AmapAccessibilityProbeService.active != null)
        if (owner == null || nonce == null || blocker != null) {
            status.text = "视觉授权已过期：${blocker ?: "OWNER_MISSING"}；AIDL 基础导航继续。"
            openAmap()
            return
        }
        startForegroundService(Intent(this, MobileVisualCaptureService::class.java)
            .setAction(MobileVisualCaptureService.START)
            .putExtra("bitmapMode", true)
            .putExtra("aidlFusionMode", true)
            .putExtra("aidlFusionExpectedOwner", layoutOwner(owner).toString())
            .putExtra("consent", data)
            .putExtra("resultCode", resultCode)
            .putExtra("grantNonce", nonce))
        status.text = "AIDL 导航与视觉大卡已启动；仅安全匹配帧会发卡。"
        openAmap()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("fusionOwner", fusionOwner?.let { layoutOwner(it).toString() })
        outState.putString("fusionNonce", fusionNonce)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        waitingForFusionOwner = false
        main.removeCallbacks(awaitFusionOwner)
        client.close()
        super.onDestroy()
    }
}
