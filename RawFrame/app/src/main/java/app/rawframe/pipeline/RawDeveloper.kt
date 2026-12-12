package app.rawframe.pipeline

import java.io.OutputStream
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.pow

/** Android's SENSOR_INFO_COLOR_FILTER_ARRANGEMENT order. 0 = R, 1 = G, 2 = B. */
internal val CFA = arrayOf(
    intArrayOf(0, 1, 1, 2), // RGGB
    intArrayOf(1, 0, 2, 1), // GRBG
    intArrayOf(1, 2, 0, 1), // GBRG
    intArrayOf(2, 1, 1, 0), // BGGR
)

/** A smooth gain over the frame, row-major, one value per grid point, corners on the frame corners. */
class GainGrid(val columns: Int, val rows: Int, val gains: FloatArray) {
    /** Gains along one image row, interpolated between grid rows. [fy] is 0..1 down the frame. */
    fun row(fy: Float, out: FloatArray = FloatArray(columns)): FloatArray {
        val y = (fy * (rows - 1)).coerceIn(0f, rows - 1f)
        val y0 = minOf(y.toInt(), rows - 2).coerceAtLeast(0)
        val y1 = minOf(y0 + 1, rows - 1)
        val t = y - y0
        for (c in 0 until columns) {
            val a = gains[y0 * columns + c]
            out[c] = a + (gains[y1 * columns + c] - a) * t
        }
        return out
    }

    companion object {
        /** Value at [fx] (0..1 across the frame) along a row from [row]. */
        fun along(row: FloatArray, fx: Float): Float {
            val n = row.size
            if (n == 1) return row[0]
            val x = fx * (n - 1)
            val x0 = minOf(x.toInt(), n - 2).coerceAtLeast(0)
            return row[x0] + (row[x0 + 1] - row[x0]) * (x - x0)
        }
    }
}

enum class Tone(val label: String) {
    /** Exactly what the sensor and colour matrix give, only the output curve on top. */
    LINEAR("LINEAR"),
    /** A gentle S-curve, closest to a camera's standard picture. */
    STANDARD("STANDARD"),
    /** Brighter mid-tones with a soft highlight shoulder instead of a hard clip. */
    FILMIC("FILMIC"),
}

/** Every look decision for the developed JPEG. */
class Look(
    val colourSpace: ColourSpace = ColourSpace.SRGB,
    val tone: Tone = Tone.STANDARD,
    /** Digital exposure in stops; positive values roll highlights off rather than clipping them. */
    val exposure: Float = 0f,
    val saturation: Float = 1f,
    /** 0 off, 1 low, 2 high. */
    val sharpen: Int = 0,
    /** Colour noise reduction: 0 off, 1 low, 2 high. Luminance grain is never touched. */
    val chromaNoise: Int = 0,
)

class DevelopParams(
    val cfa: Int,
    /** 1 for an ordinary Bayer mosaic, 2 for quad Bayer, 3 for nona. */
    val binning: Int,
    /** Black level for each cell of the 2x2 colour pattern, row-major. */
    val black: FloatArray,
    val white: Float,
    /** White balance multipliers for R, G, B; all >= 1 so clipped photosites stay clipped. */
    val wb: FloatArray,
    /** Row-major 3x3: white-balanced camera RGB to XYZ D50. */
    val toXyz: FloatArray,
    /** Luminance vignetting correction, or null to leave the lens as it is. */
    val vignette: GainGrid? = null,
)

/** Part of the frame to keep, in sensor pixels. */
class Crop(val left: Int, val top: Int, val width: Int, val height: Int) {
    companion object {
        /** Centred crop to [aspect] (long side / short side); 0 keeps the whole sensor (open gate). */
        fun of(aspect: Float, width: Int, height: Int): Crop {
            if (aspect <= 0f) return Crop(0, 0, width, height)
            val landscape = width >= height
            val long = if (landscape) width else height
            val short = if (landscape) height else width
            var l = long
            var s = (long / aspect).toInt()
            if (s > short) {
                s = short
                l = (short * aspect).toInt()
            }
            l = l and 1.inv()
            s = s and 1.inv()
            val w = if (landscape) l else s
            val h = if (landscape) s else l
            return Crop(((width - w) / 2) and 1.inv(), ((height - h) / 2) and 1.inv(), w, h)
        }
    }
}

/**
 * In order: black level, white balance, optional vignette correction, demosaic
 * (Malvar-He-Cutler for Bayer, weighted interpolation for quad/nona Bayer),
 * factory colour matrix into the chosen colour space, saturation, colour noise reduction,
 * tone curve, output transfer curve, sharpening.
 */
