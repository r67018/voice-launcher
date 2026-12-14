package dev.voicelauncher.lang

import dev.voicelauncher.LaunchableApp
import dev.voicelauncher.PhoneticMatcher
import java.util.Locale

/**
 * Pluggable per-language optimization profile.
 * Resolved once per active language so hot-path calls add zero runtime overhead.
 */
interface LanguageProfile {
    val languageCode: String
    val displayName: String
    val recognizerLanguage: String?
    val catalogLocales: List<Locale>

    /** Optional language-specific alias expansion (e.g., phonetic Katakana for Japanese). */
    fun expandApps(apps: List<LaunchableApp>, phoneticMatcher: PhoneticMatcher): List<LaunchableApp>

    /**
     * Optional language-specific search readings (e.g., Kana readings for Kanji text)
     * used to enrich app-drawer text search without altering ASR voice candidates.
     */
    fun buildSearchReadings(texts: Collection<String>): Map<String, List<String>> = emptyMap()

    /**
     * Optional language-specific preprocessing before eSpeak-NG IPA conversion.
     * Returns (espeakVoice, cleanedText) if handled, or null to use the universal script router.
     */
    fun prepareTextForIpa(text: String): Pair<String, String>?

    /** Rejects foreign-script ASR hallucinations from polluting learned aliases and Trie candidates. */
    fun isAllowedLearnedAlias(text: String): Boolean

    /**
     * Language-appropriate phonetic unit length range (minUnits, maxUnits) for duration guardrails.
     * Allows unspaced acronyms like "JAL" to be spoken either as a short word ("ジャル") or letter-by-letter.
     */
    fun weightedCharLenRange(text: String): Pair<Double, Double>
}
