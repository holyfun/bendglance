package dev.motonav.bridge

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.media.projection.MediaProjectionConfig
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.*
import java.util.UUID

/** 单产品入口。连接、采集和位图自动绑定同一个owner；系统授权不自动绕过。 */
class MobileExperienceActivity:Activity() {
    private val handler=Handler(Looper.getMainLooper())
    private lateinit var statusCard:LinearLayout
    private lateinit var statusTitle:TextView
    private lateinit var statusDetail:TextView
    private lateinit var statusRoad:TextView
    private lateinit var primaryButton:Button
    private lateinit var basicButton:Button
    private lateinit var stopButton:Button
    private lateinit var advancedPanel:LinearLayout
    private lateinit var advancedButton:Button
    private lateinit var rideModeButton:Button
    private lateinit var rideModeHint:TextView
    private lateinit var technicalStatus:TextView
    private var consentOwner:SourceToken?=null
    private var nonce:String?=null
    private var prepareDeadline=0L
    private var advancedExpanded=false
    private val refresh=object:Runnable {override fun run(){
        if(prepareDeadline!=0L) {
            val owner=AidlVisualFusionRuntime.currentOwner()
            if(owner!=null && owner==BridgeService.currentSource) {
                prepareDeadline=0L
                authorize(owner)
            } else if(SystemClock.elapsedRealtime()>=prepareDeadline) {
                prepareDeadline=0L
                toast("大卡启动超时，可以先使用基础导航")
            }
        }
        // 只读快照：页面不再分别到各 service 取状态，也不由此处改变任何链路行为。
        val snapshot=ChainHealth.evaluate(RuntimeChainHealthSources(bluetoothAllowed()))
        render(snapshot)
        RideCaptureRuntime.tick()
        handler.postDelayed(this,500)
    }}
    override fun onCreate(state:Bundle?) {
        super.onCreate(state);MobileEv1Runtime.initialize(this);RideCaptureRuntime.initialize(this);LowPowerHandsOff.initialize(this)
        consentOwner=state?.getString("consentOwner")?.let {visualOwner(org.json.JSONObject(it))};nonce=state?.getString("nonce")
        prepareDeadline=state?.getLong("prepareDeadline") ?: 0L
        advancedExpanded=state?.getBoolean("advancedExpanded") ?: false
        val box=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL
            setPadding(dp(20),dp(24),dp(20),dp(32))
            setBackgroundColor(Color.rgb(245,247,250))
        }
        box.addView(TextView(this).apply {
            text="MOTONAV"
            textSize=12f
            letterSpacing=.12f
            setTextColor(Color.rgb(11,87,208))
            setTypeface(typeface,Typeface.BOLD)
        })
        box.addView(TextView(this).apply {
            text="摩托导航辅屏"
            textSize=30f
            setTextColor(Color.rgb(18,28,45))
            setTypeface(typeface,Typeface.BOLD)
            setPadding(0,dp(2),0,0)
        })
        box.addView(TextView(this).apply {
            text="在 H569 上显示高德导航、红绿灯和车道。开启大卡后，锁屏会结束画面共享，基础导航继续。"
            textSize=15f
            setTextColor(Color.rgb(80,91,108))
            setLineSpacing(0f,1.12f)
            setPadding(0,dp(6),0,dp(18))
        })

