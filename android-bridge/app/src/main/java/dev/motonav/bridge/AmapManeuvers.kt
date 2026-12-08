package dev.motonav.bridge

/** SDK definitions are an engineering baseline for Auto, not a claim of Auto protocol identity. */
object AmapManeuvers {
    enum class Confidence { CONFIRMED_REAL_SAMPLE, SDK_DEFINED, UNKNOWN }
    data class Mapping(val turn: String, val confidence: Confidence, val source: String)
    const val ANDROID_SDK = "https://a.amap.com/lbs/static/unzip/Android_Navi_Doc/constant-values.html"
    const val IOS_SDK = "https://a.amap.com/lbs/static/unzip/iOS_Navi_Doc/_a_map_navi_common_obj_8h.html"
    private fun real(turn: String) = Mapping(turn, Confidence.CONFIRMED_REAL_SAMPLE, "K40 video/EVT 2026-10-05")
    private fun sdk(turn: String, source: String = ANDROID_SDK) = Mapping(turn, Confidence.SDK_DEFINED, source)
    // Each raw icon has its own entry, so a later real sample can override one independently.
    private val mappings = mapOf(
        2 to real("left"), 3 to real("right"), 5 to real("slight_right"),
        4 to sdk("slight_left"), 6 to sdk("sharp_left"), 7 to sdk("sharp_right"),
        8 to sdk("uturn"), 9 to sdk("straight"), 15 to sdk("arrive"), 20 to sdk("straight"),
        11 to sdk("roundabout"), 12 to sdk("roundabout"), 17 to sdk("roundabout"), 18 to sdk("roundabout"),
        21 to sdk("roundabout"), 22 to sdk("roundabout"), 23 to sdk("roundabout"), 24 to sdk("roundabout"),
        25 to sdk("roundabout"), 26 to sdk("roundabout"), 27 to sdk("roundabout"), 28 to sdk("roundabout"),
        65 to sdk("keep_left", IOS_SDK), 66 to sdk("keep_right", IOS_SDK)
    )
    fun lookup(icon: Int?): Mapping = mappings[icon] ?: Mapping("unknown", Confidence.UNKNOWN,
        "Unconfirmed or unsupported maneuver; ICON55 deliberately unknown")
}
