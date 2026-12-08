package dev.motonav.bridge

data class SourceFrame(val state: UnifiedState, val decision: DisplayDecision)
interface NormalizedSource {
    fun frame(session: String, seq: Long, nowMs: Long): SourceFrame
    fun close(reason: String = "SOURCE_CLOSED")
    // Core-only hooks keep Debug metadata and collector classes out of Release.
    fun publication(frame: SourceFrame, time: CaptureTime, origin: String) {}
    fun status(): String = ""
}
