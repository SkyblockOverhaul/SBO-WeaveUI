package net.sbo.weaveui.fabric.image

/**
 * Decodes the lossless WebP bitstream (VP8L) to ARGB pixels with straight alpha.
 * Written after the WebP lossless specification (RFC 9649). The distance table comes from libwebp (BSD license).
 * Covers all four transforms, the color cache and meta prefix codes.
 * [decodeAlpha] reads the headerless stream inside an `ALPH` chunk. Its alpha values are the green channel.
 */
internal object Vp8lDecoder {
    class Image(val width: Int, val height: Int, val argb: IntArray)

    private const val SIGNATURE = 0x2F
    private const val NUM_LITERALS = 256
    private const val NUM_LENGTHS = 24
    private const val NUM_DISTANCES = 40
    private const val MAX_CACHE_BITS = 11
    private const val ROOT_BITS = 8
    private const val MAX_CODE_LENGTH = 15
    private const val BLACK = 0xFF000000.toInt()
    private const val CACHE_MULTIPLIER = 0x1E35A7BD

    private val CODE_LENGTH_ORDER = intArrayOf(17, 18, 0, 1, 2, 3, 4, 5, 16, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15)

    private val CODE_TO_PLANE = intArrayOf(
        0x18, 0x07, 0x17, 0x19, 0x28, 0x06, 0x27, 0x29, 0x16, 0x1a, 0x26, 0x2a, 0x38, 0x05, 0x37, 0x39, 0x15, 0x1b, 0x36, 0x3a,
        0x25, 0x2b, 0x48, 0x04, 0x47, 0x49, 0x14, 0x1c, 0x35, 0x3b, 0x46, 0x4a, 0x24, 0x2c, 0x58, 0x45, 0x4b, 0x34, 0x3c, 0x03,
        0x57, 0x59, 0x13, 0x1d, 0x56, 0x5a, 0x23, 0x2d, 0x44, 0x4c, 0x55, 0x5b, 0x33, 0x3d, 0x68, 0x02, 0x67, 0x69, 0x12, 0x1e,
        0x66, 0x6a, 0x22, 0x2e, 0x54, 0x5c, 0x43, 0x4d, 0x65, 0x6b, 0x32, 0x3e, 0x78, 0x01, 0x77, 0x79, 0x53, 0x5d, 0x11, 0x1f,
        0x64, 0x6c, 0x42, 0x4e, 0x76, 0x7a, 0x21, 0x2f, 0x75, 0x7b, 0x31, 0x3f, 0x63, 0x6d, 0x52, 0x5e, 0x00, 0x74, 0x7c, 0x41,
        0x4f, 0x10, 0x20, 0x62, 0x6e, 0x30, 0x73, 0x7d, 0x51, 0x5f, 0x40, 0x72, 0x7e, 0x61, 0x6f, 0x50, 0x71, 0x7f, 0x60, 0x70,
    )

    /** Reads the header of a `VP8L` chunk payload: width and height. */
    fun size(bytes: ByteArray, start: Int, end: Int): Pair<Int, Int>? {
        if (end - start < 5 || bytes[start].toInt() and 0xFF != SIGNATURE) return null
        val bits = RasterDecoder.le32(bytes, start + 1)
        return (bits and 0x3FFF) + 1 to (bits ushr 14 and 0x3FFF) + 1
    }

    fun decode(bytes: ByteArray, start: Int, end: Int): Image {
        require(end - start >= 5 && bytes[start].toInt() and 0xFF == SIGNATURE) { "VP8L signature missing" }
        val br = BitReader(bytes, start + 1, end)
        val width = br.read(14) + 1
        val height = br.read(14) + 1
        br.read(1)
        require(br.read(3) == 0) { "VP8L version is not 0" }
        RasterDecoder.checkArea(width, height)
        return Image(width, height, imageStream(br, width, height))
    }

    /** Decodes the alpha plane of an `ALPH` chunk with lossless compression into [out]. */
    fun decodeAlpha(bytes: ByteArray, start: Int, end: Int, width: Int, height: Int, out: ByteArray) {
        val argb = imageStream(BitReader(bytes, start, end), width, height)
        for (i in 0 until width * height) out[i] = (argb[i] ushr 8).toByte()
    }

