package dev.motonav.bridge

/**
 * Compact, versioned record of the low-power mode. Persisted so an Activity rebuild (or a
 * later launch) can tell "was the mode on" and "which baseline was recorded", without this
 * process holding any window.
 *
 * Pure string codec: no android imports, unit-testable.
 */
object HandsOffRecord {
    fun encode(snapshot: HandsOffSnapshot): String = buildString {
        append("v1")
        append(";state=").append(snapshot.state.name)
        append(";b=").append(snapshot.baseline?.systemBrightness?.toString() ?: "")
        append(";m=").append(snapshot.baseline?.brightnessMode?.toString() ?: "")
        append(";wb=").append(snapshot.baseline?.appWindowBrightness?.let { trim(it) } ?: "")
        append(";ks=").append(if (snapshot.baseline?.appKeepScreenOn == true) "1" else "0")
        append(";y=").append(if (snapshot.brightnessYielded) "1" else "0")
        append(";p=").append(if (snapshot.partial) "1" else "0")
    }

    fun decode(raw: String?): HandsOffSnapshot? {
        if (raw.isNullOrBlank()) return null
        val parts = raw.split(';')
        if (parts.firstOrNull() != "v1") return null
        val fields = parts.mapNotNull { part ->
            val at = part.indexOf('='); if (at <= 0) null else part.substring(0, at) to part.substring(at + 1)
        }.toMap()
        val state = HandsOffState.values().firstOrNull { it.name == fields["state"] } ?: return null
        val baseline = DisplayBaseline(
            systemBrightness = fields["b"]?.toIntOrNull(),
            brightnessMode = fields["m"]?.toIntOrNull(),
            appWindowBrightness = fields["wb"]?.toFloatOrNull(),
            appKeepScreenOn = fields["ks"] == "1")
        return HandsOffSnapshot(state = state, baseline = baseline,
            brightnessYielded = fields["y"] == "1", partial = fields["p"] == "1")
    }

    private fun trim(value: Float): String =
        if (value == value.toInt().toFloat()) value.toInt().toString() else value.toString()
}
