package dev.voicelauncher.lang

import android.content.Context
import java.util.Locale

/**
 * Resolves and persists the active LanguageProfile.
 * Selecting a language injects that language's optimizations into the common core pipeline.
 */
object LanguageProfileRegistry {
    private const val PREFS_SETTINGS = "voice_launcher_settings"
    private const val KEY_LANGUAGE = "selected_language"

    fun getSelectedLanguageCode(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        return prefs.getString(KEY_LANGUAGE, null)?.takeIf { it.isNotBlank() }
    }

    fun setSelectedLanguageCode(context: Context, languageCode: String?) {
        val prefs = context.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        if (languageCode.isNullOrBlank()) {
            prefs.edit().remove(KEY_LANGUAGE).apply()
        } else {
            prefs.edit().putString(KEY_LANGUAGE, languageCode.lowercase(Locale.ROOT)).apply()
        }
    }

    fun resolve(context: Context, languageCode: String? = null): LanguageProfile {
        val code = (languageCode ?: getSelectedLanguageCode(context) ?: Locale.getDefault().language)
            .lowercase(Locale.ROOT)
        return when (code) {
            "ja" -> JapaneseLanguageProfile(context)
            "en" -> UniversalLanguageProfile("en", "English")
            else -> UniversalLanguageProfile(code, Locale(code).getDisplayLanguage(Locale.ENGLISH).ifBlank { code })
        }
    }

    fun supportedLanguages(): List<Pair<String, String>> = listOf(
        "ja" to "日本語",
        "en" to "English",
    )
}
