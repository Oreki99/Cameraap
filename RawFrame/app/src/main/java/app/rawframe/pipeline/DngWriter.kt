package app.rawframe.pipeline

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Everything a DNG reader needs to reproduce the colour the app develops. */
class DngInfo(
    val make: String,
    val model: String,
    val orientation: Int,
    val dateTime: String,
    val exposureNanos: Long,
    val iso: Int,
    val aperture: Float,
    val focalLength: Float,
    /** Android CFA arrangement 0..3. */
    val cfa: Int,
    /** 1 Bayer, 2 quad Bayer, 3 nona Bayer. */
    val binning: Int,
    /** Per 2x2 colour cell, row-major. */
    val black: FloatArray,
    val white: Int,
    /** Camera response to grey, normalised so the largest value is 1. */
    val neutral: FloatArray,
    val first: ColorScience.Calibration?,
    val second: ColorScience.Calibration?,
    /** Noise model (scale, offset) for normalised values, or null. */
    val noise: DoubleArray?,
    /** Luminance-only lens shading still to be applied by the raw editor, or null. */
    val vignette: GainGrid?,
)

/**
 * Writes an uncompressed little-endian DNG 1.4. Unlike Android's DngCreator it uses the per-frame
 * (dynamic) black and white levels, supports quad/nona Bayer mosaics from full-resolution sensors,
 * stores a default crop for the chosen aspect while keeping the whole open-gate frame, and writes
 * only the vignetting part of lens shading as an opcode, because the colour part is already
 * corrected in the pixel data (so viewers that ignore opcodes still show correct colour).
 */
object DngWriter {
    private const val BYTE = 1
    private const val ASCII = 2
    private const val SHORT = 3
    private const val LONG = 4
    private const val RATIONAL = 5
    private const val UNDEFINED = 7
    private const val SRATIONAL = 10
    private const val DOUBLE = 12

    private class Entry(val tag: Int, val type: Int, val count: Int, val value: ByteArray)

    fun write(out: OutputStream, info: DngInfo, pixels: ShortArray, width: Int, height: Int, crop: Crop) {
        fun entries(stripOffset: Int): List<Entry> {
            val bin = info.binning.coerceAtLeast(1)
            val period = 2 * bin
            fun cell(r: Int, c: Int) = ((r / bin) and 1) * 2 + ((c / bin) and 1)
            val pattern = ByteArray(period * period) { CFA[info.cfa][cell(it / period, it % period)].toByte() }
            val black = FloatArray(period * period) { info.black[cell(it / period, it % period)] }

            val list = mutableListOf(
                long(254, 0),
                long(256, width),
                long(257, height),
                shorts(258, 16),
                shorts(259, 1),
                shorts(262, 32803),
                ascii(271, info.make),
                ascii(272, info.model),
                long(273, stripOffset),
                shorts(274, info.orientation),
                shorts(277, 1),
                long(278, height),
                long(279, width * height * 2),
                shorts(284, 1),
                ascii(305, "RawFrame"),
                ascii(306, info.dateTime),
                shorts(33421, period, period),
                Entry(33422, BYTE, pattern.size, pattern),
                rationals(33434, longArrayOf(info.exposureNanos / 1000), 1_000_000),
                rationals(33437, longArrayOf((info.aperture * 100).toLong()), 100),
                shorts(34855, info.iso.coerceIn(0, 65535)),
                ascii(36867, info.dateTime),
                rationals(37386, longArrayOf((info.focalLength * 100).toLong()), 100),
                Entry(50706, BYTE, 4, byteArrayOf(1, 4, 0, 0)),
                Entry(50707, BYTE, 4, byteArrayOf(1, 3, 0, 0)),
                ascii(50708, "${info.make} ${info.model}"),
                Entry(50710, BYTE, 3, byteArrayOf(0, 1, 2)),
                shorts(50711, 1),
                shorts(50713, period, period),
                rationals(50714, LongArray(black.size) { Math.round(black[it] * 1000.0) }, 1000),
                long(50717, info.white),
                rationals(50718, longArrayOf(1, 1), 1),
                longs(50719, crop.left, crop.top),
                longs(50720, crop.width, crop.height),
                rationals(50727, longArrayOf(1_000_000, 1_000_000, 1_000_000), 1_000_000),
                rationals(50728, LongArray(3) { Math.round(info.neutral[it] * 1_000_000.0) }, 1_000_000),
                srationals(50730, floatArrayOf(0f)),
            )
            val a = info.first
            val b = info.second
            if (a != null) {
                list += srationals(50721, a.colorMatrix)
                list += srationals(50723, a.calibration)
                list += shorts(50778, a.illuminant)
                list += srationals(50964, a.forwardMatrix)
            }
            if (b != null) {
                list += srationals(50722, b.colorMatrix)
                list += srationals(50724, b.calibration)
                list += shorts(50779, b.illuminant)
                list += srationals(50965, b.forwardMatrix)
            }
            info.noise?.let { list += doubles(51041, it) }
            info.vignette?.let {
                val opcodes = gainMap(it, width, height)
                list += Entry(51009, UNDEFINED, opcodes.size, opcodes)
            }
            return list.sortedBy { it.tag }
        }

        val ifdSize = ifd(entries(0), 8).size
        val stripOffset = (8 + ifdSize + 15) and 15.inv()
        val header = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        header.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(8)
        out.write(header.array())
        val ifd = ifd(entries(stripOffset), 8)
        out.write(ifd)
        out.write(ByteArray(stripOffset - 8 - ifd.size))

        val rows = maxOf(1, (1 shl 20) / (width * 2))
        val chunk = ByteBuffer.allocate(rows * width * 2).order(ByteOrder.LITTLE_ENDIAN)
        var y = 0
        while (y < height) {
            val n = minOf(rows, height - y)
            chunk.clear()
            chunk.asShortBuffer().put(pixels, y * width, n * width)
            out.write(chunk.array(), 0, n * width * 2)
            y += n
        }
        out.flush()
    }

