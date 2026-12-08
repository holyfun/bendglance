package dev.motonav.bridge.aiotpoc

import org.json.JSONObject

enum class AidlVisualBoundary {
    SESSION_STARTED,
    ROUTE_CHANGED,
    ROUTE_SELECTED,
    NAV_STOP,
    SOURCE_STOPPED
}

/** Recognises explicit navigation boundaries without contributing navigation state. */
internal class AidlVisualBoundaryTracker {
    private var pathId: String? = null

    fun observe(events: List<DirectEvent>): AidlVisualBoundary? {
        if (events.any { it.type == 100 }) {
            pathId = null
            return AidlVisualBoundary.NAV_STOP
        }
        if (events.any { it.type == 7 }) {
            pathId = null
            return AidlVisualBoundary.SESSION_STARTED
        }
        val route = events.any { it.type == 2 }
        val selected = events.any { it.type == 20 }
        val nextPath = events.lastOrNull { it.type == 4 && it.type4Json != null }
            ?.type4Json?.let { raw -> runCatching { JSONObject(raw).opt("pathID") }.getOrNull() }
            ?.toString()?.takeIf { it.isNotBlank() }
        val pathChanged = nextPath != null && pathId != null && nextPath != pathId
        if (nextPath != null) pathId = nextPath
        return when {
            route || pathChanged -> AidlVisualBoundary.ROUTE_CHANGED
            selected -> AidlVisualBoundary.ROUTE_SELECTED
            else -> null
        }
    }
}
