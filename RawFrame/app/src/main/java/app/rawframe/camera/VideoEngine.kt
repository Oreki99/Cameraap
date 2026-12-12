package app.rawframe.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.Surface
import java.io.File
import java.util.concurrent.Executor
import kotlin.math.ln

enum class VideoColour(val label: String) {
    /** Whatever the phone's own video look is. */
    STANDARD("STD"),
    REC709("709"),
    SRGB("sRGB"),
    /** A flat logarithmic curve that keeps highlight and shadow detail for grading. */
    LOG("LOG"),
}

class VideoOptions(
    val colour: VideoColour = VideoColour.REC709,
    /** 0 = best available (HEVC first), 1 = HEVC, 2 = H.264. */
    val codec: Int = 0,
    /** 0 standard, 1 high, 2 the encoder's maximum. */
    val bitrate: Int = 1,
    /** In-camera noise reduction and sharpening: 0 off, 1 fast, 2 high quality. */
    val processing: Int = 0,
)

class VideoEngine(private val context: Context, private val listener: Listener, private val handler: Handler) {
    interface Listener {
        fun onReadout(readout: Readout)
        fun onError(message: String)
        fun onRecordingStarted()
        /** [uri] is null when nothing usable was recorded. */
        fun onRecordingStopped(uri: Uri?)
    }

    private val executor = Executor { handler.post(it) }
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var preview: Surface? = null
    private var recorderSurface: Surface? = null
    private var recorder: MediaRecorder? = null
    private var file: ParcelFileDescriptor? = null
    private var uri: Uri? = null
    private var lens: Lens? = null
    private var format: VideoFormat? = null
    private var options = VideoOptions()
    private var settings = Settings()
    private var mime = MediaFormat.MIMETYPE_VIDEO_HEVC
    private var generation = 0
    private var recording = false
    private var lastIso = 100
    private var lastShutter = 10_000_000L
    private var lastReadout = 0L

