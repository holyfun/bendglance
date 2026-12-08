package dev.motonav.bridge

/** A specific capture/log endpoint. Its stop callback must release this token, never current-by-name. */
data class MobileEv1VisualEndpoint(val owner:SourceToken,val token:VisualCaptureToken,val log:MobileEv1Log,
    val running:()->Boolean,val stop:(()->Unit)->Unit)
