package dev.motonav.bridge

import org.json.JSONObject

/** Side observer only. The owner supplier is read-only; this class cannot commit normalized state. */
class MobileLayoutObserver(private val token:SourceToken,private val activeOwner:()->SourceToken?,
    private val clock:()->CaptureTime,private val config:()->MobileLayoutConfig,private val emit:(JSONObject)->Unit,
    private val schedule:(Long,()->Unit)->(()->Unit)) {
    private var closed=false
    private var lastId:String?=null
    private var lastElapsed:Long?=null
    private var lastTree:JSONObject?=null
    private var cancel:(()->Unit)?=null
    private var sequence=0L
    fun observe(tree:JSONObject) {
        if (closed)return
        val now=clock();val cfg=config()
        var result=MobileLayoutDetector.evaluate(tree,token,activeOwner(),now.elapsedRealtimeMs,cfg)
        val id=tree.optString("snapshotId");val elapsed=tree.optLong("elapsedRealtimeMs")
        if (token==activeOwner() && (id==lastId || lastElapsed?.let { elapsed<=it }==true))
            result=result.copy(candidate=null,reason="OBSERVATION_NOT_NEW")
        cancel?.invoke();cancel=null
        // Unavailable is new evidence too. Keep its watermark separate from timer eligibility,
        // so an older readable tree cannot revive a layout after a newer root/dialog loss.
        if (token==activeOwner() && tree.has("elapsedRealtimeMs") && elapsed>=0 && elapsed<=now.elapsedRealtimeMs &&
            id.isNotBlank() && (lastElapsed==null || elapsed>lastElapsed!!)) {
            lastId=id;lastElapsed=elapsed;lastTree=tree
        }
        if (result.candidate!=null) {
            cancel=schedule((cfg.maxAgeMs-(now.elapsedRealtimeMs-elapsed)).coerceAtLeast(0)) {
                if (!closed && lastId==id && lastElapsed==elapsed) {
                    val time=clock()
                    val expired=MobileLayoutDetector.evaluate(tree,token,activeOwner(),time.elapsedRealtimeMs,cfg)
                    if (expired.reason=="OBSERVATION_STALE" || expired.reason=="SOURCE_GENERATION_MISMATCH")
                        publish(tree,expired,time,"stale_deadline")
                }
            }
        }
        publish(tree,result,now,tree.optString("trigger","observation"))
    }
    private fun publish(tree:JSONObject,result:MobileLayoutDecision,time:CaptureTime,trigger:String) {
        val owner=activeOwner()
        val r=if(owner!=token)result.copy(candidate=null,reason="SOURCE_GENERATION_MISMATCH") else result
        emit(JSONObject().put("schema","mobile-m2a-layout-v1").put("kind","decision")
            .put("debugSession","m2a-${token.instanceId}-${token.generation}").put("debugSeq",++sequence)
            .put("observationId",tree.optString("snapshotId")).put("trigger",trigger)
            .put("wallTimeMs",time.wallTimeMs).put("elapsedRealtimeMs",time.elapsedRealtimeMs)
            .put("capturedWallTimeMs",tree.optLong("wallClockMs")).put("capturedElapsedRealtimeMs",tree.optLong("elapsedRealtimeMs"))
            .put("capturedOwner",layoutOwner(token)).put("activeOwner",layoutOwner(owner))
            .put("largeGuidancePanelLayoutCandidate",r.candidate ?: JSONObject.NULL)
            .put("availability",if(r.candidate==null) "unavailable" else "available")
            .put("reason",r.reason).put("visualContentVisible",r.visualContentVisible).put("features",r.features)
            .put("navigationMode",r.features.optString("navigationMode",NavigationRunContext.declared().id)))
    }
    fun close() {
        if(closed)return
        closed=true;cancel?.invoke();cancel=null
        val tree=lastTree ?: JSONObject().put("snapshotId","none")
        val r=MobileLayoutDecision(null,"OBSERVER_CLOSED",JSONObject())
        // Explicit close is not a data observation; it cannot renew freshness.
        emit(JSONObject().put("schema","mobile-m2a-layout-v1").put("kind","lifecycle")
            .put("debugSession","m2a-${token.instanceId}-${token.generation}").put("debugSeq",++sequence)
            .put("observationId",tree.optString("snapshotId")).put("wallTimeMs",clock().wallTimeMs)
            .put("elapsedRealtimeMs",clock().elapsedRealtimeMs).put("capturedOwner",layoutOwner(token))
            .put("activeOwner",layoutOwner(activeOwner())).put("largeGuidancePanelLayoutCandidate",JSONObject.NULL)
            .put("availability","unavailable").put("reason",r.reason).put("visualContentVisible","UNKNOWN")
            .put("navigationMode",NavigationRunContext.declared().id))
        lastTree=null
    }
}

internal fun layoutOwner(token:SourceToken?):Any=token?.let { JSONObject().put("instanceId",it.instanceId)
    .put("source",it.source).put("generation",it.generation) } ?: JSONObject.NULL