    private class Transform(val type: Int, val xsize: Int, val bits: Int, val data: IntArray)

    private fun imageStream(br: BitReader, width: Int, height: Int): IntArray {
        val transforms = ArrayList<Transform>(4)
        var xsize = width
        var seen = 0
        while (br.read(1) == 1) {
            val type = br.read(2)
            require(seen and (1 shl type) == 0) { "VP8L transform $type repeats" }
            seen = seen or (1 shl type)
            when (type) {
                PREDICTOR, CROSS_COLOR -> {
                    val bits = br.read(3) + 2
                    val data = entropyImage(br, subSize(xsize, bits), subSize(height, bits))
                    transforms += Transform(type, xsize, bits, data)
                }
                SUBTRACT_GREEN -> transforms += Transform(type, xsize, 0, IntArray(0))
                else -> {
                    val colors = br.read(8) + 1
                    val bits = when {
                        colors > 16 -> 0
                        colors > 4 -> 1
                        colors > 2 -> 2
                        else -> 3
                    }
                    val raw = entropyImage(br, colors, 1)
                    val palette = IntArray(NUM_LITERALS)
                    var prev = 0
                    for (i in 0 until colors) {
                        prev = addPixels(prev, raw[i])
                        palette[i] = prev
                    }
                    transforms += Transform(type, xsize, bits, palette)
                    xsize = subSize(xsize, bits)
                }
            }
        }
        val pixels = spatialImage(br, xsize, height, true)
        var data = pixels
        for (i in transforms.indices.reversed()) data = inverse(transforms[i], data, height)
        return data
    }

    private const val PREDICTOR = 0
    private const val CROSS_COLOR = 1
    private const val SUBTRACT_GREEN = 2

    private fun subSize(size: Int, bits: Int) = (size + (1 shl bits) - 1) shr bits

    private fun entropyImage(br: BitReader, width: Int, height: Int) = spatialImage(br, width, height, false)

    /** One group of five prefix codes: green with lengths and cache, red, blue, alpha and distance. */
    private class Group(val green: Huffman, val red: Huffman, val blue: Huffman, val alpha: Huffman, val dist: Huffman)

    private fun spatialImage(br: BitReader, width: Int, height: Int, main: Boolean): IntArray {
        var cacheBits = 0
        if (br.read(1) == 1) {
            cacheBits = br.read(4)
            require(cacheBits in 1..MAX_CACHE_BITS) { "VP8L color cache bits $cacheBits" }
        }
        var metaBits = 0
        var meta: IntArray? = null
        var metaWidth = 0
        var groupCount = 1
        if (main && br.read(1) == 1) {
            metaBits = br.read(3) + 2
            metaWidth = subSize(width, metaBits)
            val image = entropyImage(br, metaWidth, subSize(height, metaBits))
            var max = 0
            for (i in image.indices) {
                val g = image[i] ushr 8 and 0xFFFF
                image[i] = g
                if (g > max) max = g
            }
            meta = image
            groupCount = max + 1
        }
        val cacheSize = if (cacheBits > 0) 1 shl cacheBits else 0
        val lengths = IntArray(NUM_LITERALS + NUM_LENGTHS + cacheSize)
        val groups = Array(groupCount) {
            Group(
                readCode(br, NUM_LITERALS + NUM_LENGTHS + cacheSize, lengths),
                readCode(br, NUM_LITERALS, lengths),
                readCode(br, NUM_LITERALS, lengths),
                readCode(br, NUM_LITERALS, lengths),
                readCode(br, NUM_DISTANCES, lengths),
            )
        }
        val cache = if (cacheBits > 0) IntArray(cacheSize) else null
        val cacheShift = 32 - cacheBits
        val total = width * height
        val out = IntArray(total)
        val metaMask = (1 shl metaBits) - 1
        var group = groups[0]
        var pos = 0
        var cached = 0
        var x = 0
        var y = 0
        var lookup = true
        while (pos < total) {
            if (meta != null && (lookup || x and metaMask == 0)) {
                group = groups[meta[(y shr metaBits) * metaWidth + (x shr metaBits)]]
                lookup = false
            }
            val code = group.green.decode(br)
            var advance = 1
            if (code < NUM_LITERALS) {
                val red = group.red.decode(br)
                val blue = group.blue.decode(br)
                val alpha = group.alpha.decode(br)
                out[pos] = (alpha shl 24) or (red shl 16) or (code shl 8) or blue
            } else if (code < NUM_LITERALS + NUM_LENGTHS) {
                val length = prefixValue(br, code - NUM_LITERALS)
                val dist = planeDistance(width, prefixValue(br, group.dist.decode(br)))
                require(dist <= pos && pos + length <= total) { "VP8L copy out of range" }
                for (k in pos until pos + length) out[k] = out[k - dist]
                advance = length
                lookup = true
            } else {
                val c = requireNotNull(cache) { "VP8L cache code without cache" }
                out[pos] = c[code - NUM_LITERALS - NUM_LENGTHS]
            }
            pos += advance
            x += advance
            while (x >= width) {
                x -= width
                y++
            }
            if (cache != null) {
                while (cached < pos) {
                    val c = out[cached++]
                    cache[(c * CACHE_MULTIPLIER) ushr cacheShift] = c
                }
            }
            require(!br.overrun) { "VP8L data ends early" }
        }
        return out
    }

