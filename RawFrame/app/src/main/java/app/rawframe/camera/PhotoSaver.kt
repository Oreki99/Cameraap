package app.rawframe.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.media.Image
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import app.rawframe.pipeline.CFA
import app.rawframe.pipeline.ColorScience
import app.rawframe.pipeline.ColourSpace
import app.rawframe.pipeline.Crop
import app.rawframe.pipeline.DevelopParams
import app.rawframe.pipeline.DngInfo
import app.rawframe.pipeline.DngWriter
import app.rawframe.pipeline.ExifData
import app.rawframe.pipeline.GainGrid
import app.rawframe.pipeline.Look
import app.rawframe.pipeline.RawDeveloper
import java.io.OutputStream
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A frame copied off the sensor, colour shading already corrected, ready to be saved on any thread. */
class Shot(
    private val pixels: ShortArray,
    val width: Int,
    val height: Int,
    private val params: DevelopParams,
    private val dng: DngInfo,
    private val exif: ExifData,
    val name: String,
) {
    val megapixels: Float get() = width.toFloat() * height / 1e6f

    fun saveJpeg(context: Context, look: Look, crop: Crop, fixVignette: Boolean): Uri =
        PhotoSaver.write(context, "$name.jpg", "image/jpeg") {
            val p = if (fixVignette) {
                DevelopParams(params.cfa, params.binning, params.black, params.white, params.wb, params.toXyz, dng.vignette)
            } else {
                params
            }
            RawDeveloper(pixels, width, height, p, look, crop).writeJpeg(it, exif)
        }

    fun saveDng(context: Context, crop: Crop): Uri = PhotoSaver.write(context, "$name.dng", "image/x-adobe-dng") {
        DngWriter.write(it, dng, pixels, width, height, crop)
    }
}

object PhotoSaver {
    fun newName(): String = "RF_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())

    /** Android's own DngCreator, kept as a fallback. It cannot describe quad-Bayer data. */
    fun saveSystemDng(
        context: Context, name: String, image: Image, result: TotalCaptureResult, lens: Lens, orientation: Int,
    ): Uri = write(context, "$name.dng", "image/x-adobe-dng") { out ->
        DngCreator(lens.characteristics, result).use {
            it.setOrientation(orientation)
            it.writeImage(out, image)
        }
    }

    /**
     * Copy the RAW buffer, correct the sensor's colour shading in place and gather the calibration
     * needed to develop it. [grouping] is 1 for Bayer, 2 or 3 for quad/nona Bayer data.
     */
    fun read(
        name: String, image: Image, result: TotalCaptureResult, lens: Lens, orientation: Int,
        maxRes: Boolean, grouping: Int,
    ): Shot {
        val c = lens.characteristics
        val bin = grouping.coerceAtLeast(1)
        val period = 2 * bin

        // Drop masked border pixels. Offsets stay on the mosaic period so the colour pattern keeps its phase.
        val array: Rect? = if (maxRes) MaxRes.preCorrectionArray(c)
        else c.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)
        val crop = if (array != null && image.width >= array.width() && image.height >= array.height() &&
            (image.width > array.width() || image.height > array.height()) &&
            array.right <= image.width && array.bottom <= image.height
        ) {
            val left = array.left - array.left % period
            val top = array.top - array.top % period
            val w = minOf(array.width() - array.width() % period, image.width - left)
            val h = minOf(array.height() - array.height() % period, image.height - top)
            Rect(left, top, left + w, top + h)
        } else {
            Rect(0, 0, image.width, image.height)
        }
        val width = crop.width()
        val height = crop.height()

        val plane = image.planes[0]
        val buffer = plane.buffer.duplicate().order(ByteOrder.nativeOrder())
        val pixels = ShortArray(width * height)
        for (y in 0 until height) {
            buffer.position((crop.top + y) * plane.rowStride + crop.left * 2)
            buffer.asShortBuffer().get(pixels, y * width, width)
        }