    @SuppressLint("MissingPermission")
    fun open(newLens: Lens, surface: Surface, newFormat: VideoFormat, newSettings: Settings, newOptions: VideoOptions) =
        handler.post {
            closeNow()
            lens = newLens
            preview = surface
            format = newFormat
            settings = newSettings
            options = newOptions
            mime = when {
                newOptions.codec == 2 && MediaFormat.MIMETYPE_VIDEO_AVC in newFormat.mimes -> MediaFormat.MIMETYPE_VIDEO_AVC
                newOptions.codec == 1 && MediaFormat.MIMETYPE_VIDEO_HEVC in newFormat.mimes -> MediaFormat.MIMETYPE_VIDEO_HEVC
                else -> newFormat.mimes.first()
            }
            val mine = ++generation

            // A persistent encoder surface lets one camera session serve any number of recordings.
            // Preparing a throwaway recorder once gives the surface its size before the camera sees it.
            val persistent = MediaCodec.createPersistentInputSurface()
            try {
                val probe = newRecorder()
                try {
                    configure(probe, null, false, 0, persistent)
                    probe.prepare()
                } finally {
                    probe.release()
                }
            } catch (e: Exception) {
                persistent.release()
                listener.onError("The encoder refused ${newFormat.sizeLabel} at ${newFormat.fps} fps")
                return@post
            }
            recorderSurface = persistent

            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            try {
                manager.openCamera(newLens.id, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (mine != generation) return camera.close()
                        device = camera
                        createSession(camera, mine)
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

    private fun createSession(camera: CameraDevice, mine: Int) {
        val f = format ?: return
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(configured: CameraCaptureSession) {
                if (mine != generation) return
                session = configured
                repeat(false)
            }

            override fun onConfigureFailed(failed: CameraCaptureSession) {
                if (mine == generation) listener.onError("This camera rejected ${f.sizeLabel} at ${f.fps} fps")
            }
        }
        try {
            val outputs = listOf(OutputConfiguration(preview!!), OutputConfiguration(recorderSurface!!))
            val type = if (f.highSpeed) SessionConfiguration.SESSION_HIGH_SPEED else SessionConfiguration.SESSION_REGULAR
            camera.createCaptureSession(SessionConfiguration(type, outputs, executor, callback))
        } catch (e: Exception) {
            listener.onError("Could not start video: ${e.message}")
        }
    }

    fun update(newSettings: Settings) = handler.post {
        settings = newSettings
        repeat(recording)
    }

    fun reset() = update(Settings())

    private fun request(record: Boolean): CaptureRequest? {
        val camera = device ?: return null
        val l = lens ?: return null
        val f = format ?: return null
        val c = l.characteristics
        val b = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        b.addTarget(preview ?: return null)
        if (record) b.addTarget(recorderSurface ?: return null)
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, f.range)

        // Keep the whole field of view: no electronic stabilisation crop, no distortion-correction crop.
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        if (c.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES)
                ?.contains(CameraMetadata.DISTORTION_CORRECTION_MODE_OFF) == true
        ) {
            b.set(CaptureRequest.DISTORTION_CORRECTION_MODE, CameraMetadata.DISTORTION_CORRECTION_MODE_OFF)
        }
        if (l.stabilised) {
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
        }
        b.set(
            CaptureRequest.CONTROL_AWB_MODE,
            if (l.whiteBalanceModes.contains(settings.whiteBalance)) settings.whiteBalance else CameraMetadata.CONTROL_AWB_MODE_AUTO,
        )

        fun mode(key: CaptureRequest.Key<Int>, available: IntArray?, wanted: Int) {
            if (available?.contains(wanted) == true) b.set(key, wanted)
        }
        val nr = c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
        val edge = c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
        val level = when (options.processing) { 0 -> 0; 1 -> 1; else -> 2 } // OFF, FAST, HIGH_QUALITY share numbers
        mode(CaptureRequest.NOISE_REDUCTION_MODE, nr, level)
        mode(CaptureRequest.EDGE_MODE, edge, level)

        val tonemaps = c.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: intArrayOf()
        when (options.colour) {
            VideoColour.STANDARD -> Unit
            VideoColour.REC709, VideoColour.SRGB -> if (tonemaps.contains(CameraMetadata.TONEMAP_MODE_PRESET_CURVE)) {
                b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_PRESET_CURVE)
                b.set(
                    CaptureRequest.TONEMAP_PRESET_CURVE,
                    if (options.colour == VideoColour.SRGB) CameraMetadata.TONEMAP_PRESET_CURVE_SRGB
                    else CameraMetadata.TONEMAP_PRESET_CURVE_REC709,
                )
            }
            VideoColour.LOG -> if (tonemaps.contains(CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)) {
                val n = (c.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 32).coerceIn(2, 64)
                val points = FloatArray(n * 2)
                for (k in 0 until n) {
                    val t = k / (n - 1f)
                    val x = t * t // denser points near black, where the log curve bends most
                    points[k * 2] = x
                    points[k * 2 + 1] = log(x)
                }
                b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
                b.set(CaptureRequest.TONEMAP_CURVE, TonemapCurve(points, points, points))
            }
        }

