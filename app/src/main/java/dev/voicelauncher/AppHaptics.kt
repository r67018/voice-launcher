package dev.voicelauncher

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

object AppHaptics {
    /**
     * Custom-tuned PWLE v2 low-frequency sink haptic used on app launch:
     * 95Hz -> 55Hz, 50% amplitude, 90ms total (58ms body + 32ms decay).
     */
    fun playHeavyThud(context: Context) {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Vibrator::class.java)
            } ?: return

            if (!vibrator.hasVibrator()) return

            val pwleEffect = runCatching {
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
                addCp.invoke(builder, 0.50f, 55f, 58L)
                addCp.invoke(builder, 0.0f, 55f, 32L)
                build.invoke(builder) as? VibrationEffect
            }.getOrNull()

            if (pwleEffect != null) {
                vibrator.vibrate(pwleEffect)
                return
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                vibrator.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_THUD)
            ) {
                val effect = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 0.50f)
                    .compose()
                vibrator.vibrate(effect)
                return
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK))
            } else {
                vibrator.vibrate(VibrationEffect.createOneShot(32L, 140))
            }
        }
    }
}
