package dev.voicelauncher

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import kotlin.math.abs

class VoiceWaveView(context: Context) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val dotDiameter = 8f * density
    private val barGap = 8f * density
    private val maxBarHeight = 52f * density

    private val targets = FloatArray(BAR_COUNT)
    private val current = FloatArray(BAR_COUNT)
    private val rect = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    @Volatile
    private var active = false

    fun setListening(listening: Boolean) {
        active = listening
        if (listening) {
            visibility = VISIBLE
            postInvalidateOnAnimation()
        } else {
            for (i in 0 until BAR_COUNT) {
                targets[i] = 0f
                current[i] = 0f
            }
            visibility = GONE
        }
    }

    fun updateLevels(levels: FloatArray) {
        if (!active) return
        val n = minOf(BAR_COUNT, levels.size)
        for (i in 0 until n) {
            targets[i] = levels[i].coerceIn(0f, 1f)
        }
        postInvalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val totalWidth = (BAR_COUNT * dotDiameter + (BAR_COUNT - 1) * barGap + 16f * density).toInt()
        val totalHeight = (maxBarHeight + 16f * density).toInt()
        setMeasuredDimension(
            resolveSize(totalWidth, widthMeasureSpec),
            resolveSize(totalHeight, heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!active) return

        var needsMoreFrames = false
        for (i in 0 until BAR_COUNT) {
            val t = targets[i]
            val c = current[i]
            val factor = if (t > c) ATTACK else RELEASE
            val next = c + (t - c) * factor
            current[i] = if (next < 0.004f && t == 0f) 0f else next
            if (abs(t - current[i]) > 0.004f || current[i] > 0f) {
                needsMoreFrames = true
            }
        }

        val totalWidth = BAR_COUNT * dotDiameter + (BAR_COUNT - 1) * barGap
        val startX = (width - totalWidth) * 0.5f
        val centerY = height * 0.5f
        val radius = dotDiameter * 0.5f

        for (i in 0 until BAR_COUNT) {
            val level = current[i]
            val barHeight = dotDiameter + (maxBarHeight - dotDiameter) * level
            val left = startX + i * (dotDiameter + barGap)
            val top = centerY - barHeight * 0.5f
            paint.alpha = (170 + (85 * level).toInt()).coerceIn(170, 255)
            rect.set(left, top, left + dotDiameter, top + barHeight)
            canvas.drawRoundRect(rect, radius, radius, paint)
        }

        if (needsMoreFrames) {
            postInvalidateOnAnimation()
        }
    }

    companion object {
        const val BAR_COUNT = 7
        private const val ATTACK = 0.40f
        private const val RELEASE = 0.18f
    }
}
