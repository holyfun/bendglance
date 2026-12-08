package dev.motonav.bridge
class VisualEpochFence {
    private val usedGrants=mutableSetOf<String>()
    @Synchronized fun authorize(nonce:String,epoch:String):VisualCaptureToken? {
        if(nonce.isBlank() || epoch.isBlank() || !usedGrants.add(nonce))return null
        return start(epoch)
    }
    private var generation=0L
    @Volatile var current:VisualCaptureToken?=null;private set
    @Synchronized fun start(epoch:String):VisualCaptureToken {
        require(epoch.isNotBlank());return VisualCaptureToken(++generation,epoch).also {current=it}
    }
    fun isCurrent(token:VisualCaptureToken)=current==token
    @Synchronized fun stop(token:VisualCaptureToken):Boolean {
        if(current!=token)return false
        generation++;current=null;return true
    }
}
data class VisualClockReading(val domain:String,val producerElapsedMs:Long?)
class VisualFrameClock {
    private var domain:String?=null
    private var offset:Long?=null
    private var lastRaw:Long?=null
    fun measure(rawNs:Long,monotonicNs:Long,elapsedNs:Long):VisualClockReading {
        if(rawNs<=0 || monotonicNs<0 || elapsedNs<0)return VisualClockReading("INVALID_TIMESTAMP",null)
        val newOffset=elapsedNs-monotonicNs
        if(offset?.let {kotlin.math.abs(newOffset-it)>2_000_000}==true) {
            offset=newOffset;domain=null;lastRaw=null
            return VisualClockReading("MONOTONIC_OFFSET_CHANGED",null)
        }
        offset=newOffset
        if(lastRaw?.let {rawNs<=it}==true)return VisualClockReading("TIMESTAMP_NOT_NEW",null)
        val monoAge=monotonicNs-rawNs;val elapsedAge=elapsedNs-rawNs
        if(domain==null) {
            val m=monoAge in 0 until 500_000_000;val e=elapsedAge in 0 until 500_000_000
            domain=when {m && e->"BOTH_CONSERVATIVE_MAX";m->"MONOTONIC_NANO";e->"ELAPSED_REALTIME";else->null}
        }
        val selected=domain ?: return VisualClockReading("UNVERIFIED",null)
        val age=when(selected) {"MONOTONIC_NANO"->monoAge;"ELAPSED_REALTIME"->elapsedAge;else->maxOf(monoAge,elapsedAge)}
        if(age<0)return VisualClockReading("FUTURE_TIMESTAMP",null)
        lastRaw=rawNs
        return VisualClockReading(selected,(elapsedNs-age)/1_000_000)
    }
}
