package dev.motonav.bridge

/**
 * v2 LARGE_GUIDANCE asset: a rectangular 4-color image whose payload is the
 * PackBits stream, not raw 2bpp.
 *
 * The payload is carried verbatim. The encoder that produced the reviewed
 * pixels and the bytes that go on the wire are the same bytes, so there is no
 * second packing path that could drift from the validated one.
 *
 * Geometry is deliberately not square and not limited to 64/80/100: that was
 * the v1 receiver's restriction, and lifting it is the whole point of op=8.
 */
class LargeGuidanceAsset(
    val width: Int,
    val height: Int,
    bytes: ByteArray,
    val palette: IntArray = DEFAULT_PALETTE
) {
    private val data = bytes.copyOf()

    init {
        require(width in 1..MAX_WIDTH && height in 1..MAX_HEIGHT) { "geometry ${width}x$height" }
        require(data.isNotEmpty() && data.size <= MAX_PAYLOAD) { "payload ${data.size}" }
        require(palette.size == 4) { "palette must be four RGB565 entries" }
        require(palette.all { it in 0..0xffff }) { "palette entries must be RGB565" }
    }

    val bytes get() = data.copyOf()

    /** The receiver allocates exactly this many bytes before decoding. */
    val uncompressed get() = (width * height + 3) / 4

    val crc get() = VisualAssetWire.crc(data)

    val hash get() = visualSha(header())

    private fun header(): ByteArray {
        val p = paletteBytes(palette)
        return byteArrayOf(
            (width and 255).toByte(), ((width shr 8) and 255).toByte(),
            (height and 255).toByte(), ((height shr 8) and 255).toByte()
        ) + p + data
    }

    companion object {
        const val MAX_WIDTH = 320
        const val MAX_HEIGHT = 170
        const val MAX_PAYLOAD = 8192

        /** Same palette the 07A screen validation used; changing it changes pixels. */
        val DEFAULT_PALETTE = intArrayOf(0x7E2F, 0xF7BF, 0x2105, 0xFE80)

        fun paletteBytes(p: IntArray) = ByteArray(8) { i ->
            ((p[i / 2] ushr (8 * (i % 2))) and 255).toByte()
        }
    }
}
