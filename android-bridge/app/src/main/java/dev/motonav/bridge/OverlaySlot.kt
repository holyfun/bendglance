package dev.motonav.bridge

/**
 * The single window reference the low-power mode owns, kept free of android.* so the
 * attach/detach edge cases are unit-testable on the JVM.
 *
 * Two failures this exists to prevent:
 *  - a reference left behind by a failed attach being mistaken for a live window on retry,
 *  - a late callback from a window we already gave up clearing or reporting against its successor.
 * Both are identity questions, so every mutation compares the exact instance.
 */
class OverlaySlot<T : Any> {
    private var window: T? = null

    val hasWindow: Boolean get() = window != null

    fun current(): T? = window

    /** Makes [value] the current window. Any older reference is dropped. */
    fun adopt(value: T) { window = value }

    fun isCurrent(value: T): Boolean = window === value

    /** Drops the reference only if it still points at [value]; returns whether it did. */
    fun clearIfCurrent(value: T): Boolean {
        if (window !== value) return false
        window = null
        return true
    }

    /** Clears and returns whatever is held, so an exit always takes the reference exactly once. */
    fun take(): T? {
        val held = window
        window = null
        return held
    }

    /** Puts back a window whose removal failed, so a second close can still retry it. */
    fun restore(value: T) { window = value }

    /**
     * Runs [remove] and drops the reference only when it confirms the window is gone.
     * A rejected cleanup keeps ownership: forgetting it here is what leaks a window that can
     * still attach later, with no reference left to close it.
     */
    fun discard(value: T, remove: (T) -> Boolean): Boolean {
        if (!remove(value)) return false
        clearIfCurrent(value)
        return true
    }

    fun clear() { window = null }
}