    private fun prefixValue(br: BitReader, prefix: Int): Int {
        if (prefix < 4) return prefix + 1
        val extra = (prefix - 2) shr 1
        val offset = (2 + (prefix and 1)) shl extra
        return offset + br.read(extra) + 1
    }

    private fun planeDistance(width: Int, code: Int): Int {
        if (code > CODE_TO_PLANE.size) return code - CODE_TO_PLANE.size
        val d = CODE_TO_PLANE[code - 1]
        val dist = (d shr 4) * width + (8 - (d and 0xF))
        return if (dist >= 1) dist else 1
    }

    private fun readCode(br: BitReader, alphabet: Int, lengths: IntArray): Huffman {
        lengths.fill(0, 0, alphabet)
        if (br.read(1) == 1) {
            val count = br.read(1) + 1
            val first = br.read(if (br.read(1) == 0) 1 else 8)
            require(first < alphabet) { "VP8L symbol out of range" }
            lengths[first] = 1
            if (count == 2) {
                val second = br.read(8)
                require(second < alphabet) { "VP8L symbol out of range" }
                lengths[second] = 1
            }
        } else {
            val codeLengths = IntArray(CODE_LENGTH_ORDER.size)
            val num = br.read(4) + 4
            for (i in 0 until num) codeLengths[CODE_LENGTH_ORDER[i]] = br.read(3)
            val lengthCode = Huffman(codeLengths, codeLengths.size)
            var max = alphabet
            if (br.read(1) == 1) {
                val bits = 2 + 2 * br.read(3)
                max = 2 + br.read(bits)
                require(max <= alphabet) { "VP8L code length count too large" }
            }
            var symbol = 0
            var prev = 8
            while (symbol < alphabet) {
                if (max-- == 0) break
                val len = lengthCode.decode(br)
                if (len < 16) {
                    lengths[symbol++] = len
                    if (len != 0) prev = len
                } else {
                    val repeat = when (len) {
                        16 -> br.read(2) + 3
                        17 -> br.read(3) + 3
                        else -> br.read(7) + 11
                    }
                    require(symbol + repeat <= alphabet) { "VP8L code lengths overflow" }
                    val value = if (len == 16) prev else 0
                    repeat(repeat) { lengths[symbol++] = value }
                }
            }
        }
        require(!br.overrun) { "VP8L data ends early" }
        return Huffman(lengths, alphabet)
    }

    /**
     * A canonical prefix code. Codes up to [ROOT_BITS] long come from one table lookup, longer ones are walked bit by bit.
     * A code with a single symbol takes no bits, like libwebp.
     */
    private class Huffman(lengths: IntArray, alphabet: Int) {
        private val counts = IntArray(MAX_CODE_LENGTH + 1)
        private val symbols: IntArray
        private val table = IntArray(1 shl ROOT_BITS)
        private var single = -1

