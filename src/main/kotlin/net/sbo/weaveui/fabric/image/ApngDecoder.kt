package net.sbo.weaveui.fabric.image

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import javax.imageio.ImageIO

/**
 * Decodes animated PNGs (APNG). Each frame is rebuilt as a small plain PNG (its own IHDR, the shared PLTE and tRNS and its
 * image data) and read with the JDK PNG reader. Frames are then composited like a browser: offsets, `blend_op` (source or over)
 * and `dispose_op` (none, background or previous) are applied, so every frame is a complete image.
 * A default image without its own frame control is not part of the animation and is skipped, like the spec says.
 */
internal object ApngDecoder {
    private const val SIGNATURE_SIZE = 8
    private const val MIN_DELAY_MS = 20
    private const val DEFAULT_DELAY_MS = 100

    private class Chunk(val type: String, val start: Int, val length: Int)

    private class Frame(
        val width: Int, val height: Int, val x: Int, val y: Int, val delayMs: Int, val dispose: Int, val blend: Int,
        val data: ByteArrayOutputStream = ByteArrayOutputStream(),
    )

    /** True when the PNG has an animation control chunk before its image data. */
    fun isAnimated(bytes: ByteArray): Boolean {
        for (c in chunks(bytes)) {
            if (c.type == "acTL") return true
            if (c.type == "IDAT") return false
        }
        return false
    }

    private fun chunks(bytes: ByteArray): Sequence<Chunk> = sequence {
        var i = SIGNATURE_SIZE
        while (i + 8 <= bytes.size) {
            val length = RasterDecoder.be32(bytes, i)
            if (length < 0 || i + 12L + length > bytes.size) break
            val type = String(bytes, i + 4, 4, Charsets.US_ASCII)
            yield(Chunk(type, i + 8, length))
            if (type == "IEND") break
            i += 12 + length
        }
    }

    fun decode(bytes: ByteArray, maxTotalPixels: Long, onTruncated: (Int) -> Unit): RasterDecoder.Decoded {
        var ihdr: Chunk? = null
        val shared = ArrayList<Chunk>()
        val frames = ArrayList<Frame>()
        var plays = 1
        var current: Frame? = null
        for (c in chunks(bytes)) when (c.type) {
            "IHDR" -> ihdr = c
            "PLTE", "tRNS" -> if (frames.isEmpty() && current == null) shared += c
            "acTL" -> plays = RasterDecoder.be32(bytes, c.start + 4).let { if (it == 0) 0 else it }
            "fcTL" -> {
                current?.let { frames += it }
                current = frameControl(bytes, c.start)
            }
            "IDAT" -> current?.data?.write(bytes, c.start, c.length)
            "fdAT" -> current?.data?.write(bytes, c.start + 4, c.length - 4)
        }
        current?.let { frames += it }
        val header = requireNotNull(ihdr) { "APNG without IHDR" }
        val width = RasterDecoder.be32(bytes, header.start)
        val height = RasterDecoder.be32(bytes, header.start + 4)
        require(width in 1..4096 && height in 1..4096) { "APNG too large (${width}x$height)" }
        require(frames.isNotEmpty()) { "APNG has no frames" }

        val canvas = IntArray(width * height)
        val out = ArrayList<IntArray>()
        val delays = ArrayList<Int>()
        for ((index, f) in frames.withIndex()) {
            if ((out.size + 1L) * width * height > maxTotalPixels) {
                onTruncated(out.size)
                break
            }
            val argb = frame(bytes, header, shared, f)
            val previous = if (f.dispose == DISPOSE_PREVIOUS && index > 0) region(canvas, width, f) else null
            draw(canvas, width, height, f, argb)
            out += canvas.copyOf()
            delays += f.delayMs
            when {
                f.dispose == DISPOSE_BACKGROUND || f.dispose == DISPOSE_PREVIOUS && index == 0 -> clear(canvas, width, height, f)
                previous != null -> restore(canvas, width, f, previous)
            }
        }
        return RasterDecoder.Decoded(width, height, out, GifDecoder.Timing(delays.toIntArray(), plays))
    }

    private const val DISPOSE_BACKGROUND = 1
    private const val DISPOSE_PREVIOUS = 2
    private const val BLEND_OVER = 1

