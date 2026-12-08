package dev.motonav.bridge
data class Navigation(
    val turn: String = "unknown", val nextDistance: Int? = null, val road: String? = null,
    val speed: Int? = null, val speedLimit: Int? = null, val remainDistance: Int? = null,
    val remainTime: Int? = null
)
data class Light(val direction: String, val color: String, val seconds: Int?, val ageMs: Long = 0)
data class UnifiedState(
    val session: String, val sequence: Long, val context: String = "idle",
    val navigation: Navigation? = null, val lights: List<Light> = emptyList(), val theme: String = "day",
    val guidance: StructuredGuidance? = null
)
