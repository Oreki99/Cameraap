package app.rawframe.pipeline

import java.nio.ByteBuffer
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

class Meter(
    /** 64 bins of display brightness, black to white. */
    val histogram: IntArray,
    /** Centre-weighted mean scene light, linear 0..1. */
    val mean: Float,
    /** Fraction of samples at or near white. */
    val clipped: Float,
)

/** Reads the viewfinder only. Nothing here touches a saved photo. */
object Metering {
    private val linear = FloatArray(256) { Rec709.decode(it / 255f) }

    fun measure(luma: ByteBuffer, width: Int, height: Int, rowStride: Int, step: Int = 4): Meter {
        val histogram = IntArray(64)
        var sum = 0f
        var weights = 0f
        var clipped = 0
        var count = 0
        for (y in 0 until height step step) {
            for (x in 0 until width step step) {
                val v = luma.get(y * rowStride + x).toInt() and 255
                histogram[v shr 2]++
                val centre = x > width / 4 && x < width * 3 / 4 && y > height / 4 && y < height * 3 / 4
                val weight = if (centre) 3f else 1f
                sum += linear[v] * weight
                weights += weight
                if (v >= 250) clipped++
                count++
            }
        }
        return Meter(histogram, sum / weights, clipped.toFloat() / count)
    }

    /** How far [mean] sits from [target], in stops. Positive is brighter. */
    fun stops(mean: Float, target: Float): Float =
        (ln(mean.coerceAtLeast(0.001f) / target.coerceAtLeast(0.001f)) / ln(2f))

    /**
     * Multiplier for whichever of ISO or shutter the camera is still choosing.
     * Half steps (in stops) with a dead band, so it settles despite the sensor's frame delay.
     */
    fun correction(mean: Float, target: Float): Float {
        if (kotlin.math.abs(stops(mean, target)) < 0.12f) return 1f
        return sqrt(target.coerceAtLeast(0.001f) / mean.coerceAtLeast(0.001f)).coerceIn(0.6f, 1.6f)
    }

    fun compensate(target: Float, stops: Float): Float = target * 2f.pow(stops)
}
