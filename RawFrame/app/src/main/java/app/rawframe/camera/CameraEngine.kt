package app.rawframe.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.util.Size
import android.view.Surface
import app.rawframe.pipeline.Meter
import app.rawframe.pipeline.Metering
import java.util.concurrent.Executor

/** A back camera that can deliver RAW. */
class Lens(
    val id: String,
    val characteristics: CameraCharacteristics,
    val rawSize: Size,
    val previewSize: Size,
    /** Small stream for the histogram and exposure meter. */
    val meterSize: Size,
    /** Every photosite of a quad/nona-Bayer sensor (Android 12+), or null. */
    val fullRawSize: Size? = null,
    val fullRawMinFrame: Long = 0L,
    /** Mosaic grouping of the full-resolution RAW: 1 Bayer, 2 quad, 3 nona. */
    val fullGrouping: Int = 1,
    /** Grouping the sensor physically has, for the manual override. */
    val sensorGrouping: Int = 2,
) {
    val megapixels: Int get() = Math.round(rawSize.width.toFloat() * rawSize.height / 1e6f)
    val fullMegapixels: Int get() = fullRawSize?.let { Math.round(it.width.toFloat() * it.height / 1e6f) } ?: 0
    val videoFormats: List<VideoFormat> by lazy { VideoFormats.list(this) }

    val sensorOrientation: Int = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    val focalLength: Float =
        characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f

    /** 35 mm equivalent, from the diagonal. */
    val equivalentFocal: Int = run {
        val s = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        if (s == null || focalLength == 0f) 0
        else Math.round(focalLength * 43.27f / Math.hypot(s.width.toDouble(), s.height.toDouble()).toFloat())
    }
    val isoRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
    val exposureRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
    val evRange = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
    val evStep: Float =
        characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
    val minFocusDiopters: Float =
        characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    val whiteBalanceModes: IntArray =
        characteristics.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()
    val stabilised: Boolean =
        characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
    val manualExposure: Boolean =
        characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true &&
            isoRange != null && exposureRange != null

    companion object {
        fun list(context: Context): List<Lens> {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            return manager.cameraIdList.mapNotNull { id ->
                val c = manager.getCameraCharacteristics(id)
                if (c.get(CameraCharacteristics.LENS_FACING) != CameraMetadata.LENS_FACING_BACK) return@mapNotNull null
                val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return@mapNotNull null
                if (!caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)) return@mapNotNull null
                val cfa = c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: return@mapNotNull null
                if (cfa !in 0..3) return@mapNotNull null // monochrome and infrared sensors
                val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return@mapNotNull null
                val raw = map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height }
                    ?: return@mapNotNull null
                val ratio = raw.width.toFloat() / raw.height

                // Closest shape to the sensor first, then the biggest within the limit.
                fun pick(sizes: Array<Size>?, maxWidth: Int, maxHeight: Int): Size? = sizes
                    ?.filter { it.width <= maxWidth && it.height <= maxHeight }
                    ?.sortedWith(
                        compareBy<Size> { Math.round(Math.abs(it.width.toFloat() / it.height - ratio) * 20) }
                            .thenByDescending { it.width * it.height },
                    )
                    ?.firstOrNull()

                // These limits are the preview + preview + RAW combination Android guarantees.
                val preview = pick(map.getOutputSizes(android.view.SurfaceHolder::class.java), 1920, 1080)
                    ?: return@mapNotNull null
                val meter = pick(map.getOutputSizes(ImageFormat.YUV_420_888), 640, 480) ?: return@mapNotNull null
                val full = MaxRes.rawSize(c)?.takeIf { it.width.toLong() * it.height > raw.width.toLong() * raw.height * 3 / 2 }
                if (full == null) {
                    Lens(id, c, raw, preview, meter)
                } else {
                    Lens(
                        id, c, raw, preview, meter, full, MaxRes.minFrameNanos(c, full),
                        MaxRes.nativeGrouping(c), MaxRes.groupSize(c).coerceAtLeast(2),
                    )
                }
            }.sortedBy { it.equivalentFocal }
        }
    }
}

