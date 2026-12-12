package app.rawframe.pipeline

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ExifData(
    val make: String,
    val model: String,
    /** EXIF orientation: 1, 3, 6 or 8. Pixels are never rotated or resampled. */
    val orientation: Int,
    /** "yyyy:MM:dd HH:mm:ss" */
    val dateTime: String,
    val exposureNanos: Long,
    val iso: Int,
    val aperture: Float,
    val focalLength: Float,
) {
    private class Entry(val tag: Int, val type: Int, val count: Int, val value: ByteArray)

    /** A complete APP1 segment. */
    fun toSegment(width: Int, height: Int): ByteArray {
        val exif = listOf(
            rational(0x829A, exposureNanos / 1000, 1_000_000),
            rational(0x829D, (aperture * 100).toLong(), 100),
            short(0x8827, iso.coerceIn(0, 65535)),
            ascii(0x9003, dateTime),
            rational(0x920A, (focalLength * 100).toLong(), 100),
            short(0xA001, 0xFFFF),
            long(0xA002, width),
            long(0xA003, height),
        )
        fun root(exifOffset: Int) = listOf(
            ascii(0x010F, make),
            ascii(0x0110, model),
            short(0x0112, orientation),
            ascii(0x0131, "RawFrame"),
            long(0x8769, exifOffset),
        )
        val exifOffset = 8 + ifd(root(0), 8).size
        val tiff = ByteArrayOutputStream()
        tiff.write(byteArrayOf(0x49, 0x49, 42, 0, 8, 0, 0, 0))
        tiff.write(ifd(root(exifOffset), 8))
        tiff.write(ifd(exif, exifOffset))

        val body = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII) + tiff.toByteArray()
        return byteArrayOf(0xFF.toByte(), 0xE1.toByte(), ((body.size + 2) shr 8).toByte(), (body.size + 2).toByte()) + body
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
        val bytes = (s + "\u0000").toByteArray(Charsets.US_ASCII)
        return Entry(tag, 2, bytes.size, bytes)
    }

    private fun short(tag: Int, v: Int) = Entry(tag, 3, 1, le(2).putShort(v.toShort()).array())
    private fun long(tag: Int, v: Int) = Entry(tag, 4, 1, le(4).putInt(v).array())
    private fun rational(tag: Int, n: Long, d: Int) = Entry(tag, 5, 1, le(8).putInt(n.toInt()).putInt(d).array())
}

/** A small ICC v2 display profile describing the pixels' primaries and curve. */
object IccProfile {
    fun segment(space: ColourSpace): ByteArray {
        val profile = profile(space)
        val body = "ICC_PROFILE\u0000".toByteArray(Charsets.US_ASCII) + byteArrayOf(1, 1) + profile
        return byteArrayOf(0xFF.toByte(), 0xE2.toByte(), ((body.size + 2) shr 8).toByte(), (body.size + 2).toByte()) + body
    }

    fun profile(space: ColourSpace): ByteArray {
        val curve = ByteBuffer.allocate(12 + 1024 * 2).put("curv".toByteArray()).putInt(0).putInt(1024)
        for (i in 0 until 1024) {
            curve.putShort((space.transfer.decode(i / 1023f).coerceIn(0f, 1f) * 65535f + 0.5f).toInt().toShort())
        }
        // Columns of the RGB to XYZ (D50) matrix are the colourants.
        val m = space.toXyzD50
        fun colourant(c: Int) = xyz(m[c].toDouble(), m[3 + c].toDouble(), m[6 + c].toDouble())

        val tags = listOf(
            "desc" to description(space.iccName),
            "cprt" to ("text\u0000\u0000\u0000\u0000Public domain\u0000".toByteArray()),
            "wtpt" to xyz(0.9642, 1.0, 0.8249),
            "rXYZ" to colourant(0),
            "gXYZ" to colourant(1),
            "bXYZ" to colourant(2),
            "rTRC" to curve.array(),
            "gTRC" to curve.array(),
            "bTRC" to curve.array(),
        )
        val tableSize = 4 + tags.size * 12
        val data = ByteArrayOutputStream()
        val table = ByteBuffer.allocate(tableSize).putInt(tags.size)
        for ((name, bytes) in tags) {
            table.put(name.toByteArray()).putInt(128 + tableSize + data.size()).putInt(bytes.size)
            data.write(bytes)
            while (data.size() % 4 != 0) data.write(0)
        }
        val size = 128 + tableSize + data.size()
        val header = ByteBuffer.allocate(128)
        header.putInt(size).putInt(0).putInt(0x02100000)
        header.put("mntrRGB XYZ ".toByteArray())
        header.position(36)
        header.put("acsp".toByteArray())
        header.position(68)
        header.put(xyz(0.9642, 1.0, 0.8249), 8, 12)
        return header.array() + table.array() + data.toByteArray()
    }

    private fun xyz(x: Double, y: Double, z: Double): ByteArray {
        val b = ByteBuffer.allocate(20).put("XYZ ".toByteArray()).putInt(0)
        for (v in doubleArrayOf(x, y, z)) b.putInt(Math.round(v * 65536).toInt())
        return b.array()
    }

    private fun description(text: String): ByteArray {
        val ascii = (text + "\u0000").toByteArray()
        return ByteBuffer.allocate(12 + ascii.size + 8 + 3 + 67)
            .put("desc".toByteArray()).putInt(0).putInt(ascii.size).put(ascii).array()
    }
}
