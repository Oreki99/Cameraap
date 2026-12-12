package app.rawframe.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import app.rawframe.pipeline.Meter
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

object Theme {
    const val BLACK = 0xFF000000.toInt()
    const val WHITE = 0xFFF2F2F0.toInt()
    const val GREY = 0xFF7A7A78.toInt()
    const val ACCENT = 0xFFFFB000.toInt()
    val MONO: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
}

fun View.dp(v: Float) = v * resources.displayMetrics.density

/** Keeps its children at [ratio] (width / height), centred inside whatever space it gets. */
class AspectFrame(context: Context) : FrameLayout(context) {
    var ratio = 3f / 4f
        set(value) {
            field = value
            requestLayout()
        }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        var w = MeasureSpec.getSize(widthSpec)
        var h = MeasureSpec.getSize(heightSpec)
        if (w > h * ratio) w = (h * ratio).roundToInt() else h = (w / ratio).roundToInt()
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
        )
    }
}

/** Grid, level, histogram, self-timer count and focus square, drawn over the viewfinder. */
class Overlay(context: Context) : View(context) {
    var grid = false
        set(value) {
            field = value
            invalidate()
        }
    /** Tilt away from level in degrees, or null to hide the line. */
    var tilt: Float? = null
        set(value) {
            field = value
            if (grid) invalidate()
        }
    private var meter: Meter? = null
    var countdown = 0
        set(value) {
            field = value
            invalidate()
        }
    /** Share of the view's width and height the saved frame covers (aspect crop); the rest is shaded. */
    var keepWidth = 1f
        set(value) { field = value; invalidate() }
    var keepHeight = 1f
        set(value) { field = value; invalidate() }
    var onTap: (Float, Float) -> Unit = { _, _ -> }
    private var focusX = -1f
    private var focusY = -1f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val hide = Runnable {
        focusX = -1f
        invalidate()
    }

    fun show(next: Meter) {
        meter = next
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_UP) {
            focusX = e.x
            focusY = e.y
            invalidate()
            removeCallbacks(hide)
            postDelayed(hide, 1200)
            onTap(e.x / width, e.y / height)
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        if (keepWidth < 0.999f || keepHeight < 0.999f) {
            paint.style = Paint.Style.FILL
            paint.color = 0xB3000000.toInt()
            val sx = width * (1f - keepWidth) / 2f
            val sy = height * (1f - keepHeight) / 2f
            canvas.drawRect(0f, 0f, sx, height.toFloat(), paint)
            canvas.drawRect(width - sx, 0f, width.toFloat(), height.toFloat(), paint)
            canvas.drawRect(sx, 0f, width - sx, sy, paint)
            canvas.drawRect(sx, height - sy, width - sx, height.toFloat(), paint)
        }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(1f)
        if (grid) {
            paint.color = 0x55FFFFFF
            for (i in 1..2) {
                canvas.drawLine(width * i / 3f, 0f, width * i / 3f, height.toFloat(), paint)
                canvas.drawLine(0f, height * i / 3f, width.toFloat(), height * i / 3f, paint)
            }
        }
        val roll = tilt
        if (grid && roll != null) {
            paint.color = if (abs(roll) < 1f) Theme.ACCENT else Theme.WHITE
            canvas.save()
            canvas.rotate(roll, width / 2f, height / 2f)
            canvas.drawLine(width / 2f - dp(48f), height / 2f, width / 2f + dp(48f), height / 2f, paint)
            canvas.restore()
        }
        meter?.let { drawHistogram(canvas, it) }
        if (countdown > 0) {
            paint.style = Paint.Style.FILL
            paint.color = Theme.WHITE
            paint.textSize = dp(72f)
            paint.textAlign = Paint.Align.CENTER
            paint.typeface = Theme.MONO
            canvas.drawText(countdown.toString(), width / 2f, height / 2f - dp(40f), paint)
            paint.style = Paint.Style.STROKE
        }
        if (focusX >= 0) {
            paint.color = Theme.ACCENT
            val r = dp(28f)
            canvas.drawRect(focusX - r, focusY - r, focusX + r, focusY + r, paint)
        }
    }

