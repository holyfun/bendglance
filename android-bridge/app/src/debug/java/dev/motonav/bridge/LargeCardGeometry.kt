package dev.motonav.bridge

/**
 * Where the guidance core sits inside a full-portrait AMap viewport.
 *
 * 07A measured the card on a K40 (1080x2400): outer rect `(22,121)-(1059,1145)`,
 * header band down to `y=291`, so the crop this trial uses is
 * `(22,291)-(1059,1145)` = 1037x854. Those are that device's pixels, not a
 * general rule -- they are stored here as ratios of the viewport so a
 * different density does not silently crop the wrong place, and the caller logs
 * the rect it actually used.
 *
 * Coordinates are `left/top` inclusive, `right/bottom` exclusive, matching
 * `Image.crop` in the 07A driver and every other rect in this code base.
 * Only full-portrait viewports are supported; `MobileLayoutDetector` already
 * rejects the other shapes before anything reaches this object.
 */
object LargeCardGeometry {
    private const val REF_WIDTH = 1080
    private const val REF_HEIGHT = 2400

    private const val CORE_LEFT = 22
    private const val CORE_TOP = 291
    private const val CORE_RIGHT = 1059
    private const val CORE_BOTTOM = 1145

    /** 07A card outer rect, for the log line and for sanity checks. */
    const val CARD_TOP = 121
    const val HEADER_BOTTOM = 291

    private fun scaleX(width: Int, part: Int): Int = ((width.toLong() * part + REF_WIDTH / 2) / REF_WIDTH).toInt()
    private fun scaleY(height: Int, part: Int): Int = ((height.toLong() * part + REF_HEIGHT / 2) / REF_HEIGHT).toInt()

    /** The rect to read for a 206x170 card, relative to [viewport]. */
    fun coreRect(viewport: VisualRect): VisualRect {
        require(viewport.width > 0 && viewport.height > 0) { "viewport ${viewport.width}x${viewport.height}" }
        val rect = VisualRect(
            viewport.left + scaleX(viewport.width, CORE_LEFT),
            viewport.top + scaleY(viewport.height, CORE_TOP),
            viewport.left + scaleX(viewport.width, CORE_RIGHT),
            viewport.top + scaleY(viewport.height, CORE_BOTTOM)
        )
        require(rect.width > 0 && rect.height > 0) { "degenerate core $rect" }
        require(rect.right <= viewport.right && rect.bottom <= viewport.bottom) {
            "core $rect escapes viewport $viewport"
        }
        return rect
    }
}