    private fun frameControl(bytes: ByteArray, at: Int): Frame {
        val num = RasterDecoder.be16(bytes, at + 20)
        val den = RasterDecoder.be16(bytes, at + 22).let { if (it == 0) 100 else it }
        val ms = num * 1000 / den
        return Frame(
            width = RasterDecoder.be32(bytes, at + 4), height = RasterDecoder.be32(bytes, at + 8),
            x = RasterDecoder.be32(bytes, at + 12), y = RasterDecoder.be32(bytes, at + 16),
            delayMs = if (ms < MIN_DELAY_MS) DEFAULT_DELAY_MS else ms,
            dispose = bytes[at + 24].toInt() and 0xFF, blend = bytes[at + 25].toInt() and 0xFF,
        )
    }

    /** Builds a plain PNG for one frame and reads it. */
    private fun frame(bytes: ByteArray, ihdr: Chunk, shared: List<Chunk>, f: Frame): IntArray {
        require(f.width > 0 && f.height > 0) { "APNG frame without size" }
        val png = ByteArrayOutputStream()
        png.write(bytes, 0, SIGNATURE_SIZE)
        val header = bytes.copyOfRange(ihdr.start, ihdr.start + ihdr.length)
        put32(header, 0, f.width)
        put32(header, 4, f.height)
        chunk(png, "IHDR", header, 0, header.size)
        for (c in shared) chunk(png, c.type, bytes, c.start, c.length)
        val data = f.data.toByteArray()
        chunk(png, "IDAT", data, 0, data.size)
        chunk(png, "IEND", ByteArray(0), 0, 0)
        val img = ImageIO.read(ByteArrayInputStream(png.toByteArray())) ?: throw IllegalArgumentException("cannot read APNG frame")
        return img.getRGB(0, 0, img.width, img.height, null, 0, img.width)
    }

    private fun chunk(out: ByteArrayOutputStream, type: String, data: ByteArray, start: Int, length: Int) {
        val head = ByteArray(8)
        put32(head, 0, length)
        val name = type.toByteArray(Charsets.US_ASCII)
        name.copyInto(head, 4)
        out.write(head)
        out.write(data, start, length)
        val crc = CRC32()
        crc.update(name)
        crc.update(data, start, length)
        val tail = ByteArray(4)
        put32(tail, 0, crc.value.toInt())
        out.write(tail)
    }

    private fun put32(b: ByteArray, i: Int, v: Int) {
        b[i] = (v ushr 24).toByte(); b[i + 1] = (v ushr 16).toByte(); b[i + 2] = (v ushr 8).toByte(); b[i + 3] = v.toByte()
    }

    private fun draw(canvas: IntArray, width: Int, height: Int, f: Frame, argb: IntArray) {
        for (y in 0 until f.height) {
            val cy = f.y + y
            if (cy !in 0 until height) continue
            for (x in 0 until f.width) {
                val cx = f.x + x
                if (cx !in 0 until width) continue
                val src = argb[y * f.width + x]
                val i = cy * width + cx
                canvas[i] = if (f.blend == BLEND_OVER) over(src, canvas[i]) else src
            }
        }
    }

    /** Straight alpha source over destination. */
    private fun over(src: Int, dst: Int): Int {
        val sa = src ushr 24
        if (sa == 255) return src
        if (sa == 0) return dst
        val da = dst ushr 24
        val outA = sa + da * (255 - sa) / 255
        if (outA == 0) return 0
        fun channel(shift: Int): Int {
            val s = src shr shift and 0xFF
            val d = dst shr shift and 0xFF
            return (s * sa + d * da * (255 - sa) / 255) / outA
        }
        return (outA shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

    private fun region(canvas: IntArray, width: Int, f: Frame): IntArray {
        val out = IntArray(f.width * f.height)
        for (y in 0 until f.height) for (x in 0 until f.width) {
            val i = (f.y + y) * width + f.x + x
            if (f.x + x < width && i in canvas.indices) out[y * f.width + x] = canvas[i]
        }
        return out
    }

    private fun restore(canvas: IntArray, width: Int, f: Frame, saved: IntArray) {
        for (y in 0 until f.height) for (x in 0 until f.width) {
            val i = (f.y + y) * width + f.x + x
            if (f.x + x < width && i in canvas.indices) canvas[i] = saved[y * f.width + x]
        }
    }

    private fun clear(canvas: IntArray, width: Int, height: Int, f: Frame) {
        for (y in maxOf(f.y, 0) until minOf(f.y + f.height, height)) {
            canvas.fill(0, y * width + maxOf(f.x, 0), y * width + minOf(f.x + f.width, width))
        }
    }
}
