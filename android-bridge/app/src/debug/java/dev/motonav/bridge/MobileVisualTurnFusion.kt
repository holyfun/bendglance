package dev.motonav.bridge

data class VisualFrameIdentity(val owner:SourceToken?,val capture:VisualCaptureToken,val ordinal:Long,val producerElapsedMs:Long?)
data class FusionDecision(val finalTurn:String,val reason:String,val usedVisual:Boolean,
    val frameIdentity:VisualFrameIdentity?=null,val enabled:Boolean=false,val baseTurn:String="unknown",
    val frameAgeMs:Long?=null,val cacheAgeMs:Long?=null,val m1AgeMs:Long?=null,
    val score:Double?=null,val margin:Double?=null,val publicationBoundaryMs:Long?=null,val requiredProducerBoundaryMs:Long?=null)

/** Pure optional turn enrichment. It has no Android/UI/reader/publisher/transport dependency. */
object MobileVisualTurnFusion {
    const val OBSERVATION_EXPIRY_MS=1000L
    const val CACHE_MAX_AGE_MS=750L
    const val M1_MAX_AGE_MS=1500L
    fun evaluate(base:UnifiedState,inputs:VisualTurnInputs,nowMs:Long,owner:SourceToken,publishingEnabled:Boolean,
        publicationBoundaryMs:Long=Long.MIN_VALUE):FusionDecision {
        val baseTurn=base.navigation?.turn ?: "unknown";val e=inputs.eligibility;val s=inputs.sample
        val identity=s?.let {VisualFrameIdentity(it.owner,it.capture,it.ordinal,it.producerElapsedMs)}
        fun result(turn:String,reason:String,visual:Boolean=false)=FusionDecision(turn,reason,visual,identity,publishingEnabled,baseTurn,
            s?.producerElapsedMs?.let {nowMs-it},e?.let {nowMs-it.readElapsedMs},e?.m1ObservedAtMs?.let {nowMs-it},s?.top1Score,s?.margin,
            publicationBoundaryMs.takeUnless {it==Long.MIN_VALUE},
            maxOf(e?.minFrameElapsedMs ?: Long.MIN_VALUE,publicationBoundaryMs).takeUnless {it==Long.MIN_VALUE})
        fun reject(reason:String)=result(baseTurn,reason)
        if(!publishingEnabled)return reject("FEATURE_DISABLED")
        if(base.context!="nav" || base.navigation==null)return reject("M1_NAV_UNAVAILABLE")
        if(owner.source!="mobile" || inputs.captureOwner!=owner)return reject("SOURCE_GENERATION_MISMATCH")
        val capture=inputs.currentCapture ?: return reject("PROJECTION_UNAVAILABLE")
        if(e==null || e.capture!=capture || e.owner!=owner || e.m1Owner!=owner)return reject("ELIGIBILITY_TOKEN_MISMATCH")
        if(!e.eligible)return reject(e.reason)
        if(nowMs<e.readElapsedMs)return reject("CLOCK_REVERSED")
        if(nowMs-e.readElapsedMs>=CACHE_MAX_AGE_MS)return reject("ELIGIBILITY_STALE")
        val observed=e.m1ObservedAtMs ?: return reject("M1_CONTEXT_UNAVAILABLE")
        if(nowMs<observed)return reject("CLOCK_REVERSED")
        if(nowMs-observed>=M1_MAX_AGE_MS)return reject("M1_CONTEXT_STALE")
        if(s==null)return reject("WAITING_VISUAL_OBSERVATION")
        if(s.capture!=capture || s.owner!=owner)return reject("VISUAL_TOKEN_MISMATCH")
        if(s.turn!=VisualTurn.LEFT && s.turn!=VisualTurn.RIGHT)return reject(if(s.turn==VisualTurn.UNKNOWN)"VISUAL_UNKNOWN" else "VISUAL_UNAVAILABLE")
        val produced=s.producerElapsedMs ?: return reject("FRAME_CLOCK_UNVERIFIED")
        if(s.rawTimestampNs<=0)return reject("FRAME_CLOCK_UNVERIFIED")
        if(nowMs<produced)return reject("CLOCK_REVERSED")
        if(nowMs-produced>=OBSERVATION_EXPIRY_MS)return reject("VISUAL_OBSERVATION_EXPIRED")
        if(produced<maxOf(e.minFrameElapsedMs,publicationBoundaryMs))return reject("FRAME_BEFORE_PUBLICATION_BOUNDARY")
        if(s.reason!="ACCEPT" || s.top1Score?.isFinite()!=true || s.margin?.isFinite()!=true || s.top1Score<.99 || s.margin<.71)
            return reject("VISUAL_ACCEPTANCE_MISMATCH")
        val visual=if(s.turn==VisualTurn.LEFT)"left" else "right"
        if(baseTurn!="unknown")return reject(if(baseTurn==visual)"BASE_TURN_KNOWN" else "VISUAL_BASE_CONFLICT")
        return result(visual,"VISUAL_${s.turn.name}",true)
    }
}
