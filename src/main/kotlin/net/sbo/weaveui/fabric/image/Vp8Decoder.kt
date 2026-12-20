package net.sbo.weaveui.fabric.image

/**
 * Decodes a lossy WebP key frame (VP8, RFC 6386) to ARGB pixels.
 * The prediction, transform, loop filter, color conversion and fancy upsampling follow libwebp (BSD license, see
 * THIRD_PARTY_NOTICES), so the result matches what browsers and libwebp show.
 * All macroblocks are reconstructed first. The loop filter then runs over the whole planes in macroblock order.
 * This equals the row by row order of libwebp because prediction always reads unfiltered pixels.
 */
internal object Vp8Decoder {
    class Image(val width: Int, val height: Int, val argb: IntArray)

    private const val BPS = 32
    private const val Y_OFF = BPS + 8
    private const val U_OFF = Y_OFF + BPS * 16 + BPS
    private const val V_OFF = U_OFF + 16
    private const val WORK_SIZE = BPS * 17 + BPS * 9

    private const val NUM_TYPES = 4
    private const val NUM_BANDS = 8
    private const val NUM_CTX = 3
    private const val NUM_PROBAS = 11

    private const val B_DC_PRED = 0
    private const val B_TM_PRED = 1
    private const val B_VE_PRED = 2
    private const val B_HE_PRED = 3
    private const val DC_NOTOP = 4
    private const val DC_NOLEFT = 5
    private const val DC_NOTOPLEFT = 6

    private val BANDS = intArrayOf(0, 1, 2, 3, 6, 4, 5, 6, 6, 6, 6, 6, 6, 6, 6, 7, 0)
    private val ZIGZAG = intArrayOf(0, 1, 4, 8, 5, 2, 3, 6, 9, 12, 13, 10, 7, 11, 14, 15)
    private val CAT3 = intArrayOf(173, 148, 140)
    private val CAT4 = intArrayOf(176, 155, 140, 135)
    private val CAT5 = intArrayOf(180, 157, 141, 134, 130)
    private val CAT6 = intArrayOf(254, 254, 243, 230, 196, 177, 153, 140, 133, 130, 129)
    private val CATS = arrayOf(CAT3, CAT4, CAT5, CAT6)
    private val YMODES_INTRA4 = intArrayOf(0, 1, -1, 2, -2, 3, 4, 6, -3, 5, -4, -5, -6, 7, -7, 8, -8, -9)
    private val SCAN = IntArray(16) { (it and 3) * 4 + (it shr 2) * 4 * BPS }

    /** Reads width and height from a `VP8 ` chunk payload. */
    fun size(bytes: ByteArray, start: Int, end: Int): Pair<Int, Int>? {
        if (end - start < 10 || !signature(bytes, start + 3)) return null
        return (RasterDecoder.le16(bytes, start + 6) and 0x3FFF) to (RasterDecoder.le16(bytes, start + 8) and 0x3FFF)
    }

    private fun signature(b: ByteArray, i: Int) =
        b[i].toInt() and 0xFF == 0x9D && b[i + 1].toInt() and 0xFF == 0x01 && b[i + 2].toInt() and 0xFF == 0x2A

    /** Decodes the frame. [alpha] holds one byte per pixel or is `null` for an opaque image. */
    fun decode(bytes: ByteArray, start: Int, end: Int, alpha: ByteArray?): Image {
        require(end - start >= 10) { "VP8 frame too short" }
        val tag = (bytes[start].toInt() and 0xFF) or (bytes[start + 1].toInt() and 0xFF shl 8) or (bytes[start + 2].toInt() and 0xFF shl 16)
        require(tag and 1 == 0) { "VP8 frame is not a key frame" }
        require(tag shr 1 and 7 <= 3) { "VP8 profile unknown" }
        require(signature(bytes, start + 3)) { "VP8 start code missing" }
        val width = RasterDecoder.le16(bytes, start + 6) and 0x3FFF
        val height = RasterDecoder.le16(bytes, start + 8) and 0x3FFF
        require(width > 0 && height > 0) { "VP8 frame without size" }
        RasterDecoder.checkArea(width, height)
        val partStart = start + 10
        val partLength = tag ushr 5
        require(partStart + partLength <= end) { "VP8 first partition too long" }
        return Frame(bytes, partStart, partLength, end, width, height).decode(alpha)
    }

    /** One key frame. Holds the header state, the planes and the per macroblock filter settings. */
    private class Frame(bytes: ByteArray, partStart: Int, partLength: Int, end: Int, val width: Int, val height: Int) {
        val br = BoolReader(bytes, partStart, partStart + partLength)
        val mbW = (width + 15) shr 4
        val mbH = (height + 15) shr 4

        var useSegment = false
        var updateMap = false
        var absoluteDelta = false
        val quantizer = IntArray(4)
        val filterStrength = IntArray(4)
        val segmentProba = intArrayOf(255, 255, 255)

        var simple = false
        var level = 0
        var sharpness = 0
        var useLfDelta = false
        val refLfDelta = IntArray(4)
        val modeLfDelta = IntArray(4)
        var filterType = 0

        val parts: Array<BoolReader>
        val y1 = IntArray(8)
        val y2 = IntArray(8)
        val uv = IntArray(8)
        val proba = IntArray(NUM_TYPES * NUM_BANDS * NUM_CTX * NUM_PROBAS)
        var useSkip = false
        var skipProba = 0

        val fLimit = IntArray(8)
        val fInner = IntArray(8)
        val fIlevel = IntArray(8)
        val fHev = IntArray(8)

        val yStride = mbW * 16
        val uvStride = mbW * 8
        val yPlane = ByteArray(yStride * mbH * 16)
        val uPlane = ByteArray(uvStride * mbH * 8)
        val vPlane = ByteArray(uvStride * mbH * 8)