        statusCard=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL
            setPadding(dp(18),dp(16),dp(18),dp(16))
            background=roundRect(Color.rgb(234,242,255),0,16)
        }
        statusTitle=TextView(this).apply {
            textSize=21f
            setTypeface(typeface,Typeface.BOLD)
            setTextColor(Color.rgb(11,87,208))
        }
        statusDetail=TextView(this).apply {
            textSize=15f
            setTextColor(Color.rgb(52,64,84))
            setLineSpacing(0f,1.15f)
            setPadding(0,dp(5),0,0)
        }
        statusRoad=TextView(this).apply {
            textSize=14f
            setTextColor(Color.rgb(31,47,70))
            setTypeface(typeface,Typeface.BOLD)
            setPadding(0,dp(10),0,0)
        }
        statusCard.addView(statusTitle)
        statusCard.addView(statusDetail)
        statusCard.addView(statusRoad)
        box.addView(statusCard)

        primaryButton=button("开启大卡模式",true).also {
            box.addView(it,fullWidth(top=16))
        }
        wire(primaryButton){if(cardCaptureActive())openAmap() else start(withCard=true)}

        basicButton=button("仅使用基础导航",false).also {
            box.addView(it,fullWidth(top=10))
        }
        wire(basicButton){start(withCard=false)}

        rideModeButton=button("进入低功耗触控锁",false).also {
            it.visibility=View.GONE
            box.addView(it,fullWidth(top=10))
        }
        wire(rideModeButton){toggleRideMode()}
        rideModeHint=TextView(this).apply {
            visibility=View.GONE
            textSize=13f
            setTextColor(Color.rgb(80,91,108))
            setPadding(dp(4),dp(8),dp(4),0)
        }
        box.addView(rideModeHint)

        stopButton=button("停止辅屏连接与采集",false,danger=true).also {
            box.addView(it,fullWidth(top=12))
        }
        wire(stopButton){stopEverything()}

        advancedButton=button("更多设置",false,quiet=true).also {
            box.addView(it,fullWidth(top=12))
        }
        wire(advancedButton){
            advancedExpanded=!advancedExpanded
            renderAdvanced()
        }
        advancedPanel=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL
            setPadding(dp(16),dp(8),dp(16),dp(16))
            background=roundRect(Color.WHITE,Color.rgb(221,227,234),16)
            visibility=View.GONE
        }
        sectionLabel("导航与诊断",advancedPanel)
        advancedPanel.addView(button("AIDL 基础导航",false).also {
            wire(it){openDirectAidl(false)}
        })
        advancedPanel.addView(button("AIDL 导航与视觉大卡",false).also {
            wire(it){openDirectAidl(true)}
        })
        advancedPanel.addView(button("辅助功能设置",false).also {
            wire(it){startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))}
        })
        advancedPanel.addView(button("诊断与记录（可选）",false).also {
            wire(it){startActivity(Intent(this@MobileExperienceActivity,MobileEv1Activity::class.java))}
        })
        sectionLabel("停车路测",advancedPanel)
        advancedPanel.addView(button("开始新的路测记录",false).also {
            wire(it){val id=RideCaptureRuntime.start();toast("新路测记录：$id；不改变导航或投影")}
        })
        advancedPanel.addView(button("停止并封存路测记录",false).also {
            wire(it){RideCaptureRuntime.stop();toast("正在等待后台写入完成并封存")}
        })
        advancedPanel.addView(button("小分段轮转检查（仅停车测试）",false).also {
            wire(it){RideCaptureRuntime.startRotationSmoke();toast("本次16KiB小分段；正常路测请用开始新的路测记录")}
        })
        technicalStatus=TextView(this).apply {
            textSize=12f
            setTextColor(Color.rgb(84,95,112))
            setLineSpacing(0f,1.12f)
            setPadding(dp(4),dp(12),dp(4),0)
        }
        advancedPanel.addView(technicalStatus)
        box.addView(advancedPanel,fullWidth(top=8))

        setContentView(ScrollView(this).apply {
            clipToPadding=false
            isFillViewport=true
            isVerticalScrollBarEnabled=false
            overScrollMode=View.OVER_SCROLL_NEVER
            addView(box,android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT
            ))
        })
        renderAdvanced()
    }
    private fun render(snapshot:PreflightSnapshot) {
        val cardActive=cardCaptureActive()
        val aidlActive=BridgeService.currentSource?.source=="amap_link"
        val productStatus=productStatus(snapshot,aidlActive,cardActive)
        val accent=when(productStatus.level) {
            ChainLevel.READY->Color.rgb(24,128,56)
            ChainLevel.ACTION_REQUIRED->Color.rgb(180,83,9)
            ChainLevel.DEGRADED->Color.rgb(185,28,28)
            ChainLevel.UNKNOWN,ChainLevel.NOT_ACTIVE->Color.rgb(71,85,105)
        }
        val fill=when(productStatus.level) {
            ChainLevel.READY->Color.rgb(232,247,235)
            ChainLevel.ACTION_REQUIRED->Color.rgb(255,247,232)
            ChainLevel.DEGRADED->Color.rgb(254,242,242)
            ChainLevel.UNKNOWN,ChainLevel.NOT_ACTIVE->Color.rgb(241,245,249)
        }
        statusCard.background=roundRect(fill,0,16)
        statusTitle.setTextColor(accent)
        statusTitle.text=productStatus.title
        statusDetail.text=productStatus.detail
        statusRoad.text=snapshot.evidence.navigationRoad?.takeIf { it.isNotBlank() }?.let {"当前道路  $it"} ?: ""
        statusRoad.visibility=if(statusRoad.text.isBlank())View.GONE else View.VISIBLE

        primaryButton.text=when {
            cardActive->"返回高德导航"
            prepareDeadline!=0L || consentOwner!=null->"正在开启大卡"
            else->"开启大卡模式"
        }
        primaryButton.isEnabled=cardActive || (prepareDeadline==0L && consentOwner==null)
        basicButton.text=if(aidlActive && !cardActive)"返回高德（基础导航）" else "仅使用基础导航"
        rideModeButton.visibility=if(cardActive)View.VISIBLE else View.GONE
        rideModeHint.visibility=rideModeButton.visibility
        rideModeHint.text="降低手机亮度，保持大卡可用并防止误触。长按右下角约 2.5 秒后松手解锁。"
        val connectionActive=aidlActive || snapshot.evidence.sourceSelected==true ||
            snapshot.evidence.captureRunning==true || snapshot.evidence.bleConnected==true
        stopButton.visibility=if(connectionActive)View.VISIBLE else View.GONE
        technicalStatus.text=buildString {
            append(ChainHealthFormatter.product(snapshot))
            appendLine()
            appendLine()
            appendLine(LowPowerHandsOff.productDetail())
            appendLine(TouchLockOverlay.statusLines().joinToString("\n"))
            appendLine()
            append(RideCaptureRuntime.status())
        }
    }
    private fun renderAdvanced() {
        advancedButton.text=if(advancedExpanded)"收起更多设置  ⌃" else "更多设置  ›"
        advancedPanel.visibility=if(advancedExpanded)View.VISIBLE else View.GONE
    }
    private fun stopEverything() {
        prepareDeadline=0L;consentOwner=null;nonce=null
        TouchLockOverlay.shutdown("CAPTURE_END")
        LowPowerHandsOff.disable()
        MobileEv1Evidence.shared.m2b?.stop?.invoke {}
        stopService(Intent(this,BridgeService::class.java))
    }
    private fun openDirectAidl(visual:Boolean) {
        startActivity(Intent(this,dev.motonav.bridge.aiotpoc.AiotPocActivity::class.java)
            .putExtra(if(visual)"startVisualFusion" else "startBasicNavigation",true))
    }
    private fun sectionLabel(label:String,parent:LinearLayout) {
        parent.addView(TextView(this).apply {
            text=label
            textSize=13f
            setTextColor(Color.rgb(71,85,105))
            setTypeface(typeface,Typeface.BOLD)
            setPadding(dp(4),dp(12),dp(4),dp(4))
        })
    }
    private fun button(label:String,primary:Boolean,danger:Boolean=false,quiet:Boolean=false):Button {
        val fill=when {primary->Color.rgb(11,87,208);danger->Color.WHITE;quiet->Color.TRANSPARENT;else->Color.WHITE}
        val border=when {primary->0;danger->Color.rgb(220,38,38);quiet->0;else->Color.rgb(207,215,224)}
        val textColor=when {primary->Color.WHITE;danger->Color.rgb(185,28,28);else->Color.rgb(22,34,52)}
        return Button(this).apply {
            text=label
            textSize=16f
            isAllCaps=false
            minHeight=0
            minimumHeight=dp(if(quiet)48 else 54)
            setTextColor(textColor)
            setTypeface(typeface,if(primary)Typeface.BOLD else Typeface.NORMAL)
            gravity=if(quiet)Gravity.START or Gravity.CENTER_VERTICAL else Gravity.CENTER
            background=roundRect(fill,border,14)
            setPadding(dp(12),0,dp(12),0)
            stateListAnimator=null
            elevation=0f
        }
    }
    private fun wire(target:Button,action:()->Unit) {
        target.setOnClickListener {
            try{action()}catch(e:Exception){toast(e.message ?: "操作失败")}
        }
    }
    private fun roundRect(fill:Int,border:Int,radiusDp:Int)=GradientDrawable().apply {
        shape=GradientDrawable.RECTANGLE
        setColor(fill)
        cornerRadius=dp(radiusDp).toFloat()
        if(border!=0)setStroke(dp(1),border)
    }
    private fun fullWidth(top:Int=0)=LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply {topMargin=dp(top)}
    private fun weightedWidth(weight:Float,left:Int=0,right:Int=0)=LinearLayout.LayoutParams(
        0,LinearLayout.LayoutParams.WRAP_CONTENT,weight
    ).apply {leftMargin=dp(left);rightMargin=dp(right)}
    private fun dp(value:Int)=(value*resources.displayMetrics.density).toInt()
    private fun productStatus(snapshot:PreflightSnapshot,aidlActive:Boolean,cardActive:Boolean):ProductStatus {
        val evidence=snapshot.evidence
        if(evidence.bluetoothAllowed==false)
            return ProductStatus(ChainLevel.ACTION_REQUIRED,snapshot.headline,snapshot.detail)
        if(cardActive)
            return ProductStatus(ChainLevel.READY,"大卡模式已开启","可直接返回高德，或先进入低功耗触控锁。")
        if(aidlActive && evidence.bleConnected!=true)
            return ProductStatus(ChainLevel.ACTION_REQUIRED,"正在连接辅屏","连接后自动同步基础导航。")
        if(aidlActive)
            return ProductStatus(ChainLevel.READY,"基础导航已连接","可以锁屏使用，或开启大卡模式。")
        return ProductStatus(ChainLevel.NOT_ACTIVE,"选择导航模式",
            "大卡模式需要系统画面授权。仅使用基础导航可直接返回高德。")
    }
    private fun bluetoothPermissions()=if(Build.VERSION.SDK_INT>=31)
        listOf(Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT)
    else listOf(Manifest.permission.ACCESS_FINE_LOCATION)
    private fun bluetoothAllowed()=bluetoothPermissions().all {checkSelfPermission(it)==PackageManager.PERMISSION_GRANTED}
    private fun permissions()=buildList {
        addAll(bluetoothPermissions())
        if(Build.VERSION.SDK_INT>=33)add(Manifest.permission.POST_NOTIFICATIONS)
    }
    private fun start(withCard:Boolean,askPermissions:Boolean=true) {
        if(MobileEv1Runtime.exclusiveCapture()) {
            toast("请先结束正在运行的诊断记录，再连接导航")
            return
        }
        if(withCard && (prepareDeadline!=0L || consentOwner!=null))return
        if(withCard && AmapAccessibilityProbeService.active==null) {
            toast("请在辅助功能中启用「${getString(R.string.amap_probe_label)}」，然后返回开启大卡")
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        val missing=permissions().filter {checkSelfPermission(it)!=PackageManager.PERMISSION_GRANTED}
        if(askPermissions && missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(),if(withCard)73 else 71)
            return
        }
        val source=BridgeService.currentSource
        if(!withCard) {
            prepareDeadline=0L;consentOwner=null;nonce=null
            val fusion=AidlVisualFusionRuntime.currentOwner()
            if(fusion!=null && fusion==source) {
                TouchLockOverlay.shutdown("BASIC_NAV_SELECTED")
                AidlVisualCaptureTeardown.stop(MobileEv1Evidence.shared,fusion)
            } else if(source?.source!="amap_link") {
                startForegroundService(Intent(this,BridgeService::class.java).setAction(ExperimentalSources.ACTION_AIDL))
            }
            openAmap()
            return
        }
        val fusion=AidlVisualFusionRuntime.currentOwner()
        if(fusion!=null && fusion==source) {
            authorize(fusion)
        } else {
            startForegroundService(Intent(this,BridgeService::class.java).setAction(ExperimentalSources.ACTION_AIDL_VISUAL_CARD))
            prepareDeadline=SystemClock.elapsedRealtime()+5_000L
        }
    }
    private fun cardCaptureActive():Boolean {
        val endpoint=MobileEv1Evidence.shared.m2b ?: return false
        return endpoint.owner==BridgeService.currentSource &&
            AidlVisualFusionRuntime.acceptsVisualOwner(endpoint.owner) &&
            endpoint.token==MobileVisualRuntime.fence.current && endpoint.running()
    }
    private fun authorize(owner:SourceToken) {
        if(AmapAccessibilityProbeService.active==null) {
            toast("辅助功能已断开，基础导航继续")
            openAmap()
            return
        }
        consentOwner=owner;nonce=UUID.randomUUID().toString()
        val manager=getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(if(Build.VERSION.SDK_INT>=34)
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        else manager.createScreenCaptureIntent(),72)
    }
    @Deprecated("Platform activity result")
    override fun onActivityResult(request:Int,result:Int,data:Intent?) {
        super.onActivityResult(request,result,data)
        if(request!=72)return
        val owner=consentOwner;val grant=nonce
        consentOwner=null;nonce=null
        if(owner==null || grant==null)return
        if(result!=RESULT_OK || data==null) {
            toast("未开启大卡，基础导航继续")
            openAmap()
            return
        }
        val blocker=AidlVisualCaptureStartPolicy.blocker(owner,MobileEv1Evidence.shared.owner(),
            AidlVisualFusionRuntime.currentOwner(),AmapAccessibilityProbeService.active!=null)
        if(owner!=BridgeService.currentSource || blocker!=null) {
            toast("连接已改变，请重新开启大卡")
            return
        }
        startForegroundService(Intent(this,MobileVisualCaptureService::class.java).setAction(MobileVisualCaptureService.START)
            .putExtra("bitmapMode",true).putExtra("aidlFusionMode",true)
            .putExtra("aidlFusionExpectedOwner",layoutOwner(owner).toString())
            .putExtra("consent",data).putExtra("resultCode",result).putExtra("grantNonce",grant))
    }
    private fun openAmap():Boolean {
        val launcher=packageManager.getLaunchIntentForPackage(AmapProbeCodec.PACKAGE)
            ?.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if(launcher==null) {
            toast("请打开高德，开始或继续导航")
            return false
        }
        startActivity(launcher)
        return true
    }
    private fun toggleRideMode() {
        if(!cardCaptureActive()) {
            toast("请先开启大卡模式")
            return
        }
        enableRideMode(requestPermission=true) {if(it) {
            try {if(!openAmap())TouchLockOverlay.cleanup("AMAP_HANDOFF_FAILED")} catch(error:Exception) {
                TouchLockOverlay.cleanup("AMAP_HANDOFF_FAILED")
                throw error
            }
        }}
    }
    private fun enableRideMode(requestPermission:Boolean,onOutcome:(Boolean)->Unit) {
        if(AmapAccessibilityProbeService.active==null) {
            toast("辅助功能未连接，暂时无法开启触控锁")
            onOutcome(false)
            return
        }
        if(!TouchLockOverlay.canDrawOverlays(this)) {
            if(requestPermission) {
                toast("低功耗触控锁需要允许显示在其他应用上层")
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,Uri.parse("package:$packageName")))
            }
            onOutcome(false)
            return
        }
        TouchLockOverlay.enable(this).onSuccess {onOutcome(true)}.onFailure {
            toast("低功耗触控锁未开启：${it.message ?: it.javaClass.simpleName}")
            onOutcome(false)
        }
    }
    private fun toast(s:String){Toast.makeText(this,s,Toast.LENGTH_LONG).show()}
    override fun onRequestPermissionsResult(code:Int,names:Array<out String>,grants:IntArray) {
        super.onRequestPermissionsResult(code,names,grants)
        if((code==71 || code==73) && bluetoothAllowed())start(withCard=code==73,askPermissions=false)
    }
    override fun onSaveInstanceState(out:Bundle) {
        out.putString("nonce",nonce)
        out.putString("consentOwner",consentOwner?.let {layoutOwner(it).toString()})
        out.putLong("prepareDeadline",prepareDeadline)
        out.putBoolean("advancedExpanded",advancedExpanded)
        super.onSaveInstanceState(out)
    }
    override fun onResume(){super.onResume();handler.post(refresh)}
    override fun onPause(){handler.removeCallbacks(refresh);super.onPause()}
    override fun onDestroy(){handler.removeCallbacksAndMessages(null);super.onDestroy()}


}

private data class ProductStatus(val level:ChainLevel,val title:String,val detail:String)