    /** DNG opcode 9 (GainMap), applied to every photosite. Opcode lists are always big-endian. */
    private fun gainMap(grid: GainGrid, width: Int, height: Int): ByteArray {
        val points = grid.columns * grid.rows
        val params = 76 + 4 * points
        val b = ByteBuffer.allocate(4 + 16 + params).order(ByteOrder.BIG_ENDIAN)
        b.putInt(1) // opcode count
        b.putInt(9).put(byteArrayOf(1, 3, 0, 0)).putInt(0).putInt(params)
        b.putInt(0).putInt(0).putInt(height).putInt(width) // top, left, bottom, right
        b.putInt(0).putInt(1).putInt(1).putInt(1) // plane, planes, row pitch, column pitch
        b.putInt(grid.rows).putInt(grid.columns)
        b.putDouble(1.0 / maxOf(1, grid.rows - 1)).putDouble(1.0 / maxOf(1, grid.columns - 1))
        b.putDouble(0.0).putDouble(0.0)
        b.putInt(1) // map planes
        for (g in grid.gains) b.putFloat(g)
        return b.array()
    }

    private fun le(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    private fun ifd(entries: List<Entry>, start: Int): ByteArray {
        val head = le(2 + entries.size * 12 + 4)
        val data = ByteArrayOutputStream()
        val dataStart = start + head.capacity()
        head.putShort(entries.size.toShort())
        for (e in entries) {
            head.putShort(e.tag.toShort()).putShort(e.type.toShort()).putInt(e.count)
            if (e.value.size <= 4) {
                head.put(e.value.copyOf(4))
            } else {
                head.putInt(dataStart + data.size())
                data.write(e.value)
                if (e.value.size % 2 == 1) data.write(0)
            }
        }
        head.putInt(0)
        return head.array() + data.toByteArray()
    }

    private fun ascii(tag: Int, s: String): Entry {
        val clean = s.map { if (it.code in 32..126) it else '?' }.joinToString("")
        val bytes = (clean + "\u0000").toByteArray(Charsets.US_ASCII)
        return Entry(tag, ASCII, bytes.size, bytes)
    }

    private fun shorts(tag: Int, vararg v: Int): Entry {
        val b = le(2 * v.size)
        for (x in v) b.putShort(x.toShort())
        return Entry(tag, SHORT, v.size, b.array())
    }

    private fun long(tag: Int, v: Int) = Entry(tag, LONG, 1, le(4).putInt(v).array())

    private fun longs(tag: Int, vararg v: Int): Entry {
        val b = le(4 * v.size)
        for (x in v) b.putInt(x)
        return Entry(tag, LONG, v.size, b.array())
    }

    private fun rationals(tag: Int, numerators: LongArray, denominator: Int): Entry {
        val b = le(8 * numerators.size)
        for (n in numerators) b.putInt(n.coerceIn(0L, 0xFFFFFFFFL).toInt()).putInt(denominator)
        return Entry(tag, RATIONAL, numerators.size, b.array())
    }

    private fun srationals(tag: Int, v: FloatArray): Entry {
        val b = le(8 * v.size)
        for (x in v) b.putInt(Math.round(x.toDouble() * 1_000_000.0).toInt()).putInt(1_000_000)
        return Entry(tag, SRATIONAL, v.size, b.array())
    }

    private fun doubles(tag: Int, v: DoubleArray): Entry {
        val b = le(8 * v.size)
        for (x in v) b.putDouble(x)
        return Entry(tag, DOUBLE, v.size, b.array())
    }
}