/** What the user has dialled in. null means automatic. */
data class Settings(
    val iso: Int? = null,
    val shutterNanos: Long? = null,
    val evSteps: Int = 0,
    val focusDiopters: Float? = null,
    val whiteBalance: Int = CameraMetadata.CONTROL_AWB_MODE_AUTO,
)

class Readout(
    /** P = all auto, S = shutter locked, ISO = ISO locked, M = both locked. */
    val mode: String,
    val iso: Int,
    val shutterNanos: Long,
    val aperture: Float,
    /** In M only: how far the picture is from the metered exposure. */
    val meterStops: Float?,
)

/** [handler] is shared with the video engine so opening one camera always waits for the other to close. */
class CameraEngine(private val context: Context, private val listener: Listener, private val handler: Handler) {
    interface Listener {
        fun onReadout(readout: Readout)
        fun onMeter(meter: Meter)
        /** The image is only valid during this call, which runs on the camera thread. */
        fun onRaw(image: Image, result: TotalCaptureResult, lens: Lens, fullRes: Boolean)
        /** The phone refused the full-resolution setup; the binned RAW is being used instead. */
        fun onFullResUnavailable()
        fun onError(message: String)
    }

    private val executor = Executor { handler.post(it) }

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var rawReader: ImageReader? = null
    private var meterReader: ImageReader? = null
    private var preview: Surface? = null
    private var lens: Lens? = null
    private var settings = Settings()
    private var generation = 0
    private var fullRes = false
    private var lastIso = 100
    private var lastShutter = 10_000_000L
    private var lastFocus: Float? = null

    private var capturing = false
    private var captureDone: () -> Unit = {}
    private var image: Image? = null
    private var result: TotalCaptureResult? = null
    private var focusRegion: MeteringRectangle? = null

    // Metering. "exposure" is ISO x nanoseconds (x any digital boost) of the latest preview frame.
    private var exposure = 100.0 * 10_000_000
    private var target = 0.18f
    private var mean = 0.18f
    private var aeSettled = false
    private var drivenIso = 100
    private var drivenShutter = 10_000_000L
    private var lastMeter = 0L
    private var lastAdjust = 0L
    private var lastReadout = 0L

