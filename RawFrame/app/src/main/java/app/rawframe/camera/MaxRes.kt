package app.rawframe.camera

import android.annotation.TargetApi
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.os.Build
import android.util.Size

/**
 * Quad/nona-Bayer phones (48, 50, 108, 200 MP) give apps a binned RAW by default.
 * Android 12 added a maximum-resolution mode that reads every photosite. Only call these
 * when [supported] is true.
 */
@TargetApi(31)
object MaxRes {
    val supported: Boolean get() = Build.VERSION.SDK_INT >= 31

    fun rawSize(c: CameraCharacteristics): Size? {
        if (!supported) return null
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return null
        if (!caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR)) return null
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION) ?: return null
        return map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height }
    }

    fun minFrameNanos(c: CameraCharacteristics, size: Size): Long {
        if (!supported) return 0L
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION) ?: return 0L
        return try { map.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, size) } catch (e: Exception) { 0L }
    }

    /** Photosites under one colour filter, per side: 2 for quad Bayer, 3 for nona. */
    fun groupSize(c: CameraCharacteristics): Int {
        if (!supported) return 2
        return c.get(CameraCharacteristics.SENSOR_INFO_BINNING_FACTOR)?.width?.coerceIn(1, 4) ?: 2
    }

    /**
     * Android: if the camera offers REMOSAIC_REPROCESSING, its full-resolution RAW is the native
     * quad/nona mosaic; otherwise the sensor already outputs a regular Bayer pattern.
     */
    fun nativeGrouping(c: CameraCharacteristics): Int {
        if (!supported) return 1
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return 1
        return if (caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_REMOSAIC_REPROCESSING)) groupSize(c) else 1
    }

    fun preCorrectionArray(c: CameraCharacteristics): Rect? =
        if (supported) c.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE_MAXIMUM_RESOLUTION) else null

    fun markOutput(config: OutputConfiguration) {
        if (supported) config.addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
    }

    fun markRequest(b: CaptureRequest.Builder) {
        if (supported) b.set(CaptureRequest.SENSOR_PIXEL_MODE, CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
    }
}
