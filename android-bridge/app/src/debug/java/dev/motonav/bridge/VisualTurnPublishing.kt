package dev.motonav.bridge

data class VisualPublishingBinding(val owner:SourceToken,val capture:VisualCaptureToken)
data class VisualPublishingChange(val before:VisualPublishingBinding?,val after:VisualPublishingBinding?,val reason:String)

/** Explicit in-memory opt-in; never restores ON for a new process/source/capture. */
class VisualTurnPublishing(private val inputs:VisualTurnInputStore) {
    private class Listener(val callback:(VisualPublishingChange)->Unit)
    private val listeners=mutableListOf<Listener>()
    @Volatile var binding:VisualPublishingBinding?=null;private set
    init {inputs.subscribe {i->binding?.let {b->
        if(i.currentCapture!=b.capture || i.captureOwner!=b.owner || (i.eligibility?.owner!=null && i.eligibility.owner!=b.owner))
            disable("OWNER_OR_CAPTURE_CHANGED")
    }}}
    fun subscribe(callback:(VisualPublishingChange)->Unit):()->Unit {
        val l=Listener(callback);listeners.add(l);return {listeners.remove(l);Unit}
    }
    private fun change(next:VisualPublishingBinding?,reason:String) {
        val before=binding;binding=next
        listeners.toList().forEach {try {it.callback(VisualPublishingChange(before,next,reason))}catch(_:Exception) {}}
    }
    fun enable(owner:SourceToken,capture:VisualCaptureToken):Boolean {
        val i=inputs.snapshot()
        if(owner.source!="mobile" || i.currentCapture!=capture || i.captureOwner!=owner)return false
        val next=VisualPublishingBinding(owner,capture)
        if(binding!=next)change(next,"EXPERIMENT_ENABLED")
        return true
    }
    fun disable(reason:String):Boolean {if(binding==null)return false;change(null,reason);return true}
    fun disableForOwner(owner:SourceToken,reason:String):Boolean = if(binding?.owner==owner)disable(reason) else false
    fun enabledFor(owner:SourceToken,capture:VisualCaptureToken?):Boolean {
        val i=inputs.snapshot()
        return capture!=null && binding==VisualPublishingBinding(owner,capture) && i.currentCapture==capture && i.captureOwner==owner
    }
}
