package dev.motonav.bridge
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.media.projection.MediaProjectionConfig
import android.os.*
import android.widget.*
import java.util.UUID
import java.io.File
import java.util.zip.ZipOutputStream
import java.util.zip.ZipEntry

class MobileVisualActivity:Activity() {
    private lateinit var status:TextView
    private val main=Handler(Looper.getMainLooper())
    private var nonce:String?=null
    private var exportPath:String?=null
    private var exporting=false
    private val refresh=object:Runnable {
        override fun run() {
            val r=MobileVisualRuntime.latest;val log=MobileVisualRuntime.log
            val turn=when(r?.optString("classification")) {"LEFT"->"左转";"RIGHT"->"右转";"UNKNOWN"->"未知（视觉证据不足）";"UNAVAILABLE"->"不可判断（画面无资格）";else->"尚无观察"}
            status.text="${MobileVisualRuntime.status}\n\n结果：$turn\n"+
                "原因：${r?.optString("rejectReason") ?: "--"}\n"+
                "首选/次选：${r?.optJSONObject("top1")} / ${r?.optJSONObject("top2")}\n差值：${r?.opt("margin")}\n"+
                "帧年龄：${r?.opt("frameAgeMs")} ms\n时钟：${r?.opt("clockCompatibility")}\n"+
                "owner：${r?.opt("activeOwner")}\n采集generation：${r?.opt("captureGeneration")}\n"+
                "M1 marker：${r?.opt("m1Marker")}\nM2a提示（不作Gate）：${r?.opt("m2aLayoutHint")}\n"+
                "日志：${MobileVisualRuntime.directory?.name ?: "--"}\n"+
                "写入丢失=${log?.health?.dropped ?: 0}／异常=${log?.health?.failures ?: 0}／容量丢失=${log?.budgetDropped ?: 0}\n"+
                "封存完成：${log?.sealed ?: false}"
            main.postDelayed(this,500)
        }
    }
    override fun onCreate(saved:Bundle?) {
        super.onCreate(saved);nonce=saved?.getString("grantNonce");exportPath=saved?.getString("exportPath")
        val column=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL;setPadding(24,24,24,24)}
        column.addView(TextView(this).apply {text="高德动作箭头探针（调试版）";textSize=23f})
        column.addView(TextView(this).apply {text="停车时操作。请先手动准备已有 Mobile M1，再授权采集并返回高德前台。\n只记录单帧分数；不保存全屏、不改导航、不发送视觉结果到辅屏。\n直行仅为实验分数；M2a外测继续独立进行。";textSize=16f})
        fun button(label:String,action:()->Unit) {column.addView(Button(this).apply {text=label;setOnClickListener {action()}})}
        button("授权并开始视觉采集") {
            if(MobileEv1Runtime.exclusiveCapture()) {toast("EV1正在准备、采集或封存，请在EV1页面操作");return@button}
            if(nonce!=null) {toast("系统授权正在等待，请勿重复点击");return@button}
            val manager=getSystemService(MediaProjectionManager::class.java);nonce=UUID.randomUUID().toString()
            @Suppress("DEPRECATION")
            startActivityForResult(if(Build.VERSION.SDK_INT>=34)manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                else manager.createScreenCaptureIntent(),86)
        }
        button("停止采集") {
            if(MobileEv1Runtime.exclusiveCapture()) {toast("请在EV1页面停止三路采集");return@button}
            TouchLockOverlay.shutdown("VISUAL_CAPTURE_END")
            val token=MobileVisualRuntime.fence.current
            if(token==null)toast("当前没有正在运行的采集") else startService(Intent(this,MobileVisualCaptureService::class.java)
                .setAction(MobileVisualCaptureService.STOP).putExtra("sessionEpoch",token.sessionEpoch))
        }
        button("导出当前记录") {export()}
        button("打开已有 Mobile M1 页面") {startActivity(Intent(this,AmapMobileM1Activity::class.java))}
        column.addView(TextView(this).apply {text="本页在前台时显示不可判断符合预期。采集停止后必须重新走系统授权。\n系统录屏可能终止投影，请以当前K40实测为准。";textSize=15f})
        status=TextView(this).apply {textSize=14f;setTextIsSelectable(true)};column.addView(status)
        setContentView(ScrollView(this).apply {addView(column)})
    }
    override fun onResume() {super.onResume();main.post(refresh)}
    override fun onPause() {main.removeCallbacks(refresh);super.onPause()}
    override fun onSaveInstanceState(out:Bundle) {out.putString("grantNonce",nonce);out.putString("exportPath",exportPath);super.onSaveInstanceState(out)}
    private fun toast(text:String)=Toast.makeText(this,text,Toast.LENGTH_LONG).show()
    private fun export() {
        val dir=MobileVisualRuntime.directory
        if(dir==null || MobileVisualRuntime.log?.sealed!=true) {toast("请先停止采集，并等待封存完成");return}
        if(exporting)return
        exporting=true
        Thread {
            val result=runCatching {
                val file=File(cacheDir,"${dir.name}.zip")
                ZipOutputStream(file.outputStream()).use {zip->
                    for(name in listOf("manifest.json","observations.jsonl","health.json")) {
                        val source=File(dir,name);check(source.isFile) {"缺少$name，记录不完整"}
                        zip.putNextEntry(ZipEntry(name));source.inputStream().use {it.copyTo(zip)};zip.closeEntry()
                    }
                }
                file
            }
            runOnUiThread {
                exporting=false
                result.onSuccess {f->if(!isDestroyed && !isFinishing) {
                    exportPath=f.absolutePath
                    @Suppress("DEPRECATION")
                    startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("application/zip").putExtra(Intent.EXTRA_TITLE,f.name),87)
                }}.onFailure {toast("导出失败：${it.javaClass.simpleName}")}
            }
        }.start()
    }
    @Deprecated("Platform Activity result")
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if(requestCode==86) {
            val grant=nonce;nonce=null
            if(MobileEv1Runtime.exclusiveCapture()) {toast("迟到的独立授权已忽略，请使用EV1入口");return}
            if(resultCode!=RESULT_OK || data==null || grant==null) {toast("未授权采集，现有导航不受影响");return}
            try {startForegroundService(Intent(this,MobileVisualCaptureService::class.java).setAction(MobileVisualCaptureService.START)
                .putExtra("consent",data).putExtra("resultCode",resultCode).putExtra("grantNonce",grant))}
            catch(e:Exception) {toast("采集启动失败：${e.javaClass.simpleName}")}
        } else if(requestCode==87) {
            val path=exportPath;exportPath=null
            val uri=data?.data
            if(resultCode!=RESULT_OK || path==null || uri==null)return
            Thread {
                runCatching {checkNotNull(contentResolver.openOutputStream(uri,"wt")).use {out->File(path).inputStream().use {it.copyTo(out)}}}
                    .onSuccess {runOnUiThread {toast("调试记录已导出")}}.onFailure {runOnUiThread {toast("保存失败")}}
            }.start()
        }
    }
}
