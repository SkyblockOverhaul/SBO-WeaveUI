package net.sbo.weaveui.fabric.image

import java.io.ByteArrayInputStream
import javax.imageio.ImageIO

/**
 * Turns the bytes of a raster image into full ARGB frames. The format comes from the first bytes, not from the file name.
 * Only TGA has no signature, so it needs the `.tga` name.
 * - PNG, JPEG and BMP: the JDK reader (ImageIO)
 * - APNG: [ApngDecoder], frames composited like a browser
 * - GIF: [GifDecoder], frames composited like a browser
 * - TGA: [TgaDecoder]
 * - WebP: [WebpDecoder], lossy, lossless, alpha and animation
 * Uses no Minecraft classes, so it can be unit-tested. Images with an edge above [MAX_EDGE] are scaled down.
 */
internal object RasterDecoder {
    enum class Format { PNG, APNG, JPEG, BMP, GIF, TGA, WEBP }

    /** Decoded frames, each [width]x[height] ARGB with straight alpha. A still image has one frame. */
    class Decoded(val width: Int, val height: Int, val frames: List<IntArray>, val timing: GifDecoder.Timing)

    /** Bigger images are scaled down to this edge. Minecraft textures above it are slow or fail on some GPUs. */
    const val MAX_EDGE = 4096

    /** Every name WeaveUI can load from a folder, SVG included. */
    val EXTENSIONS = setOf("png", "apng", "jpg", "jpeg", "bmp", "gif", "tga", "webp", "svg")

    fun sniff(bytes: ByteArray, name: String): Format? = when {
        starts(bytes, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) -> if (ApngDecoder.isAnimated(bytes)) Format.APNG else Format.PNG
        starts(bytes, 0xFF, 0xD8, 0xFF) -> Format.JPEG
        starts(bytes, 'B'.code, 'M'.code) -> Format.BMP
        starts(bytes, 'G'.code, 'I'.code, 'F'.code, '8'.code) -> Format.GIF
        starts(bytes, 'R'.code, 'I'.code, 'F'.code, 'F'.code) && bytes.size >= 12 &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() && bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte() -> Format.WEBP
        name.endsWith(".tga", ignoreCase = true) -> Format.TGA
        else -> null
    }

    private fun starts(bytes: ByteArray, vararg sig: Int): Boolean {
        if (bytes.size < sig.size) return false
        for (i in sig.indices) if (bytes[i].toInt() and 0xFF != sig[i]) return false
        return true
    }

    /** The size from the header without decoding, or `null` when the header does not say it. */
    fun size(bytes: ByteArray, format: Format): Pair<Int, Int>? {
        val size = when (format) {
            Format.PNG, Format.APNG -> if (bytes.size >= 24) be32(bytes, 16) to be32(bytes, 20) else null
            Format.GIF -> GifDecoder.screenSize(bytes)
            Format.BMP -> bmpSize(bytes)
            Format.JPEG -> jpegSize(bytes)
            Format.TGA -> if (bytes.size >= 18) le16(bytes, 12) to le16(bytes, 14) else null
            Format.WEBP -> WebpDecoder.size(bytes)
        } ?: return null
        if (size.first <= 0 || size.second <= 0) return null
        return fit(size.first, size.second)
    }

    /** The shown size: [width] and [height] scaled down to [MAX_EDGE] with the same ratio. */
    fun fit(width: Int, height: Int): Pair<Int, Int> {
        val edge = maxOf(width, height)
        if (edge <= MAX_EDGE) return width to height
        val scale = MAX_EDGE.toDouble() / edge
        return maxOf(1, (width * scale).toInt()) to maxOf(1, (height * scale).toInt())
    }

    /** Decodes every frame. [maxTotalPixels] cuts long animations, [onTruncated] gets the number of kept frames. */
    fun decode(bytes: ByteArray, format: Format, maxTotalPixels: Long = GifDecoder.MAX_TOTAL_PIXELS, onTruncated: (Int) -> Unit = {}): Decoded {
        val raw = when (format) {
            Format.PNG, Format.JPEG, Format.BMP -> still(bytes, format)
            Format.APNG -> ApngDecoder.decode(bytes, maxTotalPixels, onTruncated)
            Format.GIF -> GifDecoder.decode(ByteArrayInputStream(bytes), maxTotalPixels, onTruncated).let { gif ->
                Decoded(gif.width, gif.height, gif.frames.map { it.argb }, gif.timing)
            }
            Format.TGA -> TgaDecoder.decode(bytes).let { Decoded(it.width, it.height, listOf(it.argb), STILL) }
            Format.WEBP -> WebpDecoder.decode(bytes, maxTotalPixels, onTruncated)
        }
        val (w, h) = fit(raw.width, raw.height)
        if (w == raw.width && h == raw.height) return raw
        return Decoded(w, h, raw.frames.map { shrink(it, raw.width, raw.height, w, h) }, raw.timing)
    }

