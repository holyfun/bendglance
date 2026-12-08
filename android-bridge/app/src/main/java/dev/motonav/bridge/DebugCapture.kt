package dev.motonav.bridge

/** Debug data never enters UnifiedState or the BLE frame. Preserve both raw icon values. */
data class CaptureTime(val wallTimeMs: Long, val elapsedRealtimeMs: Long)
data class CaptureFields(
    val icon: Int? = null, val newIcon: Int? = null, val road: String? = null,
    val currentRoad: String? = null, val distanceM: Int? = null, val distanceText: String? = null,
    val segment: Int? = null, val type: Int? = null, val nextNextRoad: String? = null
) {
    companion object {
        fun from(fields: Map<String, Any?>) = CaptureFields(
            AmapFields.integer(fields["ICON"]), AmapFields.integer(fields["NEW_ICON"]),
            fields["NEXT_ROAD_NAME"] as? String, fields["CUR_ROAD_NAME"] as? String,
            AmapFields.distance(fields["SEG_REMAIN_DIS"], fields["SEG_REMAIN_DIS_AUTO"]),
            fields["SEG_REMAIN_DIS_AUTO"] as? String, AmapFields.integer(fields["CUR_SEG_NUM"]),
            AmapFields.integer(fields["TYPE"]), fields["NEXT_NEXT_ROAD_NAME"] as? String)
    }
}
data class CaptureCandidate(val kind: String, val reason: String, val time: CaptureTime, val fields: CaptureFields)
data class CaptureEvent(val captureId: String, val eventId: String, val candidate: CaptureCandidate) {
    val label: String get() = if (candidate.kind == "SYNC_START" || candidate.kind == "SYNC_END")
        "${candidate.kind} $captureId" else "$eventId  ICON=${candidate.fields.icon ?: "--"}  NEW=${candidate.fields.newIcon ?: "--"}"
}

class CaptureDetector {
    var latest = CaptureFields(); private set
    private var previous: CaptureFields? = null
    private var lifecycle: Int? = null
    private var boundary = false
    fun beginCapture() { previous = null; boundary = false }

    fun onBroadcast(type: Int, fields: Map<String, Any?>, time: CaptureTime): CaptureCandidate? {
        if (type == 10019) {
            // REFERENCE_ONLY lifecycle meanings; actual start=8 captured on K40. No icon mapping here.
            val state = AmapFields.integer(fields["EXTRA_STATE"])
            if (state in listOf(8, 10, 9, 12, 39) && state != lifecycle) {
                lifecycle = state; boundary = true
            }
            return null
        }
        if (type != 10001) return null
        latest = CaptureFields.from(fields) // Latest snapshot; missing fields must not retain stale values.
        if (latest.icon == null && latest.newIcon == null) return null
        val old = previous
        val reason = when {
            old == null -> "initial"
            boundary -> "navigation_boundary"
            (latest.icon != null && old.icon != latest.icon) ||
                (latest.newIcon != null && old.newIcon != latest.newIcon) -> "icon_changed"
            // CUR_SEG_NUM is K40_CAPTURED; action/segment semantics remain ROAD_TEST_PENDING.
            old.segment != null && latest.segment != null && old.segment != latest.segment -> "segment_changed"
            !old.road.isNullOrBlank() && !latest.road.isNullOrBlank() && old.road != latest.road -> "next_road_changed"
            else -> null
        }
        // Preserve known values only as dedup anchors. Display/export latest still contains genuine nulls.
        previous = latest.copy(icon = latest.icon ?: old?.icon, newIcon = latest.newIcon ?: old?.newIcon,
            road = latest.road?.takeIf { it.isNotBlank() } ?: old?.road, segment = latest.segment ?: old?.segment)
        boundary = false
        return reason?.let { CaptureCandidate("EVT", it, time, latest) }
    }
    fun mark(time: CaptureTime) = CaptureCandidate("MARK", "manual", time, latest)
}

/** Pure timing logic: queued markers each get 1.6 s, rather than replacing a marker mid-display. */
class MarkerQueue(private val durationMs: Long = 1600) {
    private val pending = java.util.ArrayDeque<String>()
    var current: String? = null; private set
    private var until = 0L
    fun enqueue(id: String, now: Long): String? {
        pending.addLast(id)
        return if (current == null) next(now) else null
    }
    fun advance(now: Long): String? {
        if (current != null && now < until) return null
        current = null
        return next(now)
    }
    private fun next(now: Long): String? {
        current = pending.pollFirst(); until = now + durationMs
        return current
    }
    fun remaining(now: Long) = (until - now).coerceAtLeast(1)
    fun clear(): List<String> = buildList {
        current?.let { add(it) }; addAll(pending); pending.clear(); current = null
    }
}