        init {
            br.bit(128)
            br.bit(128)
            parseSegments()
            parseFilter()
            val count = 1 shl br.value(2)
            val sizes = partStart + partLength
            var at = sizes + 3 * (count - 1)
            require(at <= end) { "VP8 partition sizes missing" }
            parts = Array(count) { p ->
                val left = end - at
                val size = if (p == count - 1) left else minOf(left, RasterDecoder.le16(bytes, sizes + p * 3) or (bytes[sizes + p * 3 + 2].toInt() and 0xFF shl 16))
                BoolReader(bytes, at, at + size).also { at += size }
            }
            parseQuant()
            br.bit(128)
            parseProba()
            strengths()
        }

        private fun parseSegments() {
            useSegment = br.bit(128)
            if (!useSegment) return
            updateMap = br.bit(128)
            if (br.bit(128)) {
                absoluteDelta = br.bit(128)
                for (s in 0 until 4) quantizer[s] = if (br.bit(128)) br.signed(7) else 0
                for (s in 0 until 4) filterStrength[s] = if (br.bit(128)) br.signed(6) else 0
            }
            if (updateMap) for (s in 0 until 3) segmentProba[s] = if (br.bit(128)) br.value(8) else 255
        }

        private fun parseFilter() {
            simple = br.bit(128)
            level = br.value(6)
            sharpness = br.value(3)
            useLfDelta = br.bit(128)
            if (useLfDelta && br.bit(128)) {
                for (i in 0 until 4) if (br.bit(128)) refLfDelta[i] = br.signed(6)
                for (i in 0 until 4) if (br.bit(128)) modeLfDelta[i] = br.signed(6)
            }
            filterType = if (level == 0) 0 else if (simple) 1 else 2
        }

        private fun parseQuant() {
            val base = br.value(7)
            val dqy1Dc = if (br.bit(128)) br.signed(4) else 0
            val dqy2Dc = if (br.bit(128)) br.signed(4) else 0
            val dqy2Ac = if (br.bit(128)) br.signed(4) else 0
            val dquvDc = if (br.bit(128)) br.signed(4) else 0
            val dquvAc = if (br.bit(128)) br.signed(4) else 0
            for (i in 0 until 4) {
                val q = if (useSegment) quantizer[i] + if (absoluteDelta) 0 else base else base
                y1[i * 2] = Vp8Tables.DC_TABLE[clip(q + dqy1Dc, 127)]
                y1[i * 2 + 1] = Vp8Tables.AC_TABLE[clip(q, 127)]
                y2[i * 2] = Vp8Tables.DC_TABLE[clip(q + dqy2Dc, 127)] * 2
                y2[i * 2 + 1] = maxOf(8, Vp8Tables.AC_TABLE[clip(q + dqy2Ac, 127)] * 101581 shr 16)
                uv[i * 2] = Vp8Tables.DC_TABLE[clip(q + dquvDc, 117)]
                uv[i * 2 + 1] = Vp8Tables.AC_TABLE[clip(q + dquvAc, 127)]
            }
        }

        private fun clip(v: Int, max: Int) = if (v < 0) 0 else if (v > max) max else v

        private fun parseProba() {
            for (i in proba.indices) {
                proba[i] = if (br.bit(Vp8Tables.COEFFS_UPDATE_PROBA[i])) br.value(8) else Vp8Tables.COEFFS_PROBA[i]
            }
            useSkip = br.bit(128)
            if (useSkip) skipProba = br.value(8)
        }

        private fun strengths() {
            if (filterType == 0) return
            for (s in 0 until 4) {
                val base = if (useSegment) filterStrength[s] + if (absoluteDelta) 0 else level else level
                for (i4 in 0..1) {
                    var lv = base
                    if (useLfDelta) {
                        lv += refLfDelta[0]
                        if (i4 == 1) lv += modeLfDelta[0]
                    }
                    lv = clip(lv, 63)
                    val k = s * 2 + i4
                    if (lv > 0) {
                        var il = lv
                        if (sharpness > 0) {
                            il = if (sharpness > 4) il shr 2 else il shr 1
                            if (il > 9 - sharpness) il = 9 - sharpness
                        }
                        if (il < 1) il = 1
                        fIlevel[k] = il
                        fLimit[k] = 2 * lv + il
                        fHev[k] = if (lv >= 40) 2 else if (lv >= 15) 1 else 0
                    } else {
                        fLimit[k] = 0
                    }
                    fInner[k] = i4
                }
            }
        }

        fun decode(alpha: ByteArray?): Image {
            val intraT = IntArray(mbW * 4)
            val intraL = IntArray(4)
            val modes = IntArray(mbW * 16)
            val uvModes = IntArray(mbW)
            val i4 = BooleanArray(mbW)
            val segments = IntArray(mbW)
            val skips = BooleanArray(mbW)

            val tnz = IntArray(mbW * 9)
            val lnz = IntArray(9)
            val coeffs = IntArray(384)
            val dc = IntArray(16)
            val work = IntArray(WORK_SIZE)
            val topY = IntArray(mbW * 16)
            val topU = IntArray(mbW * 8)
            val topV = IntArray(mbW * 8)
            val filterInfo = IntArray(mbW * mbH)

            for (mby in 0 until mbH) {
                val token = parts[mby and parts.size - 1]
                for (mbx in 0 until mbW) parseModes(mbx, intraT, intraL, modes, uvModes, i4, segments, skips)
                intraL.fill(0)
                lnz.fill(0)
                for (mbx in 0 until mbW) {
                    coeffs.fill(0)
                    var skip = useSkip && skips[mbx]
                    if (!skip) {
                        skip = residuals(token, mbx, i4[mbx], segments[mbx], tnz, lnz, coeffs, dc)
                    } else {
                        for (k in 0 until 8) {
                            tnz[mbx * 9 + k] = 0
                            lnz[k] = 0
                        }
                        if (!i4[mbx]) {
                            tnz[mbx * 9 + 8] = 0
                            lnz[8] = 0
                        }
                    }
                    if (filterType > 0) {
                        val k = segments[mbx] * 2 + if (i4[mbx]) 1 else 0
                        filterInfo[mby * mbW + mbx] = k or (if (!skip || fInner[k] == 1) 8 else 0)
                    }
                    reconstruct(mbx, mby, work, topY, topU, topV, modes, uvModes[mbx], i4[mbx], coeffs)
                }
                require(!br.eof && !token.eof) { "VP8 data ends early" }
            }
            if (filterType > 0) filter(filterInfo)
            return Image(width, height, Yuv.toArgb(this, alpha))
        }

