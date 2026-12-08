package dev.motonav.bridge

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.*
import android.view.View
import android.media.projection.MediaProjectionManager
import android.media.projection.MediaProjectionConfig
import android.widget.*

/** 仅停车时操作；统一显式投影授权，不修改数据源、设置或导航。 */
class MobileEv1Activity:Activity() {
    private val handler=Handler(Looper.getMainLooper())
    private lateinit var readiness:TextView;private lateinit var details:TextView;private lateinit var card:TextView
    private lateinit var start:Button;private lateinit var stop:Button;private lateinit var mark:Button
    private lateinit var publishing:CheckBox
    private var rendering=false
    private var shownSync:String?=null
    private var grantNonce:String?=null
    private val hideCard=Runnable {card.visibility=View.GONE}
    private val refresh=object:Runnable {override fun run() {render();handler.postDelayed(this,500)}}
    override fun onCreate(state:Bundle?) {
        super.onCreate(state);MobileEv1Runtime.initialize(this);LowPowerHandsOff.initialize(this)
        grantNonce=state?.getString("grantNonce")
        val column=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL;setPadding(20,20,20,20)}
        column.addView(TextView(this).apply {text="摩托导航辅屏 · EV1 测试（调试版）";textSize=23f})
        readiness=TextView(this).apply {textSize=19f};column.addView(readiness)
        column.addView(TextView(this).apply {text="仅停车操作。先开系统录屏，再从本页授权屏幕采集并开始EV1；无需另开箭头探针。\n"+
            "不启动导航、不切换数据源或修改系统设置。保持高德前台亮屏，骑行中无需标记。";textSize=15f})
        card=TextView(this).apply {textSize=26f;setTextColor(Color.BLACK);setBackgroundColor(Color.YELLOW)
            setPadding(12,12,12,12);visibility=View.GONE};column.addView(card)
        fun button(label:String,action:()->Unit):Button=Button(this).apply {text=label;setOnClickListener {
            try {action()} catch(e:Exception) {Toast.makeText(this@MobileEv1Activity,e.message ?: "EV1 操作失败",Toast.LENGTH_LONG).show()}
            render()
        }}.also {column.addView(it)}
        start=button("授权屏幕采集并开始 EV1") {begin()}
        mark=button("手动同步标记（MARK，完全可选，仅停车）") {MobileEv1Runtime.session.mark();showSync()}
        stop=button("停止 EV1 采集（SYNC_END）· 等待封存") {MobileEv1Runtime.stop();showSync()}
        publishing=CheckBox(this).apply {
            text="发送高德主箭头小位图（采集就绪后自动开启，可手动关闭）"
            setOnCheckedChangeListener {_,enabled->if(!rendering) {
                try {if(enabled)MobileEv1Runtime.enablePublishing() else MobileBitmapRuntime.disable("USER_OFF")}
                catch(e:Exception) {Toast.makeText(this@MobileEv1Activity,e.message ?: "实验发布未开启",Toast.LENGTH_LONG).show()}
                render()
            }}
        };column.addView(publishing)
        column.addView(CheckBox(this).apply {text="MTU23位图测试（下次BLE连接生效；取消则请求247）";isChecked=MobileBitmapRuntime.transport.forceMtu23
            setOnCheckedChangeListener{_,on->MobileBitmapRuntime.transport.forceMtu23=on}})
        column.addView(TextView(this).apply {text="顺序：准备 Mobile M1 → 开系统录屏 → 授权并开始 EV1 → 等采集中自动开启位图 → 回高德。\n"+
            "本页前台时导航待机、视觉不可用符合预期。新采集先清旧绑定，再自动开启本次发布；停止或更换数据源会关闭。可随时手动关闭；位图无效后回到原问号/语义图形。";textSize=14f})
        button("取消授权后的采集准备（不停止导航）") {
            val p=MobileEv1Runtime.authorization.pending
            MobileEv1Runtime.authorization.cancel();grantNonce=null
            TouchLockOverlay.shutdown("AUTHORIZATION_CANCELLED")
            if(p!=null && MobileVisualRuntime.grantNonce==p.nonce)MobileEv1Evidence.shared.m2b?.stop?.invoke {}
        }
        button("打开已有 M1 页面（手动准备数据源和权限）") {startActivity(Intent(this, AmapMobileM1Activity::class.java))}
        button("查看 M2a 配置（EV1 不更改配置）") {startActivity(Intent(this, AmapMobileM2aActivity::class.java))}
        button("导出说明／本次采集") {Toast.makeText(this,"停止后等待显示“已封存”或“记录不完整”，再运行 tools/mobile_ev1.py export；录屏请另行提供。",Toast.LENGTH_LONG).show()}
        details=TextView(this).apply {textSize=13f;setTextIsSelectable(true)};column.addView(details)
        setContentView(ScrollView(this).apply {addView(column)})
    }
    private fun showSync() {
        val row=MobileEv1Runtime.latestSync ?: return
        if(row.optString("runId")!=MobileEv1Runtime.session.runId)return
        val key="${row.optString("runId")}:${row.optString("event")}:${row.optLong("elapsedRealtimeMs")}"
        if(shownSync==key)return
        shownSync=key
        val event=row.getString("event")
        val title=when(event) {"SYNC_START"->"开始同步";"SYNC_END"->"结束同步";"MARK"->"手动标记";else->"同步标记"}
        card.text="$title（$event）\n${row.getString("runId")}\n时钟毫秒：${row.getLong("wallTimeMs")}\n单调时间毫秒：${row.getLong("elapsedRealtimeMs")}"
        card.visibility=View.VISIBLE;handler.removeCallbacks(hideCard);handler.postDelayed(hideCard,1800)
    }
    private fun render() {
        try {MobileEv1Runtime.tryPendingStart(this)} catch(e:Exception) {
            MobileEv1Runtime.authorization.cancel();TouchLockOverlay.shutdown("EV1_START_FAILED")
            Toast.makeText(this,e.message ?: "三路采集启动失败",Toast.LENGTH_LONG).show()
        }
        val (ready,text)=MobileEv1Runtime.status(this);val phase=MobileEv1Runtime.session.phase
        readiness.text=if(ready.ready)"可开始 EV1 采集 · 仅表示采集条件就绪" else "暂不能开始采集\n"+ready.blockers.joinToString("\n")
        readiness.setTextColor(if(ready.ready)Color.rgb(0,110,40) else Color.RED)
        details.text=text+"\n— 低功耗导航 —\n"+LowPowerHandsOff.debugLines().joinToString("\n")
        showSync()
        val pending=MobileEv1Runtime.authorization.pending
        start.text=if(pending!=null)"正在等待授权或可信捕获帧…" else if(ready.ready)"开始 EV1 三路采集（SYNC_START）" else "授权屏幕采集并开始 EV1"
        start.isEnabled=MobileEv1Runtime.status(this,false).first.ready && pending==null && phase !in setOf("RECOVERING","STARTING","ACTIVE","SEALING")
        stop.isEnabled=phase=="ACTIVE";mark.isEnabled=phase=="ACTIVE"
        rendering=true
        publishing.isChecked=MobileBitmapRuntime.transport.enabled
        publishing.isEnabled=publishing.isChecked || (phase=="ACTIVE"&&MobileBitmapRuntime.mode&&MobileBitmapRuntime.transport.connected)
        rendering=false
    }
    override fun onResume() {super.onResume();handler.post(refresh)}
    private fun begin() {
        if(MobileEv1Runtime.authorization.reusableCapture(MobileEv1Runtime.status(this).first.ready,"BITMAP",if(MobileBitmapRuntime.mode)"BITMAP" else "CLASSIFIER")) {MobileEv1Runtime.start(this);showSync();return}
        if(MobileEv1Evidence.shared.m2b?.running?.invoke()==true&&!MobileBitmapRuntime.mode){MobileEv1Evidence.shared.m2b?.stop?.invoke {runOnUiThread {begin()}};return}
        val base=MobileEv1Runtime.status(this,false).first;check(base.ready) {base.blockers.joinToString("\n")}
        val req=MobileEv1Runtime.authorization.request(checkNotNull(MobileEv1Evidence.shared.owner()));grantNonce=req.nonce
        val manager=getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(if(Build.VERSION.SDK_INT>=34)manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            else manager.createScreenCaptureIntent(),93)
    }
    override fun onSaveInstanceState(out:Bundle) {out.putString("grantNonce",grantNonce);super.onSaveInstanceState(out)}
    @Deprecated("Platform activity result")
    override fun onActivityResult(request:Int,result:Int,data:Intent?) {
        super.onActivityResult(request,result,data)
        if(request!=93)return
        val nonce=grantNonce;grantNonce=null
        val pending=MobileEv1Runtime.authorization.pending
        if(nonce==null || !MobileEv1Runtime.authorization.acceptGrant(nonce,MobileEv1Evidence.shared.owner(),result==RESULT_OK && data!=null))return
        try {startForegroundService(Intent(this,MobileVisualCaptureService::class.java).setAction(MobileVisualCaptureService.START).putExtra("bitmapMode",true)
            .putExtra("consent",data).putExtra("resultCode",result).putExtra("grantNonce",nonce)
            .putExtra("ev1ExpectedOwner",layoutOwner(pending!!.owner).toString()))}
        catch(e:Exception) {MobileEv1Runtime.authorization.cancel();TouchLockOverlay.shutdown("EV1_SERVICE_START_FAILED")
            Toast.makeText(this,"采集服务未启动：${e.javaClass.simpleName}",Toast.LENGTH_LONG).show()}
    }
    override fun onPause() {handler.removeCallbacks(refresh);super.onPause()}
    override fun onDestroy() {handler.removeCallbacksAndMessages(null);super.onDestroy()}
}
