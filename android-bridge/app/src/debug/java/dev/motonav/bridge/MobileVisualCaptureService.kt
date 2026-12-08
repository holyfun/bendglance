package dev.motonav.bridge

import android.app.*
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.util.Log
import android.view.WindowManager
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/** Debug capture only. No NormalizedSource, source selection, publisher, BLE or H569 access. */
class MobileVisualCaptureService:Service() {
    companion object {
        const val START="dev.motonav.bridge.VISUAL_START"
        const val STOP="dev.motonav.bridge.VISUAL_STOP"
        const val TAG="MotoNavMobileM2b"
    }
    private data class CapturedImage(val image:Image,val frame:VisualFrameInfo,val nano:Long,val elapsedNs:Long,
        val authority:AidlVisualFusionRuntime.Snapshot?)
    private class Run(val token:VisualCaptureToken,@Volatile var display:VisualRect,val log:MobileVisualLog,
        val engine:VisualManeuverExtractor?,val bitmapMode:Boolean,val thread:HandlerThread,val worker:Handler,val captureOwner:SourceToken?,val aidlCardOnly:Boolean) {
        val closed=AtomicBoolean();val busy=AtomicBoolean();val images=VisualImagePool {log.health.fail(it)};val clock=VisualFrameClock()
        var reader:ImageReader?=null;var projection:MediaProjection?=null;var vd:VirtualDisplay?=null
        var callback:MediaProjection.Callback?=null;var resources:VisualResourceLease?=null
        val health=CaptureHealth(token.generation,SystemClock.elapsedRealtime())
        var visualInvalidated=false;var lastHealthLogged=0L;var lastHealthState:CaptureState?=null
        var lastAttempt=Long.MIN_VALUE;var lastEmitted=0L;var seq=0L
        var previousLayoutCandidate=false
        var uiEligible=false;var uiBoundary=0L;val trafficBoundary=WindowCapabilityBoundary()
        var released=false;val stopCallbacks=mutableListOf<()->Unit>()
        var cancelWindowSignals:(()->Unit)?=null
        var unsubscribeAidlCard:(()->Unit)?=null
        var rideShortcut:RideModeShortcut?=null
        val pending=PendingVisualFrame<CapturedImage>()
        @Volatile var awaitingContext=false
    }
    private val main=Handler(Looper.getMainLooper())
    private lateinit var contextReader:MobileVisualContextReader
    private var run:Run?=null
    private val screenReceiver=object:BroadcastReceiver() {
        override fun onReceive(context:Context,intent:Intent) {
            val active=run
            if(intent.action==Intent.ACTION_SCREEN_OFF && active?.aidlCardOnly==true)
                stopRun(active,"SCREEN_OFF")
            MobileVisualRuntime.windowSignals.signal(intent.action ?: "SCREEN_CHANGED")
        }
    }
    override fun onCreate() {
        super.onCreate();contextReader=MobileVisualContextReader(this){MobileBitmapRuntime.productMode}
        val filter=IntentFilter().apply {addAction(Intent.ACTION_SCREEN_OFF);addAction(Intent.ACTION_SCREEN_ON);addAction(Intent.ACTION_USER_PRESENT)}
        if(Build.VERSION.SDK_INT>=33)registerReceiver(screenReceiver,filter,Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION")registerReceiver(screenReceiver,filter)
    }
    override fun onBind(intent:Intent?)=null
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        if(intent?.action==STOP) {
            if(MobileEv1Runtime.exclusiveCapture())return START_NOT_STICKY
            val current=run
            if(current!=null && intent.getStringExtra("sessionEpoch")==current.token.sessionEpoch)stopRun(current,"USER_STOP")
            else if(current==null)stopSelf(startId)
            return START_NOT_STICKY
        }
        if(intent?.action!=START) {if(run==null)stopSelf(startId);return START_NOT_STICKY}
        val aidlFusionMode=intent.getBooleanExtra("aidlFusionMode",false)
        if(intent.getBooleanExtra("experienceMode",false)) {
            val captured=intent.getStringExtra("experienceExpectedOwner")?.let {runCatching {visualOwner(JSONObject(it))}.getOrNull()}
            if(captured==null || captured.source!="mobile" || captured!=MobileEv1Evidence.shared.owner()) {
                if(run==null)stopSelf(startId);return START_NOT_STICKY
            }
            if(aidlFusionMode) {if(run==null)stopSelf(startId);return START_NOT_STICKY}
        }
        if(aidlFusionMode) {
            val expected=intent.getStringExtra("aidlFusionExpectedOwner")?.let {
                runCatching {visualOwner(JSONObject(it))}.getOrNull()
            }
            val blocker=AidlVisualCaptureStartPolicy.blocker(expected,MobileEv1Evidence.shared.owner(),
                AidlVisualFusionRuntime.currentOwner(),AmapAccessibilityProbeService.active!=null)
            if(blocker!=null || !AidlVisualFusionRuntime.acceptsVisualOwner(expected)) {
                MobileVisualRuntime.status="AIDL 视觉大卡启动被拒绝：${blocker ?: "FUSION_NOT_CURRENT"}"
                if(run==null)stopSelf(startId);return START_NOT_STICKY
            }
            if(!screenAvailable()) {
                MobileVisualRuntime.status="手机已锁屏，基础导航继续。"
                if(run==null)stopSelf(startId);return START_NOT_STICKY
            }
        }
        val expected=intent.getStringExtra("ev1ExpectedOwner")?.let {runCatching {visualOwner(JSONObject(it))}.getOrNull()}
        if(!VisualCaptureBoundary.startAllowed(intent.hasExtra("ev1ExpectedOwner"),expected,intent.getStringExtra("grantNonce"),
                MobileEv1Runtime.authorization,MobileEv1Evidence.shared.owner(),MobileEv1Runtime.exclusiveCapture())) {
            if(run==null)stopSelf(startId);return START_NOT_STICKY
        }
        var attempt:Run?=null
        var attemptToken:VisualCaptureToken?=null
        try {
            @Suppress("DEPRECATION")
            val consent=if(Build.VERSION.SDK_INT>=33)intent.getParcelableExtra("consent",Intent::class.java) else intent.getParcelableExtra<Intent>("consent")
            if(intent.getIntExtra("resultCode",0)!=Activity.RESULT_OK || consent==null) {
                if(run==null)stopSelf(startId);return START_NOT_STICKY
            }
            val bitmapMode=intent.getBooleanExtra("bitmapMode",false)
            val templates=if(bitmapMode)null else VisualBaselineTemplates.parse(assets.open("visual-m2b0-baseline.json").bufferedReader().use {it.readText()})
            val id="M2B1-"+LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))+"-"+UUID.randomUUID().toString().take(8)
            val token=MobileVisualRuntime.fence.authorize(intent.getStringExtra("grantNonce").orEmpty(),id)
                ?: return START_NOT_STICKY.also {if(run==null)stopSelf(startId)}
            attemptToken=token
            run?.let {stopRun(it,"REAUTHORIZED",stopService=false)}
            foreground()
            val wm=getSystemService(WindowManager::class.java)
            @Suppress("DEPRECATION")
            val rect=if(Build.VERSION.SDK_INT>=30)wm.maximumWindowMetrics.bounds else android.graphics.Rect().apply {
                val metrics=android.util.DisplayMetrics();wm.defaultDisplay.getRealMetrics(metrics);set(0,0,metrics.widthPixels,metrics.heightPixels)
            }
            require(rect.width().toLong()*rect.height() in 1..8_000_000 && rect.left==0 && rect.top==0) {"Unsupported native display"}
            val dir=File(filesDir,"amap-mobile-m2b/$id")
            val manifest=JSONObject().put("schema","mobile-m2b-visual-v1").put("runId",id).put("sessionEpoch",id)
                .put("captureGeneration",token.generation).put("wallTimeMs",System.currentTimeMillis()).put("elapsedRealtimeMs",SystemClock.elapsedRealtime())
                .put("apkVersion",BuildConfig.VERSION_NAME).put("buildId",BuildConfig.EV1_BUILD_ID).put("baselineHash",templates?.configHash ?: "M2C_NO_CLASSIFIER")
                .put("baseline",templates?.let{JSONObject(it.raw)} ?: JSONObject.NULL).put("sampleRateHz",2).put("frameMaxAgeMs",500).put("contextMaxAgeMs",1500)
                .put("captureSize",JSONObject().put("width",rect.width()).put("height",rect.height())).put("captureScaling","NATIVE_NO_EXTRA_RESAMPLE")
                .put("fullFramesPersisted",false).put("roiFramesPersisted",false).put("temporalSmoothing",false)
                // 本 run 目录仍不存 ROI；到达段拒绝帧的取证落在另一个有界目录，这里显式声明，避免被读成「全 App 不落 ROI」。
                .put("arrivalRejectRoiPersisted",bitmapMode).put("arrivalRejectRoiDir",VisualAmbiguousCapture.DIR_NAME)
                .put("arrivalRejectRoiBounded",JSONObject().put("maxRecordsPerSession",VisualAmbiguousCapture.MAX_RECORDS_PER_SESSION)
                    .put("maxTotalBytes",VisualAmbiguousCapture.MAX_TOTAL_BYTES)
                    .put("maxDirectoryBytes",VisualAmbiguousCapture.MAX_DIRECTORY_BYTES)
                    .put("minIntervalMs",VisualAmbiguousCapture.MIN_INTERVAL_MS))
            val captureOwner=MobileEv1Evidence.shared.owner()
            manifest.put("captureOwner",layoutOwner(captureOwner))
            val log=MobileVisualLog(dir,manifest)
            // WB07D.1: enable the asset-attempt channel for this process. It is
            // written by the sender in the background; nothing here is read back.
            AssetAttemptLog.attach(filesDir)
            val thread=HandlerThread("mobile-visual-capture").apply {start()}
            val r=Run(token,VisualRect(0,0,rect.width(),rect.height()),log,templates?.let{VisualManeuverExtractor(it)},bitmapMode,thread,Handler(thread.looper),captureOwner,aidlFusionMode)
            attempt=r;run=r;MobileVisualRuntime.log=log;MobileVisualRuntime.directory=dir;MobileVisualRuntime.latest=null
            if(aidlFusionMode)r.unsubscribeAidlCard=ExperimentalSources.subscribeAidlCard(this,requireNotNull(captureOwner))
            contextReader.begin(SystemClock.elapsedRealtime())
            MobileVisualRuntime.inputs.begin(captureOwner,token)
            if(bitmapMode) {
                MobileBitmapRuntime.begin(token,captureOwner,
                    intent.getBooleanExtra("experienceMode",false) || aidlFusionMode)
                LargeCardRuntime.begin(this,token)
            }
            r.cancelWindowSignals=MobileVisualRuntime.windowSignals.subscribe {reason->
                if(current(r)) {
                    // Structural revision fences cached evidence immediately; bounded provider refresh
                    // runs off-main. Positive occlusion remains a hard capability failure.
                    try {readContext(r)}catch(e:Exception) {
                        r.log.health.fail(e);MobileVisualRuntime.inputs.dirty(r.token,SystemClock.elapsedRealtime(),"CONTEXT_READ_EXCEPTION")
                    }
                }
            }
            MobileVisualRuntime.grantNonce=intent.getStringExtra("grantNonce")
            getSharedPreferences("mobile-visual",MODE_PRIVATE).edit().putString("latestRunId",id).apply()
            MobileVisualRuntime.status="屏幕采集已授权；请回到高德前台。当前箭头自动发送，不保存全屏。"
            val projection=getSystemService(MediaProjectionManager::class.java).getMediaProjection(Activity.RESULT_OK,consent)
            r.projection=projection
            val cb=object:MediaProjection.Callback() {
                override fun onStop() {if(current(r)) {r.health.projectionStopped();invalidateVisual(r,"PROJECTION_STOPPED");recordHealth(r,true);stopRun(r,"PROJECTION_STOPPED")}}
                override fun onCapturedContentResize(width:Int,height:Int) {
                    if(current(r) && (width!=r.display.width || height!=r.display.height))reconfigure(r,VisualRect(0,0,width,height),"CAPTURE_SIZE_CHANGED")
                }
            }
            r.callback=cb;projection.registerCallback(cb,main)
            val epoch=r.health.snapshot().viewportGeneration
            val reader=createReader(r,r.display,epoch);r.reader=reader
            r.vd=projection.createVirtualDisplay("MotoNavDebugVisual",rect.width(),rect.height(),resources.configuration.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,reader.surface,object:VirtualDisplay.Callback() {
                    override fun onPaused() {if(current(r)) {r.health.boundary(SystemClock.elapsedRealtime(),"VD_PAUSED");invalidateVisual(r,"VIRTUAL_DISPLAY_PAUSED");recordHealth(r,true,"VD_PAUSED")}}
                    override fun onResumed() {if(current(r)) {r.health.boundary(SystemClock.elapsedRealtime(),"VD_RESUMED");invalidateVisual(r,"VIRTUAL_DISPLAY_RESUMED");recordHealth(r,true,"VD_RESUMED")}}
                    override fun onStopped() {if(current(r)) {r.health.failed("VIRTUAL_DISPLAY_STOPPED");invalidateVisual(r,"VIRTUAL_DISPLAY_STOPPED");recordHealth(r,true)}}
                },main)
            r.health.resourcesReady(epoch);recordHealth(r,true)
            if(aidlFusionMode)r.rideShortcut=RideModeShortcut {canOfferRideShortcut(r)}
            r.resources=VisualResourceLease(token,MobileVisualRuntime.fence,listOf(
                {r.images.closeAll()},
                {r.reader?.setOnImageAvailableListener(null,null);r.reader?.close()},
                {r.vd?.release()}, {r.callback?.let {r.projection?.unregisterCallback(it)}},
                {r.projection?.stop()}, {r.thread.quitSafely();Unit}),{log.health.fail(it)})
            if(captureOwner!=null)MobileEv1Evidence.shared.attachM2b(MobileEv1VisualEndpoint(captureOwner,token,log,{current(r)}) {done->
                main.post {
                    if(r.released)done() else {
                        r.stopCallbacks.add(done)
                        stopRun(r,"EV1_STOP")
                    }
                }
            })
            main.post(heartbeat)
        } catch(e:Exception) {
            Log.e(TAG,"Debug capture start failed",e)
            attemptToken?.let {MobileVisualRuntime.fence.stop(it)}
            val current=attempt
            if(current!=null) {current.log.health.fail(e);stopRun(current,"CAPTURE_START_EXCEPTION")}
            else {
                MobileVisualRuntime.status="新采集启动失败：${e.javaClass.simpleName}；现有导航不受影响。"
                if(run==null || run?.closed?.get()==true)stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }
    private fun foreground() {
        val nm=getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("mobile-visual","动作箭头调试采集",NotificationManager.IMPORTANCE_LOW))
        val pending=PendingIntent.getActivity(this,2002,Intent(this,MobileExperienceActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
        val notification=Notification.Builder(this,"mobile-visual").setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("摩托导航辅屏").setContentText("导航画面采集中；自动发送当前箭头，不保存全屏").setOngoing(true).setContentIntent(pending).build()
        if(Build.VERSION.SDK_INT>=29)startForeground(2002,notification,ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(2002,notification)
    }
    private fun current(r:Run)=!r.closed.get() && MobileVisualRuntime.fence.isCurrent(r.token)
    private fun current(r:Run,epoch:Long)=current(r) && r.health.accepts(epoch)
    private fun screenAvailable()=getSystemService(PowerManager::class.java).isInteractive &&
        !getSystemService(KeyguardManager::class.java).isKeyguardLocked
    private fun canOfferRideShortcut(r:Run):Boolean {
        if(!current(r) || !screenAvailable() || TouchLockOverlay.isEngaged() ||
            !AidlVisualFusionRuntime.acceptsVisualOwner(r.captureOwner) ||
            r.health.snapshot().state==CaptureState.REAUTH_REQUIRED)return false
        val tree=AmapAccessibilityProbeService.active?.latestTree ?: return false
        return tree.amapFocused && tree.stamp.owner==r.captureOwner &&
            SystemClock.elapsedRealtime()-tree.stamp.startedMs in 0L..1_250L
    }
    private fun displayViewport():VisualRect {
        val wm=getSystemService(WindowManager::class.java)
        @Suppress("DEPRECATION")
        val rect=if(Build.VERSION.SDK_INT>=30)wm.maximumWindowMetrics.bounds else android.graphics.Rect().apply {
            val m=android.util.DisplayMetrics();wm.defaultDisplay.getRealMetrics(m);set(0,0,m.widthPixels,m.heightPixels)
        }
        return VisualRect(rect.left,rect.top,rect.right,rect.bottom)
    }
    private fun createReader(r:Run,rect:VisualRect,epoch:Long):ImageReader {
        val reader=ImageReader.newInstance(rect.width,rect.height,PixelFormat.RGBA_8888,3)
        reader.setOnImageAvailableListener({source->
            if(current(r,epoch) && source===r.reader)try {onImage(r,source,epoch)}catch(e:Exception) {
                r.log.health.fail(e)
                main.post {if(current(r,epoch)) {invalidateVisual(r,"FRAME_CALLBACK_EXCEPTION");recordHealth(r,true,"FRAME_CALLBACK_EXCEPTION")}}
            }
        },r.worker)
        return reader
    }
    private fun invalidateVisual(r:Run,reason:String) {
        if(!current(r) || r.visualInvalidated)return
        r.visualInvalidated=true
        MobileVisualRuntime.inputs.dirty(r.token,SystemClock.elapsedRealtime(),reason)
        if(r.bitmapMode)MobileBitmapRuntime.invalidateCapture(r.token,reason)
        MobileTrafficLightRuntime.invalidate(r.token,reason)
    }
    private fun reconfigure(r:Run,next:VisualRect,reason:String) {
        if(!current(r))return
        if(next.left!=0 || next.top!=0 || next.width.toLong()*next.height !in 1..8_000_000) {
            r.health.failed("UNSUPPORTED_CAPTURE_VIEWPORT");invalidateVisual(r,"UNSUPPORTED_CAPTURE_VIEWPORT");recordHealth(r,true);return
        }
        val previous=r.display
        val epoch=r.health.reconfigure(SystemClock.elapsedRealtime(),reason) ?: return
        // Fence first, then revoke. Old callbacks/final results must not close or publish a new surface's images.
        r.visualInvalidated=false;invalidateVisual(r,reason)
        r.pending.discard();r.awaitingContext=false;r.display=next
        recordHealth(r,true,reason,previous)
        r.worker.post {
            if(!current(r,epoch))return@post
            try {
                val vd=requireNotNull(r.vd) {"No virtual display"}
                vd.surface=null
                r.reader?.setOnImageAvailableListener(null,null);r.reader?.close();r.reader=null
                r.images.closeAll();r.pending.discard();r.busy.set(false);r.lastAttempt=Long.MIN_VALUE
                val reader=createReader(r,next,epoch);r.reader=reader
                vd.resize(next.width,next.height,resources.configuration.densityDpi)
                // Mark installed before setSurface can enqueue its first callback on this worker.
                r.health.resourcesReady(epoch);vd.surface=reader.surface
                main.post {if(current(r,epoch))recordHealth(r,true,"SURFACE_INSTALLED")}
            } catch(e:Exception) {main.post {if(current(r,epoch)) {
                r.log.health.fail(e);r.health.failed("RECONFIGURE_FAILED:${e.javaClass.simpleName}")
                invalidateVisual(r,"RECONFIGURE_FAILED");recordHealth(r,true)
            }}}
        }
    }
    private fun recordHealth(r:Run,force:Boolean=false,event:String?=null,previous:VisualRect?=null) {
        if(run!==r)return
        val now=SystemClock.elapsedRealtime();val h=r.health.snapshot()
        MobileVisualRuntime.captureHealth=h
        MobileVisualRuntime.status=when(h.state) {
            CaptureState.HEALTHY->"屏幕帧流正常；视觉资格按当前画面独立判断。"
            CaptureState.STALLED->"画面采集已断帧；旧视觉已清除，文字导航继续。可重新连接授权。"
            CaptureState.RECONFIGURING->"正在恢复画面采集；不显示旧箭头或旧灯。"
            CaptureState.REAUTH_REQUIRED->"画面采集需重新授权：${h.lastCaptureFailureReason}；请点击连接辅屏并开启导航采集。"
        }
        if(!force && h.state==r.lastHealthState && now-r.lastHealthLogged<1000)return
        r.lastHealthState=h.state;r.lastHealthLogged=now
        val row=captureHealthJson(h).put("kind","capture_health").put("event",event ?: "HEALTH_TICK")
            .put("wallTimeMs",System.currentTimeMillis()).put("elapsedRealtimeMs",now)
            .put("sessionEpoch",r.token.sessionEpoch).put("owner",layoutOwner(r.captureOwner))
            .put("viewport",org.json.JSONArray(listOf(r.display.left,r.display.top,r.display.right,r.display.bottom)))
        if(previous!=null)row.put("previousViewport",org.json.JSONArray(listOf(previous.left,previous.top,previous.right,previous.bottom)))
        r.log.record(row);Log.i(TAG,row.toString())
    }
    private fun readContext(r:Run,reuseUnchanged:Boolean=false):VisualContext {
        val c=try {contextReader.read(reuseUnchanged)}catch(e:Exception) {
            if(current(r))MobileVisualRuntime.inputs.dirty(r.token,SystemClock.elapsedRealtime(),"CONTEXT_READ_EXCEPTION")
            throw e
        }
        val ui=MobileVisualEligibility.context(c,SystemClock.elapsedRealtime(),c.owner)
        val trafficBase=if(r.aidlCardOnly)VisualEligibilityDecision(false,"AIDL_CARD_ONLY")
            else MobileVisualEligibility.trafficContext(c,SystemClock.elapsedRealtime(),c.owner)
        val traffic=if(r.aidlCardOnly)VisualEligibilityDecision(false,"AIDL_CARD_ONLY")
            else MobileTrafficLightRuntime.contextEligibility(c,SystemClock.elapsedRealtime())
        if(current(r) && !r.aidlCardOnly && !traffic.eligible)MobileTrafficLightRuntime.invalidate(r.token,traffic.reason)
        r.trafficBoundary.observe(!r.aidlCardOnly && traffic.eligible,c.readElapsedMs)
        if(ui.eligible && !r.uiEligible)r.uiBoundary=maxOf(r.uiBoundary,c.readElapsedMs)
        r.uiEligible=ui.eligible
        val updated=c.copy(minFrameElapsedMs=maxOf(c.minFrameElapsedMs,r.uiBoundary,r.health.snapshot().minimumFrameAt),
            trafficFrameBoundaryMs=maxOf(c.minFrameElapsedMs,r.trafficBoundary.minimum,r.health.snapshot().minimumFrameAt))
        if(current(r))MobileVisualRuntime.inputs.eligibility(VisualEligibilitySnapshot(updated.owner,updated.m1Owner,r.token,
            updated.readElapsedMs,updated.m1ObservedAtMs,ui.eligible && MobileVisualRuntime.windowSignals.policyHealthy,
            if(MobileVisualRuntime.windowSignals.policyHealthy)ui.reason else "WINDOW_SIGNAL_POLICY_UNAVAILABLE",updated.minFrameElapsedMs,
            trafficEligible=!r.aidlCardOnly && traffic.eligible && MobileVisualRuntime.windowSignals.policyHealthy,
            trafficReason=if(r.aidlCardOnly)"AIDL_CARD_ONLY" else if(MobileVisualRuntime.windowSignals.policyHealthy)traffic.reason else "WINDOW_SIGNAL_POLICY_UNAVAILABLE",
            trafficMinFrameElapsedMs=maxOf(c.minFrameElapsedMs,r.trafficBoundary.minimum,r.health.snapshot().minimumFrameAt),
            trafficFrameEligible=!r.aidlCardOnly && trafficBase.eligible && MobileVisualRuntime.windowSignals.policyHealthy))
        return updated
    }
    private fun onImage(r:Run,source:ImageReader,epoch:Long) {
        if(!current(r,epoch) || source!==r.reader)return
        r.health.callback(epoch,SystemClock.elapsedRealtime())
        val image=try {source.acquireLatestImage()}catch(e:Exception) {
            if(current(r))r.log.health.fail(e);return
        } ?: return
        r.health.acquired(epoch,SystemClock.elapsedRealtime())
        val lease=r.images.lease {image.close()}
        val now=SystemClock.elapsedRealtime()
        if(!current(r,epoch)) {lease.close();return}
        val raw=image.timestamp;val nano=System.nanoTime();val elapsedNs=SystemClock.elapsedRealtimeNanos()
        val clock=r.clock.measure(raw,nano,elapsedNs)
        val frame=VisualFrameInfo(r.token,image.width,image.height,clock.producerElapsedMs,raw,clock.domain,now)
        // Capture health is measured before UI queries/throttling, not after classification/publication.
        r.health.produced(epoch,now,frame.producerElapsedMs)
        val captured=CapturedImage(image,frame,nano,elapsedNs,
            if(r.aidlCardOnly) AidlVisualFusionRuntime.snapshot(r.captureOwner) else null)
        if(r.busy.get()) {
            if(r.awaitingContext)r.pending.offer(captured,lease) else lease.close()
            return
        }
        val layoutCandidate=r.bitmapMode && LargeCardRuntime.enabled &&
            LargeCardLayoutEvidence.snapshot(r.captureOwner,now).candidate==true
        if(!MobileVisualCaptureCadence.admits(now,r.lastAttempt,layoutCandidate,r.previousLayoutCandidate) ||
            !r.busy.compareAndSet(false,true)) {lease.close();return}
        r.lastAttempt=now
        r.previousLayoutCandidate=layoutCandidate
        r.awaitingContext=true;r.pending.begin(captured,lease)
        val timing=VisualPipelineTiming(now)
        val admission=VisualEv1Admission(MobileEv1Evidence.shared.binding,r.token)
        main.post {
            if(!current(r,epoch))return@post
            try {
                timing.mark("initialMainStart",SystemClock.elapsedRealtime())
                val context=readContext(r)
                timing.mark("initialContextEnd",SystemClock.elapsedRealtime())
                if(context.display!=null && context.display!=r.display) {reconfigure(r,context.display,"VIEWPORT_CHANGED");return@post}
                val posted=r.worker.post worker@{
                    if(!current(r,epoch))return@worker
                    r.awaitingContext=false
                    val selected=r.pending.take() ?: run {r.busy.set(false);return@worker}
                    if(!current(r,epoch)) {selected.lease.close();return@worker}
                    val chosen=selected.value;val image=chosen.image;val frame=chosen.frame
                    val started=SystemClock.elapsedRealtime();val cpuStarted=android.os.Debug.threadCpuTimeNanos()
                    timing.mark("workerStart",started)
                    timing.mark("selectedAcquire",frame.acquiredElapsedMs)
                    var assetResult:BitmapExtraction?=null
                    var trafficResult:TrafficVisual?=null
                    var rejectedRoi:VisualRoi?=null
                    var v1ProcessingMs=0L
                    var largeCardPrepared=false
                    val p=try {
                        selected.lease.use {
                            if(AidlVisualCardOnly.trafficOcrEnabled(r.bitmapMode,MobileBitmapRuntime.productMode,context.owner) &&
                                MobileVisualEligibility.trafficFrame(context,frame,started,context.owner,MobileVisualRuntime.fence.current).eligible)
                                trafficResult=try {AnchoredTrafficLight.detect(navigationPixels(image),context.mapDetached)}
                                    catch(e:Exception){TrafficVisual("NONE",null,"TL_EXTRACTION_EXCEPTION:${e.javaClass.simpleName}")}
                            val v1=if(r.aidlCardOnly) {
                                val gate=MobileVisualEligibility.evaluate(context,frame,started,context.owner,
                                    MobileVisualRuntime.fence.current)
                                VisualObservation(if(gate.eligible)VisualTurn.UNKNOWN else VisualTurn.UNAVAILABLE,
                                    if(gate.eligible)"AIDL_CARD_ONLY" else gate.reason,context,frame,gate)
                            } else MobileVisualProcessor.prepare(context,frame,started,context.owner,MobileVisualRuntime.fence.current,
                                {
                                    pixels(image)
                                },{roi->if(r.bitmapMode){assetResult=VisualManeuverAssetExtractor.extract(roi.rgb,roi.rect.width,roi.rect.height,
                                    startupGuidance=context.startupGuidance)
                                    // 只要这一帧没有提取成功就留住像素；是否落盘由到达语义决定。
                                    // 不按拒绝原因名过滤：原因名是候选解释，用它会漏掉下一次的真实形态。
                                    if(assetResult!!.reason!=VisualAmbiguousCapture.EXTRACTED)rejectedRoi=roi
                                    VisualClassification(VisualTurn.UNKNOWN,assetResult!!.reason)}
                                else requireNotNull(r.engine).classify(roi.rgb,roi.rect.width,roi.rect.height)})
                            // P3 大卡：v1 的 processingMs 先定格，别把 1037x854 的读取算进箭头的数字。
                            // 仍然在 lease 内，读的是同一帧；重活留在 worker，决策部分转到 main。
                            v1ProcessingMs=SystemClock.elapsedRealtime()-started
                            if(r.bitmapMode)largeCardPrepared=LargeCardRuntime.onFrame(r.token,context,frame,image,SystemClock.elapsedRealtime(),main,chosen.authority) {
                                largeCardFrameAllowed(r.health,epoch,frame.producerElapsedMs,
                                    {SystemClock.elapsedRealtime()},{current(r)})
                            }
                            v1
                        }.copy(processingMs=v1ProcessingMs)
                    } catch(e:Exception) {
                        r.log.health.fail(e)
                        VisualObservation(VisualTurn.UNAVAILABLE,"CAPTURE_EXCEPTION",context,frame,VisualEligibilityDecision(false,"CAPTURE_EXCEPTION"),error=e.toString().take(512))
                    }
                    val cpuMs=(android.os.Debug.threadCpuTimeNanos()-cpuStarted)/1e6
                    timing.mark("workerEnd",SystemClock.elapsedRealtime())
                    // 取证排在 workerEnd 之后：结论已定、不参与任何判定，也不污染管线计时。
                    if(r.bitmapMode && rejectedRoi!=null) {
                        VisualAmbiguousCapture.maybeRecord(File(filesDir,VisualAmbiguousCapture.DIR_NAME),p,rejectedRoi,
                            VisualAmbiguousCapture.arrival(p.context,MobileEv1Evidence.shared.lastM1,SystemClock.elapsedRealtime()),
                            System.currentTimeMillis(),SystemClock.elapsedRealtime())
                    }
                    main.post {
                        try {
                            if(current(r,epoch)) {
                                timing.mark("finalMainStart",SystemClock.elapsedRealtime())
                                val after=readContext(r,reuseUnchanged=true)
                                timing.mark("finalContextEnd",SystemClock.elapsedRealtime())
                                if(after.display!=null && after.display!=r.display) {reconfigure(r,after.display,"VIEWPORT_CHANGED");return@post}
                                val final=MobileVisualProcessor.finish(p,after,SystemClock.elapsedRealtime(),after.owner,MobileVisualRuntime.fence.current)
                                val admitted=emit(r,final,after.owner,contextReader.hint(),JSONObject().put("acquiredMonotonicNs",chosen.nano).put("acquiredElapsedRealtimeNs",chosen.elapsedNs).put("workerCpuMs",cpuMs)
                                    .put("largeCardPrepared",largeCardPrepared).put("contextRead",contextReader.diagnostics()).put("pipelineTiming",timing.json(SystemClock.elapsedRealtime())).put("viewportGeneration",epoch),admission,assetResult,epoch,trafficResult)
                                if(admitted && current(r,epoch) && !r.aidlCardOnly && r.bitmapMode && MobileBitmapRuntime.productMode)MobileTrafficLightRuntime.accept(r.token,final,after,trafficResult)
                            }
                        } catch(e:Exception) {r.log.health.fail(e);if(current(r,epoch))failure(r,"CONTEXT_RECHECK_EXCEPTION",e,p.frame,admission)} finally {if(current(r,epoch))r.busy.set(false)}
                    }
                }
                if(!posted && current(r,epoch)) {r.pending.discard();r.awaitingContext=false;r.busy.set(false)}
            } catch(e:Exception) {if(current(r,epoch)) {r.pending.discard();r.awaitingContext=false;r.busy.set(false);r.log.health.fail(e);failure(r,"CONTEXT_READ_EXCEPTION",e,frame,admission)}}
        }
    }
    private fun pixels(image:Image):VisualRoi {
        require(image.format==PixelFormat.RGBA_8888 && image.planes.size==1) {"Unsupported capture format"}
        val crop=image.cropRect;require(crop.left==0 && crop.top==0 && crop.right==image.width && crop.bottom==image.height) {"Captured region not full viewport"}
        val plane=image.planes[0]
        return VisualPixelReader.read(image.width,image.height,plane.pixelStride,plane.rowStride,plane.buffer)
    }
    private fun navigationPixels(image:Image):NavigationPixels {
        require(image.format==PixelFormat.RGBA_8888&&image.planes.size==1)
        val crop=image.cropRect;require(crop.left==0&&crop.top==0&&crop.right==image.width&&crop.bottom==image.height)
        val plane=image.planes[0];val buffer=plane.buffer.duplicate();val base=buffer.position();val stride=plane.rowStride;val pixel=plane.pixelStride
        require(pixel>=4&&stride>=image.width*pixel && base.toLong()+(image.height-1L)*stride+(image.width-1L)*pixel+2<buffer.limit())
        return NavigationPixels(image.width,image.height){x,y->val offset=base+y*stride+x*pixel
            ((buffer.get(offset).toInt() and 255) shl 16) or ((buffer.get(offset+1).toInt() and 255) shl 8) or (buffer.get(offset+2).toInt() and 255)}
    }
    private fun emit(r:Run,p:VisualObservation,owner:SourceToken?,hint:JSONObject,extra:JSONObject?=null,admission:VisualEv1Admission?=null,asset:BitmapExtraction?=null,viewportGeneration:Long?=null,traffic:TrafficVisual?=null):Boolean {
        if(!current(r))return false
        if(viewportGeneration!=null) {
            if(!current(r,viewportGeneration))return false
            val fresh=r.health.processed(viewportGeneration,SystemClock.elapsedRealtime(),p.frame.producerElapsedMs)
            if(!fresh && p.turn!=VisualTurn.UNAVAILABLE)return false
            if(fresh)r.visualInvalidated=false
        }
        return VisualCaptureBoundary.publishFrame(admission,p.frame,MobileEv1Evidence.shared.binding,MobileVisualRuntime.fence.current) {
            val now=SystemClock.elapsedRealtime();val row=visualObservationJson(p,++r.seq,now,System.currentTimeMillis(),owner,hint)
            extra?.keys()?.forEach {row.put(it,extra.get(it))}
            if(r.bitmapMode){row.put("pipelineMode","BITMAP").put("classification",JSONObject.NULL).put("classifierProfile",JSONObject.NULL)
                .put("assetAvailable",p.turn!=VisualTurn.UNAVAILABLE&&asset?.asset!=null)
                .put("assetHash",asset?.asset?.hash ?: JSONObject.NULL).put("assetBytes",asset?.asset?.bytes?.size ?: 0)
                .put("assetProcessingMs",asset?.processingMs ?: JSONObject.NULL).put("assetFormat","INDEXED_2BIT")
                .put("startupGuidance",p.context.startupGuidance)
                .put("assetReason",if(p.turn==VisualTurn.UNAVAILABLE)p.reason else asset?.reason ?: "NO_ASSET")}
            row.put("captureHealth",captureHealthJson(r.health.snapshot())).put("viewportGeneration",r.health.snapshot().viewportGeneration)
            row.put("sourceWidth",p.frame.width).put("sourceHeight",p.frame.height).put("sourceFormat","RGBA_8888")
                .put("trafficFrameEligibility",(if(r.aidlCardOnly)VisualEligibilityDecision(false,"AIDL_CARD_ONLY") else MobileVisualEligibility.trafficFrame(p.context,p.frame,now,p.context.owner,MobileVisualRuntime.fence.current)).let {
                    JSONObject().put("eligible",it.eligible).put("reason",it.reason)})
                .put("trafficSource",traffic?.let {trafficDiagnosticJson(it)} ?: JSONObject.NULL)
            row.put("liveImages",r.images.activeCount).put("owner",layoutOwner(r.captureOwner));r.log.record(row);Log.d(TAG,row.toString())
            r.lastEmitted=now;MobileVisualRuntime.latest=row
            if(r.bitmapMode) {
                if(AidlVisualCardOnly.maneuverEnabled(r.bitmapMode,MobileBitmapRuntime.productMode,p.context.owner))
                    MobileBitmapRuntime.frame(r.token,p,asset)
                else MobileBitmapRuntime.cardOnlyFrame(r.token,p)
            } else MobileVisualRuntime.inputs.sample(VisualTurnSample(p.context.owner ?: r.captureOwner,r.token,r.seq,
                p.frame.producerElapsedMs,p.frame.rawTimestampNs,p.turn,p.reason,p.classification?.top1?.score,p.classification?.margin))
            if(r.bitmapMode && !r.aidlCardOnly && p.turn==VisualTurn.UNAVAILABLE && !p.context.independentCapabilities)
                MobileTrafficLightRuntime.invalidate(r.token,p.reason)
            recordHealth(r)
        }
    }
    private val heartbeat=object:Runnable {
        override fun run() {
            val r=run ?: return
            if(!current(r))return
            try {
                val available=screenAvailable()
                if(r.aidlCardOnly && !available) {stopRun(r,"SCREEN_LOCKED");return}
                val c=displayViewport()
                if(c!=r.display)reconfigure(r,c,"VIEWPORT_CHANGED")
                r.rideShortcut?.update(r.display)
                val decision=r.health.tick(SystemClock.elapsedRealtime(),available)
                if(decision.invalidate)invalidateVisual(r,r.health.snapshot().lastCaptureFailureReason ?: "CAPTURE_STALLED")
                if(decision.reset)reconfigure(r,r.display,"BOUNDED_STALL_RESET")
                recordHealth(r)
            } catch(e:Exception) {r.log.health.fail(e);r.health.failed("HEALTH_CHECK_EXCEPTION");invalidateVisual(r,"HEALTH_CHECK_EXCEPTION");recordHealth(r,true)}
            if(!r.busy.get() && r.health.snapshot().state!=CaptureState.REAUTH_REQUIRED)try {
                val c=readContext(r);val ui=MobileVisualEligibility.context(c,SystemClock.elapsedRealtime(),c.owner)
                if(SystemClock.elapsedRealtime()-r.lastEmitted>=1000) {
                val f=VisualFrameInfo(r.token,r.display.width,r.display.height,null,0,"NO_FRAME",SystemClock.elapsedRealtime())
                emit(r,VisualObservation(VisualTurn.UNAVAILABLE,if(ui.eligible) "NO_NEW_FRAME" else ui.reason,c,f,ui),c.owner,contextReader.hint())
                }
            } catch(e:Exception) {r.log.health.fail(e);MobileVisualRuntime.inputs.dirty(r.token,SystemClock.elapsedRealtime(),"CONTEXT_READ_EXCEPTION");failure(r,"CONTEXT_READ_EXCEPTION",e)}
            main.postDelayed(this,250)
        }
    }
    private fun failure(r:Run,reason:String,e:Exception,frame:VisualFrameInfo?=null,admission:VisualEv1Admission?=null) {
        if(!current(r))return
        val now=SystemClock.elapsedRealtime()
        val c=VisualContext(null,null,null,"INDETERMINATE",false,"INDETERMINATE",false,null,null,false,false,true,
            r.display,null,false,false,now,now,reason)
        val f=frame ?: VisualFrameInfo(r.token,r.display.width,r.display.height,null,0,"UNAVAILABLE",now)
        try {emit(r,VisualObservation(VisualTurn.UNAVAILABLE,reason,c,f,VisualEligibilityDecision(false,reason),error=e.toString().take(512)),null,JSONObject(),admission=admission)}
        catch(failure:Exception) {r.log.health.fail(failure)}
    }
    private fun stopRun(r:Run,reason:String,stopService:Boolean=true) {
        if(!r.closed.compareAndSet(false,true))return
        r.rideShortcut?.hide()
        // Projection stop and explicit capture end must not leave a Debug touch lock or WB04
        // window override behind, even when WB04 predated the lock.
        TouchLockOverlay.shutdown("CAPTURE_END:$reason")
        r.health.projectionStopped();recordHealth(r,true,reason)
        r.pending.close();r.awaitingContext=false
        MobileTrafficLightRuntime.clear(r.token)
        if(r.bitmapMode)MobileBitmapRuntime.stop(r.token,reason)
        LargeCardRuntime.stop(r.token,reason)
        try {r.unsubscribeAidlCard?.invoke()} catch(error:Exception) {r.log.health.fail(error)}
        r.unsubscribeAidlCard=null
        MobileVisualRuntime.fence.stop(r.token)
        MobileVisualRuntime.inputs.stop(r.token,reason)
        r.cancelWindowSignals?.invoke();r.cancelWindowSignals=null
        if(run===r) {
            main.removeCallbacks(heartbeat)
            if(MobileVisualRuntime.log===r.log) {
                MobileVisualRuntime.status="采集已停止，正在释放资源和封存。"
                MobileVisualRuntime.latest=JSONObject().put("classification","UNAVAILABLE").put("rejectReason",reason)
                    .put("runId",r.token.sessionEpoch).put("captureGeneration",r.token.generation)
            }
        }
        r.worker.post {
            val resource=r.resources ?: VisualResourceLease(r.token,MobileVisualRuntime.fence,listOf(
                {r.images.closeAll()},{r.reader?.close()},{r.vd?.release()},{r.callback?.let {r.projection?.unregisterCallback(it)}},{r.projection?.stop()},{r.thread.quitSafely();Unit}),{r.log.health.fail(it)})
            resource.close()
            val seal=JSONObject().put("sessionEpoch",r.token.sessionEpoch).put("captureGeneration",r.token.generation)
                .put("wallTimeMs",System.currentTimeMillis()).put("elapsedRealtimeMs",SystemClock.elapsedRealtime())
                .put("captureHealth",captureHealthJson(r.health.snapshot()))
                .put("ownedImageLeases",r.images.activeCount).put("resourceReleaseAttempted",true)
            r.log.captureStopped(reason,seal)
            main.post {
                r.released=true
                val keepForEv1=MobileEv1Evidence.shared.ownsVisual(r.log)
                if(keepForEv1) {
                    MobileVisualRuntime.status="投影已停止：$reason；EV1将封存已有证据，M1继续独立运行。"
                    r.log.record(JSONObject().put("kind","capture_lifecycle").put("reason",reason)
                        .put("wallTimeMs",System.currentTimeMillis()).put("elapsedRealtimeMs",SystemClock.elapsedRealtime())
                        .put("sessionEpoch",r.token.sessionEpoch).put("captureGeneration",r.token.generation).put("owner",layoutOwner(r.captureOwner)))
                } else {
                    r.log.close(reason,seal) {main.post {
                        if(run===r && MobileVisualRuntime.log===r.log)MobileVisualRuntime.status=
                            if(r.log.health.failures>0 || r.log.health.dropped>0 || r.log.budgetDropped>0)"已封存，但记录不完整：$reason"
                            else "已封存：$reason；再次采集需要重新授权。"
                    }}
                }
                r.stopCallbacks.toList().also {r.stopCallbacks.clear()}.forEach {done->try {done()}catch(e:Exception) {r.log.health.fail(e)}}
                if(stopService && run===r) {@Suppress("DEPRECATION") stopForeground(true);stopSelf()}
            }
        }
    }
    override fun onDestroy() {
        run?.let {stopRun(it,"SERVICE_DESTROYED",stopService=false)}
        TouchLockOverlay.shutdown("CAPTURE_SERVICE_DESTROYED")
        main.removeCallbacksAndMessages(null)
        runCatching {unregisterReceiver(screenReceiver)};super.onDestroy()
    }
}