        private fun parseModes(
            mbx: Int, intraT: IntArray, intraL: IntArray, modes: IntArray, uvModes: IntArray,
            i4: BooleanArray, segments: IntArray, skips: BooleanArray,
        ) {
            segments[mbx] = if (updateMap) {
                if (!br.bit(segmentProba[0])) (if (br.bit(segmentProba[1])) 1 else 0) else (if (br.bit(segmentProba[2])) 3 else 2)
            } else 0
            skips[mbx] = useSkip && br.bit(skipProba)
            val isI4 = !br.bit(145)
            i4[mbx] = isI4
            if (!isI4) {
                val ymode = if (br.bit(156)) (if (br.bit(128)) B_TM_PRED else B_HE_PRED) else (if (br.bit(163)) B_VE_PRED else B_DC_PRED)
                modes[mbx * 16] = ymode
                for (k in 0 until 4) {
                    intraT[mbx * 4 + k] = ymode
                    intraL[k] = ymode
                }
            } else {
                for (y in 0 until 4) {
                    var ymode = intraL[y]
                    for (x in 0 until 4) {
                        val prob = (intraT[mbx * 4 + x] * 10 + ymode) * 9
                        var i = YMODES_INTRA4[if (br.bit(Vp8Tables.BMODES_PROBA[prob])) 1 else 0]
                        while (i > 0) i = YMODES_INTRA4[2 * i + if (br.bit(Vp8Tables.BMODES_PROBA[prob + i])) 1 else 0]
                        ymode = -i
                        intraT[mbx * 4 + x] = ymode
                        modes[mbx * 16 + y * 4 + x] = ymode
                    }
                    intraL[y] = ymode
                }
            }
            uvModes[mbx] = if (!br.bit(142)) B_DC_PRED else if (!br.bit(114)) B_VE_PRED else if (br.bit(183)) B_TM_PRED else B_HE_PRED
        }

        /** Parses the coefficients of one macroblock. Returns true when all of them are zero. */
        private fun residuals(
            token: BoolReader, mbx: Int, isI4: Boolean, segment: Int, tnz: IntArray, lnz: IntArray, coeffs: IntArray, dc: IntArray,
        ): Boolean {
            val t = mbx * 9
            val first: Int
            val acType: Int
            if (!isI4) {
                dc.fill(0)
                val nz = coefficients(token, 1, tnz[t + 8] + lnz[8], y2[segment * 2], y2[segment * 2 + 1], 0, dc, 0)
                val flag = if (nz > 0) 1 else 0
                tnz[t + 8] = flag
                lnz[8] = flag
                if (nz > 1) {
                    wht(dc, coeffs)
                } else {
                    val dc0 = (dc[0] + 3) shr 3
                    for (i in 0 until 256 step 16) coeffs[i] = dc0
                }
                first = 1
                acType = 0
            } else {
                first = 0
                acType = 3
            }
            for (y in 0 until 4) for (x in 0 until 4) {
                val ctx = lnz[y] + tnz[t + x]
                val nz = coefficients(token, acType, ctx, y1[segment * 2], y1[segment * 2 + 1], first, coeffs, (y * 4 + x) * 16)
                val flag = if (nz > first) 1 else 0
                lnz[y] = flag
                tnz[t + x] = flag
            }
            for (ch in 0..1) for (y in 0 until 2) for (x in 0 until 2) {
                val ti = t + 4 + ch * 2 + x
                val li = 4 + ch * 2 + y
                val nz = coefficients(token, 2, lnz[li] + tnz[ti], uv[segment * 2], uv[segment * 2 + 1], 0, coeffs, 256 + ch * 64 + (y * 2 + x) * 16)
                val flag = if (nz > 0) 1 else 0
                lnz[li] = flag
                tnz[ti] = flag
            }
            for (c in coeffs) if (c != 0) return false
            return true
        }

        private fun coefficients(
            token: BoolReader, type: Int, ctx: Int, dcq: Int, acq: Int, start: Int, out: IntArray, off: Int,
        ): Int {
            val base = type * NUM_BANDS * NUM_CTX * NUM_PROBAS
            var n = start
            var p = base + (BANDS[n] * NUM_CTX + ctx) * NUM_PROBAS
            while (n < 16) {
                if (!token.bit(proba[p])) return n
                while (!token.bit(proba[p + 1])) {
                    n++
                    if (n == 16) return 16
                    p = base + BANDS[n] * NUM_CTX * NUM_PROBAS
                }
                val v: Int
                val next: Int
                if (!token.bit(proba[p + 2])) {
                    v = 1
                    next = 1
                } else {
                    v = large(token, p)
                    next = 2
                }
                out[off + ZIGZAG[n]] = (if (token.bit(128)) -v else v) * if (n > 0) acq else dcq
                n++
                p = base + (BANDS[n] * NUM_CTX + next) * NUM_PROBAS
            }
            return 16
        }

