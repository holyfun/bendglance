package dev.motonav.bridge

/** Writes/subscriptions run on main; readers get a single immutable value without querying UI. */
class VisualTurnInputStore {
    private class Listener(val callback:(VisualTurnInputs)->Unit)
    private val listeners=mutableListOf<Listener>()
    @Volatile private var value=VisualTurnInputs()
    var consumerFailures=0L;private set
    private var highWater=-1L
    private var ordinal=0L
    private var boundary=Long.MIN_VALUE
    private var dirtyBoundary=Long.MIN_VALUE
    fun snapshot():VisualTurnInputs=value
    fun subscribe(callback:(VisualTurnInputs)->Unit):()->Unit {
        val l=Listener(callback);listeners.add(l);return {listeners.remove(l);Unit}
    }
    private fun publish(next:VisualTurnInputs) {
        value=next
        listeners.toList().forEach {try {it.callback(next)}catch(_:Exception) {consumerFailures++}}
    }
    fun begin(owner:SourceToken?,capture:VisualCaptureToken):Boolean {
        if(capture.generation<=highWater)return false
        highWater=capture.generation;ordinal=0;boundary=Long.MIN_VALUE;dirtyBoundary=Long.MIN_VALUE
        publish(VisualTurnInputs(currentCapture=capture,captureOwner=owner));return true
    }
    fun eligibility(snapshot:VisualEligibilitySnapshot):Boolean {
        val before=value
        if(snapshot.capture!=before.currentCapture || snapshot.readElapsedMs<(before.eligibility?.readElapsedMs ?: Long.MIN_VALUE))return false
        val bound=snapshot.owner==before.captureOwner && snapshot.m1Owner==before.captureOwner && before.captureOwner!=null
        val valid=snapshot.eligible && bound
        boundary=maxOf(boundary,snapshot.minFrameElapsedMs)
        val accepted=snapshot.copy(eligible=valid,reason=if(snapshot.eligible && !valid)"CAPTURE_OWNER_MISMATCH" else snapshot.reason,minFrameElapsedMs=boundary,trafficEligible=snapshot.trafficEligible?.let {it && bound},trafficFrameEligible=snapshot.trafficFrameEligible?.let {it && bound},
            trafficMinFrameElapsedMs=snapshot.trafficMinFrameElapsedMs?.let {maxOf(dirtyBoundary,it)})
        val sample=before.sample?.takeIf {valid && (it.producerElapsedMs ?: Long.MIN_VALUE)>=boundary}
        publish(before.copy(eligibility=accepted,sample=sample));return true
    }
    fun sample(sample:VisualTurnSample):Boolean {
        val before=value
        if(sample.capture!=before.currentCapture || sample.owner!=before.captureOwner || sample.ordinal<=ordinal)return false
        val positive=sample.turn==VisualTurn.LEFT || sample.turn==VisualTurn.RIGHT
        if(positive && (before.eligibility?.eligible!=true || (sample.producerElapsedMs ?: Long.MIN_VALUE)<boundary))return false
        ordinal=sample.ordinal;publish(before.copy(sample=sample));return true
    }
    fun dirty(capture:VisualCaptureToken,nowMs:Long,reason:String):Boolean {
        val before=value;if(capture!=before.currentCapture)return false
        boundary=maxOf(boundary,nowMs+1);dirtyBoundary=maxOf(dirtyBoundary,nowMs+1)
        val e=VisualEligibilitySnapshot(before.captureOwner,before.eligibility?.m1Owner,capture,nowMs,
            before.eligibility?.m1ObservedAtMs,false,reason,boundary)
        publish(before.copy(eligibility=e,sample=null));return true
    }
    fun stop(capture:VisualCaptureToken,reason:String):Boolean {
        val before=value;if(capture!=before.currentCapture)return false
        publish(before.copy(currentCapture=null,sample=null,eligibility=before.eligibility?.copy(eligible=false,reason=reason,trafficEligible=false,trafficReason=reason,trafficFrameEligible=false)))
        return true
    }
}
