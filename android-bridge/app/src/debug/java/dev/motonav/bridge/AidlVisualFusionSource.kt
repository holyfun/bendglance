package dev.motonav.bridge

/** Preserves the AIDL normalized source while owning debug-only visual evidence resources. */
class AidlVisualFusionSource(
    private val delegate: NormalizedSource,
    private val detach: () -> Unit
) : NormalizedSource {
    private var closed = false

    override fun frame(session: String, seq: Long, nowMs: Long) = delegate.frame(session, seq, nowMs)
    override fun publication(frame: SourceFrame, time: CaptureTime, origin: String) =
        delegate.publication(frame, time, origin)
    override fun status() = delegate.status()

    override fun close(reason: String) {
        if (closed) return
        closed = true
        try { delegate.close(reason) } finally { detach() }
    }
}