        private fun large(token: BoolReader, p: Int): Int {
            if (!token.bit(proba[p + 3])) {
                return if (!token.bit(proba[p + 4])) 2 else 3 + if (token.bit(proba[p + 5])) 1 else 0
            }
            if (!token.bit(proba[p + 6])) {
                return if (!token.bit(proba[p + 7])) {
                    5 + if (token.bit(159)) 1 else 0
                } else {
                    7 + (if (token.bit(165)) 2 else 0) + if (token.bit(145)) 1 else 0
                }
            }
            val bit1 = if (token.bit(proba[p + 8])) 1 else 0
            val bit0 = if (token.bit(proba[p + 9 + bit1])) 1 else 0
            val cat = 2 * bit1 + bit0
            var v = 0
            for (pr in CATS[cat]) v += v + if (token.bit(pr)) 1 else 0
            return v + 3 + (8 shl cat)
        }

        private val tmp = IntArray(16)

        private fun wht(input: IntArray, out: IntArray) {
            for (i in 0 until 4) {
                val a0 = input[i] + input[12 + i]
                val a1 = input[4 + i] + input[8 + i]
                val a2 = input[4 + i] - input[8 + i]
                val a3 = input[i] - input[12 + i]
                tmp[i] = a0 + a1
                tmp[8 + i] = a0 - a1
                tmp[4 + i] = a3 + a2
                tmp[12 + i] = a3 - a2
            }
            var o = 0
            for (i in 0 until 4) {
                val dc = tmp[i * 4] + 3
                val a0 = dc + tmp[3 + i * 4]
                val a1 = tmp[1 + i * 4] + tmp[2 + i * 4]
                val a2 = tmp[1 + i * 4] - tmp[2 + i * 4]
                val a3 = dc - tmp[3 + i * 4]
                out[o] = (a0 + a1) shr 3
                out[o + 16] = (a3 + a2) shr 3
                out[o + 32] = (a0 - a1) shr 3
                out[o + 48] = (a3 - a2) shr 3
                o += 64
            }
        }

        private fun reconstruct(
            mbx: Int, mby: Int, w: IntArray, topY: IntArray, topU: IntArray, topV: IntArray,
            modes: IntArray, uvMode: Int, isI4: Boolean, coeffs: IntArray,
        ) {
            if (mbx == 0) {
                for (j in 0 until 16) w[Y_OFF + j * BPS - 1] = 129
                for (j in 0 until 8) {
                    w[U_OFF + j * BPS - 1] = 129
                    w[V_OFF + j * BPS - 1] = 129
                }
                if (mby > 0) {
                    w[Y_OFF - 1 - BPS] = 129
                    w[U_OFF - 1 - BPS] = 129
                    w[V_OFF - 1 - BPS] = 129
                } else {
                    w.fill(127, Y_OFF - BPS - 1, Y_OFF - BPS - 1 + 21)
                    w.fill(127, U_OFF - BPS - 1, U_OFF - BPS - 1 + 9)
                    w.fill(127, V_OFF - BPS - 1, V_OFF - BPS - 1 + 9)
                }
            } else {
                for (j in -1 until 16) System.arraycopy(w, Y_OFF + j * BPS + 12, w, Y_OFF + j * BPS - 4, 4)
                for (j in -1 until 8) {
                    System.arraycopy(w, U_OFF + j * BPS + 4, w, U_OFF + j * BPS - 4, 4)
                    System.arraycopy(w, V_OFF + j * BPS + 4, w, V_OFF + j * BPS - 4, 4)
                }
            }
            if (mby > 0) {
                System.arraycopy(topY, mbx * 16, w, Y_OFF - BPS, 16)
                System.arraycopy(topU, mbx * 8, w, U_OFF - BPS, 8)
                System.arraycopy(topV, mbx * 8, w, V_OFF - BPS, 8)
            }
            if (isI4) {
                val tr = Y_OFF - BPS + 16
                if (mby > 0) {
                    if (mbx >= mbW - 1) w.fill(topY[mbx * 16 + 15], tr, tr + 4)
                    else System.arraycopy(topY, (mbx + 1) * 16, w, tr, 4)
                }
                for (r in 1..3) System.arraycopy(w, tr, w, tr + r * 4 * BPS, 4)
                for (n in 0 until 16) {
                    val dst = Y_OFF + SCAN[n]
                    Predict.luma4(modes[mbx * 16 + n], w, dst)
                    transform(coeffs, n * 16, w, dst)
                }
            } else {
                Predict.luma16(checkMode(mbx, mby, modes[mbx * 16]), w, Y_OFF)
                for (n in 0 until 16) transform(coeffs, n * 16, w, Y_OFF + SCAN[n])
            }
            val m = checkMode(mbx, mby, uvMode)
            Predict.chroma8(m, w, U_OFF)
            Predict.chroma8(m, w, V_OFF)
            for (n in 0 until 4) {
                val off = (n and 1) * 4 + (n shr 1) * 4 * BPS
                transform(coeffs, 256 + n * 16, w, U_OFF + off)
                transform(coeffs, 320 + n * 16, w, V_OFF + off)
            }
            if (mby < mbH - 1) {
                System.arraycopy(w, Y_OFF + 15 * BPS, topY, mbx * 16, 16)
                System.arraycopy(w, U_OFF + 7 * BPS, topU, mbx * 8, 8)
                System.arraycopy(w, V_OFF + 7 * BPS, topV, mbx * 8, 8)
            }
            for (j in 0 until 16) {
                val o = (mby * 16 + j) * yStride + mbx * 16
                for (i in 0 until 16) yPlane[o + i] = w[Y_OFF + j * BPS + i].toByte()
            }
            for (j in 0 until 8) {
                val o = (mby * 8 + j) * uvStride + mbx * 8
                for (i in 0 until 8) {
                    uPlane[o + i] = w[U_OFF + j * BPS + i].toByte()
                    vPlane[o + i] = w[V_OFF + j * BPS + i].toByte()
                }
            }
        }

