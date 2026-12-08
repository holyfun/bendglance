package dev.motonav.bridge

/** Only guards reuse within one frame's final check; never turns an old frame fresh. */
data class VisualTreeReuseStamp(val owner:SourceToken?,val observationId:String?,val windowId:Int?,
 val windowEvidence:String?,val revision:Long,val atMs:Long)
object VisualTreeReusePolicy {
 fun allows(old:VisualTreeReuseStamp?,current:VisualTreeReuseStamp):Boolean = old!=null &&
  old.owner!=null && old.observationId!=null && old.windowId!=null && !old.windowEvidence.isNullOrBlank() &&
  current.atMs-old.atMs in 0..250 && current.copy(atMs=old.atMs)==old
}
