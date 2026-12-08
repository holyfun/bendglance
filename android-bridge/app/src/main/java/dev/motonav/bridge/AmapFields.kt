package dev.motonav.bridge
object AmapFields {
    // K40_CAPTURED 2026-10-04: integer CUR_SPEED=0, LIMITED_SPEED=-1;
    // numeric distances agree with meter/km text, numeric duration with "7时42分".
    // TYPE=0, ICON/NEW_ICON=55, lamp status=1/4, dir=4, state=8/38 were captured.
    // Captured values do not verify every enum's meaning. See docs/field-evidence.md.
    fun integer(value: Any?): Int? = when (value) {
        is Number -> value.toDouble().takeIf { it.isFinite() && it >= Int.MIN_VALUE && it <= Int.MAX_VALUE && it % 1.0 == 0.0 }?.toInt()
        is String -> value.trim().toIntOrNull()
        else -> null
    }
    fun nonnegative(value: Any?, max: Int = 100_000_000): Int? = integer(value)?.takeIf { it in 0..max }
    fun distance(raw: Any?, formatted: Any?): Int? {
        nonnegative(raw)?.let { return it } // K40_CAPTURED: prefer exact meters over rounded *_AUTO.
        val s = (formatted as? String)?.trim() ?: return null
        val m = Regex("^([0-9]+(?:\\.[0-9]+)?)\\s*(公里|千米|km|米|m)$", RegexOption.IGNORE_CASE).matchEntire(s) ?: return null
        val scale = if (m.groupValues[2].lowercase() in listOf("公里", "千米", "km")) 1000 else 1
        return (m.groupValues[1].toDouble() * scale).takeIf { it <= 100_000_000 }?.toInt()
    }
    fun duration(raw: Any?, formatted: Any?): Int? {
        nonnegative(raw, 604800)?.let { return it }
        val s = (formatted as? String)?.replace(" ", "") ?: return null
        // K40_CAPTURED text is "7时42分"; fallback parsing is unit based, never ETA_TEXT.
        val m = Regex("^(?:(\\d+)(?:小时|时))?(?:(\\d+)(?:分钟|分))?(?:(\\d+)秒)?$").matchEntire(s) ?: return null
        if (s.isEmpty()) return null
        val h = if (m.groupValues[1].isEmpty()) 0 else m.groupValues[1].toLongOrNull() ?: return null
        val minutes = if (m.groupValues[2].isEmpty()) 0 else m.groupValues[2].toLongOrNull() ?: return null
        val seconds = if (m.groupValues[3].isEmpty()) 0 else m.groupValues[3].toLongOrNull() ?: return null
        if (h > 168 || minutes > 10080 || seconds > 604800) return null
        return (h * 3600 + minutes * 60 + seconds).takeIf { it <= 604800 }?.toInt()
    }
    // Raw ICON/NEW_ICON are retained by the unchanged broadcast/Blackbox loggers.
    fun turn(icon: Int?): String = AmapManeuvers.lookup(icon).turn
    fun navigationColor(status: Int?): String = when (status) {
        // K40_CAPTURED: 1/4; H569/K40 real red→green phase confirmed by user 2026-10-08.
        1 -> "red"; 4 -> "green"; else -> "unknown"
        // Navi-Link uses 'else yellow', which does not identify a specific yellow code.
        // Keep unknown until a real sample confirms yellow. Never invent a permissive color.
    }
    fun navigationDirection(dir: Int?): String = when (dir) {
        // REFERENCE_ONLY meaning; stored K40 samples include dir=1/4, not all direction enums.
        1 -> "left"; 2 -> "right"; 3 -> "uturn"; 4 -> "straight"; else -> "unknown"
    }
}