        private fun checkMode(mbx: Int, mby: Int, mode: Int): Int {
            if (mode != B_DC_PRED) return mode
            return if (mbx == 0) (if (mby == 0) DC_NOTOPLEFT else DC_NOLEFT) else (if (mby == 0) DC_NOTOP else B_DC_PRED)
        }

        /** Inverse DCT of one 4x4 block added onto the prediction. Blocks without coefficients are left alone. */
        private fun transform(c: IntArray, off: Int, w: IntArray, dst: Int) {
            var any = false
            for (i in off until off + 16) if (c[i] != 0) {
                any = true
                break
            }
            if (!any) return
            var t = 0
            for (i in 0 until 4) {
                val a = c[off + i] + c[off + 8 + i]
                val b = c[off + i] - c[off + 8 + i]
                val cc = mul2(c[off + 4 + i]) - mul1(c[off + 12 + i])
                val d = mul1(c[off + 4 + i]) + mul2(c[off + 12 + i])
                tmp[t] = a + d
                tmp[t + 1] = b + cc
                tmp[t + 2] = b - cc
                tmp[t + 3] = a - d
                t += 4
            }
            var row = dst
            for (i in 0 until 4) {
                val dc = tmp[i] + 4
                val a = dc + tmp[8 + i]
                val b = dc - tmp[8 + i]
                val cc = mul2(tmp[4 + i]) - mul1(tmp[12 + i])
                val d = mul1(tmp[4 + i]) + mul2(tmp[12 + i])
                w[row] = clip8(w[row] + (a + d shr 3))
                w[row + 1] = clip8(w[row + 1] + (b + cc shr 3))
                w[row + 2] = clip8(w[row + 2] + (b - cc shr 3))
                w[row + 3] = clip8(w[row + 3] + (a - d shr 3))
                row += BPS
            }
        }

        private fun mul1(a: Int) = (a * 20091 shr 16) + a
        private fun mul2(a: Int) = a * 35468 shr 16

        private fun filter(info: IntArray) {
            for (mby in 0 until mbH) for (mbx in 0 until mbW) {
                val f = info[mby * mbW + mbx]
                val k = f and 7
                val limit = fLimit[k]
                if (limit == 0) continue
                val inner = f and 8 != 0
                val y = mby * 16 * yStride + mbx * 16
                if (filterType == 1) {
                    if (mbx > 0) Loop.simpleH(yPlane, y, yStride, limit + 4)
                    if (inner) for (s in 1..3) Loop.simpleH(yPlane, y + s * 4, yStride, limit)
                    if (mby > 0) Loop.simpleV(yPlane, y, yStride, limit + 4)
                    if (inner) for (s in 1..3) Loop.simpleV(yPlane, y + s * 4 * yStride, yStride, limit)
                } else {
                    val il = fIlevel[k]
                    val hev = fHev[k]
                    val c = mby * 8 * uvStride + mbx * 8
                    if (mbx > 0) {
                        Loop.edge(yPlane, y, 1, yStride, 16, limit + 4, il, hev, true)
                        Loop.edge(uPlane, c, 1, uvStride, 8, limit + 4, il, hev, true)
                        Loop.edge(vPlane, c, 1, uvStride, 8, limit + 4, il, hev, true)
                    }
                    if (inner) {
                        for (s in 1..3) Loop.edge(yPlane, y + s * 4, 1, yStride, 16, limit, il, hev, false)
                        Loop.edge(uPlane, c + 4, 1, uvStride, 8, limit, il, hev, false)
                        Loop.edge(vPlane, c + 4, 1, uvStride, 8, limit, il, hev, false)
                    }
                    if (mby > 0) {
                        Loop.edge(yPlane, y, yStride, 1, 16, limit + 4, il, hev, true)
                        Loop.edge(uPlane, c, uvStride, 1, 8, limit + 4, il, hev, true)
                        Loop.edge(vPlane, c, uvStride, 1, 8, limit + 4, il, hev, true)
                    }
                    if (inner) {
                        for (s in 1..3) Loop.edge(yPlane, y + s * 4 * yStride, yStride, 1, 16, limit, il, hev, false)
                        Loop.edge(uPlane, c + 4 * uvStride, uvStride, 1, 8, limit, il, hev, false)
                        Loop.edge(vPlane, c + 4 * uvStride, uvStride, 1, 8, limit, il, hev, false)
                    }
                }
            }
        }
    }

    private fun clip8(v: Int) = if (v < 0) 0 else if (v > 255) 255 else v

    /** The VP8 boolean decoder. Reading past the end shifts in zeros and sets [eof]. */
    private class BoolReader(private val bytes: ByteArray, private var pos: Int, private val end: Int) {
        private var range = 254
        private var value = 0
        private var bits = -8
        var eof = false
            private set

        private fun load() {
            if (pos < end) {
                value = (value shl 8) or (bytes[pos++].toInt() and 0xFF)
            } else {
                value = value shl 8
                if (pos++ > end) eof = true
            }
            bits += 8
        }

        fun bit(prob: Int): Boolean {
            if (bits < 0) load()
            var r = range
            val split = r * prob ushr 8
            val v = value ushr bits
            val bit = v > split
            if (bit) {
                r -= split
                value -= (split + 1) shl bits
            } else {
                r = split + 1
            }
            val shift = 7 xor (31 - Integer.numberOfLeadingZeros(r))
            r = r shl shift
            bits -= shift
            range = r - 1
            return bit
        }

        fun value(n: Int): Int {
            var v = 0
            for (i in n - 1 downTo 0) if (bit(128)) v = v or (1 shl i)
            return v
        }

        fun signed(n: Int): Int {
            val v = value(n)
            return if (bit(128)) -v else v
        }
    }

