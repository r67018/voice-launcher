package dev.voicelauncher

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.graphics.fonts.FontStyle
import android.graphics.fonts.SystemFonts
import android.os.Build
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

data class FontAxisSpec(
    val tag: String,
    @StringRes val labelRes: Int,
    val minValue: Int,
    val maxValue: Int,
    val defaultValue: Int,
    val step: Int,
    val reversed: Boolean = false,
) {
    fun normalize(raw: Int): Int {
        val clamped = raw.coerceIn(minValue, maxValue)
        val steps = ((clamped - minValue).toFloat() / step).roundToInt()
        return (minValue + steps * step).coerceIn(minValue, maxValue)
    }
}

enum class JapaneseFont(
    val id: String,
    val displayName: String?,
    val variableAsset: String? = null,
    val staticWeights: Map<Int, String> = emptyMap(),
    val minWeight: Int = 100,
    val maxWeight: Int = 900,
) {
    SYSTEM(
        id = "system",
        displayName = null,
    ),
    IBM_PLEX_SANS_JP(
        id = "ibm_plex_sans_jp",
        displayName = "IBM Plex Sans JP",
        staticWeights = linkedMapOf(
            100 to "fonts/IBMPlexSansJP-Thin.ttf",
            200 to "fonts/IBMPlexSansJP-ExtraLight.ttf",
            300 to "fonts/IBMPlexSansJP-Light.ttf",
            400 to "fonts/IBMPlexSansJP-Regular.ttf",
            500 to "fonts/IBMPlexSansJP-Medium.ttf",
            600 to "fonts/IBMPlexSansJP-SemiBold.ttf",
            700 to "fonts/IBMPlexSansJP-Bold.ttf",
        ),
    ),
    LINE_SEED_JP(
        id = "line_seed_jp",
        displayName = "LINE Seed JP",
        staticWeights = linkedMapOf(
            100 to "fonts/LINESeedJP-Thin.ttf",
            400 to "fonts/LINESeedJP-Regular.ttf",
            700 to "fonts/LINESeedJP-Bold.ttf",
            800 to "fonts/LINESeedJP-ExtraBold.ttf",
        ),
    ),
    M_PLUS_ROUNDED_1C(
        id = "m_plus_rounded_1c",
        displayName = "M PLUS Rounded 1c",
        staticWeights = linkedMapOf(
            100 to "fonts/MPLUSRounded1c-Thin.ttf",
            300 to "fonts/MPLUSRounded1c-Light.ttf",
            400 to "fonts/MPLUSRounded1c-Regular.ttf",
            500 to "fonts/MPLUSRounded1c-Medium.ttf",
            700 to "fonts/MPLUSRounded1c-Bold.ttf",
            800 to "fonts/MPLUSRounded1c-ExtraBold.ttf",
            900 to "fonts/MPLUSRounded1c-Black.ttf",
        ),
    ),
    NOTO_SANS_JP(
        id = "noto_sans_jp",
        displayName = "Noto Sans JP",
        variableAsset = "fonts/NotoSansJP.ttf",
        minWeight = 100,
        maxWeight = 900,
    ),
    ZEN_KAKU_GOTHIC_NEW(
        id = "zen_kaku_gothic_new",
        displayName = "Zen Kaku Gothic New",
        staticWeights = linkedMapOf(
            300 to "fonts/ZenKakuGothicNew-Light.ttf",
            400 to "fonts/ZenKakuGothicNew-Regular.ttf",
            500 to "fonts/ZenKakuGothicNew-Medium.ttf",
            700 to "fonts/ZenKakuGothicNew-Bold.ttf",
            900 to "fonts/ZenKakuGothicNew-Black.ttf",
        ),
    ),
    ZEN_MARU_GOTHIC(
        id = "zen_maru_gothic",
        displayName = "Zen Maru Gothic",
        staticWeights = linkedMapOf(
            300 to "fonts/ZenMaruGothic-Light.ttf",
            400 to "fonts/ZenMaruGothic-Regular.ttf",
            500 to "fonts/ZenMaruGothic-Medium.ttf",
            700 to "fonts/ZenMaruGothic-Bold.ttf",
            900 to "fonts/ZenMaruGothic-Black.ttf",
        ),
    );

    val isVariableWeight: Boolean
        get() = variableAsset != null

    fun closestStaticEntry(targetWeight: Int): Pair<Int, String>? {
        if (staticWeights.isEmpty()) return null
        var bestWeight = -1
        var bestAsset: String? = null
        var bestDiff = Int.MAX_VALUE
        for ((w, asset) in staticWeights) {
            val diff = abs(w - targetWeight)
            if (diff < bestDiff || (diff == bestDiff && w > bestWeight)) {
                bestDiff = diff
                bestWeight = w
                bestAsset = asset
            }
        }
        return bestAsset?.let { bestWeight to it }
    }

    fun label(context: Context): String = displayName ?: context.getString(R.string.font_system)

    companion object {
        fun fromId(id: String?): JapaneseFont =
            entries.firstOrNull { it.id == id } ?: SYSTEM
    }
}

