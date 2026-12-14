package dev.voicelauncher.agent

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import android.widget.FrameLayout

/**
 * Borderless drop-shadow host for floating TYPE_ACCESSIBILITY_OVERLAY windows.
 *
 * Service-hosted WindowManager overlays do not reliably render noticeable RenderNode
 * elevation shadows across all screen positions and themes, so this container draws a
 * soft dual-layer Gaussian drop shadow (tight contact shadow + diffused ambient shadow)
 * strictly outside the child's rounded silhouette using clipOutPath.
 */
open class OverlayShadowLayout(
    context: Context,
    private val cornerRadiusPx: Float,
) : FrameLayout(context) {

    private val density = context.resources.displayMetrics.density
    private val cardRect = RectF()
    private val shadowRect = RectF()
    private val cardPath = Path()

    private val ambientPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val contactPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private var ambientOffsetYPx = 0f
    private var contactOffsetYPx = 0f

    init {
        setWillNotDraw(false)
        clipChildren = false
        clipToPadding = false
        setShadowProfile(
            ambientBlurDp = 16f,
            ambientOffsetYDp = 7f,
            ambientAlpha = 165,
            contactBlurDp = 6f,
            contactOffsetYDp = 2.5f,
            contactAlpha = 130,
        )
    }

    fun setShadowProfile(
        ambientBlurDp: Float,
        ambientOffsetYDp: Float,
        ambientAlpha: Int,
        contactBlurDp: Float,
        contactOffsetYDp: Float,
        contactAlpha: Int,
    ) {
        val ambientRadius = (ambientBlurDp * density).coerceAtLeast(1f)
        val contactRadius = (contactBlurDp * density).coerceAtLeast(1f)
        ambientOffsetYPx = ambientOffsetYDp * density
        contactOffsetYPx = contactOffsetYDp * density
        ambientPaint.color = Color.argb(ambientAlpha.coerceIn(0, 255), 0, 0, 0)
        ambientPaint.maskFilter = BlurMaskFilter(ambientRadius, BlurMaskFilter.Blur.NORMAL)
        contactPaint.color = Color.argb(contactAlpha.coerceIn(0, 255), 0, 0, 0)
        contactPaint.maskFilter = BlurMaskFilter(contactRadius, BlurMaskFilter.Blur.NORMAL)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val child = getChildAt(0) ?: return
        if (child.visibility != View.VISIBLE || child.width <= 0 || child.height <= 0) return

        val left = child.left + child.translationX
        val top = child.top + child.translationY
        val right = left + child.width
        val bottom = top + child.height

        cardRect.set(left, top, right, bottom)
        cardPath.rewind()
        cardPath.addRoundRect(cardRect, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW)

        val save = canvas.save()
        canvas.clipOutPath(cardPath)

        shadowRect.set(cardRect)
        shadowRect.offset(0f, ambientOffsetYPx)
        canvas.drawRoundRect(shadowRect, cornerRadiusPx, cornerRadiusPx, ambientPaint)

        shadowRect.set(cardRect)
        shadowRect.offset(0f, contactOffsetYPx)
        canvas.drawRoundRect(shadowRect, cornerRadiusPx, cornerRadiusPx, contactPaint)

        canvas.restoreToCount(save)
    }
}