        val s = settings
        if (!f.highSpeed && l.manualExposure && (s.iso != null || s.shutterNanos != null)) {
            val frame = 1_000_000_000L / f.fps
            val shutter = (s.shutterNanos ?: lastShutter)
                .coerceIn(l.exposureRange!!.lower, minOf(frame, l.exposureRange.upper).coerceAtLeast(l.exposureRange.lower))
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, (s.iso ?: lastIso).coerceIn(l.isoRange!!.lower, l.isoRange.upper))
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, shutter)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, frame)
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, s.evSteps)
        }

        val afModes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        if (s.focusDiopters != null) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, s.focusDiopters)
        } else if (afModes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        }
        return b.build()
    }

    /** Scene-linear 0..1 to a flat log signal; mid grey lands near 0.42. */
    private fun log(x: Float): Float {
        val o = 0.09f
        return ((ln(x + o) - ln(o)) / (ln(1f + o) - ln(o))).coerceIn(0f, 1f)
    }

    private val callback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, r: TotalCaptureResult) {
            val iso = r.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
            val shutter = r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
            lastIso = iso
            lastShutter = shutter
            val now = System.currentTimeMillis()
            if (now - lastReadout < 250) return
            lastReadout = now
            val f = format ?: return
            val mode = if (recording) "● REC" else "${f.sizeLabel} ${f.fpsLabel}"
            listener.onReadout(Readout(mode, iso, shutter, r.get(CaptureResult.LENS_APERTURE) ?: 0f, null))
        }
    }

    private fun repeat(record: Boolean) {
        val s = session ?: return
        try {
            val req = request(record) ?: return
            if (s is CameraConstrainedHighSpeedCaptureSession) {
                s.setRepeatingBurst(s.createHighSpeedRequestList(req), callback, handler)
            } else {
                s.setRepeatingRequest(req, callback, handler)
            }
        } catch (e: Exception) {
            listener.onError("Video preview failed: ${e.message}")
        }
    }

    /** [orientation] is the clockwise rotation, in degrees, players should apply. */
    fun startRecording(orientation: Int, audio: Boolean) = handler.post {
        if (recording || session == null) return@post
        val surface = recorderSurface ?: return@post
        val resolver = context.contentResolver
        var u: Uri? = null
        var pfd: ParcelFileDescriptor? = null
        var r: MediaRecorder? = null
        try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, PhotoSaver.newName() + ".mp4")
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/RawFrame")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            u = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: error("no storage")
            pfd = resolver.openFileDescriptor(u, "w") ?: error("no storage")
            r = newRecorder()
            configure(r, pfd, audio, orientation, surface)
            r.prepare()
            recorder = r
            file = pfd
            uri = u
            repeat(true)
            r.start()
            recording = true
            listener.onRecordingStarted()
        } catch (e: Exception) {
            try { r?.release() } catch (ignored: Exception) {}
            try { pfd?.close() } catch (ignored: Exception) {}
            if (u != null) resolver.delete(u, null, null)
            recorder = null
            file = null
            uri = null
            repeat(false)
            listener.onError("Recording failed: ${e.message}")
        }
    }

    fun stopRecording() = handler.post { finish() }

    private fun finish() {
        if (!recording) return
        recording = false
        repeat(false)
        var ok = true
        try {
            recorder?.stop()
        } catch (e: RuntimeException) {
            ok = false // stopped before any frame was written
        }
        recorder?.release()
        recorder = null
        try { file?.close() } catch (ignored: Exception) {}
        file = null
        val u = uri
        uri = null
        if (u != null) {
            val resolver = context.contentResolver
            if (ok) {
                val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                resolver.update(u, values, null, null)
            } else {
                resolver.delete(u, null, null)
            }
        }
        listener.onRecordingStopped(if (ok) u else null)
    }

    private fun newRecorder(): MediaRecorder =
        if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else @Suppress("DEPRECATION") MediaRecorder()

    private fun configure(r: MediaRecorder, out: ParcelFileDescriptor?, audio: Boolean, orientation: Int, surface: Surface) {
        val f = format!!
        if (audio) r.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
        r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        if (out != null) r.setOutputFile(out.fileDescriptor) else r.setOutputFile(File(context.cacheDir, "probe.mp4"))
        r.setVideoEncodingBitRate(bitrate(f))
        r.setVideoFrameRate(f.fps)
        r.setVideoSize(f.size.width, f.size.height)
        r.setVideoEncoder(
            if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264,
        )
        if (audio) {
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioSamplingRate(48_000)
            r.setAudioChannels(2)
            r.setAudioEncodingBitRate(256_000)
        }
        r.setInputSurface(surface)
        r.setOrientationHint(orientation)
    }

    private fun bitrate(f: VideoFormat): Int {
        val max = VideoFormats.maxBitrate(mime, f.size, f.fps).toLong()
        if (options.bitrate >= 2) return max.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val hevc = mime == MediaFormat.MIMETYPE_VIDEO_HEVC
        val bitsPerPixel = when (options.bitrate) {
            0 -> if (hevc) 0.07 else 0.12
            else -> if (hevc) 0.14 else 0.24
        }
        return (f.pixels * f.fps * bitsPerPixel).toLong()
            .coerceAtMost(max).coerceAtLeast(minOf(4_000_000L, max)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    val isRecording: Boolean get() = recording

    fun close() = handler.post { closeNow() }

    private fun closeNow() {
        generation++
        finish()
        session?.close()
        session = null
        device?.close()
        device = null
        recorderSurface?.release()
        recorderSurface = null
    }
}