    /** Intra predictors on the work buffer, laid out like libwebp with a row stride of [BPS]. */
    private object Predict {
        fun luma16(mode: Int, w: IntArray, d: Int) {
            when (mode) {
                B_DC_PRED -> {
                    var dc = 16
                    for (j in 0 until 16) dc += w[d - 1 + j * BPS] + w[d + j - BPS]
                    fill(w, d, 16, dc shr 5)
                }
                DC_NOTOP -> {
                    var dc = 8
                    for (j in 0 until 16) dc += w[d - 1 + j * BPS]
                    fill(w, d, 16, dc shr 4)
                }
                DC_NOLEFT -> {
                    var dc = 8
                    for (i in 0 until 16) dc += w[d + i - BPS]
                    fill(w, d, 16, dc shr 4)
                }
                DC_NOTOPLEFT -> fill(w, d, 16, 0x80)
                B_TM_PRED -> trueMotion(w, d, 16)
                B_VE_PRED -> for (j in 0 until 16) System.arraycopy(w, d - BPS, w, d + j * BPS, 16)
                else -> for (j in 0 until 16) w.fill(w[d + j * BPS - 1], d + j * BPS, d + j * BPS + 16)
            }
        }

        fun chroma8(mode: Int, w: IntArray, d: Int) {
            when (mode) {
                B_DC_PRED -> {
                    var dc = 8
                    for (i in 0 until 8) dc += w[d + i - BPS] + w[d - 1 + i * BPS]
                    fill(w, d, 8, dc shr 4)
                }
                DC_NOLEFT -> {
                    var dc = 4
                    for (i in 0 until 8) dc += w[d + i - BPS]
                    fill(w, d, 8, dc shr 3)
                }
                DC_NOTOP -> {
                    var dc = 4
                    for (i in 0 until 8) dc += w[d - 1 + i * BPS]
                    fill(w, d, 8, dc shr 3)
                }
                DC_NOTOPLEFT -> fill(w, d, 8, 0x80)
                B_TM_PRED -> trueMotion(w, d, 8)
                B_VE_PRED -> for (j in 0 until 8) System.arraycopy(w, d - BPS, w, d + j * BPS, 8)
                else -> for (j in 0 until 8) w.fill(w[d + j * BPS - 1], d + j * BPS, d + j * BPS + 8)
            }
        }

        private fun fill(w: IntArray, d: Int, size: Int, v: Int) {
            for (j in 0 until size) w.fill(v, d + j * BPS, d + j * BPS + size)
        }

        private fun trueMotion(w: IntArray, d: Int, size: Int) {
            val tl = w[d - BPS - 1]
            for (y in 0 until size) {
                val left = w[d + y * BPS - 1] - tl
                for (x in 0 until size) w[d + y * BPS + x] = clip8(w[d - BPS + x] + left)
            }
        }

        private fun avg3(a: Int, b: Int, c: Int) = (a + 2 * b + c + 2) shr 2
        private fun avg2(a: Int, b: Int) = (a + b + 1) shr 1

