package dev.voicelauncher

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Converts installed app icons into crisp, frameless monochrome white service glyphs
 * for the OLED-black home screen, inspired by Niagara Launcher's minimalist white icons.
 *
 * Pipeline:
 * 1. Android 13+ official AdaptiveIconDrawable.monochrome layer -> tinted white.
 * 2. AdaptiveIconDrawable.foreground layer when sparse (transparent backdrop) ->
 *    clean single-tone silhouette or luminance-preserving white glyph.
 * 3. Full-bleed adaptive or legacy bitmap icons -> uniform border color stripping
 *    to extract the floating white service logo, or high-contrast circular monochrome
 *    fallback for complex multi-color illustrations.
 * 4. Optical bounding-box normalization so every pinned app aligns to a uniform visual weight.
 */
class MonochromeIconRenderer(context: Context) {
    private val appContext = context.applicationContext
    private val pm: PackageManager = appContext.packageManager
    private val cache = ConcurrentHashMap<String, Drawable>()

    fun getCached(packageName: String): Drawable? = cache[packageName]

    fun clearCache() {
        cache.clear()
    }

    fun render(packageName: String): Drawable? {
        cache[packageName]?.let { return it }
        val raw = runCatching { pm.getApplicationIcon(packageName) }.getOrNull() ?: return null
        val rendered = renderFromDrawable(raw) ?: return null
        cache[packageName] = rendered
        return rendered
    }

    private fun renderFromDrawable(drawable: Drawable): Drawable? {
        val workBitmap = extractMonochromeGlyph(drawable) ?: return null
        val normalized = normalizeAndTint(workBitmap)
        workBitmap.recycle()
        return BitmapDrawable(appContext.resources, normalized)
    }

    private fun extractMonochromeGlyph(drawable: Drawable): Bitmap? {
        if (drawable is AdaptiveIconDrawable) {
            // Tier 1: Official Android 13+ monochrome layer
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val mono = drawable.monochrome?.constantState?.newDrawable()?.mutate()
                    ?: drawable.monochrome?.mutate()
                if (mono != null) {
                    val rawMono = renderAdaptiveLayer(mono)
                    val ratio = visiblePixelRatioInCircle(rawMono)
                    if (ratio in 0.005f..0.85f) {
                        val glyph = alphaOnlyMask(rawMono)
                        rawMono.recycle()
                        return glyph
                    }
                    rawMono.recycle()
                }
            }

            // Tier 2: Adaptive foreground layer (often already an isolated logo on transparent)
            val fg = drawable.foreground?.constantState?.newDrawable()?.mutate()
                ?: drawable.foreground?.mutate()
            if (fg != null) {
                val rawFg = renderAdaptiveLayer(fg)
                val fgRatio = visiblePixelRatioInCircle(rawFg)
                if (fgRatio in 0.01f..0.72f) {
                    val glyph = convertTransparentForeground(rawFg, fgRatio)
                    rawFg.recycle()
                    if (glyph != null) return glyph
                } else {
                    rawFg.recycle()
                }
            }

            // Tier 3a: Full-bleed adaptive icon -> render full composed adaptive icon and strip border
            val fullCopy = drawable.constantState?.newDrawable()?.mutate() ?: drawable
            val rawFull = renderComposedAdaptive(fullCopy)
            val glyph = convertFullBleedIcon(rawFull, isCircular = true)
            rawFull.recycle()
            return glyph
        }

