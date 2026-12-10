package dev.voicelauncher

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log

data class HapticPreset(
    val id: String,
    val title: String,
    val subtitle: String,
)

data class CustomHapticConfig(
    val mode: String = MODE_PWLE,
    val startHz: Int = 95,
    val endHz: Int = 55,
    val ampPct: Int = 100,
    val durationMs: Int = 90,
    val primitiveKey: String = "THUD",
    val primitiveScalePct: Int = 100,
) {
    fun summaryText(): String =
        if (mode == MODE_PWLE) {
            "PWLE ${startHz}Hz→${endHz}Hz / 強さ${ampPct}% / ${durationMs}ms"
        } else {
            "$primitiveKey / 強さ${primitiveScalePct}%"
        }

    companion object {
        const val MODE_PWLE = "pwle"
        const val MODE_PRIMITIVE = "primitive"
    }
}

object HapticPresets {
    private const val TAG = "HapticPresets"
    private const val PREFS_NAME = "voice_launcher_haptics"
    private const val KEY_PRESET_ID = "selected_preset_id"
    private const val KEY_CUSTOM_MODE = "custom_mode"
    private const val KEY_CUSTOM_START_HZ = "custom_start_hz"
    private const val KEY_CUSTOM_END_HZ = "custom_end_hz"
    private const val KEY_CUSTOM_AMP_PCT = "custom_amp_pct"
    private const val KEY_CUSTOM_DURATION_MS = "custom_duration_ms"
    private const val KEY_CUSTOM_PRIMITIVE = "custom_primitive"
    private const val KEY_CUSTOM_PRIM_SCALE_PCT = "custom_prim_scale_pct"

    const val DEFAULT_ID = "sink_lift_balanced"
    const val CUSTOM_ID = "custom"

    val primitiveKeys: List<Pair<String, String>> = listOf(
        "THUD" to "Thud (重い衝撃)",
        "LOW_TICK" to "LowTick (低いコツッ)",
        "QUICK_FALL" to "QuickFall (沈み込み)",
        "QUICK_RISE" to "QuickRise (素早い立ち上がり)",
        "SLOW_RISE" to "SlowRise (じわっと立ち上がり)",
        "SPIN" to "Spin (回転感)",
        "CLICK" to "Click (標準クリック)",
        "TICK" to "Tick (軽い目盛り)",
    )

    val all: List<HapticPreset> = listOf(
        HapticPreset(
            id = "sink_lift_balanced",
            title = "沈み込み→起動（標準・静か）",
            subtitle = "60→52→115Hz / 80ms — 静かに沈んで下からスッと立ち上がる",
        ),
        HapticPreset(
            id = "sink_lift_deep",
            title = "沈み込み→起動（深め・しっとり）",
            subtitle = "58→50→102Hz / 92ms — より深く沈み込んで温かく持ち上がる",
        ),
        HapticPreset(
            id = "sink_lift_crisp",
            title = "沈み込み→起動（軽快・短め）",
            subtitle = "65→55→125Hz / 66ms — 連発しても疲れない軽やかな起動感",
        ),
        HapticPreset(
            id = "current_lowtick_thud",
            title = "LowTick + Thud",
            subtitle = "LOW_TICK(0.55) + 10ms + THUD(1.0) — 軽めの前置き＋深いドスン",
        ),
        HapticPreset(
            id = "pure_thud_max",
            title = "純 Thud（単発・最大）",
            subtitle = "THUD(1.0) のみ — 前置きなしの純粋な重い一撃",
        ),
        HapticPreset(
            id = "heavy_double",
            title = "極重: 強 LowTick + Thud",
            subtitle = "LOW_TICK(0.95) + 8ms + THUD(1.0) — 芯が硬くて一番重厚",
        ),
        HapticPreset(
            id = "deep_drop",
            title = "沈み込み: QuickFall + Thud",
            subtitle = "QUICK_FALL(1.0) + THUD(1.0) — 重心が下にスッと落ちる",
        ),
        HapticPreset(
            id = "rise_thud",
            title = "溜め衝撃: QuickRise → Thud",
            subtitle = "QUICK_RISE(0.8) + THUD(1.0) — ぐっと立ち上がってドスン",
        ),
        HapticPreset(
            id = "subtle_thud",
            title = "控えめ重厚: Thud 0.65",
            subtitle = "THUD(0.65) — 低さは保ちつつ軽快で上品",
        ),
        HapticPreset(
            id = "os_heavy_click",
            title = "OS標準ヘビー",
            subtitle = "EFFECT_HEAVY_CLICK — Pixel 10 標準の重いクリック",
        ),
        HapticPreset(
            id = "pwle_subbass",
            title = "超低音 PWLE (55–95 Hz)",
            subtitle = "共振(135Hz)より低い55Hz帯まで落とす重低音エンベロープ",
        ),
    )

