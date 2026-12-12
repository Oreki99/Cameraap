package app.rawframe.pipeline

import java.io.OutputStream

/**
 * Baseline JPEG at true 100%: every quantiser is 1 and chroma is full resolution (4:4:4).
 * Android's Bitmap.compress(100) still halves chroma resolution, hence this encoder.
 * Rows are streamed in, so a whole RGB frame never has to sit in memory.
 */
class JpegEncoder(
    private val out: OutputStream,
    private val width: Int,
    private val height: Int,
    segments: List<ByteArray> = emptyList(),
) {
    private val pending = ByteArray(width * 3 * 8)
    private var pendingRows = 0
    private var rowsWritten = 0

    private val buffer = ByteArray(1 shl 16)
    private var used = 0
    private var bits = 0
    private var bitCount = 0

    private val blocks = Array(3) { FloatArray(64) }
    private val previousDc = IntArray(3)
    private val zz = IntArray(64)

    private val dcLuma = Huffman(DC_LUMA_BITS, DC_VALUES)
    private val acLuma = Huffman(AC_LUMA_BITS, AC_LUMA_VALUES)
    private val dcChroma = Huffman(DC_CHROMA_BITS, DC_VALUES)
    private val acChroma = Huffman(AC_CHROMA_BITS, AC_CHROMA_VALUES)

    init {
        require(width in 1..65535 && height in 1..65535)
        marker(0xD8)
        segment(0xE0, byteArrayOf(0x4A, 0x46, 0x49, 0x46, 0, 1, 1, 0, 0, 1, 0, 1, 0, 0))
        for (s in segments) for (b in s) put(b.toInt())
        for (table in 0..1) segment(0xDB, ByteArray(65) { if (it == 0) table.toByte() else 1 })
        segment(
            0xC0,
            byteArrayOf(
                8, (height shr 8).toByte(), height.toByte(), (width shr 8).toByte(), width.toByte(),
                3, 1, 0x11, 0, 2, 0x11, 1, 3, 0x11, 1,
            ),
        )
        huffmanSegment(0x00, DC_LUMA_BITS, DC_VALUES)
        huffmanSegment(0x10, AC_LUMA_BITS, AC_LUMA_VALUES)
        huffmanSegment(0x01, DC_CHROMA_BITS, DC_VALUES)
        huffmanSegment(0x11, AC_CHROMA_BITS, AC_CHROMA_VALUES)
        segment(0xDA, byteArrayOf(3, 1, 0x00, 2, 0x11, 3, 0x11, 0, 63, 0))
    }

    /** [rgb] holds [count] full rows of interleaved 8-bit RGB. */
    fun writeRows(rgb: ByteArray, count: Int) {
        val rowBytes = width * 3
        for (r in 0 until count) {
            System.arraycopy(rgb, r * rowBytes, pending, pendingRows * rowBytes, rowBytes)
            pendingRows++
            rowsWritten++
            if (pendingRows == 8) encodeBand()
        }
    }

    fun finish() {
        check(rowsWritten == height) { "expected $height rows, got $rowsWritten" }
        if (pendingRows > 0) {
            val rowBytes = width * 3
            for (r in pendingRows until 8) {
                System.arraycopy(pending, (pendingRows - 1) * rowBytes, pending, r * rowBytes, rowBytes)
            }
            encodeBand()
        }
        if (bitCount > 0) writeBits((1 shl (8 - bitCount)) - 1, 8 - bitCount)
        marker(0xD9)
        flush()
    }

    private fun encodeBand() {
        var left = 0
        while (left < width) {
            for (j in 0 until 8) for (i in 0 until 8) {
                val o = (j * width + minOf(left + i, width - 1)) * 3
                val r = (pending[o].toInt() and 255).toFloat()
                val g = (pending[o + 1].toInt() and 255).toFloat()
                val b = (pending[o + 2].toInt() and 255).toFloat()
                val k = j * 8 + i
                blocks[0][k] = 0.299f * r + 0.587f * g + 0.114f * b - 128f
                blocks[1][k] = -0.168736f * r - 0.331264f * g + 0.5f * b
                blocks[2][k] = 0.5f * r - 0.418688f * g - 0.081312f * b
            }
            encodeBlock(0, dcLuma, acLuma)
            encodeBlock(1, dcChroma, acChroma)
            encodeBlock(2, dcChroma, acChroma)
            left += 8
        }
        pendingRows = 0
    }

    private fun encodeBlock(component: Int, dc: Huffman, ac: Huffman) {
        val d = blocks[component]
        for (i in 0 until 8) dct(d, i * 8, 1)
        for (i in 0 until 8) dct(d, i, 8)
        for (k in 0 until 64) {
            val n = ZIGZAG[k]
            val v = d[n] * SCALE[n]
            val q = if (v >= 0f) (v + 0.5f).toInt() else -((-v + 0.5f).toInt())
            zz[k] = q.coerceIn(if (k == 0) -1024 else -1023, 1023)
        }

        val diff = zz[0] - previousDc[component]
        previousDc[component] = zz[0]
        val dcSize = bitLength(diff)
        writeBits(dc.code[dcSize], dc.length[dcSize])
        if (dcSize > 0) writeValue(diff, dcSize)

        var run = 0
        for (k in 1 until 64) {
            val v = zz[k]
            if (v == 0) {
                run++
                continue
            }
            while (run > 15) {
                writeBits(ac.code[0xF0], ac.length[0xF0])
                run -= 16
            }
            val size = bitLength(v)
            val symbol = (run shl 4) or size
            writeBits(ac.code[symbol], ac.length[symbol])
            writeValue(v, size)
            run = 0
        }
        if (run > 0) writeBits(ac.code[0], ac.length[0])
    }

    /** Arai-Agui-Nakajima forward DCT on 8 values spaced [step] apart. */
    private fun dct(d: FloatArray, o: Int, step: Int) {
        val t0 = d[o] + d[o + 7 * step]
        val t7 = d[o] - d[o + 7 * step]
        val t1 = d[o + step] + d[o + 6 * step]
        val t6 = d[o + step] - d[o + 6 * step]
        val t2 = d[o + 2 * step] + d[o + 5 * step]
        val t5 = d[o + 2 * step] - d[o + 5 * step]
        val t3 = d[o + 3 * step] + d[o + 4 * step]
        val t4 = d[o + 3 * step] - d[o + 4 * step]

        var a = t0 + t3
        val b = t0 - t3
        var c = t1 + t2
        var e = t1 - t2
        d[o] = a + c
        d[o + 4 * step] = a - c
        val z1 = (e + b) * 0.707106781f
        d[o + 2 * step] = b + z1
        d[o + 6 * step] = b - z1

        a = t4 + t5
        c = t5 + t6
        e = t6 + t7
        val z5 = (a - e) * 0.382683433f
        val z2 = 0.541196100f * a + z5
        val z4 = 1.306562965f * e + z5
        val z3 = c * 0.707106781f
        val z11 = t7 + z3
        val z13 = t7 - z3
        d[o + 5 * step] = z13 + z2
        d[o + 3 * step] = z13 - z2
        d[o + step] = z11 + z4
        d[o + 7 * step] = z11 - z4
    }

    private fun bitLength(v: Int) = 32 - Integer.numberOfLeadingZeros(if (v < 0) -v else v)

    private fun writeValue(v: Int, size: Int) = writeBits((if (v < 0) v - 1 else v) and ((1 shl size) - 1), size)

    private fun writeBits(code: Int, length: Int) {
        bits = (bits shl length) or code
        bitCount += length
        while (bitCount >= 8) {
            val byte = (bits shr (bitCount - 8)) and 255
            put(byte)
            if (byte == 255) put(0)
            bitCount -= 8
        }
        bits = bits and ((1 shl bitCount) - 1)
    }

    private fun put(b: Int) {
        if (used == buffer.size) flush()
        buffer[used++] = b.toByte()
    }

    private fun flush() {
        out.write(buffer, 0, used)
        used = 0
    }

    private fun marker(m: Int) {
        put(0xFF)
        put(m)
    }

    private fun segment(m: Int, body: ByteArray) {
        marker(m)
        put((body.size + 2) shr 8)
        put((body.size + 2) and 255)
        for (b in body) put(b.toInt())
    }

    private fun huffmanSegment(id: Int, counts: IntArray, values: IntArray) {
        val body = ByteArray(17 + values.size)
        body[0] = id.toByte()
        for (i in 0 until 16) body[1 + i] = counts[i].toByte()
        for (i in values.indices) body[17 + i] = values[i].toByte()
        segment(0xC4, body)
    }

    private class Huffman(counts: IntArray, values: IntArray) {
        val code = IntArray(256)
        val length = IntArray(256)

        init {
            var next = 0
            var k = 0
            for (len in 1..16) {
                repeat(counts[len - 1]) {
                    code[values[k]] = next++
                    length[values[k]] = len
                    k++
                }
                next = next shl 1
            }
        }
    }

    private companion object {
        val ZIGZAG = intArrayOf(
            0, 1, 8, 16, 9, 2, 3, 10, 17, 24, 32, 25, 18, 11, 4, 5,
            12, 19, 26, 33, 40, 48, 41, 34, 27, 20, 13, 6, 7, 14, 21, 28,
            35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23, 30, 37, 44, 51,
            58, 59, 52, 45, 38, 31, 39, 46, 53, 60, 61, 54, 47, 55, 62, 63,
        )
        private val AAN = floatArrayOf(
            1f, 1.387039845f, 1.306562965f, 1.175875602f, 1f, 0.785694958f, 0.541196100f, 0.275899379f,
        )
        val SCALE = FloatArray(64) { 1f / (AAN[it / 8] * AAN[it % 8] * 8f) }

        val DC_LUMA_BITS = intArrayOf(0, 1, 5, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0)
        val DC_CHROMA_BITS = intArrayOf(0, 3, 1, 1, 1, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0)
        val DC_VALUES = IntArray(12) { it }
        val AC_LUMA_BITS = intArrayOf(0, 2, 1, 3, 3, 2, 4, 3, 5, 5, 4, 4, 0, 0, 1, 0x7d)
        val AC_CHROMA_BITS = intArrayOf(0, 2, 1, 2, 4, 4, 3, 4, 7, 5, 4, 4, 0, 1, 2, 0x77)

        private fun hex(s: String) = s.trim().split(Regex("\\s+")).map { it.toInt(16) }.toIntArray()

        val AC_LUMA_VALUES = hex(
            """
            01 02 03 00 04 11 05 12 21 31 41 06 13 51 61 07 22 71 14 32 81 91 a1 08 23 42 b1 c1 15 52 d1 f0
            24 33 62 72 82 09 0a 16 17 18 19 1a 25 26 27 28 29 2a 34 35 36 37 38 39 3a 43 44 45 46 47 48 49
            4a 53 54 55 56 57 58 59 5a 63 64 65 66 67 68 69 6a 73 74 75 76 77 78 79 7a 83 84 85 86 87 88 89
            8a 92 93 94 95 96 97 98 99 9a a2 a3 a4 a5 a6 a7 a8 a9 aa b2 b3 b4 b5 b6 b7 b8 b9 ba c2 c3 c4 c5
            c6 c7 c8 c9 ca d2 d3 d4 d5 d6 d7 d8 d9 da e1 e2 e3 e4 e5 e6 e7 e8 e9 ea f1 f2 f3 f4 f5 f6 f7 f8
            f9 fa
            """,
        )
        val AC_CHROMA_VALUES = hex(
            """
            00 01 02 03 11 04 05 21 31 06 12 41 51 07 61 71 13 22 32 81 08 14 42 91 a1 b1 c1 09 23 33 52 f0
            15 62 72 d1 0a 16 24 34 e1 25 f1 17 18 19 1a 26 27 28 29 2a 35 36 37 38 39 3a 43 44 45 46 47 48
            49 4a 53 54 55 56 57 58 59 5a 63 64 65 66 67 68 69 6a 73 74 75 76 77 78 79 7a 82 83 84 85 86 87
            88 89 8a 92 93 94 95 96 97 98 99 9a a2 a3 a4 a5 a6 a7 a8 a9 aa b2 b3 b4 b5 b6 b7 b8 b9 ba c2 c3
            c4 c5 c6 c7 c8 c9 ca d2 d3 d4 d5 d6 d7 d8 d9 da e2 e3 e4 e5 e6 e7 e8 e9 ea f2 f3 f4 f5 f6 f7 f8
            f9 fa
            """,
        )
    }
}