        fun luma4(mode: Int, w: IntArray, d: Int) {
            fun top(i: Int) = w[d - BPS + i]
            fun left(j: Int) = w[d - 1 + j * BPS]
            fun put(x: Int, y: Int, v: Int) {
                w[d + x + y * BPS] = v
            }
            when (mode) {
                0 -> {
                    var dc = 4
                    for (i in 0 until 4) dc += top(i) + left(i)
                    for (y in 0 until 4) for (x in 0 until 4) put(x, y, dc shr 3)
                }
                1 -> trueMotion(w, d, 4)
                2 -> for (x in 0 until 4) {
                    val v = avg3(top(x - 1), top(x), top(x + 1))
                    for (y in 0 until 4) put(x, y, v)
                }
                3 -> {
                    val a = left(-1)
                    val b = left(0)
                    val c = left(1)
                    val dd = left(2)
                    val e = left(3)
                    val rows = intArrayOf(avg3(a, b, c), avg3(b, c, dd), avg3(c, dd, e), avg3(dd, e, e))
                    for (y in 0 until 4) for (x in 0 until 4) put(x, y, rows[y])
                }
                4 -> {
                    val i = left(0); val j = left(1); val k = left(2); val l = left(3)
                    val x0 = top(-1); val a = top(0); val b = top(1); val c = top(2); val dd = top(3)
                    put(0, 3, avg3(j, k, l))
                    avg3(i, j, k).let { put(1, 3, it); put(0, 2, it) }
                    avg3(x0, i, j).let { put(2, 3, it); put(1, 2, it); put(0, 1, it) }
                    avg3(a, x0, i).let { put(3, 3, it); put(2, 2, it); put(1, 1, it); put(0, 0, it) }
                    avg3(b, a, x0).let { put(3, 2, it); put(2, 1, it); put(1, 0, it) }
                    avg3(c, b, a).let { put(3, 1, it); put(2, 0, it) }
                    put(3, 0, avg3(dd, c, b))
                }
                5 -> {
                    val i = left(0); val j = left(1); val k = left(2)
                    val x0 = top(-1); val a = top(0); val b = top(1); val c = top(2); val dd = top(3)
                    avg2(x0, a).let { put(0, 0, it); put(1, 2, it) }
                    avg2(a, b).let { put(1, 0, it); put(2, 2, it) }
                    avg2(b, c).let { put(2, 0, it); put(3, 2, it) }
                    put(3, 0, avg2(c, dd))
                    put(0, 3, avg3(k, j, i))
                    put(0, 2, avg3(j, i, x0))
                    avg3(i, x0, a).let { put(0, 1, it); put(1, 3, it) }
                    avg3(x0, a, b).let { put(1, 1, it); put(2, 3, it) }
                    avg3(a, b, c).let { put(2, 1, it); put(3, 3, it) }
                    put(3, 1, avg3(b, c, dd))
                }
                6 -> {
                    val a = top(0); val b = top(1); val c = top(2); val dd = top(3)
                    val e = top(4); val f = top(5); val g = top(6); val h = top(7)
                    put(0, 0, avg3(a, b, c))
                    avg3(b, c, dd).let { put(1, 0, it); put(0, 1, it) }
                    avg3(c, dd, e).let { put(2, 0, it); put(1, 1, it); put(0, 2, it) }
                    avg3(dd, e, f).let { put(3, 0, it); put(2, 1, it); put(1, 2, it); put(0, 3, it) }
                    avg3(e, f, g).let { put(3, 1, it); put(2, 2, it); put(1, 3, it) }
                    avg3(f, g, h).let { put(3, 2, it); put(2, 3, it) }
                    put(3, 3, avg3(g, h, h))
                }
                7 -> {
                    val a = top(0); val b = top(1); val c = top(2); val dd = top(3)
                    val e = top(4); val f = top(5); val g = top(6); val h = top(7)
                    put(0, 0, avg2(a, b))
                    avg2(b, c).let { put(1, 0, it); put(0, 2, it) }
                    avg2(c, dd).let { put(2, 0, it); put(1, 2, it) }
                    avg2(dd, e).let { put(3, 0, it); put(2, 2, it) }
                    put(0, 1, avg3(a, b, c))
                    avg3(b, c, dd).let { put(1, 1, it); put(0, 3, it) }
                    avg3(c, dd, e).let { put(2, 1, it); put(1, 3, it) }
                    avg3(dd, e, f).let { put(3, 1, it); put(2, 3, it) }
                    put(3, 2, avg3(e, f, g))
                    put(3, 3, avg3(f, g, h))
                }
                8 -> {
                    val i = left(0); val j = left(1); val k = left(2); val l = left(3)
                    val x0 = top(-1); val a = top(0); val b = top(1); val c = top(2)
                    avg2(i, x0).let { put(0, 0, it); put(2, 1, it) }
                    avg2(j, i).let { put(0, 1, it); put(2, 2, it) }
                    avg2(k, j).let { put(0, 2, it); put(2, 3, it) }
                    put(0, 3, avg2(l, k))
                    put(3, 0, avg3(a, b, c))
                    put(2, 0, avg3(x0, a, b))
                    avg3(i, x0, a).let { put(1, 0, it); put(3, 1, it) }
                    avg3(j, i, x0).let { put(1, 1, it); put(3, 2, it) }
                    avg3(k, j, i).let { put(1, 2, it); put(3, 3, it) }
                    put(1, 3, avg3(l, k, j))
                }
                else -> {
                    val i = left(0); val j = left(1); val k = left(2); val l = left(3)
                    put(0, 0, avg2(i, j))
                    avg2(j, k).let { put(2, 0, it); put(0, 1, it) }
                    avg2(k, l).let { put(2, 1, it); put(0, 2, it) }
                    put(1, 0, avg3(i, j, k))
                    avg3(j, k, l).let { put(3, 0, it); put(1, 1, it) }
                    avg3(k, l, l).let { put(3, 1, it); put(1, 2, it) }
                    put(3, 2, l); put(2, 2, l); put(0, 3, l); put(1, 3, l); put(2, 3, l); put(3, 3, l)
                }
            }
        }
    }

    /** The loop filters of libwebp on byte planes. */
    private object Loop {
        private fun u(p: ByteArray, i: Int) = p[i].toInt() and 0xFF
        private fun sclip1(v: Int) = if (v < -128) -128 else if (v > 127) 127 else v
        private fun sclip2(v: Int) = if (v < -16) -16 else if (v > 15) 15 else v

        fun simpleV(p: ByteArray, at: Int, stride: Int, thresh: Int) {
            val t2 = 2 * thresh + 1
            for (i in 0 until 16) if (needs(p, at + i, stride, t2)) filter2(p, at + i, stride)
        }

        fun simpleH(p: ByteArray, at: Int, stride: Int, thresh: Int) {
            val t2 = 2 * thresh + 1
            for (i in 0 until 16) if (needs(p, at + i * stride, 1, t2)) filter2(p, at + i * stride, 1)
        }

        /** Filters [size] positions across one edge. [step] crosses the edge, [along] moves along it. */
        fun edge(p: ByteArray, at: Int, step: Int, along: Int, size: Int, thresh: Int, ithresh: Int, hev: Int, outer: Boolean) {
            val t2 = 2 * thresh + 1
            var i = at
            repeat(size) {
                if (needs2(p, i, step, t2, ithresh)) {
                    if (hev(p, i, step, hev)) filter2(p, i, step)
                    else if (outer) filter6(p, i, step)
                    else filter4(p, i, step)
                }
                i += along
            }
        }

        private fun needs(p: ByteArray, i: Int, s: Int, t: Int): Boolean {
            val p1 = u(p, i - 2 * s); val p0 = u(p, i - s); val q0 = u(p, i); val q1 = u(p, i + s)
            return 4 * kotlin.math.abs(p0 - q0) + kotlin.math.abs(p1 - q1) <= t
        }

        private fun needs2(p: ByteArray, i: Int, s: Int, t: Int, it: Int): Boolean {
            val p3 = u(p, i - 4 * s); val p2 = u(p, i - 3 * s); val p1 = u(p, i - 2 * s); val p0 = u(p, i - s)
            val q0 = u(p, i); val q1 = u(p, i + s); val q2 = u(p, i + 2 * s); val q3 = u(p, i + 3 * s)
            if (4 * kotlin.math.abs(p0 - q0) + kotlin.math.abs(p1 - q1) > t) return false
            return kotlin.math.abs(p3 - p2) <= it && kotlin.math.abs(p2 - p1) <= it && kotlin.math.abs(p1 - p0) <= it &&
                kotlin.math.abs(q3 - q2) <= it && kotlin.math.abs(q2 - q1) <= it && kotlin.math.abs(q1 - q0) <= it
        }

