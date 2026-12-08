package dev.motonav.bridge

/**
 * Coarse "is this the same navigation structure?" signature.
 *
 * This is **not** an asset identity. The asset hash answers "did these exact
 * bytes already go out"; this answers "has the picture on screen stopped
 * changing". 07C needs both, and they must not be confused: during a card's
 * entry animation the exact bytes change every frame, but once the card
 * settles the bytes still drift as the ego marker moves.
 *
 * Shape: 26x21 coarse cells over the 206x170 card, each cell reduced to its
 * majority palette index (0..3). The bottom [SKIP_BOTTOM_ROWS] rows are
 * dropped: that band holds the lane strip and the ego marker, which slide in
 * and out independently of the junction. Row `r` covers `[r*H/21, (r+1)*H/21)`,
 * so keeping rows 0..16 keeps **y = 0..136** and masks **y >= 137** (33 rows,
 * 19.4% of the card) -- see [maskFromY]. Call it 137, not 138: the interval is
 * right-open and 17*170/21 truncates to 137.
 *
 * Both choices are measured, not assumed (`tools/wb07c-signature-calibrate.py`,
 * `tools/wb07c-signature-buckets.py`; the 10-07 recording at 1 fps over the
 * whole ride plus four 4 fps windows around real cards, 1,773 consecutive
 * pairs, labelled by pixel-level palette change in the kept region):
 *
 *     settled           (picture same)   808 pairs  p50 0.000  p99 0.007  max 0.011
 *     drift             (slow pan)        89 pairs  p50 0.007             max 0.025
 *     motion            (zoom / big pan) 302 pairs  p50 0.029             max 0.109
 *     high-pixel-change (>=10% px)       574 pairs  p50 0.120  min 0.020 (1 fps)
 *
 * "high-pixel-change" is deliberately not called "junction changed": it is a
 * correlated proxy, not semantic ground truth. The only semantically labelled
 * set is the five reviewed 07A structures, whose pairwise distance is >= 0.30.
 *
 * so [STABLE_DISTANCE] = 0.05 sits 4.5x above the worst settled pair and below
 * the smallest change step seen at the capture cadence (0.188 at 4 fps; the
 * 0.020 outliers are 1 fps samples *inside* a live transition, and the
 * two-frame rule plus [CHANGE_DISTANCE] keep those from being sent).
 *
 * The mask is what makes that possible: on the frame where the lane strip
 * slides in (1007 236->237) the kept region changes by 0.08% of its pixels
 * while the band below changes by 81%, and the cell distance goes
 * 0.174 (no mask) -> 0.139 -> 0.099 -> 0.053 -> 0.000 at 4 masked rows. Three
 * rows would have left it at 0.053, i.e. right on the threshold.
 *
 * Consequence worth stating: the entry animation is classified as "not
 * stable", which is what we want -- a half-zoomed card must never be sent.
 */
object StructureSignature {
    const val COLS = 26
    const val ROWS = 21
    const val SKIP_BOTTOM_ROWS = 4
    const val KEPT_ROWS = ROWS - SKIP_BOTTOM_ROWS
    const val CELLS = KEPT_ROWS * COLS

    /** First pixel row that is masked out for a card of [height] (137 for 170). */
    fun maskFromY(height: Int): Int = KEPT_ROWS * height / ROWS

    /** Fraction of cells allowed to differ and still count as the same structure. */
    const val STABLE_DISTANCE = 0.05

    /**
     * **P3 PROVISIONAL, not calibrated.** Distance from the last *sent*
     * structure that counts as a real change (67 of 442 cells).
     *
     * Hysteresis is required: without it, a slow pan (each frame 0.02 away,
     * 0.09 from the sent card) reads as "stable yet different" and resends
     * forever, because [sameStructure] would call 0.09 a different structure.
     *
     * But the value is a guess in a wide valley: measured drift never exceeds
     * 0.025 between frames, and the first step of a change is >= 0.188 at 4 fps,
     * so anything from 0.03 to 0.18 would fit this data. 0.15 was chosen to be
     * conservative (fewer sends); the cost is that a **small but semantically
     * important** change (say, a turn arrow appearing while the map is still)
     * could be swallowed. P3 must log every settled plateau with
     * `0.05 < distanceToSent <= 0.15` and review those frames by hand before
     * this is treated as calibrated.
     */
    const val CHANGE_DISTANCE = 0.15

    /**
     * Majority palette index per cell. Cell bounds are `c*size/cells`, the same
     * integer partition the calibration script uses, so cells tile the card
     * exactly (7 or 8 source pixels wide) and never overlap.
     */
    fun of(indices: ByteArray, width: Int = LargeCardResampler.OUT_WIDTH,
           height: Int = LargeCardResampler.OUT_HEIGHT): ByteArray {
        require(indices.size == width * height) { "indices ${indices.size} != ${width}x$height" }
        require(width >= COLS && height >= ROWS) { "card ${width}x$height is smaller than the grid" }
        val out = ByteArray(CELLS)
        for (r in 0 until ROWS - SKIP_BOTTOM_ROWS) {
            val y0 = r * height / ROWS
            val y1 = (r + 1) * height / ROWS
            for (c in 0 until COLS) {
                val x0 = c * width / COLS
                val x1 = (c + 1) * width / COLS
                val counts = IntArray(4)
                for (y in y0 until y1) {
                    val base = y * width
                    for (x in x0 until x1) counts[indices[base + x].toInt() and 3]++
                }
                var best = 0
                for (k in 1 until 4) if (counts[k] > counts[best]) best = k   // ties: lower index
                out[r * COLS + c] = best.toByte()
            }
        }
        return out
    }

    /** Fraction of cells whose index differs. */
    fun distance(a: ByteArray, b: ByteArray): Double {
        require(a.size == b.size) { "signature size ${a.size} != ${b.size}" }
        var diff = 0
        for (i in a.indices) if (a[i] != b[i]) diff++
        return diff.toDouble() / a.size
    }

    fun sameStructure(a: ByteArray, b: ByteArray): Boolean = distance(a, b) <= STABLE_DISTANCE

    /** Human-readable form for the trial log: one digit per cell, row major. */
    fun describe(signature: ByteArray): String = buildString(signature.size + ROWS) {
        for (r in 0 until ROWS - SKIP_BOTTOM_ROWS) {
            if (r > 0) append('/')
            for (c in 0 until COLS) append(('0' + signature[r * COLS + c].toInt()))
        }
    }
}