class RawDeveloper(
    private val raw: ShortArray,
    private val width: Int,
    private val height: Int,
    private val p: DevelopParams,
    private val look: Look,
    private val crop: Crop,
) {
    private val bin = p.binning.coerceAtLeast(1)
    private val period = 2 * bin
    private val colourOf = IntArray(period * period) { CFA[p.cfa][cell(it / period, it % period)] }
    private val blackOf = FloatArray(period * period) { p.black[cell(it / period, it % period)] }
    private val scaleOf = FloatArray(period * period) { p.wb[colourOf[it]] / (p.white - blackOf[it]) }

    private val matrix = ColorScience.multiply(look.colourSpace.fromXyzD50, p.toXyz)
    private val luma = floatArrayOf(look.colourSpace.toXyzD50[3], look.colourSpace.toXyzD50[4], look.colourSpace.toXyzD50[5])

    private val nrRadius = when (look.chromaNoise) { 0 -> 0; 1 -> 2; else -> 4 }
    private val sharpAmount = when (look.sharpen) { 0 -> 0f; 1 -> 0.45f; else -> 0.9f }
    private val margin = nrRadius + if (sharpAmount > 0f) 1 else 0
    private val dm = maxOf(2, bin)
    private val regionWidth = crop.width + 2 * margin
    private val planeWidth = regionWidth + 2 * dm

    private val tapOffset = arrayOfNulls<IntArray>(period * period * 3)
    private val tapWeight = arrayOfNulls<FloatArray>(period * period * 3)

    private val lut = FloatArray(LUT_SIZE)

    init {
        if (bin > 1) {
            for (py in 0 until period) for (px in 0 until period) for (c in 0..2) {
                val offsets = ArrayList<Int>()
                val weights = ArrayList<Float>()
                for (dy in -dm..dm) for (dx in -dm..dm) {
                    val phase = Math.floorMod(py + dy, period) * period + Math.floorMod(px + dx, period)
                    if (colourOf[phase] != c) continue
                    offsets.add(dy * planeWidth + dx)
                    weights.add(1f / (1f + dx * dx + dy * dy))
                }
                val sum = weights.sum()
                val k = (py * period + px) * 3 + c
                tapOffset[k] = offsets.toIntArray()
                tapWeight[k] = FloatArray(weights.size) { weights[it] / sum }
            }
        }

        val gain = 2f.pow(look.exposure + if (look.tone == Tone.FILMIC) 0.7f else 0f)
        val white = maxOf(1f, gain)
        val contrast = when (look.tone) {
            Tone.LINEAR -> 0f
            Tone.STANDARD -> 0.22f
            Tone.FILMIC -> 0.12f
        }
        for (i in lut.indices) {
            var x = i / (LUT_SIZE - 1f) * gain
            // Extended Reinhard: identity at white = 1, otherwise the brightest input lands exactly on 1.
            if (white > 1f) x = x * (1f + x / (white * white)) / (1f + x)
            var v = look.colourSpace.transfer.encode(x.coerceIn(0f, 1f))
            v += contrast * v * (1f - v) * (2f * v - 1f)
            lut[i] = v.coerceIn(0f, 1f)
        }
    }

    /** Which cell of the 2x2 colour pattern a position in the repeating tile belongs to. */
    private fun cell(row: Int, col: Int) = ((row / bin) and 1) * 2 + ((col / bin) and 1)

    fun writeJpeg(out: OutputStream, exif: ExifData, threads: Int = defaultThreads()) {
        val segments = listOf(exif.toSegment(crop.width, crop.height), IccProfile.segment(look.colourSpace))
        val encoder = JpegEncoder(out, crop.width, crop.height, segments)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            var y = 0
            while (y < crop.height) {
                val jobs = ArrayList<Callable<Pair<ByteArray, Int>>>()
                var next = y
                while (next < crop.height && jobs.size < threads) {
                    val start = next
                    val count = minOf(STRIP, crop.height - start)
                    jobs.add(Callable { developStrip(start, count) to count })
                    next += count
                }
                for (f in pool.invokeAll(jobs)) {
                    val (rgb, count) = f.get()
                    encoder.writeRows(rgb, count)
                }
                y = next
            }
            encoder.finish()
        } finally {
            pool.shutdown()
        }
    }

    private fun defaultThreads(): Int {
        val cores = Runtime.getRuntime().availableProcessors()
        // Each worker holds a few float planes; keep huge sensors inside the heap.
        return if (crop.width.toLong() * crop.height > 60_000_000L) minOf(cores, 3) else cores
    }

    /** Index into the image that keeps the colour phase, for rows or columns just outside the frame. */
    private fun wrap(i: Int, n: Int): Int = when {
        i < 0 -> i + ((-i + period - 1) / period) * period
        i >= n -> i - ((i - n) / period + 1) * period
        else -> i
    }

    /** Interleaved 8-bit RGB for output rows [top, top + count) of the crop. */
    fun developStrip(top: Int, count: Int): ByteArray {
        val mg = margin
        val rw = regionWidth
        val rh = count + 2 * mg
        val pw = planeWidth
        val ph = rh + 2 * dm
        val x0 = crop.left - mg - dm
        val y0 = crop.top + top - mg - dm

        // Linear, white balanced, clipped at white so highlights stay neutral.
        val plane = FloatArray(pw * ph)
        val vignette = p.vignette
        val gainRow = if (vignette != null) FloatArray(vignette.columns) else null
        for (j in 0 until ph) {
            val vy = y0 + j
            val y = wrap(vy, height)
            val rowPhase = Math.floorMod(vy, period) * period
            val base = y * width
            if (vignette != null) vignette.row(y / (height - 1f), gainRow!!)
            for (i in 0 until pw) {
                val vx = x0 + i
                val x = wrap(vx, width)
                val phase = rowPhase + Math.floorMod(vx, period)
                var v = ((raw[base + x].toInt() and 0xFFFF) - blackOf[phase]) * scaleOf[phase]
                if (gainRow != null) v *= GainGrid.along(gainRow, x / (width - 1f))
                plane[j * pw + i] = if (v > 1f) 1f else v
            }
        }

        val rr = FloatArray(rw * rh)
        val gg = FloatArray(rw * rh)
        val bb = FloatArray(rw * rh)
        val m = matrix
        val sat = look.saturation
        val lw = luma
        val s = pw
        var o = 0
        for (j in 0 until rh) {
            val vy = y0 + dm + j
            val rowPhase = Math.floorMod(vy, period) * period
            for (i in 0 until rw) {
                val vx = x0 + dm + i
                val phase = rowPhase + Math.floorMod(vx, period)
                val c = (j + dm) * s + i + dm
                val colour = colourOf[phase]
                var r: Float
                var g: Float
                var b: Float
                if (bin == 1) {
                    val v = plane[c]
                    val n = plane[c - s]
                    val so = plane[c + s]
                    val w = plane[c - 1]
                    val e = plane[c + 1]
                    val n2 = plane[c - 2 * s]
                    val s2 = plane[c + 2 * s]
                    val w2 = plane[c - 2]
                    val e2 = plane[c + 2]
                    val diag = plane[c - s - 1] + plane[c - s + 1] + plane[c + s - 1] + plane[c + s + 1]
                    if (colour == 1) {
                        g = v
                        val horizontal = (5f * v + 4f * (w + e) - diag - (w2 + e2) + 0.5f * (n2 + s2)) / 8f
                        val vertical = (5f * v + 4f * (n + so) - diag - (n2 + s2) + 0.5f * (w2 + e2)) / 8f
                        if (colourOf[rowPhase + Math.floorMod(vx + 1, period)] == 0) {
                            r = horizontal; b = vertical
                        } else {
                            r = vertical; b = horizontal
                        }
                    } else {
                        g = (4f * v + 2f * (n + so + w + e) - (n2 + s2 + w2 + e2)) / 8f
                        val other = (6f * v + 2f * diag - 1.5f * (n2 + s2 + w2 + e2)) / 8f
                        if (colour == 0) {
                            r = v; b = other
                        } else {
                            r = other; b = v
                        }
                    }
                } else {
                    r = if (colour == 0) plane[c] else interpolate(plane, c, phase * 3)
                    g = if (colour == 1) plane[c] else interpolate(plane, c, phase * 3 + 1)
                    b = if (colour == 2) plane[c] else interpolate(plane, c, phase * 3 + 2)
                }
                r = clamp(r)
                g = clamp(g)
                b = clamp(b)
                var lr = m[0] * r + m[1] * g + m[2] * b
                var lg = m[3] * r + m[4] * g + m[5] * b
                var lb = m[6] * r + m[7] * g + m[8] * b
                if (sat != 1f) {
                    val y = lw[0] * lr + lw[1] * lg + lw[2] * lb
                    lr = y + sat * (lr - y)
                    lg = y + sat * (lg - y)
                    lb = y + sat * (lb - y)
                }
                rr[o] = lr
                gg[o] = lg
                bb[o] = lb
                o++
            }
        }

        if (nrRadius > 0) chromaDenoise(rr, gg, bb, rw, rh, nrRadius)

        for (k in rr.indices) {
            rr[k] = encode(rr[k])
            gg[k] = encode(gg[k])
            bb[k] = encode(bb[k])
        }

        val out = ByteArray(crop.width * count * 3)
        var q = 0
        if (sharpAmount > 0f) {
            val yy = FloatArray(rw * rh) { lw[0] * rr[it] + lw[1] * gg[it] + lw[2] * bb[it] }
            for (j in mg until mg + count) {
                for (i in mg until mg + crop.width) {
                    val k = j * rw + i
                    val blur = (4f * yy[k] + 2f * (yy[k - 1] + yy[k + 1] + yy[k - rw] + yy[k + rw]) +
                        yy[k - rw - 1] + yy[k - rw + 1] + yy[k + rw - 1] + yy[k + rw + 1]) / 16f
                    val d = (sharpAmount * (yy[k] - blur)).coerceIn(-0.12f, 0.12f)
                    out[q++] = byte(rr[k] + d)
                    out[q++] = byte(gg[k] + d)
                    out[q++] = byte(bb[k] + d)
                }
            }
        } else {
            for (j in mg until mg + count) {
                for (i in mg until mg + crop.width) {
                    val k = j * rw + i
                    out[q++] = byte(rr[k])
                    out[q++] = byte(gg[k])
                    out[q++] = byte(bb[k])
                }
            }
        }
        return out
    }

    private fun interpolate(plane: FloatArray, centre: Int, key: Int): Float {
        val offsets = tapOffset[key]!!
        val weights = tapWeight[key]!!
        var sum = 0f
        for (t in offsets.indices) sum += plane[centre + offsets[t]] * weights[t]
        return sum
    }

    /** Blurs only the colour difference channels, so fine detail and grain keep their sharpness. */
    private fun chromaDenoise(r: FloatArray, g: FloatArray, b: FloatArray, w: Int, h: Int, radius: Int) {
        val n = w * h
        val y = FloatArray(n) { luma[0] * r[it] + luma[1] * g[it] + luma[2] * b[it] }
        val cr = FloatArray(n) { r[it] - y[it] }
        val cb = FloatArray(n) { b[it] - y[it] }
        boxBlur(cr, w, h, radius)
        boxBlur(cb, w, h, radius)
        for (k in 0 until n) {
            val nr = y[k] + cr[k]
            val nb = y[k] + cb[k]
            r[k] = nr
            b[k] = nb
            g[k] = (y[k] - luma[0] * nr - luma[2] * nb) / luma[1]
        }
    }

    private fun boxBlur(a: FloatArray, w: Int, h: Int, radius: Int) {
        val line = FloatArray(maxOf(w, h))
        for (j in 0 until h) {
            for (i in 0 until w) line[i] = a[j * w + i]
            for (i in 0 until w) {
                var sum = 0f
                for (d in -radius..radius) sum += line[(i + d).coerceIn(0, w - 1)]
                a[j * w + i] = sum / (2 * radius + 1)
            }
        }
        for (i in 0 until w) {
            for (j in 0 until h) line[j] = a[j * w + i]
            for (j in 0 until h) {
                var sum = 0f
                for (d in -radius..radius) sum += line[(j + d).coerceIn(0, h - 1)]
                a[j * w + i] = sum / (2 * radius + 1)
            }
        }
    }

    private fun clamp(v: Float) = if (v < 0f) 0f else if (v > 1f) 1f else v

    private fun encode(v: Float): Float = lut[(clamp(v) * (LUT_SIZE - 1) + 0.5f).toInt()]

    private fun byte(v: Float): Byte = (clamp(v) * 255f + 0.5f).toInt().toByte()

    private companion object {
        const val STRIP = 64
        const val LUT_SIZE = 65536
    }
}

/** ITU-R BT.709 transfer function. */
object Rec709 {
    fun encode(l: Float): Float = if (l < 0.018f) 4.5f * l else 1.099f * l.pow(0.45f) - 0.099f
    fun decode(v: Float): Float = if (v < 0.081f) v / 4.5f else ((v + 0.099f) / 1.099f).pow(1f / 0.45f)
}
