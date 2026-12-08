package dev.motonav.bridge

import android.app.Activity
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.widget.*
import java.io.File

class AmapNotificationProbeActivity : Activity() {
    private val main=Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private var pendingExport: String?=null
    private var exportBusy=false
    private val refresh=object: Runnable { override fun run() {
        val service=AmapNotificationProbeService.active
        val component=ComponentName(this@AmapNotificationProbeActivity,AmapNotificationProbeService::class.java)
        val enabled=if(Build.VERSION.SDK_INT>=27) getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(component)
            else Settings.Secure.getString(contentResolver,"enabled_notification_listeners")?.split(":")?.contains(component.flattenToString())==true
        val next="监听授权=$enabled 连接=${service!=null} 采集=${service?.isCollecting ?: false}\n现存高德通知=${service?.currentCount() ?: "未知"}\n${AmapNotificationProbeService.latest}"
        if(status.text.toString()!=next) status.text=next
        main.postDelayed(this,1000)
    } }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state);pendingExport=state?.getString("exportPath")
        val column=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;setPadding(24,24,24,24) }
        column.addView(TextView(this).apply { text="高德导航通知探针（Debug）";textSize=23f })
        column.addView(TextView(this).apply { text="只检查 com.autonavi.minimap。停车时授权/操作。\n记录原始通知、RemoteViews 和图像，不判断动作、不发送 BLE。\n生成的系统模板与原始布局分别标注。";textSize=16f })
        fun button(label: String,click: ()->Unit) { column.addView(Button(this).apply { text=label;setOnClickListener { click() } }) }
        fun probe(action: (AmapNotificationProbeService)->Unit) {
            val service=AmapNotificationProbeService.active
            if(service==null) Toast.makeText(this,"请先启用通知使用权并等待连接",Toast.LENGTH_LONG).show() else action(service)
        }
        button("打开通知使用权设置") { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
        button("开始采集高德通知") { probe { it.startCapture() } }
        button("停止采集") { probe { it.stopCapture() } }
        button("Dump 当前高德通知") { probe { it.dumpCurrent() } }
        button("导出 ZIP") {
            if(!exportBusy) probe { service ->
                exportBusy=true
                service.exportZip { file,error -> runOnUiThread {
                    exportBusy=false
                    if(file==null) Toast.makeText(this,error ?: "导出失败",Toast.LENGTH_LONG).show()
                    else if(!isDestroyed && !isFinishing) {
                        pendingExport=file.absolutePath
                        @Suppress("DEPRECATION")
                        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                            .setType("application/zip").putExtra(Intent.EXTRA_TITLE,file.name),71)
                    }
                } }
            }
        }
        button("返回 Accessibility 树探针") { startActivity(Intent(this,AmapAccessibilityProbeActivity::class.java)) }
        column.addView(TextView(this).apply { text="文件：files/amap-notification/。停止后导出；通知使用权可在系统设置关闭。\n本轮没有毫秒同步浮层，需用 wall-clock 与录屏 PTS 近似对照。";textSize=15f })
        status=TextView(this).apply { textSize=14f;setTextIsSelectable(true) };column.addView(status)
        setContentView(ScrollView(this).apply { addView(column) })
    }
    override fun onResume() {
        super.onResume()
        val component=ComponentName(this,AmapNotificationProbeService::class.java)
        val granted=if(Build.VERSION.SDK_INT>=27) getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(component)
            else Settings.Secure.getString(contentResolver,"enabled_notification_listeners")?.split(":")?.contains(component.flattenToString())==true
        // Package replacement/self-instrumentation can disconnect a permitted listener.
        // Request our own binding once on resume; never change notification grants.
        if(granted && AmapNotificationProbeService.active==null) NotificationListenerService.requestRebind(component)
        main.post(refresh)
    }
    override fun onPause() { main.removeCallbacks(refresh);super.onPause() }
    override fun onSaveInstanceState(state: Bundle) { state.putString("exportPath",pendingExport);super.onSaveInstanceState(state) }
    @Deprecated("Minimal platform Activity result")
    override fun onActivityResult(requestCode: Int,resultCode: Int,data: Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if(requestCode!=71)return
        val path=pendingExport;pendingExport=null
        if(resultCode!=RESULT_OK || path==null)return
        val uri=data?.data ?: return
        Thread {
            runCatching { checkNotNull(contentResolver.openOutputStream(uri,"wt")).use { out -> File(path).inputStream().use { it.copyTo(out) } } }
                .onSuccess { runOnUiThread { Toast.makeText(this,"通知证据已导出",Toast.LENGTH_LONG).show() } }
                .onFailure { e -> runOnUiThread { Toast.makeText(this,e.toString(),Toast.LENGTH_LONG).show() } }
        }.start()
    }
}
