package app.rawframe.pipeline

import kotlin.math.pow

/** How linear light becomes code values. */
enum class Transfer {
    SRGB, REC709, GAMMA22, ROMM;

    fun encode(l: Float): Float {
        val x = if (l < 0f) 0f else l
        return when (this) {
            SRGB -> if (x <= 0.0031308f) 12.92f * x else 1.055f * x.pow(1f / 2.4f) - 0.055f
            REC709 -> Rec709.encode(x)
            GAMMA22 -> x.pow(256f / 563f)
            ROMM -> if (x < 1f / 512f) 16f * x else x.pow(1f / 1.8f)
        }
    }

    fun decode(v: Float): Float {
        val x = if (v < 0f) 0f else v
        return when (this) {
            SRGB -> if (x <= 0.04045f) x / 12.92f else ((x + 0.055f) / 1.055f).pow(2.4f)
            REC709 -> Rec709.decode(x)
            GAMMA22 -> x.pow(563f / 256f)
            ROMM -> if (x < 16f / 512f) x / 16f else x.pow(1.8f)
        }
    }
}

/**
 * Output colour spaces for the developed JPEG. Each one embeds a matching ICC profile,
 * so colour-managed viewers show the same colours whichever is chosen.
 * Wide spaces (P3, 2020, Adobe, ProPhoto) only pay off in a colour-managed viewer or editor.
 */
enum class ColourSpace(
    val label: String,
    val iccName: String,
    /** rx, ry, gx, gy, bx, by, white x, white y */
    primaries: DoubleArray,
    val transfer: Transfer,
) {
    SRGB("sRGB", "sRGB (RawFrame)", doubleArrayOf(0.64, 0.33, 0.30, 0.60, 0.15, 0.06, 0.3127, 0.3290), Transfer.SRGB),
    DISPLAY_P3("P3", "Display P3 (RawFrame)", doubleArrayOf(0.680, 0.320, 0.265, 0.690, 0.150, 0.060, 0.3127, 0.3290), Transfer.SRGB),
    REC709("709", "Rec.709 (RawFrame)", doubleArrayOf(0.64, 0.33, 0.30, 0.60, 0.15, 0.06, 0.3127, 0.3290), Transfer.REC709),
    REC2020("2020", "Rec.2020 (RawFrame)", doubleArrayOf(0.708, 0.292, 0.170, 0.797, 0.131, 0.046, 0.3127, 0.3290), Transfer.REC709),
    ADOBE_RGB("ADOBE", "Adobe RGB (1998) compatible (RawFrame)", doubleArrayOf(0.64, 0.33, 0.21, 0.71, 0.15, 0.06, 0.3127, 0.3290), Transfer.GAMMA22),
    PROPHOTO("PROPHOTO", "ProPhoto RGB (RawFrame)", doubleArrayOf(0.7347, 0.2653, 0.1596, 0.8404, 0.0366, 0.0001, 0.3457, 0.3585), Transfer.ROMM);

    /** Linear RGB of this space to XYZ at the ICC D50 white, Bradford adapted. Row-major. */
    val toXyzD50: FloatArray = Primaries.toXyzD50(primaries)
    val fromXyzD50: FloatArray = ColorScience.invert(toXyzD50)
}

/** Done in double precision: ProPhoto's blue primary sits almost on the axis. */
internal object Primaries {
    private val D50 = doubleArrayOf(0.9642, 1.0, 0.8249)
    private val BRADFORD = doubleArrayOf(
        0.8951, 0.2664, -0.1614,
        -0.7502, 1.7135, 0.0367,
        0.0389, -0.0685, 1.0296,
    )

    fun toXyzD50(p: DoubleArray): FloatArray {
        fun xyz(x: Double, y: Double) = doubleArrayOf(x / y, 1.0, (1.0 - x - y) / y)
        val r = xyz(p[0], p[1])
        val g = xyz(p[2], p[3])
        val b = xyz(p[4], p[5])
        val w = xyz(p[6], p[7])
        val prim = doubleArrayOf(r[0], g[0], b[0], r[1], g[1], b[1], r[2], g[2], b[2])
        val s = apply(invert(prim), w)
        val m = DoubleArray(9) { prim[it] * s[it % 3] }
        val a = apply(BRADFORD, w)
        val d = apply(BRADFORD, D50)
        val scale = doubleArrayOf(d[0] / a[0], 0.0, 0.0, 0.0, d[1] / a[1], 0.0, 0.0, 0.0, d[2] / a[2])
        val adapt = multiply(invert(BRADFORD), multiply(scale, BRADFORD))
        val out = multiply(adapt, m)
        return FloatArray(9) { out[it].toFloat() }
    }

    private fun multiply(a: DoubleArray, b: DoubleArray) = DoubleArray(9) {
        val r = it / 3
        val c = it % 3
        a[r * 3] * b[c] + a[r * 3 + 1] * b[3 + c] + a[r * 3 + 2] * b[6 + c]
    }

    private fun apply(m: DoubleArray, v: DoubleArray) = DoubleArray(3) {
        m[it * 3] * v[0] + m[it * 3 + 1] * v[1] + m[it * 3 + 2] * v[2]
    }

    private fun invert(m: DoubleArray): DoubleArray {
        val a = m[0]; val b = m[1]; val c = m[2]
        val d = m[3]; val e = m[4]; val f = m[5]
        val g = m[6]; val h = m[7]; val i = m[8]
        val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
        return doubleArrayOf(
            (e * i - f * h) / det, (c * h - b * i) / det, (b * f - c * e) / det,
            (f * g - d * i) / det, (a * i - c * g) / det, (c * d - a * f) / det,
            (d * h - e * g) / det, (b * g - a * h) / det, (a * e - b * d) / det,
        )
    }
}
