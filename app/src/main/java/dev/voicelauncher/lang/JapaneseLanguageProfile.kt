package dev.voicelauncher.lang

import android.content.Context
import android.util.Log
import com.atilika.kuromoji.ipadic.Tokenizer
import dev.voicelauncher.AppCatalog
import dev.voicelauncher.LaunchableApp
import dev.voicelauncher.PhoneticKanaGenerator
import dev.voicelauncher.PhoneticMatcher
import java.nio.charset.Charset
import java.util.Locale

/**
 * Japanese-specific optimization plugin:
 * - Zero-dictionary Katakana expansion (alphabet readings + Romaji + en-gb IPA -> Katakana)
 * - Lazy Kuromoji IPADIC Kanji -> Kana preprocessing for eSpeak-NG ("ja")
 * - MS932 / Japanese script hygiene for learned aliases
 * - Mora-based weighted character length range for duration guardrails
 */
class JapaneseLanguageProfile(context: Context) : LanguageProfile {
    override val languageCode: String = "ja"
    override val displayName: String = "日本語"
    override val recognizerLanguage: String? = null
    override val catalogLocales: List<Locale> = listOf(Locale.JAPANESE, Locale.ENGLISH)

    private val kanaGenerator = PhoneticKanaGenerator(context)
    private val jaTokenizer: Tokenizer by lazy {
        val t0 = System.currentTimeMillis()
        Tokenizer().also {
            Log.d(TAG, "Kuromoji IPADIC initialized in ${System.currentTimeMillis() - t0}ms")
        }
    }

    override fun expandApps(
        apps: List<LaunchableApp>,
        phoneticMatcher: PhoneticMatcher,
    ): List<LaunchableApp> {
        return runCatching { kanaGenerator.expandApps(apps, phoneticMatcher) }
            .onFailure { Log.e(TAG, "PhoneticKanaGenerator failed", it) }
            .getOrDefault(apps)
    }

    override fun prepareTextForIpa(text: String): Pair<String, String>? {
        if (!hasKana(text) && !hasKanji(text)) return null
        val converted = if (hasKanji(text)) kanjiToKana(text) else text
        val noKanji = KANJI_REGEX.replace(converted, " ").trim()
        if (noKanji.isEmpty()) return "" to ""
        val voice = if (hasKana(noKanji)) "ja" else "en"
        return voice to noKanji
    }

    override fun isAllowedLearnedAlias(text: String): Boolean {
        val encoder = runCatching { Charset.forName("MS932").newEncoder() }.getOrNull()
        for (ch in text) {
            val code = ch.code
            if (code < 128 || code in 0x3000..0x30FF || code in 0xFF00..0xFF9F) continue
            if (encoder != null) {
                if (!encoder.canEncode(ch)) return false
            } else if (code !in 0x4E00..0x9FFF) {
                return false
            }
        }
        return true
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
                val norm = AppCatalog.normalize(tok)
                for (ch in norm) {
                    val code = ch.code
                    when {
                        ch in SMALL_KANA -> {
                            minW += 0.3
                            maxW += 0.5
                        }
                        ch in SHORT_MORA_KANA -> {
                            minW += 0.7
                            maxW += 1.5
                        }
                        code in 0x3040..0x30FF -> {
                            minW += 1.1
                            maxW += 2.0
                        }
                        code in 0x4E00..0x9FFF -> {
                            minW += 1.5
                            maxW += 2.5
                        }
                        else -> {
                            minW += 1.0
                            maxW += 1.8
                        }
                    }
                }
            }
        }
        return maxOf(minW, 1.0) to maxOf(maxW, 1.0)
    }

    private fun kanjiToKana(text: String): String {
        return runCatching {
            val sb = StringBuilder(text.length * 2)
            for (tok in jaTokenizer.tokenize(text)) {
                val surf = tok.surface
                val reading = tok.reading
                if (hasKanji(surf) && !reading.isNullOrEmpty() && reading != "*") {
                    sb.append(reading)
                } else {
                    sb.append(surf)
                }
            }
            sb.toString()
        }.getOrElse {
            Log.w(TAG, "Kuromoji tokenize failed for '$text'", it)
            text
        }
    }

    companion object {
        private const val TAG = "JapaneseLangProfile"
        private const val SMALL_KANA = "っッゃゅょャュョぁぃぅぇぉァィゥェォ"
        private const val SHORT_MORA_KANA = "んンー"
        private val TOKEN_SPLIT_REGEX = Regex("[\\s・\\-_/]+")
        private val KANJI_REGEX = Regex("[\\u4E00-\\u9FFF\\u3400-\\u4DBF]+")

        private fun hasKana(s: String): Boolean = s.any { it in '\u3040'..'\u30FF' }
        private fun hasKanji(s: String): Boolean = s.any { it in '\u4E00'..'\u9FFF' || it in '\u3400'..'\u4DBF' }
    }
}