enum class EnglishFont(
    val id: String,
    val displayName: String?,
    val asset: String?,
    val minWeight: Int = 100,
    val maxWeight: Int = 900,
    val extraAxes: List<FontAxisSpec> = emptyList(),
) {
    SYSTEM(
        id = "system",
        displayName = null,
        asset = null,
    ),
    BRICOLAGE_GROTESQUE(
        id = "bricolage_grotesque",
        displayName = "Bricolage Grotesque",
        asset = "fonts/BricolageGrotesque.ttf",
        minWeight = 200,
        maxWeight = 800,
        extraAxes = listOf(
            FontAxisSpec(
                tag = "wdth",
                labelRes = R.string.font_axis_width,
                minValue = 75,
                maxValue = 100,
                defaultValue = 100,
                step = 1,
            ),
            FontAxisSpec(
                tag = "opsz",
                labelRes = R.string.font_axis_optical_size,
                minValue = 12,
                maxValue = 96,
                defaultValue = 16,
                step = 4,
            ),
        ),
    ),
    GEIST(
        id = "geist",
        displayName = "Geist",
        asset = "fonts/Geist.ttf",
        minWeight = 100,
        maxWeight = 900,
    ),
    GOOGLE_SANS_FLEX(
        id = "google_sans_flex",
        displayName = "Google Sans Flex",
        asset = "fonts/GoogleSansFlex.ttf",
        minWeight = 100,
        maxWeight = 900,
        extraAxes = listOf(
            FontAxisSpec(
                tag = "ROND",
                labelRes = R.string.font_axis_roundness,
                minValue = 0,
                maxValue = 100,
                defaultValue = 0,
                step = 5,
            ),
            FontAxisSpec(
                tag = "wdth",
                labelRes = R.string.font_axis_width,
                minValue = 25,
                maxValue = 150,
                defaultValue = 100,
                step = 5,
            ),
            FontAxisSpec(
                tag = "opsz",
                labelRes = R.string.font_axis_optical_size,
                minValue = 6,
                maxValue = 144,
                defaultValue = 18,
                step = 6,
            ),
            FontAxisSpec(
                tag = "slnt",
                labelRes = R.string.font_axis_slant,
                minValue = -10,
                maxValue = 0,
                defaultValue = 0,
                step = 1,
                reversed = true,
            ),
        ),
    ),
    INSTRUMENT_SANS(
        id = "instrument_sans",
        displayName = "Instrument Sans",
        asset = "fonts/InstrumentSans.ttf",
        minWeight = 400,
        maxWeight = 700,
        extraAxes = listOf(
            FontAxisSpec(
                tag = "wdth",
                labelRes = R.string.font_axis_width,
                minValue = 75,
                maxValue = 100,
                defaultValue = 100,
                step = 1,
            ),
        ),
    );

    fun formatVariationSettings(weight: Int, axisValues: Map<String, Int>): String {
        val clampedW = weight.coerceIn(minWeight, maxWeight)
        if (extraAxes.isEmpty()) return "'wght' $clampedW"
        val sb = StringBuilder(64)
        sb.append("'wght' ").append(clampedW)
        for (axis in extraAxes) {
            val v = axis.normalize(axisValues[axis.tag] ?: axis.defaultValue)
            sb.append(", '").append(axis.tag).append("' ").append(v)
        }
        return sb.toString()
    }

    fun formatDefaultVariationSettings(weight: Int): String =
        formatVariationSettings(weight, emptyMap())

    fun label(context: Context): String = displayName ?: context.getString(R.string.font_system)

    companion object {
        fun fromId(id: String?): EnglishFont =
            entries.firstOrNull { it.id == id } ?: SYSTEM
    }
}

