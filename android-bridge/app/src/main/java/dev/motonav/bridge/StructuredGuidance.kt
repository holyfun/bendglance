package dev.motonav.bridge

/** Raw Link lane codes. Null arrays remain unknown, and 255 is retained as a sentinel. */
data class LaneGuidance(val back: List<Int>, val front: List<Int>?, val optimal: List<Int>?, val ageMs: Long) {
    val count: Int get() = back.size
}
data class SignalInfo(val showType: Int, val status: Int, val mainAction: Int?)
data class StructuredGuidance(val lanes: LaneGuidance? = null, val signal: SignalInfo? = null)
