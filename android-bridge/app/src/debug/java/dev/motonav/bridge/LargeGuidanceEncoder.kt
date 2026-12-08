package dev.motonav.bridge

/**
 * 4-colour quantiser + 2bpp packer + PackBits.
 *
 * Byte-for-byte equivalent to `tools/visual_asset_codec.py` as the 07A host
 * pipeline used it, and pinned by `LargeGuidanceEncoderTest` against the five
 * frozen `.wb7a` assets.
 *
 * Three details are deliberate and must not be "cleaned up":
 *
 *  - **Quantisation happens in 8-bit RGB**, against [ROLE_RGB] exactly. The
 *    07A driver fed `nearest_index()` the PIL `uint8` crop and passed
 *    `ROLE_RGB` as the palette; `rgb565()` was only used when serialising the
 *    palette field. Quantising against a 565 round-trip moves pixels -- see
 *    `DIVERGING` in the golden file.
 *  - **Ties go to the lower index**, because numpy's `argmin` returns the
 *    first minimum and the review record was produced by that function.
 *  - **PackBits does not use a greedy matcher of its own**: the literal-run
 *    loop breaks *before* a triple it would otherwise swallow, which is what
 *    makes the stream decode to the same bytes the receiver validated.
 */
object LargeGuidanceEncoder {
    const val WIDTH = 206
    const val HEIGHT = 170

    /** 07A `ROLE_RGB`: grass / markings / asphalt / route, as 0xRRGGBB. */
    val ROLE_RGB = intArrayOf(0x78C57B, 0xF5F7FA, 0x232328, 0xFFD301)

    init {
        // The wire palette is the 565 form of the same four colours; if this
        // ever stops holding, the encoder and the reviewed assets disagree.
        require(palette565().contentEquals(LargeGuidanceAsset.DEFAULT_PALETTE)) {
            "palette565() must equal LargeGuidanceAsset.DEFAULT_PALETTE"
        }
    }

    /** 0xRRGGBB -> RGB565, the same truncation as `codec.rgb565()`. */
    fun rgb565(c: Int): Int =
        (((c shr 16) and 255) shr 3 shl 11) or
            (((c shr 8) and 255) shr 2 shl 5) or
            ((c and 255) shr 3)

    fun palette565(palette: IntArray = ROLE_RGB): IntArray = IntArray(palette.size) { rgb565(palette[it]) }

    /** Nearest palette entry per pixel, squared RGB distance, ties to the lower index. */
    fun nearestIndex(rgb: IntArray, palette: IntArray = ROLE_RGB): ByteArray {
        require(palette.isNotEmpty()) { "palette must not be empty" }
        val out = ByteArray(rgb.size)
        for (i in rgb.indices) {
            val c = rgb[i]
            val r = (c shr 16) and 255
            val g = (c shr 8) and 255
            val b = c and 255
            var best = 0
            var bestDistance = Int.MAX_VALUE
            for (k in palette.indices) {
                val p = palette[k]
                val dr = r - ((p shr 16) and 255)
                val dg = g - ((p shr 8) and 255)
                val db = b - (p and 255)
                val d = dr * dr + dg * dg + db * db
                if (d < bestDistance) {                 // strict: keeps the lower index on a tie
                    bestDistance = d
                    best = k
                }
            }
            out[i] = best.toByte()
        }
        return out
    }

    /** 2bpp, row major, four pixels per byte, first pixel in the top bits. */
    fun pack2bpp(indices: ByteArray): ByteArray {
        val out = ByteArray((indices.size + 3) / 4)
        for (i in out.indices) {
            val a = indexAt(indices, 4 * i)
            val b = indexAt(indices, 4 * i + 1)
            val c = indexAt(indices, 4 * i + 2)
            val d = indexAt(indices, 4 * i + 3)
            out[i] = ((a shl 6) or (b shl 4) or (c shl 2) or d).toByte()
        }
        return out
    }

    /**
     * Index `i`, or 0 past the end (the tail of the last byte is zero-padded).
     *
     * Anything outside 0..3 is rejected rather than masked with `& 3`. The host
     * codec never masks -- `codec.pack()` writes the value straight in -- so a
     * masked Kotlin version would silently agree on legal input and silently
     * *disagree* on illegal input, which is the worst of both. Every index the
     * pipeline produces comes from [nearestIndex] and is already 0..3; this
     * guard exists to keep a future caller from quietly inventing a fifth
     * colour.
     */
    private fun indexAt(indices: ByteArray, i: Int): Int {
        if (i >= indices.size) return 0
        val v = indices[i].toInt()
        require(v in 0..3) { "palette index $v at $i is outside 0..3" }
        return v
    }

    /**
     * PackBits: `token < 0x80` is a literal run of `token+1` bytes,
     * `token >= 0x80` repeats the next byte `(token & 0x7f)+1` times.
     * Runs of three or more bytes use the repeat form; everything else is
     * gathered into literals of at most 128, stopping just before a triple.
     */
    fun packBits(raw: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream(raw.size)
        var i = 0
        val n = raw.size
        while (i < n) {
            var j = i + 1
            while (j < n && raw[j] == raw[i] && j - i < 128) j++
            if (j - i >= 3) {
                out.write(0x80 or (j - i - 1))
                out.write(raw[i].toInt() and 255)
                i = j
                continue
            }
            val literal = java.io.ByteArrayOutputStream(128)
            var k = i
            while (k < n && literal.size() < 128) {
                if (k + 2 < n && raw[k] == raw[k + 1] && raw[k] == raw[k + 2]) break
                literal.write(raw[k].toInt() and 255)
                k++
            }
            out.write(literal.size() - 1)
            literal.writeTo(out)
            i = k
        }
        return out.toByteArray()
    }

    /** Index map -> reviewed wire payload (PackBits over the packed indices). */
    fun payload(indices: ByteArray): ByteArray = packBits(pack2bpp(indices))

    fun encodeIndices(indices: ByteArray, width: Int = WIDTH, height: Int = HEIGHT,
                      palette: IntArray = ROLE_RGB): LargeGuidanceAsset {
        require(indices.size == width * height) { "indices ${indices.size} != ${width * height}" }
        return LargeGuidanceAsset(width, height, payload(indices), palette565(palette))
    }

    /** Full path: 8-bit RGB (row major, `width*height` entries) -> asset. */
    fun encode(rgb: IntArray, width: Int = WIDTH, height: Int = HEIGHT,
               palette: IntArray = ROLE_RGB): LargeGuidanceAsset {
        require(rgb.size == width * height) { "rgb ${rgb.size} != ${width * height}" }
        return encodeIndices(nearestIndex(rgb, palette), width, height, palette)
    }
}
