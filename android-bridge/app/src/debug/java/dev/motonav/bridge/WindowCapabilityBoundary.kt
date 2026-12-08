package dev.motonav.bridge

/** Capability-local producer fence. Revocation/recovery cannot revive an in-flight old frame. */
internal class WindowCapabilityBoundary {
    private var eligible=false
    var minimum=0L;private set
    fun observe(current:Boolean,readMs:Long):Long {
        if(current!=eligible)minimum=maxOf(minimum,readMs+if(current)0 else 1)
        eligible=current
        return minimum
    }
}
