package dev.motonav.bridge
import android.annotation.SuppressLint
import android.app.*
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.*
import android.util.Log
import android.provider.Settings
import java.io.File
import java.util.UUID

class BridgeService : Service() {
    companion object {
        const val ACTION_REAL = "dev.motonav.bridge.START_REAL"
        const val ACTION_DEMO = "dev.motonav.bridge.START_DEMO"
        const val ACTION_STATUS = "dev.motonav.bridge.STATUS"
        const val ACTION_CAPTURE_START = "dev.motonav.bridge.CAPTURE_START"
        const val ACTION_CAPTURE_STOP = "dev.motonav.bridge.CAPTURE_STOP"
        const val ACTION_MARK = "dev.motonav.bridge.MARK"
        const val ACTION_CAPTURE_EXPORT = "dev.motonav.bridge.CAPTURE_EXPORT"
        const val ACTION_EXPORT_READY = "dev.motonav.bridge.EXPORT_READY"
        var captureActive = false; private set
        internal var currentSource: SourceToken? = null; private set
        // Keep one disk queue for the process: onDestroy stop barriers precede a new service's recovery.
        private val diskWriter by lazy { BackgroundWriter(onError = { Log.e("MotoNavCapture", "Background write failed", it) }) }
    }
    private val handler = Handler(Looper.getMainLooper())
    private var model = AmapNormalizer()
    private var session = UUID.randomUUID().toString()
    private var sequence = 0L
    private val sourceFence = SourceFence()
    private var experimentalSource: NormalizedSource? = null
    private var demo = false
    private var demoStart = 0L
    private var status = "服务启动"
    private lateinit var ble: BleClient
    private lateinit var raw: RawBroadcastLogger
    private lateinit var writer: BackgroundWriter
    private var capture: CaptureStore? = null // Accessed only by writer.
    private var detector = CaptureDetector()
    private var overlay: CaptureOverlay? = null
    private var running = false
    private var destroyed = false
    private var closing = false
    private var captureId: String? = null
    private var captureStatus = "记录未开启"
    private var captureHealth = WriteHealth()
    private val epochs = RecordingEpoch()
    private var flushAt = 0L
    private var wakeLock: PowerManager.WakeLock? = null
    private val exports = mutableListOf<Pair<String?, Int>>()
    private fun captureTime() = CaptureTime(System.currentTimeMillis(), SystemClock.elapsedRealtime())
    private fun post(block: () -> Unit) { handler.post { if (!destroyed) block() } }
    private fun postRecord(epoch: Long, block: () -> Unit) { post { epochs.accept(epoch, block) } }
    private val settleAction = Runnable { ble.requestSnapshot(); updateStatus() }
    private val receiver = AmapReceiver { type, fields, readErrors ->
        val time = captureTime()
        val candidate = if (BuildConfig.DEBUG && experimentalSource == null && !demo && type != null) detector.onBroadcast(type, fields, time) else null
        val record = BuildConfig.DEBUG && captureActive && !demo
        val epoch = epochs.current
        val health = if (record) captureHealth else WriteHealth()
        if (record || AmapMessages.shouldNormalize(type)) writer.submit(health) {
            val line = raw.record(type, fields, time.elapsedRealtimeMs, wallTimeMs = time.wallTimeMs,
                saveRotating = !record, readErrors = readErrors)
            if (record) {
                capture!!.broadcast(line)
                candidate?.let { val event = capture!!.event(it); postRecord(epoch) { showMarker(event) } }
            }
        }
        if (experimentalSource == null && !demo && type != null && AmapMessages.shouldNormalize(type)) {
            model.onBroadcast(type, fields, time.elapsedRealtimeMs)
            ble.requestSnapshot(); updateStatus()
            handler.removeCallbacks(settleAction)
            model.pendingDelayMs(time.elapsedRealtimeMs)?.let { handler.postDelayed(settleAction, it) }
        }
    }
    private val tick = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            if (demo) feedDemo(now)
            if (captureActive && now - flushAt >= 5000) {
                flushAt = now; writer.control(captureHealth) { capture?.flush() }
            }
            ble.requestSnapshot(); updateStatus(); handler.postDelayed(this, 1000)
        }
    }
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onCreate() {
        super.onCreate(); raw = RawBroadcastLogger(this)
        writer = diskWriter
        if (BuildConfig.DEBUG) writer.control {
            capture = CaptureStore(File(filesDir, "debug-captures")); capture!!.recoverInterrupted(captureTime())
        }
        val channel = NotificationChannel("bridge", "导航辅屏连接", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val pending = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, "bridge").setContentTitle("摩托导航辅屏")
            .setContentText("监听导航广播并连接辅屏").setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(pending).setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else startForeground(1, notification)
        ble = BleClient(this, { message -> status = message; Log.i("MotoNavBLE", message); updateStatus() }) {
            if (sequence >= 0xffff_ffffL) { session = UUID.randomUUID().toString(); sequence = 0 }
            snapshot(++sequence, "ble").also { Log.d("MotoNavSnapshot", it.trimEnd()) }.toByteArray(Charsets.UTF_8)
        }
        ExperimentalSources.configureBle(ble)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, IntentFilter(AmapReceiver.ACTION), RECEIVER_EXPORTED)
        else @Suppress("DEPRECATION") registerReceiver(receiver, IntentFilter(AmapReceiver.ACTION))
    }
    private fun snapshot(seq: Long, origin: String): String {
        val time = captureTime()
        val source = experimentalSource
        val frame = source?.frame(session, seq, time.elapsedRealtimeMs)
        val state = frame?.state ?: model.snapshot(session, seq, time.elapsedRealtimeMs)
        val encoded = SnapshotCodec.encode(state)
        val policy = if (BuildConfig.DEBUG) DisplayPolicyLog.encode(frame?.decision ?: model.displayDecision, state, time, origin) else null
        if (frame != null) source.publication(frame, time, origin)
        if (BuildConfig.DEBUG && origin == "ble") Log.d("MotoNavDisplayPolicy", policy.toString())
        if (BuildConfig.DEBUG && captureActive && !demo) writer.submit(captureHealth) { capture!!.snapshot(encoded, time, origin, policy) }
        return encoded
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CAPTURE_START -> if (BuildConfig.DEBUG) beginCapture()
            ACTION_CAPTURE_STOP -> if (BuildConfig.DEBUG) stopCapture()
            ACTION_MARK -> if (BuildConfig.DEBUG && captureActive) {
                val candidate = detector.mark(captureTime()); val epoch = epochs.current
                writer.submit(captureHealth) { val event = capture!!.event(candidate); postRecord(epoch) { showMarker(event) } }
            }
            ACTION_CAPTURE_EXPORT -> if (BuildConfig.DEBUG) {
                exports.add(intent.getStringExtra("requestId") to startId)
                if (captureActive || captureId != null) stopCapture()
                else if (!closing) finishExports()
            }
            else -> {
                if (captureActive || closing || captureId != null) captureStatus = "请先停止记录，再切换运行模式"
                else { detector = CaptureDetector(); startMode(intent?.action == ACTION_DEMO, intent?.action) }
            }
        }
        updateStatus(); return START_NOT_STICKY
    }
    @SuppressLint("WakelockTimeout")
    private fun beginCapture() {
        if (!running) startMode(false)
        if (experimentalSource != null) { captureStatus = "Mobile M1 不与 Auto Blackbox 同时记录"; return }
        if (demo) { captureStatus = "请先启动真实广播模式，再记录"; return }
        if (closing) { captureStatus = "正在封存上一条记录，请稍候"; return }
        if (captureActive) return
        if (captureId != null) { captureStatus = "上一条记录未封存，请先停止记录"; return }
        if (!Settings.canDrawOverlays(this)) { captureStatus = "需要允许显示同步浮层"; return }
        val time = captureTime()
        captureHealth = WriteHealth(); val health = captureHealth; val epoch = epochs.next()
        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
            "motonav:blackbox").apply { acquire() }
        captureActive = true; detector.beginCapture(); captureStatus = "正在开始记录"
        writer.control(health) {
            try {
                val id = capture!!.startBlackbox(time)
                val event = capture!!.sync("SYNC_START", time)
                postRecord(epoch) { captureId = id; captureStatus = "正在记录 $id"; makeOverlay(); showMarker(event); updateStatus() }
            } catch (e: Exception) {
                runCatching { capture?.stop(time, health.dropped, health.failures + 1, e.toString()) }
                val unfinished = capture?.activeId
                postRecord(epoch) { captureId = unfinished; failLifecycle(e, epoch) }
                throw e
            }
        }
    }
    private fun makeOverlay(onEnd: (() -> Unit)? = null) {
        val epoch = epochs.current; val health = captureHealth
        overlay = CaptureOverlay(this) { id, result, time, detail ->
            val write = { capture!!.overlay(id, result, time, detail) }
            if (id.startsWith("SYNC_")) writer.control(health, write) else writer.submit(health, write)
            Log.i("MotoNavCapture", "overlay $id $result wall=${time.wallTimeMs} mono=${time.elapsedRealtimeMs} ${detail.orEmpty()}")
            if (id.startsWith("SYNC_END_") && (result == "shown" || result == "failed"))
                handler.postDelayed({ if (!destroyed) epochs.accept(epoch) { onEnd?.invoke() } }, if (result == "shown") 1600 else 0)
        }
    }
    private fun showMarker(event: CaptureEvent) {
        Log.i("MotoNavCapture", CaptureStore.encode(event)); overlay?.enqueue(event)
    }
    private fun stopCapture() {
        if ((!captureActive && captureId == null) || closing) return
        val time = captureTime(); val epoch = epochs.current; val health = captureHealth
        captureActive = false; closing = true; captureStatus = "正在封存记录"
        writer.control(health) {
            try {
                val event = capture!!.sync("SYNC_END", time)
                postRecord(epoch) {
                    overlay?.close(); overlay = null
                    makeOverlay { freezeCapture(time, epoch) }; showMarker(event)
                }
            } catch (e: Exception) { postRecord(epoch) { failLifecycle(e, epoch) }; throw e }
        }
    }
    private fun freezeCapture(time: CaptureTime, epoch: Long) {
        if (epoch != epochs.current) return
        val health = captureHealth
        overlay?.close(); overlay = null
        writer.control(health) {
            try {
                capture!!.stop(time, health.dropped, health.failures, health.lastError)
                postRecord(epoch) {
                    closing = false; captureId = null; releaseWakeLock()
                    captureStatus = "记录已停止，可导出；丢失${captureHealth.dropped} / 异常${captureHealth.failures}"
                    finishExports(); updateStatus()
                }
            } catch (e: Exception) { postRecord(epoch) { failLifecycle(e, epoch) }; throw e }
        }
    }
    private fun failLifecycle(e: Exception, epoch: Long) {
        if (epoch != epochs.current) return
        captureActive = false; closing = false
        overlay?.close(); overlay = null; releaseWakeLock()
        captureStatus = "记录操作失败：${e.message}；检查存储后重试停止/导出"
        exports.forEach { (request, _) -> sendBroadcast(Intent(ACTION_EXPORT_READY).setPackage(packageName)
            .putExtra("requestId", request).putExtra("error", captureStatus)) }
        exports.clear(); updateStatus()
    }
    private fun finishExports() {
        val pending = exports.toList(); exports.clear()
        if (pending.isEmpty()) return
        writer.control {
            val result = runCatching { capture?.latestClosedId() }
            post {
                pending.forEach { (request, _) ->
                    sendBroadcast(Intent(ACTION_EXPORT_READY).setPackage(packageName).putExtra("requestId", request)
                        .putExtra("captureId", result.getOrNull()).putExtra("error", result.exceptionOrNull()?.message))
                }
                if (!running) stopSelf(pending.last().second)
            }
        }
    }
    private fun releaseWakeLock() { wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null }
    private fun startMode(useDemo: Boolean, action: String? = null) {
        ExperimentalSources.sourceChanged()
        sourceFence.invalidate()
        experimentalSource?.close("SOURCE_SWITCH"); experimentalSource = null
        epochs.next()
        demo = useDemo; model = AmapNormalizer(); session = UUID.randomUUID().toString(); sequence = 0
        demoStart = SystemClock.elapsedRealtime()
        val token = sourceFence.select(ExperimentalSources.sourceName(action) ?: if (demo) "demo" else "auto")
        currentSource = token
        experimentalSource = ExperimentalSources.create(this, action, token, { sourceFence.owner },
            { captured, block -> sourceFence.submit(captured, block) },
            { if (!destroyed) sourceFence.submit(token) { ble.requestSnapshot(); updateStatus() } })
        handler.removeCallbacks(tick); handler.removeCallbacks(settleAction); ble.start(); handler.post(tick); running = true
    }
    private fun feedDemo(now: Long) {
        val phase = ((now - demoStart) / 1000 % 20).toInt()
        val nav = mapOf<String, Any?>("KEY_TYPE" to 10001, "TYPE" to 0, "ICON" to 3,
            "SEG_REMAIN_DIS_AUTO" to if (phase in 7..11) "80米" else "350米", "NEXT_ROAD_NAME" to "学府大道", "CUR_SPEED" to 62,
            "LIMITED_SPEED" to 80, "ROUTE_REMAIN_DIS" to 83000, "ROUTE_REMAIN_TIME" to 4320)
        if (phase < 3) model.onBroadcast(10019, mapOf("EXTRA_STATE" to 9), now)
        else { writer.submit { raw.record(10001, nav, now, "demo") }; model.onBroadcast(10001, nav, now) }
        if (phase in 7..11) {
            val lamp = mapOf<String, Any?>("KEY_TYPE" to 60073, "trafficLightStatus" to 1,
                "dir" to 2, "redLightCountDownSeconds" to (32 - (phase - 7)))
            writer.submit { raw.record(60073, lamp, now, "demo") }; model.onBroadcast(60073, lamp, now)
        }
    }
    private fun updateStatus() {
        if (destroyed) return
        val preview = snapshot(sequence, "preview").trimEnd()
        val health = if (captureActive || closing) "\n丢失${captureHealth.dropped} / 异常${captureHealth.failures}" else ""
        sendBroadcast(Intent(ACTION_STATUS).setPackage(packageName).putExtra("status", status)
            .putExtra("mode", if (sourceFence.owner?.source == "amap_link") "高德 AIDL 基础导航"
                else if (experimentalSource != null) "Mobile M1（前台实验）" else if (demo) "假数据 DEMO" else "真实高德广播").putExtra("snapshot", preview)
            .putExtra("sourceStatus", experimentalSource?.status().orEmpty())
            .putExtra("captureActive", captureActive).putExtra("captureStatus", captureStatus + health)
            .putExtra("captureLatest", "ICON=${detector.latest.icon ?: "--"} NEW_ICON=${detector.latest.newIcon ?: "--"}\n${detector.latest.road.orEmpty()} ${detector.latest.distanceM?.let { "${it}m" } ?: "--"}"))
    }
    override fun onDestroy() {
        destroyed = true
        currentSource = null
        sourceFence.invalidate(); experimentalSource?.close("SERVICE_DESTROYED"); experimentalSource = null
        val wasActive = captureActive; captureActive = false
        overlay?.close(); overlay = null
        val time = captureTime()
        if (BuildConfig.DEBUG) writer.control(captureHealth) {
            if (capture?.activeId != null) {
                val event = capture!!.sync("SYNC_END", time)
                if (wasActive) Log.i("MotoNavCapture", CaptureStore.encode(event))
                capture!!.overlay(event.eventId, "cancelled", time, "Bridge stopped; overlay unavailable")
                capture!!.stop(time, captureHealth.dropped, captureHealth.failures, captureHealth.lastError)
            }
        }
        releaseWakeLock() // Shared queue remains alive until process exit; new service recovery waits behind this barrier.
        handler.removeCallbacks(tick); handler.removeCallbacks(settleAction)
        ble.stop(); unregisterReceiver(receiver); stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
    override fun onBind(intent: Intent?) = null
}
