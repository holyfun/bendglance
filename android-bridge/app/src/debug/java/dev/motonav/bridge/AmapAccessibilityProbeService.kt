package dev.motonav.bridge

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.HandlerThread
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.PowerManager
import android.app.KeyguardManager
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

/** Raw probe and a separately subscribed M1 collector. Never starts Bridge or BLE. */
class AmapAccessibilityProbeService : AccessibilityService() {
    companion object {
        const val TAG = "MotoNavA11y"
        @Volatile var active: AmapAccessibilityProbeService? = null; private set
        @Volatile var latestStatus = "探针未连接"; private set
        private val TYPES = setOf(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED)
        private class MobileDelivery(val callback: (JSONObject) -> Unit)
        private var mobileDelivery: MobileDelivery? = null // Main thread only, like service/publisher.
        fun subscribeMobile(callback: (JSONObject) -> Unit): () -> Unit {
            val delivery = MobileDelivery(callback)
            mobileDelivery = delivery
            active?.startMobileTick()
            return { if (mobileDelivery === delivery) {
                mobileDelivery = null; active?.main?.removeCallbacks(active!!.mobileTick)
            } }
        }
    }
    private val main = Handler(Looper.getMainLooper())
    private val readerThread=HandlerThread("amap-evidence-reader").apply {start()}
    private val reader=Handler(readerThread.looper)
    private val reads=LatestEvidenceReadQueue({reader.post(it)},{main.post(it)})
    var latestTree:CapturedAmapTree?=null;private set
    @Volatile private var readerDropped=0L
    @Volatile private var readerFailures=0L
    fun requestVisualRefresh(){if(active===this && mobileDelivery!=null)capture("visual_refresh",null,false,mobileDelivery)}
    private val writer = BackgroundWriter(128, "amap-a11y-writer") { Log.e(TAG, "write failed", it) }
    private val health = WriteHealth()
    private val runId = UUID.randomUUID().toString().take(8)
    private var sequence = 0L
    private var observing = false
    private lateinit var directory: File
    private var eventFile: File? = null
    private var lastWallMs = 0L
    private var lastElapsedMs = 0L
    private var mobileEventPending = false
    private var connectedMobileTarget: MobileDelivery? = null
    private val mobileTick = object : Runnable {
        override fun run() {
            val target = mobileDelivery ?: return
            if (active !== this@AmapAccessibilityProbeService) return
            val trigger = if (connectedMobileTarget !== target) "m1_service_connected" else "m1_periodic"
            connectedMobileTarget = target
            capture(trigger, null, false, target)
            main.postDelayed(this, if(MobileVisualRuntime.windowSignals.hasListeners)250 else 1000)
        }
    }
    private fun startMobileTick() { main.removeCallbacks(mobileTick); main.post(mobileTick) }

