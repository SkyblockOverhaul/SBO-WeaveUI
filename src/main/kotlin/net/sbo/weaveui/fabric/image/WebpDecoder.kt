package net.sbo.weaveui.fabric.image

/**
 * Reads WebP files: simple lossy (`VP8 `), simple lossless (`VP8L`) and extended (`VP8X`) with alpha and animation.
 * Animated frames are composited like libwebp shows them: the canvas starts transparent, frames blend with straight alpha
 * or replace their area, and a frame disposed to background clears its area before the next one.
 * The background color of the `ANIM` chunk is ignored, as browsers do.
 */
internal object WebpDecoder {
    private const val HEADER = 12
    private const val FLAG_ANIMATION = 0x02
    private const val MIN_DELAY_MS = 20
    private const val DEFAULT_DELAY_MS = 100

    private class Chunk(val type: String, val start: Int, val end: Int)

    private fun chunks(bytes: ByteArray, from: Int, to: Int): List<Chunk> {
        val out = ArrayList<Chunk>()
        var i = from
        while (i + 8 <= to) {
            val type = String(bytes, i, 4, Charsets.US_ASCII)
            val size = RasterDecoder.le32(bytes, i + 4)
            require(size >= 0 && i + 8L + size <= to) { "WebP chunk $type is cut off" }
            out += Chunk(type, i + 8, i + 8 + size)
            i += 8 + size + (size and 1)
        }
        return out
    }

    private fun end(bytes: ByteArray): Int {
        val size = RasterDecoder.le32(bytes, 4)
        return if (size < 0) bytes.size else minOf(bytes.size.toLong(), 8L + size).toInt()
    }

    private fun le24(b: ByteArray, i: Int) = RasterDecoder.le16(b, i) or (b[i + 2].toInt() and 0xFF shl 16)

