package dev.motonav.bridge

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.*
import android.content.pm.PackageManager
import android.os.*
import android.util.Log
import org.json.JSONObject
import java.io.File

/** 调试采集层只读已有广播和日志，不调用数据源启动或切换动作。 */
object MobileEv1Runtime {
    const val TAG="MotoNavEV1"
    private var app:Context?=null
    private val evidence get()=MobileEv1Evidence.shared
    lateinit var session:MobileEv1Session;private set
    var latestSync:JSONObject?=null;private set
    val authorization=MobileEv1StartCoordinator()
    fun exclusiveCapture()=authorization.pending!=null || (::session.isInitialized && session.phase in setOf("STARTING","ACTIVE","SEALING"))
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    fun initialize(context:Context) {
        if(app!=null)return
        val application=context.applicationContext;app=application
        val handler=Handler(Looper.getMainLooper())
        session=MobileEv1Session(File(application.filesDir,"mobile-ev1"),evidence,
            {CaptureTime(System.currentTimeMillis(),SystemClock.elapsedRealtime())},
            {JSONObject().put("packageName",application.packageName).put("apkVersion",BuildConfig.VERSION_NAME)
                .put("versionCode",BuildConfig.VERSION_CODE).put("buildId",BuildConfig.EV1_BUILD_ID)
                .put("androidSdk",Build.VERSION.SDK_INT).put("visualPublishingDefault",MobileBitmapRuntime.mode&&MobileBitmapRuntime.PUBLISHING_DEFAULT)
                .put("bitmapPublishingDefault",MobileBitmapRuntime.PUBLISHING_DEFAULT).put("semanticPublishingDefault",false)
                .put("pipelineMode",if(MobileBitmapRuntime.mode)"BITMAP" else "CLASSIFIER").put("bitmapSize",64).put("bitmapBits",2).put("bitmapWatchdogMs",1500).put("forceMtu23",MobileBitmapRuntime.transport.forceMtu23)
                .put("visualObservationExpiryMs",MobileVisualTurnFusion.OBSERVATION_EXPIRY_MS)
                .put("visualCacheMaxAgeMs",MobileVisualTurnFusion.CACHE_MAX_AGE_MS)},
            {job->handler.post(job)}, {sync->latestSync=sync;Log.i(TAG,sync.toString())})
        session.recover(File(application.filesDir,"amap-mobile-m1"),File(application.filesDir,"amap-mobile-m2a"),File(application.filesDir,"amap-mobile-m2b"))
        val receiver=object:BroadcastReceiver() {
            override fun onReceive(c:Context,i:Intent) {evidence.bridge(i.getStringExtra("status").orEmpty(),SystemClock.elapsedRealtime())}
        }
        if(Build.VERSION.SDK_INT>=33)application.registerReceiver(receiver,IntentFilter(BridgeService.ACTION_STATUS),Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION")application.registerReceiver(receiver,IntentFilter(BridgeService.ACTION_STATUS))
    }
    private fun window():JSONObject {
        val service=AmapAccessibilityProbeService.active ?: return JSONObject().put("package",JSONObject.NULL).put("windowId",JSONObject.NULL)
        var node:android.view.accessibility.AccessibilityNodeInfo?=null
        return try {
            node=service.rootInActiveWindow
            JSONObject().put("package",node?.packageName?.toString() ?: JSONObject.NULL).put("windowId",node?.windowId ?: JSONObject.NULL)
        } catch(e:RuntimeException) {JSONObject().put("error",e.javaClass.simpleName)}
        finally {@Suppress("DEPRECATION")node?.recycle()}
    }
    fun status(context:Context,requireVisual:Boolean=true):Pair<MobileEv1Readiness,String> {
        initialize(context)
        val now=SystemClock.elapsedRealtime();val w=window();val m1=evidence.m1;val m2=evidence.m2
        val observation=evidence.lastM1;val decision=evidence.lastM2
        val interactive=context.getSystemService(PowerManager::class.java).isInteractive
        val locked=context.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        val permissions=if(Build.VERSION.SDK_INT>=31)listOf(Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT)
            else listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        val allPermissions=permissions+if(Build.VERSION.SDK_INT>=33)listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()
        val config=MobileLayoutRuntime.config(context)
        val state=evidence.lastPublication?.optJSONObject("normalized")?.optString("ctx") ?: "unobserved"
        val available=decision?.optString("availability") ?: "unobserved"
        val endpoint=evidence.m2b;val frame=MobileVisualRuntime.latest
        val token=MobileVisualRuntime.fence.current
        val matching=endpoint!=null && frame?.optString("sessionEpoch")==endpoint.token.sessionEpoch && frame.optLong("captureGeneration",-1)==endpoint.token.generation
        val clockVerified=matching && frame?.optString("clockCompatibility") in setOf("BOTH_CONSERVATIVE_MAX","MONOTONIC_NANO","ELAPSED_REALTIME")
        val producer=frame?.takeIf {matching && it.optLong("producerTimestampNs",0)>0 && !it.isNull("producerElapsedMs")}?.optLong("producerElapsedMs")
        val i=MobileEv1PreflightInput(AmapAccessibilityProbeService.active!=null,evidence.owner(),evidence.m1Token,evidence.m2Token,
            m1!=null && !m1.ev1Closed,m2!=null && !m2.ev1Closed,observation?.optLong("elapsedRealtimeMs"),
            decision?.optLong("elapsedRealtimeMs"),evidence.bridgeSeenMs,evidence.bridgeStatus,
            allPermissions.all {context.checkSelfPermission(it)==PackageManager.PERMISSION_GRANTED},interactive,locked,
            true,BuildConfig.EV1_BUILD_ID!="UNSTAMPED",state,available,w.optString("package").takeUnless {w.isNull("package")},
            m1?.health?.dropped ?: 0,m1?.health?.failures ?: 0,m2?.health?.dropped ?: 0,m2?.health?.failures ?: 0,
            token!=null && endpoint?.token==token,endpoint?.running?.invoke()==true,endpoint?.owner,endpoint?.token,token,
            endpoint!=null && !endpoint.log.ev1Closed,producer,clockVerified,endpoint?.log?.health?.dropped ?: 0,
            endpoint?.log?.health?.failures ?: 0,(endpoint?.log as? MobileVisualLog)?.budgetDropped ?: 0,
            captureViewport=frame?.takeIf {matching}?.let {visualRect(it.optJSONArray("captureViewportLTRB"))},
            displayViewport=frame?.takeIf {matching}?.let {visualRect(it.optJSONArray("displayViewportLTRB"))})
        val ready=MobileEv1Preflight.evaluate(i,now,requireVisual)
        val chain=ChainHealth.evaluate(RuntimeChainHealthSources(
            permissions.all {context.checkSelfPermission(it)==PackageManager.PERMISSION_GRANTED}))
        fun yes(value:Boolean)=if(value)"是" else "否"
        val candidate=when(decision?.opt("largeGuidancePanelLayoutCandidate")) {true->"是";false->"否";else->"未确定"}
        val body="辅助功能就绪：${yes(i.accessibilityReady)}\n已选数据源：${ev1Text(i.owner?.source)}\n"+
            "发布实例：${i.owner?.instanceId ?: "未接入"}／代次：${i.owner?.generation ?: "--"}\n"+
            "M1 状态：${ev1Text(state)}／原因代码：${observation?.optString("reason") ?: "尚无观察"}\n"+
            "M2a 观察状态：${ev1Text(available)}／原因代码：${decision?.optString("reason") ?: "尚无观察"}\n"+
            "大面板布局候选：$candidate／图像内容是否可见：未判定\n"+
            "BLE 状态：${evidence.bridgeStatus}\n亮屏：${yes(interactive)}／锁屏：${yes(locked)}\n"+
            "当前应用包名和窗口：$w\n最新 M1 根节点信息：${observation?.optJSONObject("root") ?: "尚无观察"}\n"+
            "M1 日志健康：${m1?.let {"丢失 ${it.health.dropped} 条／异常 ${it.health.failures} 次／截断 ${it.truncatedFields} 项"} ?: "未接入"}\n"+
            "M2a 日志健康：${m2?.let {"丢失 ${it.health.dropped} 条／异常 ${it.health.failures} 次"} ?: "未接入"}\nM2a 配置：${config.json()}\n"+
            "屏幕投影授权：${yes(i.projectionAuthorized)}／M2b采集运行：${yes(i.captureRunning)}\n"+
            "帧流健康（独立于服务与视觉资格）：${MobileVisualRuntime.captureHealth?.let {captureHealthJson(it)} ?: "尚无观察"}\n"+
            "M2b owner/capture：${i.visualOwner}／${i.visualToken}\n"+
            "可信帧时钟：${yes(i.frameClockVerified)}／帧年龄：${producer?.let {now-it} ?: "--"}ms\n"+
            "实际捕获尺寸：${i.captureViewport ?: "未知"}／显示尺寸：${i.displayViewport ?: "未知"}\n"+
            "M2b日志：丢失 ${i.m3Dropped}／异常 ${i.m3Failures}／容量丢失 ${i.m3BudgetDropped}\n"+
            "M2b最近观察：${frame?.optString("classification") ?: "尚无观察"}／${frame?.optString("rejectReason") ?: "--"}\n"+
            "M2c配置：冻结ROI／64px 2-bit／无分类前置；调试页不可用符合预期\n"+
            MobileBitmapRuntime.diagnostics()+"\n"+
            "实验视觉发布：${if(MobileVisualRuntime.publishing.enabledFor(evidence.owner() ?: SourceToken("","",-1),token))"已开启（仅本次代次）" else "关闭"}\n"+
            "仅填补基础未知动作；未知/不可用立即清除，1000ms为观察过期而非保持\n"+
            visualFusionDiagnostic(evidence.lastPublication,frame,now)+"\n"+
            "资格缓存异常：${MobileVisualRuntime.inputs.consumerFailures}／窗口信号异常：${MobileVisualRuntime.windowSignals.consumerFailures}\n"+
            "APK 版本：${BuildConfig.VERSION_NAME}／构建标识：${BuildConfig.EV1_BUILD_ID}\n\n${ready.note}\n\n"+
            "链路快照（只读；不触发扫描、重连、授权或采集）\n${ChainHealthFormatter.debug(chain)}\n\n"+
            "本次采集编号：${session.runId ?: "尚未开始"}／${ev1Text(session.phase)}\n${session.lastError.orEmpty()}"
        return ready to body
    }
    fun start(context:Context):String {
        check(MobileBitmapRuntime.mode) {"M2c需要新的BITMAP采集，不能接管classifier session"}
        val readiness=status(context).first
        check(readiness.ready) {readiness.blockers.joinToString("\n")}
        MobileVisualRuntime.publishing.disable("EV1_START")
        return session.start(checkNotNull(evidence.owner()),checkNotNull(evidence.m1),checkNotNull(evidence.m2),checkNotNull(evidence.m2b) {"视觉采集未启动，请在EV1授权"},MobileLayoutRuntime.config(context).json(),evidence.owner,onActive={
            if(MobileBitmapRuntime.PUBLISHING_DEFAULT)runCatching {MobileBitmapRuntime.enable()}
                .onFailure {Log.w(TAG,"M2c默认发布未开启：${it.message}",it)}
        })
    }
    fun tryPendingStart(context:Context) {
        val p=authorization.pending ?: return
        if(p.owner!=evidence.owner()) {
            authorization.cancel()
            if(MobileVisualRuntime.grantNonce==p.nonce)evidence.m2b?.stop?.invoke {}
            return
        }
        if(authorization.claimCapture(MobileVisualRuntime.grantNonce,evidence.owner(),status(context).first.ready))start(context)
    }
    fun publishingBlocker():String? {
        val row=MobileVisualRuntime.latest
        val cap=MobileVisualRuntime.inputs.snapshot().currentCapture
        val frame=if(cap!=null && row?.optString("kind")=="frame") {
            val viewport=visualRect(row.optJSONArray("captureViewportLTRB"))
            if(viewport==null) null else VisualFrameInfo(VisualCaptureToken(row.optLong("captureGeneration",-1),row.optString("sessionEpoch")),
                viewport.width,viewport.height,row.takeUnless {it.isNull("producerElapsedMs")}?.optLong("producerElapsedMs"),
                row.optLong("producerTimestampNs",0),row.optString("clockCompatibility"),row.optLong("acquiredElapsedRealtimeMs"))
        } else null
        return VisualPublishingPreflight.blocker(session.phase,evidence.binding?.token,evidence.binding?.capture,evidence.owner(),
            MobileVisualRuntime.inputs.snapshot(),evidence.m2b?.running?.invoke()==true && evidence.m2b?.token==MobileVisualRuntime.fence.current,
            frame,SystemClock.elapsedRealtime())
    }
    fun enablePublishing() {
        if(MobileBitmapRuntime.mode){MobileBitmapRuntime.enable();return}
        check(publishingBlocker()==null) {publishingBlocker().orEmpty()}
        check(MobileVisualRuntime.publishing.enable(checkNotNull(evidence.owner()),checkNotNull(evidence.binding?.capture))) {"发布代次已改变"}
    }
    fun stop() {
        TouchLockOverlay.shutdown("EV1_END")
        MobileBitmapRuntime.disable("EV1_STOP")
        MobileVisualRuntime.publishing.disable("EV1_STOP")
        session.stop(evidence.owner())
    }
}
