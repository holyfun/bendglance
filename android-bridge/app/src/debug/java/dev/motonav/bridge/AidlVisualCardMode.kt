package dev.motonav.bridge

import java.io.Closeable

/** Temporary producer enablement that never writes the persisted LargeCard switch. */
object AidlVisualCardMode {
    fun enableTransient(): Closeable {
        val previous = LargeCardRuntime.enabled
        LargeCardRuntime.setEnabled(true)
        return Closeable { LargeCardRuntime.setEnabled(previous) }
    }
}
