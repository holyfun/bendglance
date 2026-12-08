package dev.motonav.bridge

import android.os.SystemClock
import org.json.JSONObject
import org.json.JSONArray

/** Visual adapter → immutable candidate state → existing Mobile normalized source. Never writes BLE. */
object MobileTrafficLightRuntime {
    val state=MobileTrafficLightState()
    private data class Regions(val owner:SourceToken,val capture:VisualCaptureToken,val critical:List<CriticalRegion>)
    private var observedRegions:Regions?=null
    /** Current window check against last observed candidate geometry, never extends its existing lease. */
    fun contextEligibility(c:VisualContext,now:Long):VisualEligibilityDecision {
        val base=MobileVisualEligibility.trafficContext(c,now,c.owner)
        if(!base.eligible || c.mapDetached)return if(c.mapDetached)VisualEligibilityDecision(false,"MAP_DETACHED") else base
        val regions=observedRegions?.takeIf {it.owner==c.owner && it.capture==MobileVisualRuntime.fence.current} ?: return base
        val gate=windowGate(c,regions.critical) ?: return VisualEligibilityDecision(false,"TL_WINDOW_CONTEXT_UNAVAILABLE")
        return VisualEligibilityDecision(gate.eligible,if(gate.eligible)"ELIGIBLE" else gate.reason)
    }
    private fun windowGate(c:VisualContext,critical:List<CriticalRegion>):WindowEligibilityResult? {
        val viewport=c.display?.let {LayoutRect(it.left.toDouble(),it.top.toDouble(),it.right.toDouble(),it.bottom.toDouble())}
        return if(viewport!=null && c.windowsRaw!=null && c.windowId!=null && critical.isNotEmpty())
            WindowEligibility.evaluate(c.windowsRaw,c.windowId,viewport,critical,requireFocus=!c.independentCapabilities) else null
    }
    fun accept(token:VisualCaptureToken,p:VisualObservation,c:VisualContext,visual:TrafficVisual?) {
        val owner=c.owner ?: return
        val now=SystemClock.elapsedRealtime();val producer=p.frame.producerElapsedMs
        val candidate=visual ?: TrafficVisual("NONE",null,"NO_TRAFFIC_FRAME")
        if(token!=MobileVisualRuntime.fence.current || owner!=MobileEv1Evidence.shared.owner())return
        var selected:TrackedTrafficLight?=null
        var reason=candidate.reason
        val cachedEligible=MobileTrafficLightEligibility.allows(MobileVisualRuntime.inputs.snapshot(),owner,now,producer,currentFrame=true)
        val frameGate=MobileVisualEligibility.trafficFrame(c,p.frame,now,owner,token)
        if(!frameGate.eligible || producer==null || c.mapDetached || !MobileBitmapRuntime.productMode || !cachedEligible) {
            reason=if(c.mapDetached)"MAP_DETACHED" else if(!cachedEligible)"TL_CACHED_ELIGIBILITY_REVOKED" else p.reason
            state.invalidate(if(c.mapDetached)"MAP_DETACHED" else if(!frameGate.eligible)frameGate.reason else
                MobileVisualRuntime.inputs.snapshot().eligibility?.reason?.takeUnless {it=="ELIGIBLE"} ?: "TRAFFIC_ELIGIBILITY_STALE",owner,token)
        } else {
            selected=state.select(owner,token,producer,now,candidate,MobileEv1Evidence.shared.owner(),MobileVisualRuntime.fence.current)
            val publish=selected?.visual
            if(publish?.phase in setOf("RED","GREEN")) {
                fun region(name:String,r:VisualRect)=CriticalRegion(name,LayoutRect(r.left.toDouble(),r.top.toDouble(),r.right.toDouble(),r.bottom.toDouble()),"CURRENT_FRAME_TRACKED_CANDIDATE")
                val critical=listOfNotNull(publish!!.marker?.let {region("VEHICLE_MARKER",it)},(publish.phaseRegion ?: publish.primary)?.let {region("PRIMARY_TL_PHASE",it)},publish.digitRegion?.let {region("TL_DIGITS",it)})
                val gate=if(critical.size==(if(publish.seconds!=null)3 else 2))windowGate(c,critical) else null
                observedRegions=Regions(owner,token,critical)
                if(gate?.eligible!=true) {reason=gate?.reason ?: "TL_WINDOW_CONTEXT_UNAVAILABLE";state.invalidate(reason,owner,token)}
                else {
                    // Current candidate geometry replaces old publication geometry only after its own final Gate.
                    MobileVisualRuntime.inputs.snapshot().eligibility?.takeIf {it.capture==token && it.owner==owner}?.let {
                        MobileVisualRuntime.inputs.eligibility(it.copy(trafficEligible=true,trafficReason="ELIGIBLE"))
                    }
                    state.observe(owner,token,producer,now,publish,MobileEv1Evidence.shared.owner(),MobileVisualRuntime.fence.current,selected)
                    reason=state.lastReason
                }
            } else if(selected!=null) {
                state.observe(owner,token,producer,now,selected.visual,MobileEv1Evidence.shared.owner(),MobileVisualRuntime.fence.current,selected)
                reason=state.lastReason
            } else {reason="TRAFFIC_FRAME_NOT_NEW_OR_STALE";state.invalidate(reason,owner,token)}
        }
        fun rect(r:VisualRect?)=r?.let {JSONArray(listOf(it.left,it.top,it.right,it.bottom))} ?: JSONObject.NULL
        MobileVisualRuntime.log?.record(JSONObject().put("kind","traffic_light_candidate").put("wallTimeMs",System.currentTimeMillis())
            .put("elapsedRealtimeMs",now).put("producerElapsedMs",producer ?: JSONObject.NULL).put("capturedOwner",layoutOwner(owner))
            .put("sessionEpoch",token.sessionEpoch).put("captureGeneration",token.generation)
            .put("sourceReason",candidate.reason).put("selectedReason",selected?.visual?.reason ?: JSONObject.NULL)
            .put("sourcePhase",candidate.phase).put("publishedPhase",state.light(owner,now)?.color ?: "NONE")
            .put("seconds",candidate.seconds ?: JSONObject.NULL).put("reason",reason).put("marker",rect(candidate.marker))
            .put("trackId",selected?.trackId ?: JSONObject.NULL).put("trackingReason",selected?.reason ?: JSONObject.NULL)
            .put("selectedPhase",selected?.visual?.phase ?: "NONE").put("selectedSeconds",selected?.visual?.seconds ?: JSONObject.NULL)
            .put("selectedPrimary",rect(selected?.visual?.primary)).put("publishedSeconds",state.light(owner,now)?.seconds ?: JSONObject.NULL)
            .put("trackRelativeBounds",rect(state.track?.relativeBounds)).put("trackLastSeenElapsed",state.track?.lastSeenElapsed ?: JSONObject.NULL)
            .put("candidateList",JSONArray(candidate.candidates.map {x->JSONObject().put("phase",x.phase).put("seconds",x.seconds ?: JSONObject.NULL)
                .put("reason",x.reason).put("bounds",rect(x.bounds)).put("digits",rect(x.digitRegion))}))
            .put("phaseRegion",rect(selected?.visual?.phaseRegion)).put("primary",rect(candidate.primary)).put("digits",rect(candidate.digitRegion)).put("secondaryCount",candidate.secondaryCount)
            .put("association","PRIMARY_VISUAL_CANDIDATE_ONLY").put("mapDetached",c.mapDetached))
    }
    fun clear(token:VisualCaptureToken){if(observedRegions?.capture==token)observedRegions=null;state.clear(capture=token);RideCaptureRuntime.boundary(token,"CLEAR")}
    fun invalidate(token:VisualCaptureToken,reason:String){state.invalidate(reason,capture=token);RideCaptureRuntime.boundary(token,reason)}
}