    fun getSelectedId(context: Context): String {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PRESET_ID, DEFAULT_ID)
            ?: DEFAULT_ID
        if (raw == CUSTOM_ID) return CUSTOM_ID
        return raw.takeIf { id -> all.any { it.id == id } } ?: DEFAULT_ID
    }

    fun setSelectedId(context: Context, id: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PRESET_ID, id)
            .apply()
    }

    fun getCustomConfig(context: Context): CustomHapticConfig {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return CustomHapticConfig(
            mode = prefs.getString(KEY_CUSTOM_MODE, CustomHapticConfig.MODE_PWLE) ?: CustomHapticConfig.MODE_PWLE,
            startHz = prefs.getInt(KEY_CUSTOM_START_HZ, 95).coerceIn(50, 170),
            endHz = prefs.getInt(KEY_CUSTOM_END_HZ, 55).coerceIn(50, 170),
            ampPct = prefs.getInt(KEY_CUSTOM_AMP_PCT, 100).coerceIn(10, 100),
            durationMs = prefs.getInt(KEY_CUSTOM_DURATION_MS, 90).coerceIn(40, 260),
            primitiveKey = prefs.getString(KEY_CUSTOM_PRIMITIVE, "THUD") ?: "THUD",
            primitiveScalePct = prefs.getInt(KEY_CUSTOM_PRIM_SCALE_PCT, 100).coerceIn(5, 100),
        )
    }

    fun saveCustomConfig(context: Context, config: CustomHapticConfig) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CUSTOM_MODE, config.mode)
            .putInt(KEY_CUSTOM_START_HZ, config.startHz.coerceIn(50, 170))
            .putInt(KEY_CUSTOM_END_HZ, config.endHz.coerceIn(50, 170))
            .putInt(KEY_CUSTOM_AMP_PCT, config.ampPct.coerceIn(10, 100))
            .putInt(KEY_CUSTOM_DURATION_MS, config.durationMs.coerceIn(40, 260))
            .putString(KEY_CUSTOM_PRIMITIVE, config.primitiveKey)
            .putInt(KEY_CUSTOM_PRIM_SCALE_PCT, config.primitiveScalePct.coerceIn(5, 100))
            .apply()
    }

    fun playSelected(context: Context) {
        val id = getSelectedId(context)
        if (id == CUSTOM_ID) {
            playCustom(context, getCustomConfig(context))
        } else {
            play(context, id)
        }
    }

    fun playCustom(context: Context, config: CustomHapticConfig) {
        runCatching {
            val vibrator = getVibrator(context) ?: return
            if (!vibrator.hasVibrator()) return
            val effect = buildCustomEffect(vibrator, config)
            vibrator.vibrate(effect)
        }.onFailure { e ->
            Log.w(TAG, "Failed to play custom haptic $config", e)
        }
    }

    fun play(context: Context, presetId: String) {
        if (presetId == CUSTOM_ID) {
            playCustom(context, getCustomConfig(context))
            return
        }
        runCatching {
            val vibrator = getVibrator(context) ?: return
            if (!vibrator.hasVibrator()) return
            val effect = buildEffect(vibrator, presetId)
            vibrator.vibrate(effect)
        }.onFailure { e ->
            Log.w(TAG, "Failed to play haptic $presetId", e)
        }
    }

    private fun getVibrator(context: Context): Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Vibrator::class.java)
        }

    private fun buildCustomEffect(vibrator: Vibrator, config: CustomHapticConfig): VibrationEffect {
        if (config.mode == CustomHapticConfig.MODE_PWLE) {
            val total = config.durationMs.coerceIn(40, 260).toLong()
            val bodyMs = (total * 65L / 100L).coerceAtLeast(20L)
            val decayMs = (total - bodyMs).coerceAtLeast(20L)
            val amp = (config.ampPct.coerceIn(10, 100) / 100f)
            buildPwleEnvelope(
                startHz = config.startHz.coerceIn(50, 170).toFloat(),
                endHz = config.endHz.coerceIn(50, 170).toFloat(),
                amp = amp,
                bodyMs = bodyMs,
                decayMs = decayMs,
            )?.let { return it }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val primId = resolvePrimitiveId(config.primitiveKey)
            val scale = (config.primitiveScalePct.coerceIn(5, 100) / 100f)
            if (vibrator.areAllPrimitivesSupported(primId)) {
                return VibrationEffect.startComposition()
                    .addPrimitive(primId, scale)
                    .compose()
            }
        }

        return fallbackHeavyClick()
    }

    private fun resolvePrimitiveId(key: String): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            when (key) {
                "LOW_TICK" -> VibrationEffect.Composition.PRIMITIVE_LOW_TICK
                "QUICK_FALL" -> VibrationEffect.Composition.PRIMITIVE_QUICK_FALL
                "QUICK_RISE" -> VibrationEffect.Composition.PRIMITIVE_QUICK_RISE
                "SLOW_RISE" -> VibrationEffect.Composition.PRIMITIVE_SLOW_RISE
                "SPIN" -> VibrationEffect.Composition.PRIMITIVE_SPIN
                "CLICK" -> VibrationEffect.Composition.PRIMITIVE_CLICK
                "TICK" -> VibrationEffect.Composition.PRIMITIVE_TICK
                else -> VibrationEffect.Composition.PRIMITIVE_THUD
            }
        } else {
            0
        }

    private fun buildEffect(vibrator: Vibrator, presetId: String): VibrationEffect {
        if (presetId == "os_heavy_click") {
            return fallbackHeavyClick()
        }

        when (presetId) {
            "sink_lift_balanced" -> buildPwleCurve(
                initialHz = 60f,
                points = listOf(
                    Triple(0.40f, 52f, 24L),
                    Triple(0.62f, 115f, 32L),
                    Triple(0.0f, 130f, 24L),
                ),
            )?.let { return it }

            "sink_lift_deep" -> buildPwleCurve(
                initialHz = 58f,
                points = listOf(
                    Triple(0.48f, 50f, 28L),
                    Triple(0.68f, 102f, 38L),
                    Triple(0.0f, 115f, 26L),
                ),
            )?.let { return it }

            "sink_lift_crisp" -> buildPwleCurve(
                initialHz = 65f,
                points = listOf(
                    Triple(0.36f, 55f, 20L),
                    Triple(0.56f, 125f, 26L),
                    Triple(0.0f, 138f, 20L),
                ),
            )?.let { return it }

            "pwle_subbass" -> buildPwleEnvelope(
                startHz = 95f,
                endHz = 55f,
                amp = 1.0f,
                bodyMs = 60L,
                decayMs = 40L,
            )?.let { return it }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val hasThud = vibrator.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_THUD)
            val hasLowTick = vibrator.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_LOW_TICK)
            val hasQuickFall = vibrator.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_QUICK_FALL)
            val hasQuickRise = vibrator.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_QUICK_RISE)

            when (presetId) {
                "current_lowtick_thud" -> if (hasThud && hasLowTick) {
                    return VibrationEffect.startComposition()
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.55f)
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 1.0f, 10)
                        .compose()
                }
                "pure_thud_max" -> if (hasThud) {
                    return VibrationEffect.startComposition()
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 1.0f)
                        .compose()
                }
                "heavy_double" -> if (hasThud && hasLowTick) {
                    return VibrationEffect.startComposition()
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.95f)
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 1.0f, 8)
                        .compose()
                }
                "deep_drop" -> if (hasThud && hasQuickFall) {
                    return VibrationEffect.startComposition()
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_QUICK_FALL, 1.0f)
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 1.0f)
                        .compose()
                }
                "rise_thud" -> if (hasThud && hasQuickRise) {
                    return VibrationEffect.startComposition()
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_QUICK_RISE, 0.8f)
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 1.0f)
                        .compose()
                }
                "subtle_thud" -> if (hasThud) {
                    return VibrationEffect.startComposition()
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 0.65f)
                        .compose()
                }
            }

            if (hasThud) {
                return VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 1.0f)
                    .compose()
            }
        }

        return fallbackHeavyClick()
    }

    private fun fallbackHeavyClick(): VibrationEffect =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK)
        } else {
            VibrationEffect.createOneShot(32L, 220)
        }

    private fun buildPwleEnvelope(
        startHz: Float,
        endHz: Float,
        amp: Float,
        bodyMs: Long,
        decayMs: Long,
    ): VibrationEffect? = buildPwleCurve(
        initialHz = startHz,
        points = listOf(
            Triple(amp.coerceIn(0.05f, 1.0f), endHz, bodyMs),
            Triple(0.0f, endHz, decayMs),
        ),
    )

    private fun buildPwleCurve(
        initialHz: Float,
        points: List<Triple<Float, Float, Long>>,
    ): VibrationEffect? {
        return runCatching {
            val builderClass = Class.forName("android.os.VibrationEffect\$WaveformEnvelopeBuilder")
            val builder = builderClass.getDeclaredConstructor().newInstance()
            val setInitFreq = builderClass.getMethod("setInitialFrequencyHz", Float::class.javaPrimitiveType)
            val addCp = builderClass.getMethod(
                "addControlPoint",
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
            )
            val build = builderClass.getMethod("build")

            setInitFreq.invoke(builder, initialHz.coerceIn(50f, 170f))
            for ((amp, hz, durationMs) in points) {
                addCp.invoke(
                    builder,
                    amp.coerceIn(0.0f, 1.0f),
                    hz.coerceIn(50f, 170f),
                    durationMs.coerceAtLeast(20L),
                )
            }
            build.invoke(builder) as? VibrationEffect
        }.onFailure { e ->
            Log.w(TAG, "PWLE v2 unavailable, falling back", e)
        }.getOrNull()
    }
}