        init {
            var used = 0
            var last = 0
            for (s in 0 until alphabet) {
                val l = lengths[s]
                if (l > 0) {
                    require(l <= MAX_CODE_LENGTH) { "VP8L code too long" }
                    counts[l]++
                    used++
                    last = s
                }
            }
            require(used > 0) { "VP8L empty prefix code" }
            symbols = IntArray(used)
            if (used == 1) {
                single = last
            } else {
                var left = 1
                for (l in 1..MAX_CODE_LENGTH) {
                    left = (left shl 1) - counts[l]
                    require(left >= 0) { "VP8L prefix code is over subscribed" }
                }
                require(left == 0) { "VP8L prefix code is incomplete" }
                val offs = IntArray(MAX_CODE_LENGTH + 2)
                for (l in 1..MAX_CODE_LENGTH) offs[l + 1] = offs[l] + counts[l]
                for (s in 0 until alphabet) if (lengths[s] > 0) symbols[offs[lengths[s]]++] = s
                table.fill(-1)
                var code = 0
                var index = 0
                for (l in 1..MAX_CODE_LENGTH) {
                    for (k in 0 until counts[l]) {
                        if (l <= ROOT_BITS) {
                            val rev = Integer.reverse(code) ushr (32 - l)
                            val entry = (symbols[index] shl 4) or l
                            var i = rev
                            while (i < table.size) {
                                table[i] = entry
                                i += 1 shl l
                            }
                        }
                        code++
                        index++
                    }
                    code = code shl 1
                }
            }
        }

        fun decode(br: BitReader): Int {
            if (single >= 0) return single
            val entry = table[br.peek(ROOT_BITS)]
            if (entry >= 0) {
                br.skip(entry and 15)
                return entry ushr 4
            }
            var code = 0
            var first = 0
            var index = 0
            for (l in 1..MAX_CODE_LENGTH) {
                code = code or br.read(1)
                val count = counts[l]
                if (code - count < first) return symbols[index + code - first]
                index += count
                first += count
                first = first shl 1
                code = code shl 1
            }
            throw IllegalArgumentException("VP8L bad prefix code")
        }
    }

    /** Reads bits least significant first. Reading past the end gives zero bits and sets [overrun]. */
    private class BitReader(private val bytes: ByteArray, private var pos: Int, private val end: Int) {
        private val available = (end - pos).toLong() * 8
        private var consumed = 0L
        private var buffer = 0L
        private var count = 0

        val overrun get() = consumed > available

        private fun fill() {
            while (count <= 56) {
                if (pos < end) buffer = buffer or ((bytes[pos].toLong() and 0xFF) shl count)
                pos++
                count += 8
            }
        }

        fun peek(n: Int): Int {
            if (count < n) fill()
            return (buffer and ((1L shl n) - 1)).toInt()
        }

        fun skip(n: Int) {
            if (count < n) fill()
            buffer = buffer ushr n
            count -= n
            consumed += n
        }

        fun read(n: Int): Int {
            if (n == 0) return 0
            val v = peek(n)
            skip(n)
            return v
        }
    }

    private fun inverse(t: Transform, data: IntArray, height: Int): IntArray = when (t.type) {
        PREDICTOR -> data.also { predictor(t, it, height) }
        CROSS_COLOR -> data.also { crossColor(t, it, height) }
        SUBTRACT_GREEN -> data.also {
            for (i in it.indices) {
                val p = it[i]
                val g = p ushr 8 and 0xFF
                it[i] = (p and 0xFF00FF00.toInt()) or ((p ushr 16 and 0xFF) + g and 0xFF shl 16) or ((p and 0xFF) + g and 0xFF)
            }
        }
        else -> colorIndexing(t, data, height)
    }

    private fun colorIndexing(t: Transform, data: IntArray, height: Int): IntArray {
        val width = t.xsize
        val palette = t.data
        val bits = t.bits
        if (bits == 0) {
            for (i in data.indices) data[i] = palette.getOrElse(data[i] ushr 8 and 0xFF) { 0 }
            return data
        }
        val packed = subSize(width, bits)
        val bpp = 8 shr bits
        val mask = (1 shl bpp) - 1
        val xMask = (1 shl bits) - 1
        val out = IntArray(width * height)
        for (y in 0 until height) {
            val row = y * packed
            for (x in 0 until width) {
                val p = data[row + (x shr bits)] ushr 8 and 0xFF
                out[y * width + x] = palette.getOrElse(p ushr ((x and xMask) * bpp) and mask) { 0 }
            }
        }
        return out
    }

