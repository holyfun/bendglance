package dev.motonav.bridge

/**
 * Box-area downscale of the guidance core to the H569 card rect.
 *
 * The mapping is the definition, not an approximation: output pixel `(i,j)`
 * covers the source rectangle
 *
 *     x in [i*srcW/outW, (i+1)*srcW/outW)   y in [j*srcH/outH, (j+1)*srcH/outH)
 *
 * and every source pixel contributes in proportion to its overlap **area**.
 * `1037/206 = 5.034` and `854/170 = 5.024` are not integers, so the pixel at
 * the right/bottom edge is only partly covered and must still be counted --
 * `weights` is expressed in units of `1/outW` (resp. `1/outH`), which makes
 * every overlap an exact integer and the whole average an exact rational with
 * denominator `srcW*srcH`.
 *
 * Why box and not nearest: the source route stroke is 30-40 px and lands at
 * 6-8 px; nearest-neighbour already drops the 3 px ramp stroke in 07A, and an
 * area average is what keeps thin lines visible as a dimmed line instead of
 * losing them entirely.
 *
 * Rounding is half-up: `(2*sum + den) / (2*den)`. The Python reference in
 * `tools/wb07c-boxarea-reference.py` uses the same expression over exact
 * rationals, and the tests compare against it pixel for pixel.
 */
object LargeCardResampler {
    const val OUT_WIDTH = 206
    const val OUT_HEIGHT = 170

    /** Per-output-pixel source range and integer weights for one axis. */
    private class Axis(val src: Int, val dst: Int) {
        val offset = IntArray(dst + 1)
        lateinit var index: IntArray
        lateinit var weight: IntArray

        init {
            val idx = ArrayList<Int>(dst * 6)
            val wgt = ArrayList<Int>(dst * 6)
            for (i in 0 until dst) {
                offset[i] = idx.size
                val start = i * src                       // units of 1/dst
                val end = (i + 1) * src
                val first = start / dst
                val last = (end - 1) / dst
                for (s in first..last) {
                    val overlap = minOf(end, (s + 1) * dst) - maxOf(start, s * dst)
                    if (overlap > 0) {
                        idx.add(s)
                        wgt.add(overlap)
                    }
                }
            }
            offset[dst] = idx.size
            index = idx.toIntArray()
            weight = wgt.toIntArray()
        }
    }

    private val cache = HashMap<Long, Axis>()

    private fun axis(src: Int, dst: Int): Axis =
        synchronized(cache) { cache.getOrPut((src.toLong() shl 32) or dst.toLong()) { Axis(src, dst) } }

    /**
     * [src] is `srcW*srcH` 0xRRGGBB pixels, row major. Returns `outW*outH` pixels.
     * The caller owns buffer reuse; this function allocates only the result.
     */
    fun resample(src: IntArray, srcW: Int, srcH: Int,
                 outW: Int = OUT_WIDTH, outH: Int = OUT_HEIGHT): IntArray {
        require(srcW > 0 && srcH > 0 && outW > 0 && outH > 0) { "size" }
        require(src.size == srcW * srcH) { "src ${src.size} != ${srcW}x$srcH" }
        require(outW <= srcW && outH <= srcH) { "upscaling is not supported ($srcW x $srcH -> $outW x $outH)" }
        val ax = axis(srcW, outW)
        val ay = axis(srcH, outH)
        val den = srcW.toLong() * srcH
        val out = IntArray(outW * outH)
        for (j in 0 until outH) {
            val rowBase = j * outW
            val tFrom = ay.offset[j]
            val tTo = ay.offset[j + 1]
            for (i in 0 until outW) {
                var r = 0
                var g = 0
                var b = 0
                val sFrom = ax.offset[i]
                val sTo = ax.offset[i + 1]
                for (t in tFrom until tTo) {
                    val wy = ay.weight[t]
                    val line = ay.index[t] * srcW
                    for (s in sFrom until sTo) {
                        val w = ax.weight[s] * wy
                        val c = src[line + ax.index[s]]
                        r += w * ((c shr 16) and 255)
                        g += w * ((c shr 8) and 255)
                        b += w * (c and 255)
                    }
                }
                out[rowBase + i] = (((2L * r + den) / (2 * den)).toInt() shl 16) or
                    (((2L * g + den) / (2 * den)).toInt() shl 8) or
                    ((2L * b + den) / (2 * den)).toInt()
            }
        }
        return out
    }
}
