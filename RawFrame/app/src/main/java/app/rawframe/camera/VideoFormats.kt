package app.rawframe.camera

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Range
import android.util.Size
import android.view.SurfaceHolder
import kotlin.math.abs

/** One recordable combination: what the sensor can stream at this size and rate, and a hardware encoder can keep up with. */
class VideoFormat(
    val size: Size,
    val fps: Int,
    /** Needs a constrained high-speed session (usually 120/240 fps, limited manual control). */
    val highSpeed: Boolean,
    /** Auto-exposure frame-rate range to request. */
    val range: Range<Int>,
    /** Encoders able to take this size and rate, best first: HEVC then H.264. */
    val mimes: List<String>,
) {
    val pixels: Long get() = size.width.toLong() * size.height
    val sizeLabel: String get() = "${size.width}x${size.height}"
    val fpsLabel: String get() = if (highSpeed) "${fps}HS" else "$fps"
}

enum class VideoAspect(val label: String) { GATE("OPEN GATE"), WIDE("16:9"), ALL("ALL SIZES") }

object VideoFormats {
    private class Encoder(val mime: String, val caps: MediaCodecInfo.VideoCapabilities)

    private val encoders: List<Encoder> by lazy {
        val list = ArrayList<Encoder>()
        for (mime in listOf(MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC)) {
            for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
                if (!info.isEncoder || !info.isHardwareAccelerated) continue
                if (info.supportedTypes.none { it.equals(mime, ignoreCase = true) }) continue
                val caps = try { info.getCapabilitiesForType(mime).videoCapabilities } catch (e: Exception) { null } ?: continue
                list.add(Encoder(mime, caps))
            }
        }
        list
    }

    private fun mimesFor(size: Size, fps: Int): List<String> = encoders
        .filter { it.caps.areSizeAndRateSupported(size.width, size.height, fps.toDouble()) }
        .map { it.mime }
        .distinct()

    /** Highest bitrate any hardware encoder of [mime] accepts at this size. */
    fun maxBitrate(mime: String, size: Size, fps: Int): Int = encoders
        .filter { it.mime == mime && it.caps.areSizeAndRateSupported(size.width, size.height, fps.toDouble()) }
        .maxOfOrNull { it.caps.bitrateRange.upper } ?: 100_000_000

    /** Sensor aspect of the active array, for deciding which sizes are open gate. */
    fun sensorAspect(lens: Lens): Float {
        val a = lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        return if (a != null && a.height() > 0) a.width().toFloat() / a.height() else lens.rawSize.width.toFloat() / lens.rawSize.height
    }

    fun matches(f: VideoFormat, aspect: VideoAspect, sensor: Float): Boolean {
        val r = f.size.width.toFloat() / f.size.height
        return when (aspect) {
            VideoAspect.GATE -> abs(r - sensor) < 0.03f
            VideoAspect.WIDE -> abs(r - 16f / 9f) < 0.03f
            VideoAspect.ALL -> true
        }
    }

    /** Every size and rate, largest frames first and fastest rate first within a size. */
    fun list(lens: Lens): List<VideoFormat> {
        val c = lens.characteristics
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return emptyList()
        val ae = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()
        val out = ArrayList<VideoFormat>()
        val sizes = try { map.getOutputSizes(MediaRecorder::class.java) } catch (e: Exception) { null } ?: emptyArray()
        val rates = ae.map { it.upper }.distinct().sortedDescending()
        for (size in sizes) {
            if (size.width < 640) continue
            val minFrame = try { map.getOutputMinFrameDuration(MediaRecorder::class.java, size) } catch (e: Exception) { 0L }
            val sensorMax = if (minFrame > 0) (1e9 / minFrame + 0.5).toInt() else 30
            for (fps in rates) {
                if (fps > sensorMax) continue
                // A fixed range keeps the frame rate constant; otherwise take the tightest one ending at fps.
                val range = ae.filter { it.upper == fps }.maxByOrNull { it.lower } ?: continue
                val mimes = mimesFor(size, fps)
                if (mimes.isNotEmpty()) out.add(VideoFormat(size, fps, false, range, mimes))
            }
        }
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        if (caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO)) {
            val hsSizes = try { map.highSpeedVideoSizes } catch (e: Exception) { null } ?: emptyArray()
            for (size in hsSizes) {
                val normalMax = out.filter { it.size == size }.maxOfOrNull { it.fps } ?: 0
                val ranges = try { map.getHighSpeedVideoFpsRangesFor(size) } catch (e: Exception) { null } ?: emptyArray()
                for (r in ranges.filter { it.lower == it.upper && it.upper > normalMax }.distinctBy { it.upper }) {
                    val mimes = mimesFor(size, r.upper)
                    if (mimes.isNotEmpty()) out.add(VideoFormat(size, r.upper, true, r, mimes))
                }
            }
        }
        return out.sortedWith(compareByDescending<VideoFormat> { it.pixels }.thenByDescending { it.fps })
    }

    /** Viewfinder buffer for a format: the recording size for high speed, else the same shape at up to 1080p. */
    fun previewSize(lens: Lens, f: VideoFormat): Size {
        if (f.highSpeed) return f.size
        val map = lens.characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return f.size
        val ratio = f.size.width.toFloat() / f.size.height
        return map.getOutputSizes(SurfaceHolder::class.java)
            ?.filter { it.width <= 1920 && it.height <= 1080 && abs(it.width.toFloat() / it.height - ratio) < 0.03f }
            ?.maxByOrNull { it.width * it.height }
            ?: lens.previewSize
    }
}