    private fun predictor(t: Transform, d: IntArray, height: Int) {
        val width = t.xsize
        val tiles = subSize(width, t.bits)
        d[0] = addPixels(d[0], BLACK)
        for (x in 1 until width) d[x] = addPixels(d[x], d[x - 1])
        for (y in 1 until height) {
            val row = y * width
            d[row] = addPixels(d[row], d[row - width])
            val modes = (y shr t.bits) * tiles
            for (x in 1 until width) {
                val i = row + x
                val mode = t.data[modes + (x shr t.bits)] ushr 8 and 0xF
                val l = d[i - 1]
                val top = d[i - width]
                val pred = when (mode) {
                    1 -> l
                    2 -> top
                    3 -> d[i - width + 1]
                    4 -> d[i - width - 1]
                    5 -> avg2(avg2(l, d[i - width + 1]), top)
                    6 -> avg2(l, d[i - width - 1])
                    7 -> avg2(l, top)
                    8 -> avg2(d[i - width - 1], top)
                    9 -> avg2(top, d[i - width + 1])
                    10 -> avg2(avg2(l, d[i - width - 1]), avg2(top, d[i - width + 1]))
                    11 -> select(top, l, d[i - width - 1])
                    12 -> clampFull(l, top, d[i - width - 1])
                    13 -> clampHalf(avg2(l, top), d[i - width - 1])
                    else -> BLACK
                }
                d[i] = addPixels(d[i], pred)
            }
        }
    }

    private fun crossColor(t: Transform, d: IntArray, height: Int) {
        val width = t.xsize
        val tiles = subSize(width, t.bits)
        for (y in 0 until height) {
            val modes = (y shr t.bits) * tiles
            for (x in 0 until width) {
                val m = t.data[modes + (x shr t.bits)]
                val g2r = m.toByte().toInt()
                val g2b = (m shr 8).toByte().toInt()
                val r2b = (m shr 16).toByte().toInt()
                val i = y * width + x
                val p = d[i]
                val green = (p shr 8).toByte().toInt()
                var red = (p shr 16 and 0xFF) + (g2r * green shr 5) and 0xFF
                var blue = (p and 0xFF) + (g2b * green shr 5)
                blue = blue + (r2b * red.toByte().toInt() shr 5) and 0xFF
                d[i] = (p and 0xFF00FF00.toInt()) or (red shl 16) or blue
            }
        }
    }

    private fun addPixels(a: Int, b: Int): Int {
        val ag = (a and 0xFF00FF00.toInt()) + (b and 0xFF00FF00.toInt())
        val rb = (a and 0x00FF00FF) + (b and 0x00FF00FF)
        return (ag and 0xFF00FF00.toInt()) or (rb and 0x00FF00FF)
    }

    private fun avg2(a: Int, b: Int) = (((a xor b) and 0xFEFEFEFE.toInt()) ushr 1) + (a and b)

    private fun select(a: Int, b: Int, c: Int): Int {
        var sum = 0
        for (s in 0..24 step 8) {
            val ca = a ushr s and 0xFF
            val cb = b ushr s and 0xFF
            val cc = c ushr s and 0xFF
            sum += kotlin.math.abs(cb - cc) - kotlin.math.abs(ca - cc)
        }
        return if (sum <= 0) a else b
    }

    private fun clip255(v: Int) = if (v < 0) 0 else if (v > 255) 255 else v

    private fun clampFull(a: Int, b: Int, c: Int): Int {
        var out = 0
        for (s in 0..24 step 8) out = out or (clip255((a ushr s and 0xFF) + (b ushr s and 0xFF) - (c ushr s and 0xFF)) shl s)
        return out
    }

    private fun clampHalf(avg: Int, c: Int): Int {
        var out = 0
        for (s in 0..24 step 8) {
            val a = avg ushr s and 0xFF
            out = out or (clip255(a + (a - (c ushr s and 0xFF)) / 2) shl s)
        }
        return out
    }
}