/**
 * Manages independent Latin (English) and Japanese font selection plus global weight and
 * per-font variable axis adjustments using Android's native FontFamily fallback chain.
 */
object AppFontManager {
    const val MIN_WEIGHT = 100
    const val MAX_WEIGHT = 700
    const val DEFAULT_WEIGHT = 400
    const val WEIGHT_STEP = 50
    private const val BOLD_WEIGHT_OFFSET = 300

    private const val PREFS_NAME = "voice_launcher_fonts"
    private const val KEY_JAPANESE = "japanese_font"
    private const val KEY_ENGLISH = "english_font"
    private const val KEY_WEIGHT = "font_weight"
    private const val KEY_AXIS_PREFIX = "axis_"

    private val baseAssetFontCache = ConcurrentHashMap<String, Any>()
    private val previewCache = ConcurrentHashMap<String, Typeface>()
    private val cacheLock = Any()
    private val familyCache = LruCache<String, Any>(48)
    private val compositeCache = LruCache<String, Pair<Typeface, Typeface>>(32)

    @Volatile
    private var cachedSystemLatinVariableChecked = false
    @Volatile
    private var cachedSystemLatinVariableFile: File? = null
    @Volatile
    private var cachedSystemLatinBaseFont: Any? = null
    @Volatile
    private var latestRegularTypeface: Typeface? = null
    @Volatile
    private var latestBoldTypeface: Typeface? = null

    fun normalizeWeight(raw: Int): Int {
        val clamped = raw.coerceIn(MIN_WEIGHT, MAX_WEIGHT)
        val steps = ((clamped - MIN_WEIGHT).toFloat() / WEIGHT_STEP).roundToInt()
        return (MIN_WEIGHT + steps * WEIGHT_STEP).coerceIn(MIN_WEIGHT, MAX_WEIGHT)
    }

    fun boldWeightFor(baseWeight: Int): Int =
        (normalizeWeight(baseWeight) + BOLD_WEIGHT_OFFSET).coerceIn(MIN_WEIGHT, 900)

    fun getJapaneseFont(context: Context): JapaneseFont {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return JapaneseFont.fromId(prefs.getString(KEY_JAPANESE, null))
    }

    fun getEnglishFont(context: Context): EnglishFont {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return EnglishFont.fromId(prefs.getString(KEY_ENGLISH, null))
    }

    fun getFontWeight(context: Context): Int {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return normalizeWeight(prefs.getInt(KEY_WEIGHT, DEFAULT_WEIGHT))
    }

    fun getAxisValue(context: Context, font: EnglishFont, axis: FontAxisSpec): Int {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val key = axisPrefKey(font, axis)
        return axis.normalize(prefs.getInt(key, axis.defaultValue))
    }

    fun getAxisValues(context: Context, font: EnglishFont): Map<String, Int> {
        if (font.extraAxes.isEmpty()) return emptyMap()
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val result = LinkedHashMap<String, Int>(font.extraAxes.size)
        for (axis in font.extraAxes) {
            val key = axisPrefKey(font, axis)
            result[axis.tag] = axis.normalize(prefs.getInt(key, axis.defaultValue))
        }
        return result
    }