        val cfa = c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)!!
        val pattern = c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)!!
        val black = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.takeIf { it.size >= 4 }
            ?: FloatArray(4) { pattern.getOffsetForIndex(it % 2, it / 2).toFloat() }
        val white = result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
            ?: c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)!!

        val point = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
        val gains = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
        val rawNeutral = when {
            point != null -> FloatArray(3) { point[it].toFloat() }
            gains != null -> floatArrayOf(1f / gains.red, 2f / (gains.greenEven + gains.greenOdd), 1f / gains.blue)
            else -> floatArrayOf(1f, 1f, 1f)
        }
        // Largest value 1, so every multiplier is >= 1 and a clipped photosite stays clipped after white balance.
        val top = rawNeutral.maxOrNull()!!.coerceAtLeast(1e-6f)
        val neutral = FloatArray(3) { (rawNeutral[it] / top).coerceIn(0.01f, 1f) }
        val wb = FloatArray(3) { 1f / neutral[it] }

        // Lens shading: colour part baked into the data, luminance part kept separately.
        var vignette: GainGrid? = null
        if (c.get(CameraCharacteristics.SENSOR_INFO_LENS_SHADING_APPLIED) != true) {
            result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)?.let { map ->
                val values = FloatArray(map.gainFactorCount)
                map.copyGainFactors(values, 0)
                vignette = correctColourShading(
                    pixels, width, height, cfa, bin, black, white, map.columnCount, map.rowCount, values,
                )
            }
        }

        val (first, second) = calibrations(c)
        val toXyz = when {
            first != null -> ColorScience.cameraToXyz(neutral, first, second)
            else -> {
                // No factory calibration: fall back to the ISP's own white-balanced sensor-to-sRGB matrix.
                val isp = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
                val toSrgb = if (isp != null) matrix(isp) else ColorScience.IDENTITY
                ColorScience.multiply(ColourSpace.SRGB.toXyzD50, toSrgb)
            }
        }
        // A DNG must carry a colour matrix; derive one when the phone gave none.
        val dngFirst = first ?: ColorScience.Calibration(
            21, 6504f,
            ColorScience.multiply(ColorScience.diagonal(neutral[0], neutral[1], neutral[2]), ColorScience.invert(toXyz)),
            toXyz,
        )

        val noise = result.get(CaptureResult.SENSOR_NOISE_PROFILE)?.takeIf { it.isNotEmpty() }?.let { pairs ->
            doubleArrayOf(pairs.map { it.first }.average(), pairs.map { it.second }.average())
        }

        val now = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date())
        val exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
        val aperture = result.get(CaptureResult.LENS_APERTURE) ?: 0f
        val exif = ExifData(
            make = Build.MANUFACTURER,
            model = Build.MODEL,
            orientation = orientation,
            dateTime = now,
            exposureNanos = exposure,
            iso = iso,
            aperture = aperture,
            focalLength = lens.focalLength,
        )
        val dng = DngInfo(
            make = Build.MANUFACTURER, model = Build.MODEL, orientation = orientation, dateTime = now,
            exposureNanos = exposure, iso = iso, aperture = aperture, focalLength = lens.focalLength,
            cfa = cfa, binning = bin, black = black, white = white, neutral = neutral,
            first = dngFirst, second = if (first != null) second else null, noise = noise, vignette = vignette,
        )
        val params = DevelopParams(cfa, bin, black, white.toFloat(), wb, toXyz, null)
        return Shot(pixels, width, height, params, dng, exif, name)
    }

    /**
     * Phone lenses tint the corners (green/magenta/cyan) as well as darkening them. Android reports
     * per-channel gains; the ratio of each channel to the green gain is the colour shading. That
     * ratio is applied to the photosites here, so JPEG and DNG show even colour in every viewer.
     * The green gain alone, the vignetting, is returned for optional correction.
     */
    private fun correctColourShading(
        pixels: ShortArray, width: Int, height: Int, cfa: Int, bin: Int, black: FloatArray, white: Int,
        columns: Int, rows: Int, gains: FloatArray,
    ): GainGrid {
        val n = columns * rows
        val luminance = FloatArray(n) { (gains[it * 4 + 1] + gains[it * 4 + 2]) / 2f }
        // Gain map channel order is R, G on even rows, G on odd rows, B.
        val channelGrids = Array(4) { ch -> GainGrid(columns, rows, FloatArray(n) { gains[it * 4 + ch] / luminance[it].coerceAtLeast(1e-3f) }) }
        val period = 2 * bin
        val channelOf = IntArray(period * period) { i ->
            val r = i / period
            val col = i % period
            val cellRow = (r / bin) and 1
            when (CFA[cfa][cellRow * 2 + ((col / bin) and 1)]) {
                0 -> 0
                2 -> 3
                else -> if (cellRow == 0) 1 else 2
            }
        }
        val blackOf = FloatArray(period * period) { i -> black[((i / period / bin) and 1) * 2 + (((i % period) / bin) and 1)] }
        val rowsOf = Array(4) { FloatArray(columns) }
        for (y in 0 until height) {
            val fy = y / (height - 1f).coerceAtLeast(1f)
            for (ch in 0..3) channelGrids[ch].row(fy, rowsOf[ch])
            val rowPhase = (y % period) * period
            val base = y * width
            for (x in 0 until width) {
                val v = pixels[base + x].toInt() and 0xFFFF
                if (v >= white) continue
                val phase = rowPhase + x % period
                val ratio = GainGrid.along(rowsOf[channelOf[phase]], x / (width - 1f).coerceAtLeast(1f))
                val b = blackOf[phase]
                val out = (b + (v - b) * ratio + 0.5f).toInt().coerceIn(0, white)
                pixels[base + x] = out.toShort()
            }
        }
        return GainGrid(columns, rows, luminance)
    }

    private fun matrix(t: ColorSpaceTransform) = FloatArray(9) { t.getElement(it % 3, it / 3).toFloat() }

    /** The maker's factory colour calibration, the same data a DNG editor uses. */
    private fun calibrations(c: CameraCharacteristics): Pair<ColorScience.Calibration?, ColorScience.Calibration?> {
        fun calibration(
            illuminant: Int?,
            colour: CameraCharacteristics.Key<ColorSpaceTransform>,
            forward: CameraCharacteristics.Key<ColorSpaceTransform>,
            unit: CameraCharacteristics.Key<ColorSpaceTransform>,
        ): ColorScience.Calibration? {
            val cm = c.get(colour) ?: return null
            val fm = c.get(forward) ?: return null
            val code = illuminant ?: 21
            val cc = c.get(unit)
            return if (cc == null) ColorScience.Calibration(code, ColorScience.kelvinOf(code), matrix(cm), matrix(fm))
            else ColorScience.Calibration(code, ColorScience.kelvinOf(code), matrix(cm), matrix(fm), matrix(cc))
        }

        val first = calibration(
            c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1),
            CameraCharacteristics.SENSOR_COLOR_TRANSFORM1,
            CameraCharacteristics.SENSOR_FORWARD_MATRIX1,
            CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1,
        )
        val second = calibration(
            c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt(),
            CameraCharacteristics.SENSOR_COLOR_TRANSFORM2,
            CameraCharacteristics.SENSOR_FORWARD_MATRIX2,
            CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2,
        )
        return first to second
    }

    fun write(context: Context, fileName: String, mime: String, body: (OutputStream) -> Unit): Uri =
        insert(context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, fileName, mime, body)

    fun insert(context: Context, collection: Uri, fileName: String, mime: String, body: (OutputStream) -> Unit): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/RawFrame")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: error("could not create $fileName")
        try {
            resolver.openOutputStream(uri)!!.buffered(1 shl 20).use(body)
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Throwable) {
            resolver.delete(uri, null, null)
            throw e
        }
        return uri
    }
}
