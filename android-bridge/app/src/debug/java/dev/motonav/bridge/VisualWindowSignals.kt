package dev.motonav.bridge

/** Metadata-only structural signals; never copies another application's text or tree. */
class VisualWindowSignals {
    private class Listener(val callback:(String)->Unit)
    private val listeners=mutableListOf<Listener>()
    val hasListeners get()=listeners.isNotEmpty()
    var policyChanged:(()->Unit)?=null
    @Volatile var revision=0L;private set
    @Volatile var windowRevision=0L;private set
    var consumerFailures=0L;private set
    var policyFailures=0L;private set
    var policyHealthy=true;private set
    fun refreshPolicy() {
        try {policyChanged?.invoke();policyHealthy=true}catch(_:Exception) {policyFailures++;policyHealthy=false}
    }
    fun subscribe(callback:(String)->Unit):()->Unit {
        val l=Listener(callback);listeners.add(l);refreshPolicy()
        return {listeners.remove(l);refreshPolicy();Unit}
    }
    fun frameworkEvent(type:Int):Boolean {
        revision++
        val reason=when(type) {32->"WINDOW_STATE_CHANGED";4194304->"WINDOWS_CHANGED";else->return false}
        signal(reason);return true
    }
    fun signal(reason:String) {
        revision++;windowRevision++
        listeners.toList().forEach {try {it.callback(reason)}catch(_:Exception) {consumerFailures++}}
    }
}
