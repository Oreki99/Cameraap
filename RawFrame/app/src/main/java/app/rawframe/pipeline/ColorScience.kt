package app.rawframe.pipeline

import kotlin.math.abs

/** 3x3 matrices are row-major FloatArray(9). Follows the colour model in the DNG specification. */
object ColorScience {
    val IDENTITY = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

    class Calibration(
        /** EXIF LightSource code of the reference illuminant (same numbers Camera2 uses). */
        val illuminant: Int,
        /** Kelvin of the reference illuminant. */
        val temperature: Float,
        /** XYZ to reference camera. */
        val colorMatrix: FloatArray,
        /** White-balanced reference camera to XYZ D50. */
        val forwardMatrix: FloatArray,
        /** Reference camera to this individual unit. */
        val calibration: FloatArray = IDENTITY,
    )

    /**
     * Matrix from white-balanced camera RGB (camera RGB divided by [neutral]) to XYZ D50.
     * [neutral] is the raw camera response to a grey object (SENSOR_NEUTRAL_COLOR_POINT).
     * Follows the DNG specification: FM x D x inverse(CC), with D from the reference neutral.
     */
    fun cameraToXyz(neutral: FloatArray, a: Calibration, b: Calibration?): FloatArray {
        var forward = a.forwardMatrix
        var calibration = a.calibration
        if (b != null && abs(a.temperature - b.temperature) > 1f) {
            var weight = 0.5f // weight of illuminant a
            repeat(8) {
                val xyzToCamera = multiply(
                    mix(a.calibration, b.calibration, weight),
                    mix(a.colorMatrix, b.colorMatrix, weight),
                )
                val kelvin = kelvinOf(apply(invert(xyzToCamera), neutral))
                weight = ((1f / kelvin - 1f / b.temperature) / (1f / a.temperature - 1f / b.temperature))
                    .coerceIn(0f, 1f)
            }
            forward = mix(a.forwardMatrix, b.forwardMatrix, weight)
            calibration = mix(a.calibration, b.calibration, weight)
        }
        val inverseCalibration = invert(calibration)
        val reference = apply(inverseCalibration, neutral)
        val balance = diagonal(1f / reference[0], 1f / reference[1], 1f / reference[2])
        val undoWb = diagonal(neutral[0], neutral[1], neutral[2])
        return multiply(forward, multiply(balance, multiply(inverseCalibration, undoWb)))
    }

    /** Kelvin for an EXIF LightSource code, as used by SENSOR_REFERENCE_ILLUMINANT1/2. */
    fun kelvinOf(illuminant: Int): Float = when (illuminant) {
        3, 17 -> 2856f // tungsten, standard A
        24 -> 3200f // ISO studio tungsten
        15 -> 3450f // white fluorescent
        2, 14 -> 4230f // fluorescent, cool white fluorescent
        13, 23 -> 5003f // day white fluorescent, D50
        1, 4, 9, 18, 20 -> 5503f // daylight, flash, fine weather, standard B, D55
        19 -> 6774f // standard C
        11, 22 -> 7504f // shade, D75
        else -> 6504f // D65, cloudy, daylight fluorescent and unknown
    }

    /** McCamy's approximation. */
    private fun kelvinOf(xyz: FloatArray): Float {
        val sum = xyz[0] + xyz[1] + xyz[2]
        if (sum <= 0f) return 5000f
        val x = xyz[0] / sum
        val y = xyz[1] / sum
        val n = (x - 0.3320f) / (0.1858f - y)
        return (449f * n * n * n + 3525f * n * n + 6823.3f * n + 5520.33f).coerceIn(2000f, 15000f)
    }

    fun diagonal(a: Float, b: Float, c: Float) = floatArrayOf(a, 0f, 0f, 0f, b, 0f, 0f, 0f, c)

    private fun mix(a: FloatArray, b: FloatArray, weightA: Float) =
        FloatArray(9) { a[it] * weightA + b[it] * (1f - weightA) }

    fun multiply(a: FloatArray, b: FloatArray) = FloatArray(9) {
        val r = it / 3
        val c = it % 3
        a[r * 3] * b[c] + a[r * 3 + 1] * b[3 + c] + a[r * 3 + 2] * b[6 + c]
    }

    fun apply(m: FloatArray, v: FloatArray) = FloatArray(3) {
        m[it * 3] * v[0] + m[it * 3 + 1] * v[1] + m[it * 3 + 2] * v[2]
    }

    fun invert(m: FloatArray): FloatArray {
        val (a, b, c) = Triple(m[0], m[1], m[2])
        val (d, e, f) = Triple(m[3], m[4], m[5])
        val (g, h, i) = Triple(m[6], m[7], m[8])
        val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
        require(abs(det) > 1e-8f) { "singular colour matrix" }
        return floatArrayOf(
            (e * i - f * h) / det, (c * h - b * i) / det, (b * f - c * e) / det,
            (f * g - d * i) / det, (a * i - c * g) / det, (c * d - a * f) / det,
            (d * h - e * g) / det, (b * g - a * h) / det, (a * e - b * d) / det,
        )
    }
}
