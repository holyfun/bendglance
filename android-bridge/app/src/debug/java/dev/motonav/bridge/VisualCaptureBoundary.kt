package dev.motonav.bridge

/** Final dispatch boundary shared by image results and image exception diagnostics. */
internal object VisualCaptureBoundary {
    fun startAllowed(ev1Request:Boolean,expectedOwner:SourceToken?,nonce:String?,coordinator:MobileEv1StartCoordinator,
        currentOwner:SourceToken?,exclusive:Boolean):Boolean {
        val pending=coordinator.pending
        if(!ev1Request)return !exclusive
        return pending!=null && coordinator.awaitingCapture && pending.nonce==nonce &&
            expectedOwner!=null && pending.owner==expectedOwner && expectedOwner==currentOwner
    }
    fun publishFrame(admission:VisualEv1Admission?,frame:VisualFrameInfo,binding:MobileEv1Evidence.Binding?,
        capture:VisualCaptureToken?,publish:()->Unit):Boolean {
        if(admission==null) {
            // Heartbeats are produced synchronously; an Image requires its captured admission.
            if(frame.rawTimestampNs>0)return false
        } else if(!admission.allows(binding,capture,frame.producerElapsedMs,frame.acquiredElapsedMs))return false
        publish();return true
    }
}
