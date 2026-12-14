package dev.voicelauncher.agent

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import dev.voicelauncher.AppHaptics
import dev.voicelauncher.R

/**
 * Circular red stop button with a centered crisp white rounded-square stop glyph (no text).
 */
fun createAgentStopButton(
    context: Context,
    diameterDp: Float,
    onClick: () -> Unit,
): FrameLayout {
    val density = context.resources.displayMetrics.density
    val diameterPx = (diameterDp * density).toInt().coerceAtLeast(1)
    val squarePx = (diameterDp * 0.34f * density).toInt().coerceAtLeast(1)
    val squareRadiusPx = (diameterDp * 0.065f * density).coerceAtLeast(1.5f * density)

    val circleFill = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Color.parseColor("#D14C49"))
    }
    val circleMask = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Color.WHITE)
    }
    val stopGlyph = View(context).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = squareRadiusPx
            setColor(Color.WHITE)
        }
    }
    return FrameLayout(context).apply {
        contentDescription = context.getString(R.string.agent_stop_desc)
        isClickable = true
        isFocusable = true
        minimumWidth = diameterPx
        minimumHeight = diameterPx
        background = RippleDrawable(
            ColorStateList.valueOf(Color.argb(72, 255, 255, 255)),
            circleFill,
            circleMask,
        )
        addView(
            stopGlyph,
            FrameLayout.LayoutParams(squarePx, squarePx, Gravity.CENTER),
        )
        isHapticFeedbackEnabled = false
        setOnClickListener {
            AppHaptics.playHeavyThud(context)
            onClick()
        }
    }
}
