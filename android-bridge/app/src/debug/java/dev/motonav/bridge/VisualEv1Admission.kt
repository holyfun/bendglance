package dev.motonav.bridge

/** Captured before asynchronous work. A new run cannot adopt an older image/result. */
class VisualEv1Admission(val binding:MobileEv1Evidence.Binding?,private val capture:VisualCaptureToken) {
    fun allows(current:MobileEv1Evidence.Binding?,token:VisualCaptureToken?,producerMs:Long?,acquiredMs:Long?=null):Boolean =
        binding===current && capture==token && (binding==null ||
            if(producerMs!=null)producerMs>=binding.startElapsedMs else acquiredMs!=null && acquiredMs>=binding.startElapsedMs)
}