    private fun drawHistogram(canvas: Canvas, m: Meter) {
        val bar = dp(1.5f)
        val w = bar * m.histogram.size
        val h = dp(40f)
        val left = width - w - dp(10f)
        val top = dp(10f)
        paint.style = Paint.Style.FILL
        paint.color = 0x80000000.toInt()
        canvas.drawRect(left - dp(4f), top - dp(4f), left + w + dp(4f), top + h + dp(4f), paint)
        var peak = 1
        for (v in m.histogram) peak = maxOf(peak, v)
        // The right edge turns amber when more than 1% of the frame is at white.
        val clipping = m.clipped > 0.01f
        for (i in m.histogram.indices) {
            paint.color = if (clipping && i >= 60) Theme.ACCENT else Theme.WHITE
            // Square root keeps small populations visible.
            val height = h * sqrt(m.histogram[i].toFloat() / peak)
            canvas.drawRect(left + i * bar, top + h - height, left + (i + 1) * bar, top + h, paint)
        }
        paint.style = Paint.Style.STROKE
    }
}

/** A horizontal click-stop dial, like the wheel on a camera body. */
class Dial(context: Context) : View(context) {
    private var labels: List<String> = emptyList()
    private var position = 0f
    private var selected = 0
    private var downX = 0f
    private var downPosition = 0f
    var onSelect: (Int) -> Unit = {}
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Theme.MONO
        textAlign = Paint.Align.CENTER
    }

    fun show(newLabels: List<String>, index: Int) {
        labels = newLabels
        selected = index.coerceIn(0, maxOf(0, labels.size - 1))
        position = selected.toFloat()
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (labels.isEmpty()) return false
        when (e.action) {
            MotionEvent.ACTION_DOWN -> {
                parent.requestDisallowInterceptTouchEvent(true)
                downX = e.x
                downPosition = position
            }
            MotionEvent.ACTION_MOVE -> {
                position = (downPosition - (e.x - downX) / dp(22f)).coerceIn(0f, labels.size - 1f)
                val next = position.roundToInt()
                if (next != selected) {
                    selected = next
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onSelect(next)
                }
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                position = selected.toFloat()
                invalidate()
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        if (labels.isEmpty()) return
        val mid = width / 2f
        paint.textSize = dp(15f)
        paint.color = Theme.ACCENT
        canvas.drawText(labels[selected], mid, dp(18f), paint)
        for (i in labels.indices) {
            val x = mid + (i - position) * dp(22f)
            if (x < 0 || x > width) continue
            val fade = (255 * (1f - abs(x - mid) / mid)).toInt().coerceIn(0, 255)
            paint.color = Theme.WHITE
            paint.alpha = fade
            paint.strokeWidth = dp(1f)
            canvas.drawLine(x, dp(30f), x, dp(if (i % 3 == 0) 44f else 38f), paint)
        }
        paint.color = Theme.ACCENT
        paint.strokeWidth = dp(2f)
        canvas.drawLine(mid, dp(26f), mid, dp(48f), paint)
    }
}

class ShutterButton(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    var video = false
        set(value) { field = value; invalidate() }
    var recording = false
        set(value) { field = value; invalidate() }

    init {
        isClickable = true
        contentDescription = "Shutter"
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = minOf(cx, cy) - dp(2f)
        paint.color = Theme.WHITE
        paint.alpha = if (isEnabled) 255 else 90
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(3f)
        canvas.drawCircle(cx, cy, r, paint)
        paint.style = Paint.Style.FILL
        if (video) paint.color = 0xFFE5322D.toInt()
        paint.alpha = if (isEnabled) 255 else 90
        if (recording) {
            val q = r * 0.45f
            canvas.drawRoundRect(cx - q, cy - q, cx + q, cy + q, dp(4f), dp(4f), paint)
        } else {
            canvas.drawCircle(cx, cy, r - dp(if (isPressed) 10f else 6f), paint)
        }
    }
}
