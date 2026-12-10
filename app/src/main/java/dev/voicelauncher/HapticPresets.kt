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

object HapticPresets {
    private const val TAG = "HapticPresets"
    private const val PREFS_NAME = "voice_launcher_haptics"
    private const val KEY_PRESET_ID = "selected_preset_id"
    const val DEFAULT_ID = "current_lowtick_thud"

    val all: List<HapticPreset> = listOf(
        HapticPreset(
            id = "current_lowtick_thud",
            title = "現在: LowTick + Thud",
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
            id = "double_thud",
            title = "二段重厚: Thud × 2",
            subtitle = "THUD(0.75) + 35ms + THUD(1.0) — 重低音の2連打（ズン・ドン）",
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

    fun getSelectedId(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PRESET_ID, DEFAULT_ID)
            ?.takeIf { id -> all.any { it.id == id } }
            ?: DEFAULT_ID

    fun setSelectedId(context: Context, id: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PRESET_ID, id)
            .apply()
    }

    fun playSelected(context: Context) {
        play(context, getSelectedId(context))
    }

    fun play(context: Context, presetId: String) {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Vibrator::class.java)
            } ?: return

            if (!vibrator.hasVibrator()) return

            val effect = buildEffect(vibrator, presetId)
            vibrator.vibrate(effect)
        }.onFailure { e ->
            Log.w(TAG, "Failed to play haptic $presetId", e)
        }
    }

    private fun buildEffect(vibrator: Vibrator, presetId: String): VibrationEffect {
        if (presetId == "os_heavy_click") {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK)
            } else {
                VibrationEffect.createOneShot(32L, 220)
            }
        }

        if (presetId == "pwle_subbass") {
            buildPwleSubbassEffect()?.let { return it }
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
                "double_thud" -> if (hasThud) {
                    return VibrationEffect.startComposition()
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 0.75f)
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 1.0f, 35)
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

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK)
        } else {
            VibrationEffect.createOneShot(32L, 220)
        }
    }

    private fun buildPwleSubbassEffect(): VibrationEffect? {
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

            setInitFreq.invoke(builder, 95f)
            addCp.invoke(builder, 1.0f, 75f, 25L)
            addCp.invoke(builder, 0.85f, 55f, 55L)
            addCp.invoke(builder, 0.0f, 50f, 40L)
            build.invoke(builder) as? VibrationEffect
        }.onFailure { e ->
            Log.w(TAG, "PWLE v2 unavailable, falling back", e)
        }.getOrNull()
    }
}
