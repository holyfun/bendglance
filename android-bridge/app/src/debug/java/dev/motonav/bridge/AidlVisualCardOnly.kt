package dev.motonav.bridge

/** AIDL fusion permits only the WB07D large-card extraction, never visual turn or light assets. */
internal object AidlVisualCardOnly {
    fun withdraw(sender: VisualAssetSender, receivedAtMs: Long, handledAtMs: Long) {
        sender.observeLarge(null, maxOf(receivedAtMs, handledAtMs))
    }
    fun maneuverEnabled(bitmapMode: Boolean, @Suppress("UNUSED_PARAMETER") productMode: Boolean, owner: SourceToken?): Boolean =
        bitmapMode && owner?.source != "amap_link"

    fun trafficOcrEnabled(bitmapMode: Boolean, productMode: Boolean, owner: SourceToken?): Boolean =
        bitmapMode && productMode && owner?.source != "amap_link"
}