        private fun hev(p: ByteArray, i: Int, s: Int, t: Int): Boolean {
            val p1 = u(p, i - 2 * s); val p0 = u(p, i - s); val q0 = u(p, i); val q1 = u(p, i + s)
            return kotlin.math.abs(p1 - p0) > t || kotlin.math.abs(q1 - q0) > t
        }

        private fun filter2(p: ByteArray, i: Int, s: Int) {
            val p1 = u(p, i - 2 * s); val p0 = u(p, i - s); val q0 = u(p, i); val q1 = u(p, i + s)
            val a = 3 * (q0 - p0) + sclip1(p1 - q1)
            val a1 = sclip2((a + 4) shr 3)
            val a2 = sclip2((a + 3) shr 3)
            p[i - s] = clip8(p0 + a2).toByte()
            p[i] = clip8(q0 - a1).toByte()
        }

        private fun filter4(p: ByteArray, i: Int, s: Int) {
            val p1 = u(p, i - 2 * s); val p0 = u(p, i - s); val q0 = u(p, i); val q1 = u(p, i + s)
            val a = 3 * (q0 - p0)
            val a1 = sclip2((a + 4) shr 3)
            val a2 = sclip2((a + 3) shr 3)
            val a3 = (a1 + 1) shr 1
            p[i - 2 * s] = clip8(p1 + a3).toByte()
            p[i - s] = clip8(p0 + a2).toByte()
            p[i] = clip8(q0 - a1).toByte()
            p[i + s] = clip8(q1 - a3).toByte()
        }

        private fun filter6(p: ByteArray, i: Int, s: Int) {
            val p2 = u(p, i - 3 * s); val p1 = u(p, i - 2 * s); val p0 = u(p, i - s)
            val q0 = u(p, i); val q1 = u(p, i + s); val q2 = u(p, i + 2 * s)
            val a = sclip1(3 * (q0 - p0) + sclip1(p1 - q1))
            val a1 = (27 * a + 63) shr 7
            val a2 = (18 * a + 63) shr 7
            val a3 = (9 * a + 63) shr 7
            p[i - 3 * s] = clip8(p2 + a3).toByte()
            p[i - 2 * s] = clip8(p1 + a2).toByte()
            p[i - s] = clip8(p0 + a1).toByte()
            p[i] = clip8(q0 - a1).toByte()
            p[i + s] = clip8(q1 - a2).toByte()
            p[i + 2 * s] = clip8(q2 - a3).toByte()
        }
    }

    /** YUV 4:2:0 to ARGB with the fancy upsampler of libwebp. */
    private object Yuv {
        private fun mulHi(v: Int, c: Int) = (v * c) shr 8
        private const val MASK = (256 shl 6) - 1

        private fun clip(v: Int) = if (v and MASK.inv() == 0) v shr 6 else if (v < 0) 0 else 255

        private fun rgb(y: Int, u: Int, v: Int): Int {
            val r = clip(mulHi(y, 19077) + mulHi(v, 26149) - 14234)
            val g = clip(mulHi(y, 19077) - mulHi(u, 6419) - mulHi(v, 13320) + 8708)
            val b = clip(mulHi(y, 19077) + mulHi(u, 33050) - 17685)
            return (r shl 16) or (g shl 8) or b
        }

        fun toArgb(f: Frame, alpha: ByteArray?): IntArray {
            val w = f.width
            val h = f.height
            val out = IntArray(w * h)
            val chromaRows = (h + 1) shr 1
            for (j in 0 until h) {
                val near: Int
                val far: Int
                if (j and 1 == 1) {
                    near = (j - 1) shr 1
                    far = minOf((j + 1) shr 1, chromaRows - 1)
                } else {
                    near = j shr 1
                    far = maxOf(near - 1, 0)
                }
                row(f, j, near * f.uvStride, far * f.uvStride, out, j * w, w)
            }
            if (alpha != null) for (i in 0 until w * h) out[i] = out[i] or (alpha[i].toInt() and 0xFF shl 24)
            else for (i in 0 until w * h) out[i] = out[i] or 0xFF000000.toInt()
            return out
        }

        private fun uv(f: Frame, at: Int) = (f.uPlane[at].toInt() and 0xFF) or (f.vPlane[at].toInt() and 0xFF shl 16)

        private fun put(f: Frame, out: IntArray, o: Int, yRow: Int, x: Int, packed: Int) {
            out[o + x] = rgb(f.yPlane[yRow + x].toInt() and 0xFF, packed and 0xFF, packed ushr 16 and 0xFF)
        }

        /** One output row from the near chroma row and the far one, like `UpsampleRgbaLinePair`. */
        private fun row(f: Frame, j: Int, near: Int, far: Int, out: IntArray, o: Int, len: Int) {
            val yRow = j * f.yStride
            val last = (len - 1) shr 1
            var tl = uv(f, near)
            var l = uv(f, far)
            put(f, out, o, yRow, 0, (3 * tl + l + 0x00020002) ushr 2)
            for (x in 1..last) {
                val t = uv(f, near + x)
                val c = uv(f, far + x)
                val avg = tl + t + l + c + 0x00080008
                val diag12 = (avg + 2 * (t + l)) ushr 3
                val diag03 = (avg + 2 * (tl + c)) ushr 3
                put(f, out, o, yRow, 2 * x - 1, (diag12 + tl) ushr 1)
                put(f, out, o, yRow, 2 * x, (diag03 + t) ushr 1)
                tl = t
                l = c
            }
            if (len and 1 == 0) put(f, out, o, yRow, len - 1, (3 * tl + l + 0x00020002) ushr 2)
        }
    }
}
