package dev.motonav.bridge

/** No Android nodes, mutable JSON, pixels, readers or deferred UI getters cross this boundary. */
data class VisualEligibilitySnapshot(val owner:SourceToken?,val m1Owner:SourceToken?,val capture:VisualCaptureToken,
    val readElapsedMs:Long,val m1ObservedAtMs:Long?,val eligible:Boolean,val reason:String,val minFrameElapsedMs:Long,
    val trafficEligible:Boolean?=null,val trafficReason:String?=null,val trafficMinFrameElapsedMs:Long?=null,val trafficFrameEligible:Boolean?=null)
data class VisualTurnSample(val owner:SourceToken?,val capture:VisualCaptureToken,val ordinal:Long,
    val producerElapsedMs:Long?,val rawTimestampNs:Long,val turn:VisualTurn,val reason:String,
    val top1Score:Double?,val margin:Double?)
data class VisualTurnInputs(val eligibility:VisualEligibilitySnapshot?=null,val sample:VisualTurnSample?=null,
    val currentCapture:VisualCaptureToken?=null,val captureOwner:SourceToken?=null)