    /** The canvas size from the first chunk, or `null` when the header is incomplete. */
    fun size(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < HEADER + 8) return null
        val type = String(bytes, HEADER, 4, Charsets.US_ASCII)
        val start = HEADER + 8
        val end = minOf(bytes.size, start + RasterDecoder.le32(bytes, HEADER + 4).coerceAtLeast(0))
        return when (type) {
            "VP8X" -> if (end - start >= 10) le24(bytes, start + 4) + 1 to le24(bytes, start + 7) + 1 else null
            "VP8 " -> Vp8Decoder.size(bytes, start, end)
            "VP8L" -> Vp8lDecoder.size(bytes, start, end)
            else -> null
        }
    }

    /** Decodes every frame. Broken data ends in an [IllegalArgumentException]. */
    fun decode(bytes: ByteArray, maxTotalPixels: Long, onTruncated: (Int) -> Unit): RasterDecoder.Decoded = try {
        decodeChecked(bytes, maxTotalPixels, onTruncated)
    } catch (e: IndexOutOfBoundsException) {
        throw IllegalArgumentException("WebP data is broken", e)
    }

    private fun decodeChecked(bytes: ByteArray, maxTotalPixels: Long, onTruncated: (Int) -> Unit): RasterDecoder.Decoded {
        val all = chunks(bytes, HEADER, end(bytes))
        val first = requireNotNull(all.firstOrNull()) { "WebP without chunks" }
        if (first.type != "VP8X") {
            val image = still(bytes, all, 0)
            return RasterDecoder.Decoded(image.width, image.height, listOf(image.argb), RasterDecoder.STILL)
        }
        require(first.end - first.start >= 10) { "WebP VP8X chunk too short" }
        val flags = bytes[first.start].toInt() and 0xFF
        val width = le24(bytes, first.start + 4) + 1
        val height = le24(bytes, first.start + 7) + 1
        RasterDecoder.checkArea(width, height)
        if (flags and FLAG_ANIMATION == 0) {
            val image = still(bytes, all, 1)
            return RasterDecoder.Decoded(image.width, image.height, listOf(image.argb), RasterDecoder.STILL)
        }
        return animation(bytes, all, width, height, maxTotalPixels, onTruncated)
    }

    private class Frame(val width: Int, val height: Int, val argb: IntArray)

    /** Decodes the first image in [list] from [from] on: an optional `ALPH` followed by `VP8 ` or `VP8L`. */
    private fun still(bytes: ByteArray, list: List<Chunk>, from: Int): Frame {
        var alph: Chunk? = null
        for (i in from until list.size) {
            val c = list[i]
            when (c.type) {
                "ALPH" -> if (alph == null) alph = c
                "VP8L" -> return Vp8lDecoder.decode(bytes, c.start, c.end).let { Frame(it.width, it.height, it.argb) }
                "VP8 " -> {
                    val (w, h) = requireNotNull(Vp8Decoder.size(bytes, c.start, c.end)) { "WebP VP8 header broken" }
                    val alpha = alph?.let { alpha(bytes, it, w, h) }
                    return Vp8Decoder.decode(bytes, c.start, c.end, alpha).let { Frame(it.width, it.height, it.argb) }
                }
            }
        }
        throw IllegalArgumentException("WebP without image data")
    }

    /** Decodes an `ALPH` chunk into one byte per pixel. */
    private fun alpha(bytes: ByteArray, c: Chunk, width: Int, height: Int): ByteArray {
        require(c.end - c.start > 1) { "WebP alpha chunk empty" }
        val head = bytes[c.start].toInt() and 0xFF
        val method = head and 3
        val filter = head shr 2 and 3
        require(method <= 1 && head shr 6 == 0) { "WebP alpha header unknown" }
        val out = ByteArray(width * height)
        if (method == 0) {
            require(c.end - c.start - 1 >= out.size) { "WebP alpha data too short" }
            System.arraycopy(bytes, c.start + 1, out, 0, out.size)
        } else {
            Vp8lDecoder.decodeAlpha(bytes, c.start + 1, c.end, width, height, out)
        }
        if (filter != 0) unfilter(out, width, height, filter)
        return out
    }

    private fun unfilter(a: ByteArray, width: Int, height: Int, filter: Int) {
        for (y in 0 until height) {
            val row = y * width
            if (y == 0) {
                for (x in 1 until width) a[x] = (a[x] + a[x - 1]).toByte()
                continue
            }
            val up = row - width
            when (filter) {
                1 -> {
                    a[row] = (a[row] + a[up]).toByte()
                    for (x in 1 until width) a[row + x] = (a[row + x] + a[row + x - 1]).toByte()
                }
                2 -> for (x in 0 until width) a[row + x] = (a[row + x] + a[up + x]).toByte()
                else -> {
                    a[row] = (a[row] + a[up]).toByte()
                    for (x in 1 until width) {
                        val left = a[row + x - 1].toInt() and 0xFF
                        val top = a[up + x].toInt() and 0xFF
                        val topLeft = a[up + x - 1].toInt() and 0xFF
                        val pred = (left + top - topLeft).coerceIn(0, 255)
                        a[row + x] = (a[row + x] + pred).toByte()
                    }
                }
            }
        }
    }

    private fun animation(
        bytes: ByteArray, all: List<Chunk>, width: Int, height: Int, maxTotalPixels: Long, onTruncated: (Int) -> Unit,
    ): RasterDecoder.Decoded {
        var plays = 0
        val canvas = IntArray(width * height)
        val out = ArrayList<IntArray>()
        val delays = ArrayList<Int>()
        var clear: IntArray? = null
        for (c in all) {
            if (c.type == "ANIM" && c.end - c.start >= 6) plays = RasterDecoder.le16(bytes, c.start + 4)
            if (c.type != "ANMF") continue
            require(c.end - c.start >= 16) { "WebP frame header too short" }
            if ((out.size + 1L) * width * height > maxTotalPixels) {
                onTruncated(out.size)
                break
            }
            val x = le24(bytes, c.start) * 2
            val y = le24(bytes, c.start + 3) * 2
            val fw = le24(bytes, c.start + 6) + 1
            val fh = le24(bytes, c.start + 9) + 1
            val duration = le24(bytes, c.start + 12)
            val flags = bytes[c.start + 15].toInt() and 0xFF
            clear?.let { rect -> for (row in rect[1] until rect[3]) canvas.fill(0, row * width + rect[0], row * width + rect[2]) }
            val frame = still(bytes, chunks(bytes, c.start + 16, c.end), 0)
            require(frame.width == fw && frame.height == fh) { "WebP frame size does not match its header" }
            val blend = flags and 2 == 0
            for (fy in 0 until fh) {
                val cy = y + fy
                if (cy >= height) break
                for (fx in 0 until fw) {
                    val cx = x + fx
                    if (cx >= width) break
                    val i = cy * width + cx
                    val src = frame.argb[fy * fw + fx]
                    canvas[i] = if (blend) over(src, canvas[i]) else src
                }
            }
            out += canvas.copyOf()
            delays += if (duration < MIN_DELAY_MS) DEFAULT_DELAY_MS else duration
            clear = if (flags and 1 != 0) intArrayOf(x, y, minOf(x + fw, width), minOf(y + fh, height)) else null
        }
        require(out.isNotEmpty()) { "WebP animation without frames" }
        return RasterDecoder.Decoded(width, height, out, GifDecoder.Timing(delays.toIntArray(), plays))
    }

    /** Straight alpha blend with the integer math of libwebp. A transparent destination keeps the source exactly. */
    private fun over(src: Int, dst: Int): Int {
        val sa = src ushr 24
        if (sa == 0) return dst
        val da = dst ushr 24
        if (sa == 255 || da == 0) return src
        val dstFactor = da * (256 - sa) shr 8
        val alpha = sa + dstFactor
        val scale = (1 shl 24) / alpha
        fun channel(shift: Int): Int {
            val blended = (src ushr shift and 0xFF) * sa + (dst ushr shift and 0xFF) * dstFactor
            return ((blended.toLong() * scale) ushr 24).toInt() and 0xFF
        }
        return (alpha shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }
}