        // Tier 3b: Legacy / non-adaptive drawable
        val legacyCopy = drawable.constantState?.newDrawable()?.mutate() ?: drawable
        val rawLegacy = renderLegacyDrawable(legacyCopy)
        val borderTransparent = borderTransparencyRatio(rawLegacy)
        val glyph = if (borderTransparent >= 0.50f) {
            convertTransparentForeground(rawLegacy, visiblePixelRatioInCircle(rawLegacy))
        } else {
            convertFullBleedIcon(rawLegacy, isCircular = false)
        }
        rawLegacy.recycle()
        return glyph
    }

    /**
     * Renders a single AdaptiveIconDrawable layer (monochrome or foreground) using the
     * 108dp canvas coordinate space, clipped to the central 72dp visible circle.
     */
    private fun renderAdaptiveLayer(layer: Drawable): Bitmap {
        val bmp = Bitmap.createBitmap(WORK_SIZE, WORK_SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val center = WORK_SIZE / 2f
        val clipPath = Path().apply {
            addCircle(center, center, ADAPTIVE_VISIBLE_RADIUS, Path.Direction.CW)
        }
        canvas.save()
        canvas.clipPath(clipPath)
        layer.setBounds(0, 0, WORK_SIZE, WORK_SIZE)
        layer.draw(canvas)
        canvas.restore()
        return bmp
    }

    /**
     * Renders a full AdaptiveIconDrawable centered inside the same visible circle region.
     */
    private fun renderComposedAdaptive(drawable: Drawable): Bitmap {
        val bmp = Bitmap.createBitmap(WORK_SIZE, WORK_SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val center = WORK_SIZE / 2f
        val left = (center - ADAPTIVE_VISIBLE_RADIUS).toInt()
        val top = (center - ADAPTIVE_VISIBLE_RADIUS).toInt()
        val right = (center + ADAPTIVE_VISIBLE_RADIUS).toInt()
        val bottom = (center + ADAPTIVE_VISIBLE_RADIUS).toInt()
        val clipPath = Path().apply {
            addCircle(center, center, ADAPTIVE_VISIBLE_RADIUS, Path.Direction.CW)
        }
        canvas.save()
        canvas.clipPath(clipPath)
        drawable.setBounds(left, top, right, bottom)
        drawable.draw(canvas)
        canvas.restore()
        return bmp
    }

    private fun renderLegacyDrawable(drawable: Drawable): Bitmap {
        val bmp = Bitmap.createBitmap(WORK_SIZE, WORK_SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val inset = WORK_SIZE / 6
        drawable.setBounds(inset, inset, WORK_SIZE - inset, WORK_SIZE - inset)
        drawable.draw(canvas)
        return bmp
    }

    private fun visiblePixelRatioInCircle(bmp: Bitmap): Float {
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        val cx = w / 2f
        val cy = h / 2f
        val rSq = ADAPTIVE_VISIBLE_RADIUS * ADAPTIVE_VISIBLE_RADIUS
        var total = 0
        var visible = 0
        for (y in 0 until h) {
            val dy = y - cy
            for (x in 0 until w) {
                val dx = x - cx
                if (dx * dx + dy * dy <= rSq) {
                    total++
                    if (Color.alpha(pixels[y * w + x]) >= 24) {
                        visible++
                    }
                }
            }
        }
        return if (total > 0) visible.toFloat() / total else 0f
    }

    private fun borderTransparencyRatio(bmp: Bitmap): Float {
        val w = bmp.width
        val h = bmp.height
        val inset = w / 6
        val left = inset + 2
        val top = inset + 2
        val right = w - inset - 3
        val bottom = h - inset - 3
        var total = 0
        var transparent = 0
        val step = 4
        var x = left
        while (x <= right) {
            if (Color.alpha(bmp.getPixel(x, top)) < 30) transparent++
            if (Color.alpha(bmp.getPixel(x, bottom)) < 30) transparent++
            total += 2
            x += step
        }
        var y = top + step
        while (y < bottom) {
            if (Color.alpha(bmp.getPixel(left, y)) < 30) transparent++
            if (Color.alpha(bmp.getPixel(right, y)) < 30) transparent++
            total += 2
            y += step
        }
        return if (total > 0) transparent.toFloat() / total else 0f
    }

    /**
     * Converts an official monochrome drawable (single-color on transparent) to pure white alpha mask.
     */
    private fun alphaOnlyMask(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        for (i in pixels.indices) {
            val a = Color.alpha(pixels[i])
            pixels[i] = if (a > 0) Color.argb(a, 255, 255, 255) else Color.TRANSPARENT
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, w, 0, 0, w, h)
        }
    }

    /**
     * Converts a sparse foreground glyph (sitting on transparent) into a crisp white glyph.
     * - Single-tone foreground -> pure white silhouette preserving anti-aliased alpha.
     * - Multi-tone with bright white highlights (e.g., white bubble + colored letters, or
     *   white badge + dark symbol, or white camera on colored square) -> preserves internal
     *   contrast so inner cutouts/logos remain crisp and legible.
     * - Multi-tone without bright highlights (e.g., dark text + colored accent) -> keeps all
     *   ink brightly visible in white with subtle luminance shading.
     */
    private fun convertTransparentForeground(src: Bitmap, fgRatio: Float): Bitmap? {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)

        val hist = IntArray(256)
        var opaqueCount = 0
        var brightCount = 0
        for (c in pixels) {
            if (Color.alpha(c) >= 200) {
                val lum = luminance(c)
                if (lum >= 0.82f) brightCount++
                hist[(lum * 255f).toInt().coerceIn(0, 255)]++
                opaqueCount++
            }
        }
        if (opaqueCount < 16) return null

        val p05 = percentileFromHist(hist, opaqueCount, 0.05f) / 255f
        val p95 = percentileFromHist(hist, opaqueCount, 0.95f) / 255f
        val lumSpread = p95 - p05
        val brightFrac = brightCount.toFloat() / opaqueCount

        val out = IntArray(w * h)
        when {
            lumSpread < 0.26f -> {
                // Single-tone glyph: clean pure-white silhouette
                for (i in pixels.indices) {
                    val a = Color.alpha(pixels[i])
                    out[i] = if (a > 0) Color.argb(a, 255, 255, 255) else Color.TRANSPARENT
                }
            }
            p95 >= 0.85f && (brightFrac >= 0.30f || (brightFrac >= 0.08f && fgRatio >= 0.45f)) -> {
                // White shape with darker cutouts/text (e.g., LINE bubble + colored letters,
                // white badge + dark symbol) OR colored badge containing a white foreground symbol.
                val span = max(lumSpread, 0.001f)
                val gamma = if (brightFrac >= 0.30f) 1.45f else 1.65f
                for (i in pixels.indices) {
                    val c = pixels[i]
                    val a = Color.alpha(c)
                    if (a == 0) {
                        out[i] = Color.TRANSPARENT
                    } else {
                        val normL = ((luminance(c) - p05) / span).coerceIn(0f, 1f)
                        val shaped = normL.pow(gamma)
                        val outA = (a * shaped).toInt().coerceIn(0, 255)
                        out[i] = if (outA > 0) Color.argb(outA, 255, 255, 255) else Color.TRANSPARENT
                    }
                }
            }
            else -> {
                // Multi-tone ink (e.g., black wordmark + colored accent, or sparse colorful logo):
                // keep the entire logo brightly visible in white with subtle tone preservation.
                val span = max(lumSpread, 0.001f)
                for (i in pixels.indices) {
                    val c = pixels[i]
                    val a = Color.alpha(c)
                    if (a == 0) {
                        out[i] = Color.TRANSPARENT
                    } else {
                        val normL = ((luminance(c) - p05) / span).coerceIn(0f, 1f)
                        val weight = 0.74f + 0.26f * (1f - normL)
                        val outA = (a * weight).toInt().coerceIn(0, 255)
                        out[i] = if (outA > 0) Color.argb(outA, 255, 255, 255) else Color.TRANSPARENT
                    }
                }
            }
        }

        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(out, 0, w, 0, 0, w, h)
        }
    }

    /**
     * Converts a full-bleed icon (opaque background fill + logo) into a frameless white glyph
     * by detecting and stripping a uniform border background color. Falls back to high-contrast
     * monochrome grayscale inside a clean circle if the icon has no uniform background.
     */
    private fun convertFullBleedIcon(src: Bitmap, isCircular: Boolean): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)

        val borderSamples = sampleBorderColors(src, isCircular)
        if (borderSamples.size >= 12) {
            val medianColor = medianRgb(borderSamples)
            val uniformCount = borderSamples.count { colorDistance(it, medianColor) <= 0.15f }
            val uniformity = uniformCount.toFloat() / borderSamples.size

            if (uniformity >= 0.55f) {
                val out = IntArray(w * h)
                var extractedPixels = 0
                var totalOpaque = 0
                for (i in pixels.indices) {
                    val c = pixels[i]
                    val a = Color.alpha(c)
                    if (a < 24) {
                        out[i] = Color.TRANSPARENT
                        continue
                    }
                    totalOpaque++
                    val dist = colorDistance(c, medianColor)
                    val factor = ((dist - 0.10f) / 0.18f).coerceIn(0f, 1f)
                    val outA = (a * factor).toInt().coerceIn(0, 255)
                    if (outA >= 64) extractedPixels++
                    out[i] = if (outA > 0) Color.argb(outA, 255, 255, 255) else Color.TRANSPARENT
                }
                val extractedRatio = if (totalOpaque > 0) extractedPixels.toFloat() / totalOpaque else 0f
                if (extractedRatio in 0.015f..0.88f) {
                    return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                        setPixels(out, 0, w, 0, 0, w, h)
                    }
                }
            }
        }

        // Complex multi-color illustration fallback: high-contrast monochrome grayscale in a clean circle
        return convertHighContrastMonochrome(src)
    }

    private fun convertHighContrastMonochrome(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)

        val cx = w / 2f
        val cy = h / 2f
        val maxR = ADAPTIVE_VISIBLE_RADIUS
        val maxRSq = maxR * maxR

        val hist = IntArray(256)
        var count = 0
        for (y in 0 until h) {
            val dy = y - cy
            for (x in 0 until w) {
                val dx = x - cx
                if (dx * dx + dy * dy > maxRSq) continue
                val c = pixels[y * w + x]
                if (Color.alpha(c) >= 128) {
                    hist[(luminance(c) * 255f).toInt().coerceIn(0, 255)]++
                    count++
                }
            }
        }
        val p10 = if (count > 0) percentileFromHist(hist, count, 0.10f) / 255f else 0f
        val p95 = if (count > 0) percentileFromHist(hist, count, 0.95f) / 255f else 1f
        val span = max(p95 - p10, 0.15f)

        val out = IntArray(w * h)
        for (y in 0 until h) {
            val dy = y - cy
            for (x in 0 until w) {
                val dx = x - cx
                val distSq = dx * dx + dy * dy
                val idx = y * w + x
                if (distSq > maxRSq) {
                    out[idx] = Color.TRANSPARENT
                    continue
                }
                val c = pixels[idx]
                val a = Color.alpha(c)
                if (a == 0) {
                    out[idx] = Color.TRANSPARENT
                    continue
                }
                // Soft anti-aliased edge on the circular mask
                val dist = sqrt(distSq)
                val edgeAlpha = (maxR - dist).coerceIn(0f, 1.5f) / 1.5f
                val normL = ((luminance(c) - p10) / span).coerceIn(0f, 1f)
                val shaped = (0.12f + 0.88f * normL.pow(1.15f))
                val outA = (a * shaped * edgeAlpha).toInt().coerceIn(0, 255)
                out[idx] = if (outA > 0) Color.argb(outA, 255, 255, 255) else Color.TRANSPARENT
            }
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(out, 0, w, 0, 0, w, h)
        }
    }

    /**
     * Finds the tight bounding box of the extracted white glyph and optically centers + scales it
     * into a uniform square bitmap with soft OLED-friendly white tint matching app labels.
     */
    private fun normalizeAndTint(glyph: Bitmap): Bitmap {
        val w = glyph.width
        val h = glyph.height
        val pixels = IntArray(w * h)
        glyph.getPixels(pixels, 0, w, 0, 0, w, h)

        var minX = w
        var minY = h
        var maxX = -1
        var maxY = -1
        for (y in 0 until h) {
            val rowOffset = y * w
            for (x in 0 until w) {
                if (Color.alpha(pixels[rowOffset + x]) >= 32) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }

        val out = Bitmap.createBitmap(OUTPUT_SIZE, OUTPUT_SIZE, Bitmap.Config.ARGB_8888)
        if (maxX < minX || maxY < minY) return out

        val glyphW = (maxX - minX + 1).toFloat()
        val glyphH = (maxY - minY + 1).toFloat()
        val maxDim = max(glyphW, glyphH)
        val targetMax = OUTPUT_SIZE * TARGET_FILL_FRACTION
        // Prevent tiny single-dot anomalies from over-scaling, while normalizing normal logos cleanly
        val scale = min(targetMax / maxDim, 2.2f)
        val dstW = glyphW * scale
        val dstH = glyphH * scale
        val dstLeft = (OUTPUT_SIZE - dstW) / 2f
        val dstTop = (OUTPUT_SIZE - dstH) / 2f

        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            alpha = GLYPH_WHITE_ALPHA
        }
        val srcRect = Rect(minX, minY, maxX + 1, maxY + 1)
        val dstRect = RectF(dstLeft, dstTop, dstLeft + dstW, dstTop + dstH)
        canvas.drawBitmap(glyph, srcRect, dstRect, paint)
        return out
    }

    private fun sampleBorderColors(bmp: Bitmap, isCircular: Boolean): List<Int> {
        val w = bmp.width
        val h = bmp.height
        val samples = ArrayList<Int>(48)
        if (isCircular) {
            val cx = w / 2f
            val cy = h / 2f
            val r = ADAPTIVE_VISIBLE_RADIUS * 0.92f
            val count = 48
            for (i in 0 until count) {
                val angle = (2.0 * Math.PI * i) / count
                val x = (cx + r * kotlin.math.cos(angle)).toInt().coerceIn(0, w - 1)
                val y = (cy + r * kotlin.math.sin(angle)).toInt().coerceIn(0, h - 1)
                val c = bmp.getPixel(x, y)
                if (Color.alpha(c) >= 200) samples.add(c)
            }
        } else {
            val inset = w / 6 + 3
            val maxCoord = w - inset - 1
            val step = max(1, (maxCoord - inset) / 12)
            var x = inset
            while (x <= maxCoord) {
                val top = bmp.getPixel(x, inset)
                val bot = bmp.getPixel(x, maxCoord)
                if (Color.alpha(top) >= 200) samples.add(top)
                if (Color.alpha(bot) >= 200) samples.add(bot)
                x += step
            }
            var y = inset + step
            while (y < maxCoord) {
                val left = bmp.getPixel(inset, y)
                val right = bmp.getPixel(maxCoord, y)
                if (Color.alpha(left) >= 200) samples.add(left)
                if (Color.alpha(right) >= 200) samples.add(right)
                y += step
            }
        }
        return samples
    }

    private fun medianRgb(colors: List<Int>): Int {
        val rs = IntArray(colors.size) { Color.red(colors[it]) }.apply { sort() }
        val gs = IntArray(colors.size) { Color.green(colors[it]) }.apply { sort() }
        val bs = IntArray(colors.size) { Color.blue(colors[it]) }.apply { sort() }
        val mid = colors.size / 2
        return Color.rgb(rs[mid], gs[mid], bs[mid])
    }

    private fun colorDistance(c1: Int, c2: Int): Float {
        val dr = (Color.red(c1) - Color.red(c2)) / 255f
        val dg = (Color.green(c1) - Color.green(c2)) / 255f
        val db = (Color.blue(c1) - Color.blue(c2)) / 255f
        return sqrt(0.30f * dr * dr + 0.59f * dg * dg + 0.11f * db * db)
    }

    private fun luminance(color: Int): Float {
        val r = Color.red(color) / 255f
        val g = Color.green(color) / 255f
        val b = Color.blue(color) / 255f
        return 0.2126f * r + 0.7152f * g + 0.0722f * b
    }

    private fun percentileFromHist(hist: IntArray, total: Int, fraction: Float): Int {
        val target = (total * fraction).toInt().coerceIn(0, max(total - 1, 0))
        var acc = 0
        for (i in hist.indices) {
            acc += hist[i]
            if (acc > target) return i
        }
        return 255
    }

    companion object {
        // 192px represents the full 108dp AdaptiveIconDrawable layer canvas -> central 72dp circle = 128px diameter.
        private const val WORK_SIZE = 192
        private const val ADAPTIVE_VISIBLE_RADIUS = WORK_SIZE / 3f
        private const val OUTPUT_SIZE = 128
        private const val TARGET_FILL_FRACTION = 0.78f
        private const val GLYPH_WHITE_ALPHA = 238
    }
}