    override fun onServiceConnected() {
        super.onServiceConnected()
        directory = File(filesDir, "amap-a11y")
        NavigationRunContext.restore(this)
        active = this
        MobileVisualRuntime.windowSignals.policyChanged={if(active===this)refreshVisualWindowPolicy()}
        MobileVisualRuntime.windowSignals.refreshPolicy()
        MobileVisualRuntime.windowSignals.signal("A11Y_CONNECTED")
        if (mobileDelivery != null) startMobileTick()
        latestStatus = "已连接 · 点击开始观察或 Dump（正式 Bridge 独立运行）"
        Log.i(TAG, "connected package=${AmapProbeCodec.PACKAGE}")
    }
    fun setObserving(value: Boolean) {
        if (value == observing) return
        observing = value
        if (value) eventFile = File(directory, "events_${stamp()}_$runId.jsonl")
        latestStatus = if (value) "观察中 · ${eventFile?.name}" else "已停止观察 · 丢失=${health.dropped} 写入错误=${health.failures}"
        // First drain admitted reads, then the FIFO disk barrier. Later sessions cannot delay it.
        val sealedFile=eventFile
        if (!value) reads.checkpoint { writer.control(health) {
            directory.mkdirs()
            val report=JSONObject()
                .put("dropped", health.dropped).put("writeFailures", health.failures)
                .put("readerDropped",readerDropped).put("readerFailures",readerFailures)
                .put("eventFile",sealedFile?.name ?: JSONObject.NULL)
                .put("countersScope","service_cumulative")
                .put("lastError", health.lastError ?: JSONObject.NULL).toString(2)
            File(directory, "health_${sealedFile?.nameWithoutExtension ?: runId}.json").writeText(report)
            File(directory, "health_$runId.json").writeText(report)
        } }
    }
    /** Button arms a fresh read after the Activity moves behind the current Amap task. */
    fun requestDump() {
        latestStatus = "1.5 秒后读取当前高德窗口；不会使用旧树"
        main.postDelayed({ if (active === this) capture("manual", null, true) }, 1500)
    }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // This visual-only side channel precedes the unchanged M1/raw package/type filter.
        event?.let {MobileVisualRuntime.windowSignals.frameworkEvent(it.eventType)}
        if (event == null || event.packageName?.toString() != AmapProbeCodec.PACKAGE || event.eventType !in TYPES) return
        val target = mobileDelivery // Capture this delivery now; never retag a delayed read.
        if (target != null && !mobileEventPending) {
            mobileEventPending = true
            main.postDelayed({
                mobileEventPending = false
                if (active === this) capture("m1_event", null, false, target)
            }, 200)
        }
        if (!observing) return
        // Copy framework event fields immediately; Android recycles the event after this callback.
        val rawEvent = JSONObject().put("type", event.eventType)
            .put("typeName", AccessibilityEvent.eventTypeToString(event.eventType))
            .put("eventTimeUptimeMs", event.eventTime).put("packageName", event.packageName?.toString())
            .put("className", event.className?.toString() ?: JSONObject.NULL)
            .put("text", JSONArray(event.text.map { it?.toString() ?: JSONObject.NULL }))
            .put("contentDescription", event.contentDescription?.toString() ?: JSONObject.NULL)
            .put("contentChangeTypes", event.contentChangeTypes).put("windowId", event.windowId)
        capture("event", rawEvent, false)
    }

    private fun refreshVisualWindowPolicy() {
        val watching=MobileVisualRuntime.windowSignals.hasListeners
        val info=serviceInfo ?: if(watching)error("Window event policy unavailable") else return
        info.packageNames=if(watching)null else arrayOf(AmapProbeCodec.PACKAGE)
        info.eventTypes=TYPES.fold(0) {mask,type->mask or type} or
            if(watching)AccessibilityEvent.TYPE_WINDOWS_CHANGED else 0
        serviceInfo=info
    }

    @Suppress("DEPRECATION") // recycle keeps compatibility with minSdk 26.
    private fun capture(trigger: String, rawEvent: JSONObject?, manual: Boolean, mobile: MobileDelivery? = null) {
        val requested=SystemClock.elapsedRealtime()
        val owner=MobileEv1Evidence.shared.owner()
        val id="$runId-${++sequence}"
        val file=if(manual)File(directory,"amap-a11y_${stamp()}_$id.json") else eventFile
        reads.submit({
            val revision=MobileVisualRuntime.windowSignals.windowRevision
            val snapshot=readTree(id,trigger,rawEvent)
            val finished=SystemClock.elapsedRealtime()
            snapshot.put("readerQueueMs",snapshot.optLong("elapsedRealtimeMs")-requested)
                .put("providerReadMs",finished-snapshot.optLong("elapsedRealtimeMs"))
                .put("readerDropped",readerDropped).put("readerFailures",readerFailures)
            val windowContext=snapshot.optJSONObject("windowContext")
            val windows=windowContext?.optJSONArray("windows")
            val amapFocused=windowContext?.optString("status")=="COMPLETE" && windows!=null &&
                (0 until windows.length()).mapNotNull(windows::optJSONObject).filter {it.optBoolean("focused")}
                    .singleOrNull()?.let {it.optString("packageName")==AmapProbeCodec.PACKAGE &&
                        it.optInt("type")==1 && !it.optBoolean("pip",true)}==true
            CapturedAmapTree(VisualEvidenceStamp(owner,revision,snapshot.optLong("elapsedRealtimeMs"),finished),
                snapshot.toString(),amapFocused)
        },{ result ->
            if(active===this) result.onSuccess {captured->
                val snapshot=JSONObject(captured.json)
                if(captured.stamp.owner==MobileEv1Evidence.shared.owner() &&
                    captured.stamp.windowRevision==MobileVisualRuntime.windowSignals.windowRevision) {
                    latestTree=captured
                    deliver(snapshot,mobile,manual,file)
                } else {readerDropped++;Log.i(TAG,"READ_DISCARDED window/owner changed id=$id")}
            }.onFailure {readerFailures++;Log.e(TAG,"provider read failed",it);latestTree=null}
        },{readerDropped++;if(manual)latestStatus="Dump 未完成：读取被取消，请重新 Dump"},priority=manual)
    }

    @Suppress("DEPRECATION")
    private fun readTree(id:String,trigger:String,rawEvent:JSONObject?):JSONObject {
        val wall=System.currentTimeMillis();val elapsed=SystemClock.elapsedRealtime()
        val errors = mutableListOf<String>()
        var source = "none"
        var activePackage: String? = null
        var windowContext:JSONObject?=null
        var root: AccessibilityNodeInfo? = null
        try {
            val read=CurrentAmapWindowReader.read(this)
            root=read.root;source=read.source;activePackage=read.activePackage;windowContext=read.context
        } catch (e: RuntimeException) { errors.add("root: ${e.javaClass.simpleName}: ${e.message}") }
        var visited = 0
        var truncated = false
        fun read(node: AccessibilityNodeInfo, depth: Int, path: String): Any {
            if (depth > 80 || visited >= 10000) {
                truncated = true; errors.add("truncated at $path"); return JSONObject.NULL
            }
            visited++
            return try {
                val bounds = Rect(); node.getBoundsInScreen(bounds)
                val count = node.childCount
                val children = (0 until count).map { index ->
                    var child: AccessibilityNodeInfo? = null
                    try {
                        child = node.getChild(index)
                        if (child == null) { errors.add("$path/$index unavailable"); JSONObject.NULL }
                        else read(child, depth + 1, "$path/$index")
                    } catch (e: RuntimeException) {
                        errors.add("$path/$index: ${e.javaClass.simpleName}: ${e.message}"); JSONObject.NULL
                    } finally { child?.recycle() }
                }
                AmapProbeCodec.node(node.className?.toString(), node.text?.toString(), node.contentDescription?.toString(),
                    node.viewIdResourceName, node.packageName?.toString(), listOf(bounds.left, bounds.top, bounds.right, bounds.bottom),
                    node.isClickable, node.isVisibleToUser, count, children).put("path", path).put("windowId", node.windowId)
            } catch (e: RuntimeException) {
                errors.add("$path: ${e.javaClass.simpleName}: ${e.message}"); JSONObject.NULL
            }
        }
        val rawRoot = try { root?.let { read(it, 0, "0") as? JSONObject } } finally { root?.recycle() }
        val snapshot = AmapProbeCodec.snapshot(id, wall, elapsed, trigger, source, rawRoot, errors, truncated)
            .put("event", rawEvent ?: JSONObject.NULL).put("nodeCount", visited)
            .put("windowContext",windowContext ?: JSONObject.NULL)
            .put("writerDroppedBeforeAdmission", health.dropped).put("writerFailuresBeforeAdmission", health.failures)
        return snapshot.put("screenInteractive",getSystemService(PowerManager::class.java).isInteractive)
            .put("locked",getSystemService(KeyguardManager::class.java).isKeyguardLocked)
            .put("activePackage",activePackage ?: JSONObject.NULL)
    }
    private fun deliver(snapshot:JSONObject,mobile:MobileDelivery?,manual:Boolean,file:File?) {
        val id=snapshot.optString("observationId");val wall=snapshot.optLong("wallClockMs")
        val elapsed=snapshot.optLong("elapsedRealtimeMs");val visited=snapshot.optInt("nodeCount")
        val source=snapshot.optString("rootSource");val trigger=snapshot.optString("trigger")
        lastWallMs=wall;lastElapsedMs=elapsed
        if(mobile!=null){if(mobile===mobileDelivery)mobile.callback(snapshot);return}
        val json = snapshot.toString()
        val accepted = writer.submit(health) {
            directory.mkdirs()
            checkNotNull(file) { "No event file" }
            if (manual) file.writeText(snapshot.toString(2)) else file.appendText("$json\n")
            // Logcat chunks are numbered; the file is the authoritative unabridged record.
            val chunks = json.chunked(2800)
            chunks.forEachIndexed { index, part -> Log.d(TAG, "TREE $id ${index + 1}/${chunks.size} $part") }
            latestStatus = "${file.name}\n${snapshot.getString("status")} · 节点=$visited · 来源=$source\n" +
                "wall=$wall elapsed=$elapsed\n丢失=${health.dropped} 写入错误=${health.failures}"
        }
        Log.i(TAG, "$trigger id=$id wall=$wall elapsed=$elapsed source=$source nodes=$visited accepted=$accepted")
        if (!accepted) latestStatus = "写入队列满 · 丢失=${health.dropped}（记录未保存）"
    }
    private fun stamp() = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS").withZone(ZoneId.systemDefault()).format(Instant.now())
    override fun onInterrupt() { Log.i(TAG, "interrupted");MobileVisualRuntime.windowSignals.signal("A11Y_INTERRUPTED") }
    override fun onDestroy() {
        reads.close();latestTree=null;readerThread.quitSafely()
        // Keep posted reader completions: they resolve drops before the final writer barrier.
        main.removeCallbacks(mobileTick)
        mobileDelivery?.callback?.invoke(AmapProbeCodec.snapshot("$runId-disconnected", System.currentTimeMillis(),
            SystemClock.elapsedRealtime(), "m1_service_disconnected", "none", null, listOf("service disconnected"), false)
            .put("screenInteractive", false).put("locked", true))
        if (active === this) {
            if(TouchLockOverlay.isEngaged())TouchLockOverlay.shutdown("ACCESSIBILITY_SERVICE_DESTROYED")
            active = null;latestStatus = "探针已断开"
            MobileVisualRuntime.windowSignals.policyChanged=null
            MobileVisualRuntime.windowSignals.signal("A11Y_DISCONNECTED")
        }
        reads.checkpoint { writer.control(health) {
            directory.mkdirs()
            File(directory, "health_$runId.json").writeText(JSONObject()
                .put("wallClockMs", lastWallMs).put("elapsedRealtimeMs", lastElapsedMs)
                .put("dropped", health.dropped).put("writeFailures", health.failures)
                .put("readerDropped",readerDropped).put("readerFailures",readerFailures)
                .put("lastError", health.lastError ?: JSONObject.NULL).toString(2))
        }
        writer.close() }
        super.onDestroy()
    }
}
