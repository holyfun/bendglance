package dev.motonav.bridge
import android.content.Context
import android.util.Log
import java.io.File

object ExperimentalSources {
    fun configureBle(ble:BleClient){ble.auxiliary=MobileBitmapRuntime.transport}
    fun sourceChanged(){TouchLockOverlay.shutdown("SOURCE_CHANGED");MobileBitmapRuntime.disable("SOURCE_CHANGED");MobileBitmapRuntime.transport.mobileSelected=false}
    const val ACTION_MOBILE = "dev.motonav.bridge.START_MOBILE_M1"
    const val ACTION_AIDL = "dev.motonav.bridge.START_AMAP_LINK"
    const val ACTION_AIDL_VISUAL_CARD = "dev.motonav.bridge.START_AMAP_LINK_VISUAL_CARD"
    fun sourceName(action: String?): String? = when (action) {
        ACTION_AIDL, ACTION_AIDL_VISUAL_CARD -> "amap_link"
        ACTION_MOBILE -> "mobile"
        else -> null
    }
    fun isAction(action: String?) = sourceName(action) != null
    fun create(context: Context, action: String?, token: SourceToken,
        activeOwner: () -> SourceToken?, commit: (SourceToken, () -> Unit) -> Boolean,
        onChanged: () -> Unit): NormalizedSource? {
        if (action == ACTION_AIDL_VISUAL_CARD) {
            MobileBitmapRuntime.transport.mobileSelected = true
            check(AidlVisualFusionRuntime.begin(token)) { "AIDL fusion owner unavailable" }
            val evidence = MobileEv1Evidence.shared
            val decisionLog = MobileDecisionLog(File(context.filesDir, "aiot-aidl-visual-m1"),
                sink = { Log.d("MotoNavAidlVisualM1", it) }, ev1 = evidence)
            evidence.attachM1(token, activeOwner, decisionLog)
            val restoreCardMode = AidlVisualCardMode.enableTransient()
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            lateinit var client: dev.motonav.bridge.aiotpoc.DirectAidlClient
            val source = dev.motonav.bridge.aiotpoc.AmapLinkSource(token, activeOwner, commit, onChanged,
                { events, status ->
                    client = dev.motonav.bridge.aiotpoc.DirectAidlClient(context, events, token, activeOwner, status)
                    val stop = { client.close() }
                    client.start()
                    stop
                },
                { android.os.SystemClock.elapsedRealtime() },
                { delay, block ->
                    val job = Runnable(block)
                    val cancel = { handler.removeCallbacks(job) }
                    handler.postDelayed(job, delay)
                    cancel
                }, trafficLog = { Log.i("MotoNavTrafficAidl", it) },
                onVisualAuthority = { boundary, active, nowMs ->
                    // The authority boundary takes effect now, not at the receipt time of an
                    // asynchronously decoded route payload.
                    val authority = AidlVisualFusionRuntime.updateNavigation(token, active, boundary,
                        android.os.SystemClock.elapsedRealtime())
                    if (authority != null && (boundary != null || !active))
                        MobileBitmapRuntime.authorityChanged(token,boundary?.name ?: "AIDL_NAV_INACTIVE", nowMs)
                },
                onNavigationEnded = { TouchLockOverlay.shutdown("NAV_ENDED") },
                requestLaneSnapshot = { queryContext -> client.requestLaneSnapshot(queryContext) })
            return AidlVisualFusionSource(source) {
                val at = android.os.SystemClock.elapsedRealtime()
                try {
                    TouchLockOverlay.shutdown("FUSION_SOURCE_CLOSED")
                    MobileBitmapRuntime.authorityChanged(token,"FUSION_SOURCE_CLOSED", at)
                    AidlVisualFusionRuntime.end(token, at)
                    MobileBitmapRuntime.transport.mobileSelected = false
                    AidlVisualCaptureTeardown.stop(evidence, token)
                    evidence.detachVisual(token)
                    decisionLog.close()
                } finally {
                    restoreCardMode.close()
                }
            }
        }
        if (action == ACTION_AIDL) {
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            lateinit var client: dev.motonav.bridge.aiotpoc.DirectAidlClient
            return dev.motonav.bridge.aiotpoc.AmapLinkSource(token, activeOwner, commit, onChanged,
                { events, status ->
                    client = dev.motonav.bridge.aiotpoc.DirectAidlClient(context, events, token, activeOwner, status)
                    val stop = { client.close() }
                    client.start()
                    stop
                },
                { android.os.SystemClock.elapsedRealtime() },
                { delay, block ->
                    val job = Runnable(block)
                    val cancel = { handler.removeCallbacks(job) }
                    handler.postDelayed(job, delay)
                    cancel
                }, trafficLog = { Log.i("MotoNavTrafficAidl", it) },
                requestLaneSnapshot = { queryContext -> client.requestLaneSnapshot(queryContext) })
        }
        if (action != ACTION_MOBILE) return null
        MobileBitmapRuntime.transport.mobileSelected=true
        val log = MobileDecisionLog(File(context.filesDir, "amap-mobile-m1"), sink={ Log.d("MotoNavMobileM1", it) })
        MobileEv1Evidence.shared.attachM1(token,activeOwner,log)
        log.recordLifecycle(token, CaptureTime(System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime()), "SOURCE_STARTED")
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        return MobileNavigationSource(token, activeOwner, commit, onChanged,
            { callback -> MobileLayoutRuntime.subscribe(context, token, activeOwner, callback) }, log,
            { CaptureTime(System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime()) },
            { delay, block -> val job=Runnable(block); handler.postDelayed(job,delay); { handler.removeCallbacks(job) } },
            MobileVisualRuntime.inputs,MobileVisualRuntime.publishing,MobileTrafficLightRuntime.state)
    }

    internal fun subscribeAidlCard(context: Context, token: SourceToken): () -> Unit {
        val evidence = MobileEv1Evidence.shared
        val log = requireNotNull(evidence.m1?.takeIf { evidence.m1Token == token })
        return MobileLayoutRuntime.subscribe(context, token, evidence.owner) { tree ->
            recordAidlVisualEvidence(tree, token, evidence.owner(), log)
        }
    }
}
