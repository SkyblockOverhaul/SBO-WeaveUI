package net.sbo.weaveui.fabric.image

/**
 * Decodes Truevision TGA files: color mapped, true color and grayscale, each plain or run length encoded.
 * Pixel depths 8, 15, 16, 24 and 32. Both origins (bottom left and top left) and right to left rows are handled.
 * A 32 bit image without alpha bits in its descriptor is treated as opaque. Many tools leave the alpha byte at zero then.
 */
internal object TgaDecoder {
    class Image(val width: Int, val height: Int, val argb: IntArray)

    private const val HEADER = 18

    fun decode(bytes: ByteArray): Image {
        require(bytes.size >= HEADER) { "TGA too short" }
        val idLength = bytes[0].toInt() and 0xFF
        val mapType = bytes[1].toInt() and 0xFF
        val type = bytes[2].toInt() and 0xFF
        val mapFirst = RasterDecoder.le16(bytes, 3)
        val mapLength = RasterDecoder.le16(bytes, 5)
        val mapDepth = bytes[7].toInt() and 0xFF
        val width = RasterDecoder.le16(bytes, 12)
        val height = RasterDecoder.le16(bytes, 14)
        val depth = bytes[16].toInt() and 0xFF
        val descriptor = bytes[17].toInt() and 0xFF
        require(width in 1..RasterDecoder.MAX_DECODE_EDGE && height in 1..RasterDecoder.MAX_DECODE_EDGE) { "TGA size ${width}x$height" }
        val kind = type and 7
        val rle = type and 8 != 0
        require(kind in 1..3) { "TGA type $type is not supported" }
        val alphaBits = descriptor and 15

        var pos = HEADER + idLength
        val palette = if (mapType == 1) {
            val entry = (mapDepth + 7) / 8
            IntArray(mapFirst + mapLength).also { map ->
                for (i in 0 until mapLength) map[mapFirst + i] = color(bytes, pos + i * entry, mapDepth, alphaBits)
                pos += mapLength * entry
            }
        } else null
        if (kind == 1) requireNotNull(palette) { "Color mapped TGA without a color map" }

        val step = (depth + 7) / 8
        require(step in 1..4) { "TGA pixel depth $depth is not supported" }
        fun pixel(at: Int): Int {
            require(at + step <= bytes.size) { "TGA data ends early" }
            return when (kind) {
                1 -> {
                    val index = if (step == 1) bytes[at].toInt() and 0xFF else RasterDecoder.le16(bytes, at)
                    palette?.getOrElse(index) { 0 } ?: 0
                }
                3 -> (bytes[at].toInt() and 0xFF).let { g -> (if (step == 2) bytes[at + 1].toInt() and 0xFF else 255) shl 24 or (g shl 16) or (g shl 8) or g }
                else -> color(bytes, at, depth, alphaBits)
            }
        }

        val count = width * height
        val linear = IntArray(count)
        var n = 0
        if (rle) {
            while (n < count) {
                require(pos < bytes.size) { "TGA data ends early" }
                val head = bytes[pos++].toInt() and 0xFF
                val run = (head and 0x7F) + 1
                if (head and 0x80 != 0) {
                    val c = pixel(pos)
                    pos += step
                    for (k in 0 until minOf(run, count - n)) linear[n++] = c
                } else {
                    for (k in 0 until minOf(run, count - n)) {
                        linear[n++] = pixel(pos)
                        pos += step
                    }
                }
            }
        } else {
            while (n < count) {
                linear[n++] = pixel(pos)
                pos += step
            }
        }

        val topDown = descriptor and 0x20 != 0
        val rightToLeft = descriptor and 0x10 != 0
        if (topDown && !rightToLeft) return Image(width, height, linear)
        val out = IntArray(count)
        for (y in 0 until height) {
            val sy = if (topDown) y else height - 1 - y
            for (x in 0 until width) out[y * width + x] = linear[sy * width + if (rightToLeft) width - 1 - x else x]
        }
        return Image(width, height, out)
    }

    private fun color(bytes: ByteArray, at: Int, depth: Int, alphaBits: Int): Int = when (depth) {
        15, 16 -> {
            val v = RasterDecoder.le16(bytes, at)
            fun five(shift: Int) = (v shr shift and 31).let { (it shl 3) or (it shr 2) }
            val a = if (depth == 16 && alphaBits >= 1 && v and 0x8000 == 0) 0 else 255
            (a shl 24) or (five(10) shl 16) or (five(5) shl 8) or five(0)
        }
        24 -> 0xFF000000.toInt() or (bytes[at + 2].toInt() and 0xFF shl 16) or (bytes[at + 1].toInt() and 0xFF shl 8) or (bytes[at].toInt() and 0xFF)
        32 -> {
            val a = if (alphaBits > 0) bytes[at + 3].toInt() and 0xFF else 255
            (a shl 24) or (bytes[at + 2].toInt() and 0xFF shl 16) or (bytes[at + 1].toInt() and 0xFF shl 8) or (bytes[at].toInt() and 0xFF)
        }
        8 -> (bytes[at].toInt() and 0xFF).let { g -> 0xFF000000.toInt() or (g shl 16) or (g shl 8) or g }
        else -> throw IllegalArgumentException("TGA color depth $depth is not supported")
    }
}