    /** Timing of a still image: one frame that never changes. */
    val STILL = GifDecoder.Timing(intArrayOf(0), 1)

    private fun still(bytes: ByteArray, format: Format): Decoded {
        val img = ImageIO.read(ByteArrayInputStream(bytes)) ?: throw IllegalArgumentException("cannot read $format image")
        require(img.width in 1..MAX_DECODE_EDGE && img.height in 1..MAX_DECODE_EDGE) { "$format image too large (${img.width}x${img.height})" }
        return Decoded(img.width, img.height, listOf(img.getRGB(0, 0, img.width, img.height, null, 0, img.width)), STILL)
    }

    /** Images above this edge are refused before decoding, the pixels alone would take too much memory. */
    const val MAX_DECODE_EDGE = 16384

    /** Images with more pixels are refused. A small file can claim a huge size, and the pixels alone would fill the memory. */
    const val MAX_DECODE_PIXELS = 1L shl 25

    /** Refuses sizes outside 1 to [MAX_DECODE_EDGE] on each edge or above [MAX_DECODE_PIXELS] in total. */
    fun checkArea(width: Int, height: Int) {
        require(width in 1..MAX_DECODE_EDGE && height in 1..MAX_DECODE_EDGE && width.toLong() * height <= MAX_DECODE_PIXELS) {
            "image size ${width}x$height is not supported"
        }
    }

    /**
     * Box filter from [sw]x[sh] to the smaller [dw]x[dh]. Colors are weighted by alpha, so transparent pixels do not darken edges.
     */
    fun shrink(src: IntArray, sw: Int, sh: Int, dw: Int, dh: Int): IntArray {
        val out = IntArray(dw * dh)
        for (y in 0 until dh) {
            val y0 = y * sh / dh
            val y1 = maxOf(y0 + 1, (y + 1) * sh / dh)
            for (x in 0 until dw) {
                val x0 = x * sw / dw
                val x1 = maxOf(x0 + 1, (x + 1) * sw / dw)
                var a = 0L; var r = 0L; var g = 0L; var b = 0L
                for (sy in y0 until y1) {
                    var i = sy * sw + x0
                    for (sx in x0 until x1) {
                        val c = src[i++]
                        val ca = (c ushr 24).toLong()
                        a += ca
                        r += (c shr 16 and 0xFF) * ca
                        g += (c shr 8 and 0xFF) * ca
                        b += (c and 0xFF) * ca
                    }
                }
                val n = ((y1 - y0) * (x1 - x0)).toLong()
                out[y * dw + x] = if (a == 0L) 0 else
                    ((a / n).toInt() shl 24) or ((r / a).toInt() shl 16) or ((g / a).toInt() shl 8) or (b / a).toInt()
            }
        }
        return out
    }

    private fun bmpSize(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < 26) return null
        val header = le32(bytes, 14)
        return if (header == 12) le16(bytes, 18) to le16(bytes, 20)
        else if (bytes.size >= 26) le32(bytes, 18) to kotlin.math.abs(le32(bytes, 22)) else null
    }

    /** Walks the JPEG markers to the first start of frame. */
    private fun jpegSize(bytes: ByteArray): Pair<Int, Int>? {
        var i = 2
        while (i + 9 < bytes.size) {
            if (bytes[i].toInt() and 0xFF != 0xFF) return null
            val marker = bytes[i + 1].toInt() and 0xFF
            if (marker == 0xFF) { i++; continue }
            if (marker == 0xD8 || marker in 0xD0..0xD7 || marker == 0x01) { i += 2; continue }
            val length = be16(bytes, i + 2)
            val frame = marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC
            if (frame) return be16(bytes, i + 7) to be16(bytes, i + 5)
            i += 2 + length
        }
        return null
    }

    fun be32(b: ByteArray, i: Int) =
        (b[i].toInt() and 0xFF shl 24) or (b[i + 1].toInt() and 0xFF shl 16) or (b[i + 2].toInt() and 0xFF shl 8) or (b[i + 3].toInt() and 0xFF)

    fun be16(b: ByteArray, i: Int) = (b[i].toInt() and 0xFF shl 8) or (b[i + 1].toInt() and 0xFF)

    fun le16(b: ByteArray, i: Int) = (b[i].toInt() and 0xFF) or (b[i + 1].toInt() and 0xFF shl 8)

    fun le32(b: ByteArray, i: Int) = le16(b, i) or (le16(b, i + 2) shl 16)
}