    @SuppressLint("MissingPermission")
    fun open(newLens: Lens, surface: Surface, newSettings: Settings, wantFullRes: Boolean) = handler.post {
        closeNow()
        lens = newLens
        preview = surface
        settings = newSettings
        fullRes = wantFullRes && newLens.fullRawSize != null && MaxRes.supported
        seedDriven()
        val mine = ++generation
        val rawSize = if (fullRes) newLens.fullRawSize!! else newLens.rawSize
        rawReader = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 2)
            .apply {
                setOnImageAvailableListener({ r ->
                    val next = r.acquireNextImage() ?: return@setOnImageAvailableListener
                    image?.close()
                    image = next
                    deliver()
                }, handler)
            }
        meterReader = ImageReader.newInstance(newLens.meterSize.width, newLens.meterSize.height, ImageFormat.YUV_420_888, 2)
            .apply {
                setOnImageAvailableListener({ r ->
                    val frame = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        meter(frame)
                    } finally {
                        frame.close()
                    }
                }, handler)
            }
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            manager.openCamera(newLens.id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (mine != generation) return camera.close()
                    device = camera
                    createSession(camera, surface, mine)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (mine == generation) listener.onError("Camera error $error")
                }
            }, handler)
        } catch (e: Exception) {
            listener.onError("Could not open camera: ${e.message}")
        }
    }

    private fun createSession(camera: CameraDevice, surface: Surface, mine: Int) {
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(configured: CameraCaptureSession) {
                if (mine != generation) return
                session = configured
                startPreview()
            }

            override fun onConfigureFailed(failed: CameraCaptureSession) {
                if (mine != generation) return
                val l = lens
                val s = preview
                if (fullRes && l != null && s != null) {
                    listener.onFullResUnavailable()
                    open(l, s, settings, false)
                } else {
                    listener.onError("This camera rejected the preview + RAW setup")
                }
            }
        }
        try {
            val raw = OutputConfiguration(rawReader!!.surface)
            if (fullRes) MaxRes.markOutput(raw)
            val outputs = listOf(
                OutputConfiguration(surface),
                OutputConfiguration(meterReader!!.surface),
                raw,
            )
            camera.createCaptureSession(
                SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor, callback),
            )
        } catch (e: Exception) {
            listener.onError("Could not start camera: ${e.message}")
        }
    }

    fun update(newSettings: Settings) = handler.post {
        if (newSettings.focusDiopters != settings.focusDiopters) focusRegion = null
        val exposureChanged = newSettings.iso != settings.iso || newSettings.shutterNanos != settings.shutterNanos
        settings = newSettings
        if (exposureChanged) seedDriven()
        startPreview()
    }

    /** Everything automatic again, including a tapped focus point. */
    fun reset() = handler.post {
        settings = Settings()
        focusRegion = null
        startPreview()
    }

    /** When one value is locked, start the other where the picture keeps its brightness. */
    private fun seedDriven() {
        val l = lens ?: return
        if (!l.manualExposure) return
        settings.iso?.let {
            drivenShutter = (exposure / it).toLong().coerceIn(l.exposureRange!!.lower, longestAutoShutter(l))
        }
        settings.shutterNanos?.let {
            drivenIso = (exposure / it).toInt().coerceIn(l.isoRange!!.lower, l.isoRange.upper)
        }
    }

    private fun longestAutoShutter(l: Lens) = minOf(l.exposureRange!!.upper, 500_000_000L).coerceAtLeast(l.exposureRange.lower)

    private fun meter(frame: Image) {
        val now = System.currentTimeMillis()
        if (now - lastMeter < 100) return
        lastMeter = now
        val plane = frame.planes[0]
        val m = Metering.measure(plane.buffer, frame.width, frame.height, plane.rowStride)
        listener.onMeter(m)
        mean = m.mean

        val l = lens ?: return
        val s = settings
        val isoLocked = s.iso != null
        val shutterLocked = s.shutterNanos != null
        if (!isoLocked && !shutterLocked) {
            // Learn what the phone's own metering considers correct for this kind of scene.
            if (aeSettled) {
                val unbiased = Metering.compensate(m.mean, -s.evSteps * l.evStep)
                target += (unbiased.coerceIn(0.03f, 0.5f) - target) * 0.2f
            }
            return
        }
        if (!l.manualExposure || (isoLocked && shutterLocked)) return

        // Wait for the last change to come out of the sensor before judging again.
        val frameMillis = (s.shutterNanos ?: drivenShutter) / 1_000_000
        if (now - lastAdjust < maxOf(300L, frameMillis * 6)) return
        val factor = Metering.correction(m.mean, Metering.compensate(target, s.evSteps * l.evStep))
        if (factor == 1f) return
        lastAdjust = now
        if (isoLocked) {
            drivenShutter = (drivenShutter * factor.toDouble()).toLong()
                .coerceIn(l.exposureRange!!.lower, longestAutoShutter(l))
        } else {
            // Round away from the current value so low ISOs cannot get stuck.
            val next = drivenIso * factor
            drivenIso = (if (factor > 1f) Math.ceil(next.toDouble()) else Math.floor(next.toDouble())).toInt()
                .coerceIn(l.isoRange!!.lower, l.isoRange.upper)
        }
        startPreview()
    }

    private fun builder(template: Int, vararg targets: Surface): CaptureRequest.Builder? {
        val camera = device ?: return null
        val l = lens ?: return null
        val c = l.characteristics
        val b = camera.createCaptureRequest(template)
        for (t in targets) b.addTarget(t)
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        val s = settings
        b.set(
            CaptureRequest.CONTROL_AWB_MODE,
            if (l.whiteBalanceModes.contains(s.whiteBalance)) s.whiteBalance else CameraMetadata.CONTROL_AWB_MODE_AUTO,
        )

        fun off(key: CaptureRequest.Key<Int>, available: IntArray?) {
            if (available?.contains(0) == true) b.set(key, 0)
        }
        off(CaptureRequest.NOISE_REDUCTION_MODE, c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES))
        off(CaptureRequest.EDGE_MODE, c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES))
        off(CaptureRequest.HOT_PIXEL_MODE, c.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES))
        // The map travels with the DNG; the sensor data itself is not changed by asking for it.
        b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
        if (l.stabilised) {
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
        }

        if (l.manualExposure && (s.iso != null || s.shutterNanos != null)) {
            val shutter = (s.shutterNanos ?: drivenShutter).coerceIn(l.exposureRange!!.lower, l.exposureRange.upper)
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, (s.iso ?: drivenIso).coerceIn(l.isoRange!!.lower, l.isoRange.upper))
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, shutter)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(shutter, 33_333_333L))
            // No digital gain in the viewfinder, so it shows what the RAW holds.
            if (c.get(CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE) != null) {
                b.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, 100)
            }
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, s.evSteps)
        }

        val afModes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        val region = focusRegion
        if (s.focusDiopters != null) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, s.focusDiopters)
        } else if (region != null && afModes.contains(CameraMetadata.CONTROL_AF_MODE_AUTO)) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
        } else if (afModes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }
        return b
    }

    private fun previewBuilder(): CaptureRequest.Builder? {
        val screen = preview ?: return null
        val meterSurface = meterReader?.surface ?: return null
        val b = builder(CameraDevice.TEMPLATE_PREVIEW, screen, meterSurface) ?: return null
        // Bring the viewfinder as close to the saved Rec.709 file as the ISP allows.
        val tonemaps = lens!!.characteristics.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
        if (tonemaps?.contains(CameraMetadata.TONEMAP_MODE_PRESET_CURVE) == true) {
            b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_PRESET_CURVE)
            b.set(CaptureRequest.TONEMAP_PRESET_CURVE, CameraMetadata.TONEMAP_PRESET_CURVE_REC709)
        }
        return b
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, r: TotalCaptureResult) {
            val iso = r.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
            val shutter = r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
            // Some phones add digital gain on top of ISO in low light.
            val boost = r.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100
            exposure = iso.toDouble() * shutter * boost / 100
            lastIso = iso
            lastShutter = shutter
            lastFocus = r.get(CaptureResult.LENS_FOCUS_DISTANCE)
            val aeState = r.get(CaptureResult.CONTROL_AE_STATE)
            aeSettled = aeState == CameraMetadata.CONTROL_AE_STATE_CONVERGED ||
                aeState == CameraMetadata.CONTROL_AE_STATE_LOCKED ||
                aeState == CameraMetadata.CONTROL_AE_STATE_FLASH_REQUIRED
            val now = System.currentTimeMillis()
            if (now - lastReadout < 200) return
            lastReadout = now
            val isoLocked = settings.iso != null
            val shutterLocked = settings.shutterNanos != null
            val mode = when {
                isoLocked && shutterLocked -> "M"
                shutterLocked -> "S"
                isoLocked -> "ISO"
                else -> "P"
            }
            val off = if (mode == "M") Metering.stops(mean, target) else null
            listener.onReadout(Readout(mode, iso, shutter, r.get(CaptureResult.LENS_APERTURE) ?: 0f, off))
        }
    }

    private fun startPreview() {
        val s = session ?: return
        try {
            val b = previewBuilder() ?: return
            s.setRepeatingRequest(b.build(), previewCallback, handler)
        } catch (e: Exception) {
            listener.onError("Preview failed: ${e.message}")
        }
    }

    /** [x] and [y] are 0..1 across the portrait viewfinder. */
    fun focusAt(x: Float, y: Float) = handler.post {
        val l = lens ?: return@post
        val s = session ?: return@post
        if (settings.focusDiopters != null) return@post
        val active: Rect = l.characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@post
        if ((l.characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) == 0) return@post
        val (sx, sy) = if (l.sensorOrientation == 270) (1 - y) to x else y to (1 - x)
        val half = active.width() / 16
        val cx = (sx * active.width()).toInt().coerceIn(half, active.width() - half - 1)
        val cy = (sy * active.height()).toInt().coerceIn(half, active.height() - half - 1)
        focusRegion = MeteringRectangle(cx - half, cy - half, half * 2, half * 2, MeteringRectangle.METERING_WEIGHT_MAX)
        try {
            startPreview()
            val trigger = previewBuilder() ?: return@post
            trigger.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            s.capture(trigger.build(), null, handler)
        } catch (e: Exception) {
            listener.onError("Focus failed: ${e.message}")
        }
    }

    /** One frame straight off the sensor. [done] fires if no RAW will be delivered. */
    fun capture(done: () -> Unit) = handler.post {
        val s = session
        val r = rawReader
        if (s == null || r == null || capturing) return@post done()
        try {
            val b = builder(CameraDevice.TEMPLATE_STILL_CAPTURE, r.surface) ?: return@post done()
            b.set(CaptureRequest.CONTROL_ENABLE_ZSL, false)
            if (fullRes) fullResRequest(b)
            capturing = true
            captureDone = done
            image?.close()
            image = null
            result = null
            val mine = generation
            s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    s: CameraCaptureSession, request: CaptureRequest, total: TotalCaptureResult,
                ) {
                    if (mine != generation) return
                    result = total
                    deliver()
                }

                override fun onCaptureFailed(s: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                    if (mine == generation) abandon("Capture failed")
                }

                override fun onCaptureBufferLost(
                    s: CameraCaptureSession, request: CaptureRequest, target: Surface, frameNumber: Long,
                ) {
                    if (mine == generation) abandon("The camera dropped that frame")
                }
            }, handler)
        } catch (e: Exception) {
            capturing = false
            listener.onError("Capture failed: ${e.message}")
            done()
        }
    }

    /**
     * Full-resolution frames run outside the binned mode's 3A, so freeze what the viewfinder settled on:
     * the same sensor exposure, white balance and focus distance.
     */
    private fun fullResRequest(b: CaptureRequest.Builder) {
        val l = lens ?: return
        MaxRes.markRequest(b)
        b.set(CaptureRequest.CONTROL_AF_REGIONS, null)
        b.set(CaptureRequest.CONTROL_AE_REGIONS, null)
        if (l.manualExposure) {
            val shutter = lastShutter.coerceIn(l.exposureRange!!.lower, l.exposureRange.upper)
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, lastIso.coerceIn(l.isoRange!!.lower, l.isoRange.upper))
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, shutter)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(shutter, l.fullRawMinFrame))
        } else {
            b.set(CaptureRequest.CONTROL_AE_LOCK, true)
        }
        b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
        val focus = settings.focusDiopters ?: lastFocus
        if (focus != null && l.minFocusDiopters > 0f) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focus)
        }
    }

    private fun abandon(message: String) {
        if (!capturing) return
        capturing = false
        listener.onError(message)
        captureDone()
    }

    private fun deliver() {
        val i = image ?: return
        val r = result ?: return
        val l = lens ?: return
        // Never pair a frame with another frame's exposure and colour data: drop the older half and wait.
        val resultTime = r.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
        if (resultTime != i.timestamp) {
            if (i.timestamp < resultTime) {
                i.close()
                image = null
            } else {
                result = null
            }
            return
        }
        image = null
        result = null
        capturing = false
        try {
            listener.onRaw(i, r, l, fullRes)
        } finally {
            i.close()
        }
    }

    fun close() = handler.post { closeNow() }

    private fun closeNow() {
        generation++
        session?.close()
        session = null
        device?.close()
        device = null
        image?.close()
        image = null
        result = null
        rawReader?.close()
        rawReader = null
        meterReader?.close()
        meterReader = null
        capturing = false
        focusRegion = null
        aeSettled = false
    }

    fun release() {
        close()
    }
}
