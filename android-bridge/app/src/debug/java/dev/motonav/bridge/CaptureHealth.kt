package dev.motonav.bridge

enum class CaptureState { HEALTHY, STALLED, RECONFIGURING, REAUTH_REQUIRED }
data class CaptureHealthSnapshot(
    val captureGeneration:Long,val viewportGeneration:Long,val state:CaptureState,
    val projectionActive:Boolean,val virtualDisplayActive:Boolean,
    val imageAvailableCallbackCount:Long,val lastImageAvailableAt:Long?,
    val imageAcquireSuccessCount:Long,val lastImageAcquiredAt:Long?,
    val frameProducedCount:Long,val lastFrameProducedAt:Long?,val lastProducerAt:Long?,
    val lastCaptureFailureReason:String?,val recoveryAttemptCount:Int,val minimumFrameAt:Long,
    val frameProcessedCount:Long,val lastFrameProcessedAt:Long?)
data class CaptureHealthDecision(val state:CaptureState,val invalidate:Boolean,val reset:Boolean=false)

/** Monotonic diagnostics, independent of navigation/visual eligibility. One reset per authorization.
 * 500ms is the existing content freshness; 1000ms mirrors NO_NEW_FRAME diagnostics.
 * 3000ms is ONLY the resource recovery deadline, never a lease for an old picture. */
class CaptureHealth(private val captureGeneration:Long,private val startedAt:Long) {
    companion object { const val FRAME_FRESH_MS=500L;const val STALL_MS=1000L;const val RECOVERY_MS=3000L }
    private var epoch=1L;private var state=CaptureState.RECONFIGURING
    private var projection=true;private var display=false;private var installed=false
    private var callbacks=0L;private var acquires=0L;private var frames=0L
    private var callbackAt:Long?=null;private var acquiredAt:Long?=null
    private var frameAt:Long?=null;private var producerAt:Long?=null
    private var processedFrames=0L;private var processedAt:Long?=null
    private var boundary=startedAt;private var configuringAt=startedAt
    private var failure:String?="AWAITING_FIRST_FRAME";private var attempts=0
    @Synchronized fun snapshot()=CaptureHealthSnapshot(captureGeneration,epoch,state,projection,display,
        callbacks,callbackAt,acquires,acquiredAt,frames,frameAt,producerAt,failure,attempts,boundary,processedFrames,processedAt)
    @Synchronized fun acceptsCapture(generation:Long)=generation==captureGeneration && projection
    @Synchronized fun accepts(epoch:Long)=epoch==this.epoch && projection && state!=CaptureState.REAUTH_REQUIRED
    @Synchronized fun resourcesReady(epoch:Long) {if(accepts(epoch)){installed=true;display=true}}
    @Synchronized fun callback(epoch:Long,now:Long) {if(accepts(epoch)){callbacks++;callbackAt=now}}
    @Synchronized fun acquired(epoch:Long,now:Long) {if(accepts(epoch)){acquires++;acquiredAt=now}}
    @Synchronized fun produced(epoch:Long,now:Long,producer:Long?):Boolean {
        if(!accepts(epoch)||!installed||producer==null||producer<boundary||producer>now||now-producer>FRAME_FRESH_MS)return false
        frames++;frameAt=now;producerAt=producer;state=CaptureState.HEALTHY;display=true;failure=null;return true
    }
    @Synchronized fun processed(epoch:Long,now:Long,producer:Long?):Boolean {
        if(!accepts(epoch)||!installed||producer==null||producer<boundary||producer>now||now-producer>FRAME_FRESH_MS)return false
        processedFrames++;processedAt=now;return true
    }
    @Synchronized fun reconfigure(now:Long,reason:String):Long? {
        if(!projection||state==CaptureState.REAUTH_REQUIRED)return null
        epoch++;boundary=now+1;configuringAt=now;installed=false;display=false
        state=CaptureState.RECONFIGURING;failure=reason;return epoch
    }
    @Synchronized fun boundary(now:Long,reason:String) {
        if(!projection || state==CaptureState.REAUTH_REQUIRED)return
        boundary=maxOf(boundary,now+1);failure=reason
        if(state!=CaptureState.RECONFIGURING)state=CaptureState.STALLED
    }
    @Synchronized fun failed(reason:String) {state=CaptureState.REAUTH_REQUIRED;failure=reason;installed=false;display=false}
    @Synchronized fun projectionStopped() {projection=false;failed("PROJECTION_STOPPED")}
    @Synchronized fun tick(now:Long,canReset:Boolean):CaptureHealthDecision {
        if(state==CaptureState.REAUTH_REQUIRED)return CaptureHealthDecision(state,true)
        if(state==CaptureState.RECONFIGURING) {
            if(now-configuringAt>=RECOVERY_MS)failed("RECOVERY_NO_FRESH_FRAME")
            return CaptureHealthDecision(state,true)
        }
        val age=producerAt?.let {now-it} ?: Long.MAX_VALUE
        if(age in 0..FRAME_FRESH_MS)return CaptureHealthDecision(state,false)
        // Incoming-frame freshness is independent of 2Hz visual processing latency.
        if(age in 0 until STALL_MS)return CaptureHealthDecision(state,true)
        state=CaptureState.STALLED
        failure=when {
            callbackAt==null||now-callbackAt!!>FRAME_FRESH_MS -> "CALLBACK_STOPPED"
            acquiredAt==null||now-acquiredAt!!>FRAME_FRESH_MS -> "ACQUIRE_NOT_SUCCEEDING"
            else -> "FRAME_NOT_PRODUCED"
        }
        val reset=canReset&&attempts==0&&failure!="FRAME_NOT_PRODUCED"&&now-(frameAt ?: startedAt)>=STALL_MS
        if(reset)attempts++
        return CaptureHealthDecision(state,true,reset)
    }
}

/** Checks the same capture, viewport and frame boundary before a prepared card is decided. */
internal fun largeCardFrameAllowed(health:CaptureHealth, epoch:Long, producer:Long?,
    now:()->Long, captureCurrent:()->Boolean):Boolean {
    val snapshot=health.snapshot();val at=now()
    return captureCurrent() && health.accepts(epoch) && snapshot.state==CaptureState.HEALTHY &&
        snapshot.virtualDisplayActive && producer!=null && producer>=snapshot.minimumFrameAt &&
        producer<=at && at-producer<=CaptureHealth.FRAME_FRESH_MS
}
