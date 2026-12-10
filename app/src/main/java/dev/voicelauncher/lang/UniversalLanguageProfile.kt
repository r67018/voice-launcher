package dev.voicelauncher.lang

import dev.voicelauncher.AppCatalog
import dev.voicelauncher.LaunchableApp
import dev.voicelauncher.PhoneticMatcher
import java.util.Locale

/**
 * Language-agnostic baseline profile for English and other languages without custom plugins yet.
 * Zero extra allocations, zero extra libraries loaded.
 */
class UniversalLanguageProfile(
    override val languageCode: String = "en",
    override val displayName: String = "English",
) : LanguageProfile {
    override val recognizerLanguage: String? = null

    override val catalogLocales: List<Locale> =
        listOf(Locale.getDefault(), Locale(languageCode), Locale.ENGLISH)
            .distinctBy { it.language }

    override fun expandApps(
        apps: List<LaunchableApp>,
        phoneticMatcher: PhoneticMatcher,
    ): List<LaunchableApp> = apps

    override fun prepareTextForIpa(text: String): Pair<String, String>? = null

    override fun isAllowedLearnedAlias(text: String): Boolean {
        if (languageCode == "en") {
            return text.all { ch ->
                val code = ch.code
                code < 0x0250 || ch.isWhitespace() || ch in "'-&.+/"
            }
        }
        return text.none { ch ->
            val code = ch.code
            code in 0x0600..0x06FF
        }
    }

    override fun weightedCharLenRange(text: String): Pair<Double, Double> {
        val cleaned = text.trim().trimEnd('。', '、', '.', ',', '!', '?', '！', '？', ' ', '　')
        var minW = 0.0
        var maxW = 0.0
        for (tok in cleaned.split(TOKEN_SPLIT_REGEX)) {
            if (tok.isEmpty()) continue
            val bare = tok.replace(".", "")
            if (bare.length == 1 && bare[0] in 'A'..'Z') {
                minW += 2.0
                maxW += 3.5
            } else if (bare.length in 2..4 && bare.all { it in 'A'..'Z' }) {
                minW += bare.length * 1.0
                maxW += bare.length * 3.0
            } else {
                val len = AppCatalog.normalize(tok).length.toDouble()
                minW += len
                maxW += len
            }
        }
        return maxOf(minW, 1.0) to maxOf(maxW, 1.0)
    }

    companion object {
        private val TOKEN_SPLIT_REGEX = Regex("[\\s・\\-_/]+")
    }
}
