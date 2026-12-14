package dev.voicelauncher

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.roundToInt

/**
 * Minimal borderless monochrome slider for selecting discrete variable font axis values.
 */
class FontAxisSliderView(context: Context) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val trackHeightPx = 4f * density
    private val thumbRestRadiusPx = 7.5f * density
    private val thumbDragRadiusPx = 9.5f * density
    private val defaultDotRadiusPx = 2f * density
    private val horizontalInsetPx = thumbDragRadiusPx + 2f * density

    private val trackRect = RectF()
    private val activeRect = RectF()

    private val inactiveTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(46, 255, 255, 255)
    }
    private val activeTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(220, 255, 255, 255)
    }
    private val defaultDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(115, 255, 255, 255)
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }

    var axisLabel: String = ""
        set(v) {
            field = v
            updateContentDescription()
        }

    var minValue: Int = AppFontManager.MIN_WEIGHT
        private set

    var maxValue: Int = AppFontManager.MAX_WEIGHT
        private set

    var step: Int = AppFontManager.WEIGHT_STEP
        private set

    var defaultValue: Int = AppFontManager.DEFAULT_WEIGHT
        private set

    var reversed: Boolean = false
        private set

    var value: Int = AppFontManager.DEFAULT_WEIGHT
        set(v) {
            val normalized = snapValue(v)
            if (field != normalized) {
                field = normalized
                updateContentDescription()
                invalidate()
            }
        }

    var onValueChanged: ((Int) -> Unit)? = null

    private var dragging = false

    init {
        isClickable = true
        isFocusable = true
        updateContentDescription()
    }

    fun configure(
        label: String,
        min: Int,
        max: Int,
        step: Int,
        defaultValue: Int,
        initialValue: Int,
        reversed: Boolean = false,
    ) {
        this.axisLabel = label
        this.minValue = min
        this.maxValue = max
        this.step = step.coerceAtLeast(1)
        this.defaultValue = defaultValue
        this.reversed = reversed
        this.value = snapValue(initialValue)
        updateContentDescription()
        invalidate()
    }

    private fun updateContentDescription() {
        contentDescription = if (axisLabel.isNotEmpty()) "$axisLabel $value" else value.toString()
    }

    private fun snapValue(raw: Int): Int {
        val clamped = raw.coerceIn(minValue, maxValue)
        val steps = ((clamped - minValue).toFloat() / step).roundToInt()
        return (minValue + steps * step).coerceIn(minValue, maxValue)
    }

    private fun valueToFraction(v: Int): Float {
        val span = (maxValue - minValue).coerceAtLeast(1)
        val raw = if (reversed) {
            (maxValue - v).toFloat() / span
        } else {
            (v - minValue).toFloat() / span
        }
        return raw.coerceIn(0f, 1f)
    }

    private fun xToValue(x: Float): Int {
        val left = paddingLeft + horizontalInsetPx
        val right = width - paddingRight - horizontalInsetPx
        val spanPx = (right - left).coerceAtLeast(1f)
        val fraction = ((x - left) / spanPx).coerceIn(0f, 1f)
        val span = maxValue - minValue
        val raw = if (reversed) {
            maxValue - (fraction * span).roundToInt()
        } else {
            minValue + (fraction * span).roundToInt()
        }
        return snapValue(raw)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredHeight = (36 * density).toInt() + paddingTop + paddingBottom
        setMeasuredDimension(
            getDefaultSize(suggestedMinimumWidth, widthMeasureSpec),
            resolveSize(desiredHeight, heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val left = paddingLeft + horizontalInsetPx
        val right = width - paddingRight - horizontalInsetPx
        if (right <= left) return

        val centerY = paddingTop + (height - paddingTop - paddingBottom) * 0.5f
        val halfTrack = trackHeightPx * 0.5f

        trackRect.set(left, centerY - halfTrack, right, centerY + halfTrack)
        canvas.drawRoundRect(trackRect, halfTrack, halfTrack, inactiveTrackPaint)

        val thumbX = left + (right - left) * valueToFraction(value)
        activeRect.set(left, centerY - halfTrack, thumbX.coerceAtLeast(left), centerY + halfTrack)
        if (activeRect.width() > 0.5f) {
            canvas.drawRoundRect(activeRect, halfTrack, halfTrack, activeTrackPaint)
        }

        if (defaultValue in minValue..maxValue && defaultValue != value) {
            val defaultX = left + (right - left) * valueToFraction(defaultValue)
            canvas.drawCircle(defaultX, centerY, defaultDotRadiusPx, defaultDotPaint)
        }

        val thumbRadius = if (dragging) thumbDragRadiusPx else thumbRestRadiusPx
        canvas.drawCircle(thumbX, centerY, thumbRadius, thumbPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = true
                parent?.requestDisallowInterceptTouchEvent(true)
                updateFromTouch(event.x)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                updateFromTouch(event.x)
                return true
            }
            MotionEvent.ACTION_UP -> {
                updateFromTouch(event.x)
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                invalidate()
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun updateFromTouch(x: Float) {
        val next = xToValue(x)
        if (next != value) {
            value = next
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onValueChanged?.invoke(next)
        }
    }
}
