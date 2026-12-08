package dev.motonav.bridge
import android.content.Context
import android.app.KeyguardManager
import android.os.PowerManager
import android.os.SystemClock
import org.json.JSONObject

/** Main-thread consumer of the probe's immutable tree copy. No Accessibility/provider calls. */
class MobileVisualContextReader(private val context:Context,private val bitmapExperience:()->Boolean={false}) {
    private var seenOwner:SourceToken?=null
    private var ownerBoundary=Long.MAX_VALUE
    private var captureStarted=Long.MAX_VALUE
    private var lastEvidence:CapturedAmapTree?=null
    private var fullReads=0L;private var reusedReads=0L;private var mode="NO_EVIDENCE"
    private var cachedKey:String?=null;private var cached:VisualContext?=null
    fun begin(atMs:Long){captureStarted=atMs;cached=null;cachedKey=null;AmapAccessibilityProbeService.active?.requestVisualRefresh()}
    fun diagnostics()=JSONObject().put("fullReads",fullReads).put("reusedFinalReads",reusedReads).put("mode",mode)
        .put("providerReadMs",lastEvidence?.stamp?.let {it.finishedMs-it.startedMs} ?: JSONObject.NULL)
        .put("evidenceAgeMs",lastEvidence?.stamp?.let {SystemClock.elapsedRealtime()-it.startedMs} ?: JSONObject.NULL)
        .put("providerOnMain",false)
    fun read(reuseUnchanged:Boolean=false):VisualContext {
        val now=SystemClock.elapsedRealtime();val e=MobileEv1Evidence.shared
        val owner=e.owner();val m1=e.lastM1?.let {JSONObject(it.toString())}
        if(owner!=seenOwner) {
            seenOwner=owner;ownerBoundary=if(owner!=null && visualOwner(m1?.optJSONObject("capturedOwner"))==owner)
                m1?.optLong("elapsedRealtimeMs",now) ?: now else now
        }
        val service=AmapAccessibilityProbeService.active
        val evidence=service?.latestTree
        val rejected=evidence?.stamp?.rejectReason(owner,MobileVisualRuntime.windowSignals.windowRevision,captureStarted,now)
            ?: if(evidence==null) "CONTEXT_UNAVAILABLE" else null
        val valid=rejected==null
        if(!valid)service?.requestVisualRefresh()
        val tree=evidence?.let {JSONObject(it.json)} ?: AmapProbeCodec.snapshot("no-evidence",System.currentTimeMillis(),now,
            "visual_context","none",null,listOf("no current tree"),false)
        val windows=tree.optJSONObject("windowContext") ?: JSONObject().put("status","UNAVAILABLE")
        val key="${tree.optString("snapshotId")}:${m1?.optString("observationId")}:$owner:${bitmapExperience()}"
        val decoded=if(key==cachedKey && cached!=null) {reusedReads++;cached!!} else {
            fullReads++
            VisualContextDecoder.decode(m1,owner,tree,windows,maxOf(ownerBoundary,captureStarted),
                evidence?.stamp?.startedMs ?: now,bitmapExperience()).also {cachedKey=key;cached=it}
        }
        mode=rejected ?: "IMMUTABLE_EVIDENCE";lastEvidence=evidence
        return visualContextWithEvidenceStatus(decoded.copy(
            screenInteractive=context.getSystemService(PowerManager::class.java).isInteractive,
            locked=context.getSystemService(KeyguardManager::class.java).isKeyguardLocked),rejected)
    }
    fun hint():JSONObject {
        val now=SystemClock.elapsedRealtime();val row=MobileEv1Evidence.shared.lastM2
        return JSONObject().put("candidate",row?.opt("largeGuidancePanelLayoutCandidate") ?: JSONObject.NULL)
            .put("reason",row?.opt("reason") ?: JSONObject.NULL).put("observationId",row?.opt("observationId") ?: JSONObject.NULL)
            .put("ageMs",row?.let {now-it.optLong("capturedElapsedRealtimeMs",it.optLong("elapsedRealtimeMs"))} ?: JSONObject.NULL)
            .put("capturedOwner",row?.opt("capturedOwner") ?: JSONObject.NULL).put("usedAsGate",false)
    }
}

/** An age-only lapse is soft only when the captured structure itself passes its capability Gate. */
internal fun visualContextWithEvidenceStatus(c:VisualContext,rejected:String?):VisualContext {
    if(rejected==null)return c
    if(rejected!="CONTEXT_REFRESH_PENDING")return c.copy(readReason=rejected,navigationReadReason=rejected)
    val visual=MobileVisualEligibility.context(c,c.readElapsedMs,c.owner)
    val traffic=MobileVisualEligibility.trafficContext(c,c.readElapsedMs,c.owner)
    return c.copy(readReason=if(visual.eligible)rejected else visual.reason,
        navigationReadReason=if(traffic.eligible)rejected else traffic.reason)
}