    fun setJapaneseFont(context: Context, font: JapaneseFont) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_JAPANESE, font.id)
            .apply()
    }

    fun setEnglishFont(context: Context, font: EnglishFont) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ENGLISH, font.id)
            .apply()
    }

    fun setFontWeight(context: Context, weight: Int) {
        val normalized = normalizeWeight(weight)
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_WEIGHT, normalized)
            .apply()
    }

    fun setAxisValue(context: Context, font: EnglishFont, axis: FontAxisSpec, value: Int) {
        val normalized = axis.normalize(value)
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(axisPrefKey(font, axis), normalized)
            .apply()
    }

    fun hasCustomParameters(context: Context, font: EnglishFont = getEnglishFont(context)): Boolean {
        if (getFontWeight(context) != DEFAULT_WEIGHT) return true
        if (font.extraAxes.isEmpty()) return false
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return font.extraAxes.any { axis ->
            axis.normalize(prefs.getInt(axisPrefKey(font, axis), axis.defaultValue)) != axis.defaultValue
        }
    }

    fun resetParameters(context: Context, font: EnglishFont = getEnglishFont(context)) {
        val editor = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_WEIGHT, DEFAULT_WEIGHT)
        for (axis in font.extraAxes) {
            editor.remove(axisPrefKey(font, axis))
        }
        editor.apply()
    }

    private fun axisPrefKey(font: EnglishFont, axis: FontAxisSpec): String =
        "$KEY_AXIS_PREFIX${font.id}_${axis.tag}"

    fun regular(context: Context): Typeface = resolvePair(context).first

    fun bold(context: Context): Typeface = resolvePair(context).second

    fun typeface(context: Context, bold: Boolean): Typeface =
        if (bold) bold(context) else regular(context)

    fun getCachedEnglishPreview(font: EnglishFont, bold: Boolean): Typeface? =
        previewCache["en:${font.id}:$bold"]

    fun getCachedJapanesePreview(font: JapaneseFont, bold: Boolean): Typeface? =
        previewCache["jp:${font.id}:$bold"]

    fun previewEnglish(context: Context, font: EnglishFont, bold: Boolean): Typeface {
        val key = "en:${font.id}:$bold"
        previewCache[key]?.let { return it }
        val previewWeight = if (bold) FontStyle.FONT_WEIGHT_BOLD else FontStyle.FONT_WEIGHT_NORMAL
        val built = if (font == EnglishFont.SYSTEM) {
            if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val variation = font.formatDefaultVariationSettings(previewWeight)
            val fam = getOrLoadEnglishFamily(context.applicationContext.assets, font, previewWeight, variation)
            if (fam != null) {
                buildComposite(primary = fam, fallback = null, weight = previewWeight)
            } else {
                if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
        } else {
            val base = runCatching {
                Typeface.createFromAsset(context.applicationContext.assets, font.asset!!)
            }.getOrDefault(Typeface.DEFAULT)
            if (bold) Typeface.create(base, Typeface.BOLD) else base
        }
        previewCache[key] = built
        return built
    }

    fun previewJapanese(context: Context, font: JapaneseFont, bold: Boolean): Typeface {
        val key = "jp:${font.id}:$bold"
        previewCache[key]?.let { return it }
        val previewWeight = if (bold) FontStyle.FONT_WEIGHT_BOLD else FontStyle.FONT_WEIGHT_NORMAL
        val built = if (font == JapaneseFont.SYSTEM) {
            if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val fam = getOrLoadJapaneseFamily(context.applicationContext.assets, font, previewWeight)
            if (fam != null) {
                buildComposite(primary = fam, fallback = null, weight = previewWeight)
            } else {
                if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
        } else {
            val asset = font.variableAsset ?: font.closestStaticEntry(previewWeight)?.second
            val base = asset?.let {
                runCatching { Typeface.createFromAsset(context.applicationContext.assets, it) }.getOrNull()
            } ?: Typeface.DEFAULT
            if (bold) Typeface.create(base, Typeface.BOLD) else base
        }
        previewCache[key] = built
        return built
    }

    fun markSkipGlobalFont(view: View) {
        view.setTag(R.id.tag_skip_global_font, true)
    }

    fun applyToTree(root: View?) {
        if (root == null) return
        val ctx = root.context
        val (reg, bld) = resolvePair(ctx)
        applyRecursive(root, reg, bld)
    }

    private fun applyRecursive(view: View, regularTf: Typeface, boldTf: Typeface) {
        if (view.getTag(R.id.tag_skip_global_font) == true) return
        if (view is TextView) {
            val current = view.typeface
            val lastApplied = view.getTag(R.id.tag_applied_typeface) as? Typeface
            val isBold = if (lastApplied != null && current === lastApplied) {
                (view.getTag(R.id.tag_font_role_bold) as? Boolean) ?: false
            } else {
                val inferred = when {
                    current == null || current === Typeface.DEFAULT -> false
                    current === Typeface.DEFAULT_BOLD -> true
                    current === latestBoldTypeface -> true
                    current === latestRegularTypeface -> false
                    else -> current.isBold || current.weight >= 600
                }
                view.setTag(R.id.tag_font_role_bold, inferred)
                inferred
            }
            val target = if (isBold) boldTf else regularTf
            view.includeFontPadding = false
            if (current !== target) {
                view.typeface = target
            }
            view.setTag(R.id.tag_applied_typeface, target)
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                applyRecursive(view.getChildAt(i), regularTf, boldTf)
            }
        }
    }

    private fun resolvePair(context: Context): Pair<Typeface, Typeface> {
        val en = getEnglishFont(context)
        val jp = getJapaneseFont(context)
        val baseWeight = getFontWeight(context)
        val axisValues = getAxisValues(context, en)
        val axisKey = if (axisValues.isEmpty()) {
            ""
        } else {
            axisValues.entries.joinToString(",") { "${it.key}=${it.value}" }
        }
        val key = "${en.id}|${jp.id}|$baseWeight|$axisKey"
        val cached = synchronized(cacheLock) { compositeCache.get(key) }
        val pair = cached ?: buildPair(
            assets = context.applicationContext.assets,
            en = en,
            jp = jp,
            baseWeight = baseWeight,
            axisValues = axisValues,
        ).also { built ->
            synchronized(cacheLock) { compositeCache.put(key, built) }
        }
        latestRegularTypeface = pair.first
        latestBoldTypeface = pair.second
        return pair
    }

    private fun buildPair(
        assets: AssetManager,
        en: EnglishFont,
        jp: JapaneseFont,
        baseWeight: Int,
        axisValues: Map<String, Int>,
    ): Pair<Typeface, Typeface> {
        val regWeight = normalizeWeight(baseWeight)
        val boldWeight = boldWeightFor(regWeight)

        if (en == EnglishFont.SYSTEM && jp == JapaneseFont.SYSTEM) {
            val reg = if (regWeight == FontStyle.FONT_WEIGHT_NORMAL) {
                Typeface.DEFAULT
            } else {
                Typeface.create(Typeface.DEFAULT, regWeight, false)
            }
            val bold = if (boldWeight == FontStyle.FONT_WEIGHT_BOLD) {
                Typeface.DEFAULT_BOLD
            } else {
                Typeface.create(Typeface.DEFAULT, boldWeight, false)
            }
            return reg to bold
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val reg = buildWeightedTypeface(assets, en, jp, targetWeight = regWeight, axisValues = axisValues)
            val bold = buildWeightedTypeface(assets, en, jp, targetWeight = boldWeight, axisValues = axisValues)
            if (reg != null && bold != null) {
                return reg to bold
            }
        }

        // API 28 fallback: apply whichever custom font is selected (preferring Japanese if set).
        val regAsset = jp.variableAsset ?: jp.closestStaticEntry(regWeight)?.second ?: en.asset
        val boldAsset = jp.variableAsset ?: jp.closestStaticEntry(boldWeight)?.second ?: en.asset
        val regBase = regAsset?.let { runCatching { Typeface.createFromAsset(assets, it) }.getOrNull() }
            ?: Typeface.DEFAULT
        val boldBase = boldAsset?.let { runCatching { Typeface.createFromAsset(assets, it) }.getOrNull() }
            ?: regBase
        val reg = Typeface.create(regBase, regWeight, false)
        val bold = Typeface.create(boldBase, boldWeight, false)
        return reg to bold
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun buildWeightedTypeface(
        assets: AssetManager,
        en: EnglishFont,
        jp: JapaneseFont,
        targetWeight: Int,
        axisValues: Map<String, Int>,
    ): Typeface? {
        val enFamily = if (en != EnglishFont.SYSTEM) {
            val variation = en.formatVariationSettings(targetWeight, axisValues)
            getOrLoadEnglishFamily(assets, en, targetWeight, variation)
        } else {
            getOrLoadSystemLatinFamily(targetWeight)
        }
        val jpFamily = if (jp != JapaneseFont.SYSTEM) {
            getOrLoadJapaneseFamily(assets, jp, targetWeight)
        } else {
            null
        }
        val primary = enFamily ?: jpFamily ?: return null
        val secondary = if (enFamily != null) jpFamily else null
        return buildComposite(primary = primary, fallback = secondary, weight = targetWeight)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun buildComposite(
        primary: FontFamily,
        fallback: FontFamily?,
        weight: Int,
    ): Typeface {
        val builder = Typeface.CustomFallbackBuilder(primary)
        if (fallback != null) {
            builder.addCustomFallback(fallback)
        }
        builder.setSystemFallback("sans-serif")
        builder.setStyle(FontStyle(weight.coerceIn(1, 1000), FontStyle.FONT_SLANT_UPRIGHT))
        return builder.build()
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun getOrLoadBaseAssetFont(assets: AssetManager, assetPath: String): Font? {
        (baseAssetFontCache[assetPath] as? Font)?.let { return it }
        val built = runCatching {
            Font.Builder(assets, assetPath).build()
        }.getOrNull()
        if (built != null) {
            baseAssetFontCache[assetPath] = built
        }
        return built
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun buildVariableAssetFont(
        assets: AssetManager,
        assetPath: String,
        styleWeight: Int,
        variationSettings: String,
    ): Font? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val base = getOrLoadBaseAssetFont(assets, assetPath)
                if (base != null) {
                    return@runCatching Font.Builder(base)
                        .setWeight(styleWeight)
                        .setSlant(FontStyle.FONT_SLANT_UPRIGHT)
                        .setFontVariationSettings(variationSettings)
                        .build()
                }
            }
            Font.Builder(assets, assetPath)
                .setWeight(styleWeight)
                .setSlant(FontStyle.FONT_SLANT_UPRIGHT)
                .setFontVariationSettings(variationSettings)
                .build()
        }.getOrNull()
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun getOrLoadEnglishFamily(
        assets: AssetManager,
        font: EnglishFont,
        targetWeight: Int,
        variationSettings: String,
    ): FontFamily? {
        val asset = font.asset ?: return null
        val key = "en:${font.id}:$targetWeight:$variationSettings"
        (synchronized(cacheLock) { familyCache.get(key) } as? FontFamily)?.let { return it }
        val built = runCatching {
            val f = buildVariableAssetFont(
                assets = assets,
                assetPath = asset,
                styleWeight = targetWeight.coerceIn(1, 1000),
                variationSettings = variationSettings,
            ) ?: return null
            FontFamily.Builder(f).build()
        }.getOrNull()
        if (built != null) {
            synchronized(cacheLock) { familyCache.put(key, built) }
        }
        return built
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun getOrLoadJapaneseFamily(
        assets: AssetManager,
        font: JapaneseFont,
        targetWeight: Int,
    ): FontFamily? {
        val key = "jp:${font.id}:$targetWeight"
        (synchronized(cacheLock) { familyCache.get(key) } as? FontFamily)?.let { return it }
        val built = runCatching {
            val f = if (font.isVariableWeight) {
                val asset = font.variableAsset ?: return null
                val clampedW = targetWeight.coerceIn(font.minWeight, font.maxWeight)
                buildVariableAssetFont(
                    assets = assets,
                    assetPath = asset,
                    styleWeight = targetWeight.coerceIn(1, 1000),
                    variationSettings = "'wght' $clampedW",
                )
            } else {
                val entry = font.closestStaticEntry(targetWeight) ?: return null
                val asset = entry.second
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val base = getOrLoadBaseAssetFont(assets, asset)
                    if (base != null) {
                        Font.Builder(base)
                            .setWeight(targetWeight.coerceIn(1, 1000))
                            .setSlant(FontStyle.FONT_SLANT_UPRIGHT)
                            .build()
                    } else {
                        Font.Builder(assets, asset)
                            .setWeight(targetWeight.coerceIn(1, 1000))
                            .setSlant(FontStyle.FONT_SLANT_UPRIGHT)
                            .build()
                    }
                } else {
                    Font.Builder(assets, asset)
                        .setWeight(targetWeight.coerceIn(1, 1000))
                        .setSlant(FontStyle.FONT_SLANT_UPRIGHT)
                        .build()
                }
            } ?: return null
            FontFamily.Builder(f).build()
        }.getOrNull()
        if (built != null) {
            synchronized(cacheLock) { familyCache.put(key, built) }
        }
        return built
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun getOrLoadSystemLatinFamily(targetWeight: Int): FontFamily? {
        val clampedW = targetWeight.coerceIn(100, 900)
        val key = "sys_latin:$clampedW"
        (synchronized(cacheLock) { familyCache.get(key) } as? FontFamily)?.let { return it }

        if (!cachedSystemLatinVariableChecked) {
            val available = runCatching { SystemFonts.getAvailableFonts() }.getOrNull().orEmpty()
            val varFile = available
                .mapNotNull { it.file }
                .firstOrNull { file ->
                    file.canRead() && (
                        file.name.equals("Roboto-Regular.ttf", ignoreCase = true) ||
                            file.name.equals("RobotoFlex-Regular.ttf", ignoreCase = true)
                        )
                }
            cachedSystemLatinVariableFile = varFile
            if (varFile != null) {
                cachedSystemLatinBaseFont = runCatching { Font.Builder(varFile).build() }.getOrNull()
            }
            cachedSystemLatinVariableChecked = true
        }

        var resolved: FontFamily? = null
        val varFile = cachedSystemLatinVariableFile
        if (varFile != null) {
            resolved = runCatching {
                val font = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val base = cachedSystemLatinBaseFont as? Font
                    if (base != null) {
                        Font.Builder(base)
                            .setWeight(clampedW)
                            .setSlant(FontStyle.FONT_SLANT_UPRIGHT)
                            .setFontVariationSettings("'wght' $clampedW")
                            .build()
                    } else {
                        Font.Builder(varFile)
                            .setWeight(clampedW)
                            .setSlant(FontStyle.FONT_SLANT_UPRIGHT)
                            .setFontVariationSettings("'wght' $clampedW")
                            .build()
                    }
                } else {
                    Font.Builder(varFile)
                        .setWeight(clampedW)
                        .setSlant(FontStyle.FONT_SLANT_UPRIGHT)
                        .setFontVariationSettings("'wght' $clampedW")
                        .build()
                }
                FontFamily.Builder(font).build()
            }.getOrNull()
        }

        if (resolved == null) {
            val available = runCatching { SystemFonts.getAvailableFonts() }.getOrNull().orEmpty()
            val bestStatic = available
                .filter { f ->
                    val name = f.file?.name.orEmpty()
                    name.startsWith("Roboto", ignoreCase = true) &&
                        f.style.slant == FontStyle.FONT_SLANT_UPRIGHT
                }
                .minByOrNull { f -> abs(f.style.weight - clampedW) }
            if (bestStatic != null) {
                resolved = runCatching { FontFamily.Builder(bestStatic).build() }.getOrNull()
            }
        }

        if (resolved != null) {
            synchronized(cacheLock) { familyCache.put(key, resolved) }
        }
        return resolved
    }
}
