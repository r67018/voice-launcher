package dev.voicelauncher

import android.content.Context
import android.util.Log
import java.io.File
import java.text.Normalizer
import java.util.Locale

/**
 * Purely rule-based, zero-dictionary phonetic Katakana alias generator for Latin/ASCII app names.
 * Uses universal Romaji syllable rules + bundled eSpeak-NG (en-gb) IPA -> Katakana mapping,
 * cached on disk so repeated app loads cost <1ms and inference costs 0ms extra.
 */
class PhoneticKanaGenerator(context: Context) {
    private val cacheFile = File(context.filesDir, "app_kana_v4.cache")
    private val cache = mutableMapOf<String, List<String>>()
    private var cacheLoaded = false

    @Synchronized
    fun expandApps(apps: List<LaunchableApp>, phoneticMatcher: PhoneticMatcher): List<LaunchableApp> {
        if (!cacheLoaded) {
            loadCache()
            cacheLoaded = true
        }
        val exactNormLabels = apps.map { it.normalizedLabel }.toSet()
        var dirty = false
        var espeakReady: Boolean? = null

        // Pass 1: generate (or load cached) Katakana candidates per app.
        val generatedByPkg = HashMap<String, List<String>>(apps.size)
        val hasNativeJpByPkg = HashMap<String, Boolean>(apps.size)
        // Map de-voiced Katakana -> list of (packageName, surfaceKatakana) across all apps
        // so we can detect voicing minimal-pair collisions (e.g., クロック vs グロック).
        val devoicedOwners = HashMap<String, MutableList<Pair<String, String>>>()

        for (app in apps) {
            val hasNativeJp = hasKanjiOrHiragana(app.label) || app.aliases.any { hasKanjiOrHiragana(it) }
            hasNativeJpByPkg[app.packageName] = hasNativeJp

            for (term in listOf(app.label) + app.aliases) {
                if (isKatakanaWord(term)) {
                    devoicedOwners.getOrPut(devoiceKatakana(term)) { mutableListOf() }
                        .add(app.packageName to term)
                }
            }

            val key = "${app.packageName}:${app.label}:${app.aliases.size}"
            val generated = cache[key] ?: run {
                if (espeakReady == null) {
                    espeakReady = phoneticMatcher.ensureInitialized()
                }
                val kanas = generateForApp(app, espeakReady == true)
                cache[key] = kanas
                dirty = true
                kanas
            }
            generatedByPkg[app.packageName] = generated
            for (k in generated) {
                if (isKatakanaWord(k)) {
                    devoicedOwners.getOrPut(devoiceKatakana(k)) { mutableListOf() }
                        .add(app.packageName to k)
                }
            }
        }

        if (dirty) {
            saveCache()
        }

        // Pass 2: attach generated aliases, dropping redundant auto-Katakana when an app
        // already has a native Japanese (Kanji/Hiragana) name AND the auto-Katakana forms a
        // voicing minimal pair (dakuten/handakuten difference) with another app that lacks one.
        val expanded = apps.map { app ->
            val generated = generatedByPkg[app.packageName].orEmpty()
            if (generated.isEmpty()) return@map app
            val hasNativeJp = hasNativeJpByPkg[app.packageName] == true
            val existingNorm = (setOf(app.normalizedLabel) + app.normalizedAliases)
            val newAliases = app.aliases.toMutableList()
            val newNorms = app.normalizedAliases.toMutableSet()
            for (k in generated) {
                val nk = AppCatalog.normalize(k)
                if (nk.length < 2 || nk in existingNorm || nk in exactNormLabels) continue
                if (hasNativeJp && isKatakanaWord(k)) {
                    val dv = devoiceKatakana(k)
                    val collides = devoicedOwners[dv]?.any { (otherPkg, otherTerm) ->
                        otherPkg != app.packageName &&
                            otherTerm != k &&
                            hasNativeJpByPkg[otherPkg] != true
                    } == true
                    if (collides) {
                        Log.d(TAG, "Dropped voicing-colliding auto-kana '$k' for '${app.label}' (has native JP name)")
                        continue
                    }
                }
                if (newNorms.add(nk)) {
                    newAliases.add(k)
                }
            }
            if (newAliases.size == app.aliases.size) app
            else app.copy(aliases = newAliases, normalizedAliases = newNorms)
        }

        return expanded
    }

    private fun generateForApp(app: LaunchableApp, espeakReady: Boolean): List<String> {
        val result = linkedSetOf<String>()
        val sources = (listOf(app.label) + app.aliases).distinct()
        for (src in sources) {
            if (src.isEmpty()) continue
            val hasAsciiAlpha = src.any { it in 'A'..'Z' || it in 'a'..'z' }
            val hasJp = src.any { it in '\u3040'..'\u30FF' || it in '\u4E00'..'\u9FFF' }

            // Mixed ASCII + Japanese leading 1..4 letter prefix (e.g. Vポイント -> ブイポイント, d払い -> ディー払い, JAL マイル -> ジャルマイル/ジェイエーエルマイル)
            if (hasAsciiAlpha && hasJp) {
                val m = MIXED_PREFIX_REGEX.matchEntire(src.trim())
                if (m != null) {
                    val rawPrefix = m.groupValues[1]
                    val prefix = rawPrefix.uppercase(Locale.ROOT)
                    val rest = m.groupValues[2].trimStart()
                    val spelled = prefix.mapNotNull { letterToKatakana(it) }.joinToString("")
                    if (spelled.isNotEmpty()) result.add(spelled + rest)
                    if (espeakReady && rawPrefix.length in 2..4 && prefix.any { it in "AEIOU" }) {
                        val ipa = EspeakPhonemizer.nativeTextToIpa("en-gb", rawPrefix.lowercase(Locale.ROOT)).trim()
                        if (ipa.isNotEmpty()) {
                            val spokenPrefix = ipa.split(Regex("\\s+")).joinToString("") { ipaWordToKatakana(it) }
                            if (spokenPrefix.length >= 2) result.add(spokenPrefix + rest)
                        }
                    }
                }
                continue
            }

            if (!src.all { it.code < 128 } || !hasAsciiAlpha) continue

            // 0) Universal English alphabet -> Katakana reading for 2..4 char ALL-CAPS acronyms (ANA -> エーエヌエー, JR -> ジェイアール, etc.)
            val trimmed = src.trim()
            if (trimmed.length in 2..4 && trimmed.all { it in 'A'..'Z' }) {
                val spelled = trimmed.mapNotNull { letterToKatakana(it) }.joinToString("")
                if (spelled.length >= 2) result.add(spelled)
            }

            // 1) Universal Romaji -> Katakana (+ ei -> エー long-vowel variant: Osaifu-Keitai -> オサイフケータイ)
            val rmParts = src.trim().split(Regex("[\\s\\-:]+")).filter { it.isNotEmpty() }
            if (rmParts.isNotEmpty() && rmParts.all { p -> p.length >= 3 && p.all { it.isLetter() } }) {
                val converted = rmParts.map { tryRomajiToKatakana(it) }
                if (converted.all { it != null }) {
                    val joined = converted.joinToString("")
                    if (joined.length >= 2) {
                        result.add(joined)
                        val longV = ROMAJI_EI_REGEX.replace(joined, "$1ー")
                        if (longV != joined) result.add(longV)
                    }
                }
            }

            // 2) Universal eSpeak-NG (en-gb) IPA -> Katakana (digit-letter split + 2..6 vowel-ALL-CAPS lowercase)
            if (espeakReady) {
                val digitSplit = DIGIT_LETTER_REGEX.replace(LETTER_DIGIT_REGEX.replace(src, "$1 $2"), "$1 $2")
                val spaced = splitCamel(
                    digitSplit.replace("&", " and ")
                        .replace(":", "")
                        .replace("/", " "),
                )
                val toks = spaced.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                val normToks = toks.map { t ->
                    if (t.length in 2..6 && t.all { it in 'A'..'Z' } && t.any { it in "AEIOU" }) {
                        t.lowercase(Locale.ROOT)
                    } else {
                        t
                    }
                }
                val query = normToks.joinToString(" ")
                if (query.isNotEmpty() && query.any { it.isLetter() }) {
                    val ipa = EspeakPhonemizer.nativeTextToIpa("en-gb", query).trim()
                    if (ipa.isNotEmpty()) {
                        val kana = ipa.split(Regex("\\s+")).joinToString("") { ipaWordToKatakana(it) }
                        if (kana.length >= 2) result.add(kana)
                    }
                }
                // For multi-word names containing a 2..3 char ALL-CAPS token with a vowel (e.g. "OR Goods", "Fate/GO"),
                // also generate the letter-by-letter acronym reading ("オーアールグッズ", "フェイトジーオー").
                val hasShortCapsTok = toks.size >= 2 &&
                    toks.any { it.length in 2..3 && it.all { c -> c in 'A'..'Z' } && it.any { c -> c in "AEIOU" } }
                if (hasShortCapsTok) {
                    val spelledParts = toks.map { t ->
                        if (t.length in 2..3 && t.all { it in 'A'..'Z' }) {
                            t.mapNotNull { letterToKatakana(it) }.joinToString("")
                        } else {
                            val ipa = EspeakPhonemizer.nativeTextToIpa("en-gb", t).trim()
                            if (ipa.isNotEmpty()) ipa.split(Regex("\\s+")).joinToString("") { ipaWordToKatakana(it) } else ""
                        }
                    }
                    val spelledJoined = spelledParts.joinToString("")
                    if (spelledJoined.length >= 2) result.add(spelledJoined)
                }
            }
        }
        return result.toList()
    }

    private fun letterToKatakana(ch: Char): String? = when (ch) {
        'A' -> "エー"
        'B' -> "ビー"
        'C' -> "シー"
        'D' -> "ディー"
        'E' -> "イー"
        'F' -> "エフ"
        'G' -> "ジー"
        'H' -> "エイチ"
        'I' -> "アイ"
        'J' -> "ジェイ"
        'K' -> "ケー"
        'L' -> "エル"
        'M' -> "エム"
        'N' -> "エヌ"
        'O' -> "オー"
        'P' -> "ピー"
        'Q' -> "キュー"
        'R' -> "アール"
        'S' -> "エス"
        'T' -> "ティー"
        'U' -> "ユー"
        'V' -> "ブイ"
        'W' -> "ダブリュー"
        'X' -> "エックス"
        'Y' -> "ワイ"
        'Z' -> "ゼット"
        else -> null
    }

    private fun loadCache() {
        if (!cacheFile.exists()) return
        runCatching {
            cacheFile.forEachLine { line ->
                val idx = line.indexOf('\t')
                if (idx > 0) {
                    val key = line.substring(0, idx)
                    val vals = line.substring(idx + 1).split('|').filter { it.isNotEmpty() }
                    cache[key] = vals
                }
            }
        }
    }

    private fun saveCache() {
        runCatching {
            cacheFile.bufferedWriter().use { w ->
                for ((k, v) in cache) {
                    w.write(k)
                    w.write('\t'.code)
                    w.write(v.joinToString("|"))
                    w.newLine()
                }
            }
            Log.d(TAG, "Saved phonetic kana cache (${cache.size} apps)")
        }
    }

    companion object {
        private const val TAG = "PhoneticKanaGen"

        private val ROMAJI_TABLE = mapOf(
            "kya" to "キャ", "kyu" to "キュ", "kyo" to "キョ", "sha" to "シャ", "shu" to "シュ", "sho" to "ショ",
            "cha" to "チャ", "chu" to "チュ", "cho" to "チョ", "nya" to "ニャ", "nyu" to "ニュ", "nyo" to "ニョ",
            "hya" to "ヒャ", "hyu" to "ヒュ", "hyo" to "ヒョ", "mya" to "ミャ", "myu" to "ミュ", "myo" to "ミョ",
            "rya" to "リャ", "ryu" to "リュ", "ryo" to "リョ", "gya" to "ギャ", "gyu" to "ギュ", "gyo" to "ギョ",
            "bya" to "ビャ", "byu" to "ビュ", "byo" to "ビョ", "pya" to "ピャ", "pyu" to "ピュ", "pyo" to "ピョ",
            "tsu" to "ツ", "chi" to "チ", "shi" to "シ", "sya" to "シャ", "syu" to "シュ", "syo" to "ショ",
            "tya" to "チャ", "tyu" to "チュ", "tyo" to "チョ", "jya" to "ジャ", "jyu" to "ジュ", "jyo" to "ジョ",
            "dya" to "ヂャ", "dyu" to "ヂュ", "dyo" to "ヂョ", "fya" to "フャ", "fyu" to "フュ", "fyo" to "フョ",
            "tsa" to "ツァ", "tsi" to "ツィ", "tse" to "ツェ", "tso" to "ツォ", "twi" to "ツイ", "thi" to "ティ", "dhi" to "ディ",
            "ka" to "カ", "ki" to "キ", "ku" to "ク", "ke" to "ケ", "ko" to "コ",
            "sa" to "サ", "si" to "シ", "su" to "ス", "se" to "セ", "so" to "ソ",
            "ta" to "タ", "ti" to "チ", "tu" to "ツ", "te" to "テ", "to" to "ト",
            "na" to "ナ", "ni" to "ニ", "nu" to "ヌ", "ne" to "ネ", "no" to "ノ",
            "ha" to "ハ", "hi" to "ヒ", "fu" to "フ", "hu" to "フ", "he" to "ヘ", "ho" to "ホ",
            "ma" to "マ", "mi" to "ミ", "mu" to "ム", "me" to "メ", "mo" to "モ",
            "ya" to "ヤ", "yu" to "ユ", "yo" to "ヨ",
            "ra" to "ラ", "ri" to "リ", "ru" to "ル", "re" to "レ", "ro" to "ロ",
            "wa" to "ワ", "wi" to "ウィ", "we" to "ウェ", "wo" to "ヲ",
            "ga" to "ガ", "gi" to "ギ", "gu" to "グ", "ge" to "ゲ", "go" to "ゴ",
            "za" to "ザ", "ji" to "ジ", "zi" to "ジ", "zu" to "ズ", "ze" to "ゼ", "zo" to "ゾ",
            "da" to "ダ", "di" to "ディ", "du" to "ドゥ", "de" to "デ", "do" to "ド",
            "ba" to "バ", "bi" to "ビ", "bu" to "ブ", "be" to "ベ", "bo" to "ボ",
            "pa" to "パ", "pi" to "ピ", "pu" to "プ", "pe" to "ペ", "po" to "ポ",
            "ja" to "ジャ", "ju" to "ジュ", "jo" to "ジョ", "je" to "ジェ",
            "fa" to "ファ", "fi" to "フィ", "fe" to "フェ", "fo" to "フォ",
            "va" to "ヴァ", "vi" to "ヴィ", "vu" to "ヴ", "ve" to "ヴェ", "vo" to "ヴォ",
            "a" to "ア", "i" to "イ", "u" to "ウ", "e" to "エ", "o" to "オ",
        )

        private val IPA_VOWELS = mapOf(
            "aɪ" to "アイ", "aʊ" to "アウ", "eɪ" to "エイ", "oʊ" to "オー", "ɔɪ" to "オイ", "əʊ" to "オー",
            "iː" to "イー", "uː" to "ウー", "ɑː" to "アー", "ɔː" to "オー", "ɜː" to "アー", "ɝ" to "アー", "ɚ" to "アー",
            "ɪə" to "イア", "eə" to "エア", "ʊə" to "ウア", "ɛə" to "エア", "ɑ" to "ア", "æ" to "ア", "ʌ" to "ア", "ɐ" to "ア",
            "ə" to "ア", "ɪ" to "イ", "i" to "イ", "ʊ" to "ウ", "u" to "ウ", "ɛ" to "エ", "e" to "エ", "ɒ" to "オ", "ɔ" to "オ", "o" to "オ", "a" to "ア",
        )

        private val IPA_CV = mapOf(
            "k" to mapOf('ア' to "カ", 'イ' to "キ", 'ウ' to "ク", 'エ' to "ケ", 'オ' to "コ", 'ヤ' to "キャ", 'ユ' to "キュ", 'ヨ' to "キョ", 'ー' to "ク"),
            "ɡ" to mapOf('ア' to "ガ", 'イ' to "ギ", 'ウ' to "グ", 'エ' to "ゲ", 'オ' to "ゴ", 'ヤ' to "ギャ", 'ユ' to "ギュ", 'ヨ' to "ギョ", 'ー' to "グ"),
            "g" to mapOf('ア' to "ガ", 'イ' to "ギ", 'ウ' to "グ", 'エ' to "ゲ", 'オ' to "ゴ", 'ヤ' to "ギャ", 'ユ' to "ギュ", 'ヨ' to "ギョ", 'ー' to "グ"),
            "s" to mapOf('ア' to "サ", 'イ' to "シ", 'ウ' to "ス", 'エ' to "セ", 'オ' to "ソ", 'ヤ' to "シャ", 'ユ' to "シュ", 'ヨ' to "ショ", 'ー' to "ス"),
            "z" to mapOf('ア' to "ザ", 'イ' to "ジ", 'ウ' to "ズ", 'エ' to "ゼ", 'オ' to "ゾ", 'ヤ' to "ジャ", 'ユ' to "ジュ", 'ヨ' to "ジョ", 'ー' to "ズ"),
            "ʃ" to mapOf('ア' to "シャ", 'イ' to "シ", 'ウ' to "シュ", 'エ' to "シェ", 'オ' to "ショ", 'ー' to "シュ"),
            "ʒ" to mapOf('ア' to "ジャ", 'イ' to "ジ", 'ウ' to "ジュ", 'エ' to "ジェ", 'オ' to "ジョ", 'ー' to "ジュ"),
            "tʃ" to mapOf('ア' to "チャ", 'イ' to "チ", 'ウ' to "チュ", 'エ' to "チェ", 'オ' to "チョ", 'ー' to "ッチ"),
            "dʒ" to mapOf('ア' to "ジャ", 'イ' to "ジ", 'ウ' to "ジュ", 'エ' to "ジェ", 'オ' to "ジョ", 'ー' to "ッジ"),
            "t" to mapOf('ア' to "タ", 'イ' to "ティ", 'ウ' to "トゥ", 'エ' to "テ", 'オ' to "ト", 'ヤ' to "チャ", 'ユ' to "チュ", 'ヨ' to "チョ", 'ー' to "ト"),
            "d" to mapOf('ア' to "ダ", 'イ' to "ディ", 'ウ' to "ドゥ", 'エ' to "デ", 'オ' to "ド", 'ヤ' to "ヂャ", 'ユ' to "デュ", 'ヨ' to "ヂョ", 'ー' to "ド"),
            "n" to mapOf('ア' to "ナ", 'イ' to "ニ", 'ウ' to "ヌ", 'エ' to "ネ", 'オ' to "ノ", 'ヤ' to "ニャ", 'ユ' to "ニュ", 'ヨ' to "ニョ", 'ー' to "ン"),
            "ŋ" to mapOf('ア' to "ンガ", 'イ' to "ンギ", 'ウ' to "ング", 'エ' to "ンゲ", 'オ' to "ンゴ", 'ー' to "ング"),
            "h" to mapOf('ア' to "ハ", 'イ' to "ヒ", 'ウ' to "フ", 'エ' to "ヘ", 'オ' to "ホ", 'ヤ' to "ヒャ", 'ユ' to "ヒュ", 'ヨ' to "ヒョ", 'ー' to "ハ"),
            "f" to mapOf('ア' to "ファ", 'イ' to "フィ", 'ウ' to "フ", 'エ' to "フェ", 'オ' to "フォ", 'ヤ' to "フャ", 'ユ' to "フュ", 'ヨ' to "フョ", 'ー' to "フ"),
            "v" to mapOf('ア' to "バ", 'イ' to "ビ", 'ウ' to "ブ", 'エ' to "ベ", 'オ' to "ボ", 'ー' to "ブ"),
            "b" to mapOf('ア' to "バ", 'イ' to "ビ", 'ウ' to "ブ", 'エ' to "ベ", 'オ' to "ボ", 'ヤ' to "ビャ", 'ユ' to "ビュ", 'ヨ' to "ビョ", 'ー' to "ブ"),
            "p" to mapOf('ア' to "パ", 'イ' to "ピ", 'ウ' to "プ", 'エ' to "ペ", 'オ' to "ポ", 'ヤ' to "ピャ", 'ユ' to "ピュ", 'ヨ' to "ピョ", 'ー' to "プ"),
            "m" to mapOf('ア' to "マ", 'イ' to "ミ", 'ウ' to "ム", 'エ' to "メ", 'オ' to "モ", 'ヤ' to "ミャ", 'ユ' to "ミュ", 'ヨ' to "ミョ", 'ー' to "ム"),
            "ɹ" to mapOf('ア' to "ラ", 'イ' to "リ", 'ウ' to "ル", 'エ' to "レ", 'オ' to "ロ", 'ヤ' to "リャ", 'ユ' to "リュ", 'ヨ' to "リョ", 'ー' to "ー"),
            "r" to mapOf('ア' to "ラ", 'イ' to "リ", 'ウ' to "ル", 'エ' to "レ", 'オ' to "ロ", 'ヤ' to "リャ", 'ユ' to "リュ", 'ヨ' to "リョ", 'ー' to "ー"),
            "l" to mapOf('ア' to "ラ", 'イ' to "リ", 'ウ' to "ル", 'エ' to "レ", 'オ' to "ロ", 'ヤ' to "リャ", 'ユ' to "リュ", 'ヨ' to "リョ", 'ー' to "ル"),
            "w" to mapOf('ア' to "ワ", 'イ' to "ウィ", 'ウ' to "ウ", 'エ' to "ウェ", 'オ' to "ウォ", 'ー' to "ウ"),
            "j" to mapOf('ア' to "ヤ", 'イ' to "イ", 'ウ' to "ユ", 'エ' to "イェ", 'オ' to "ヨ", 'ー' to "イ"),
            "θ" to mapOf('ア' to "サ", 'イ' to "シ", 'ウ' to "ス", 'エ' to "セ", 'オ' to "ソ", 'ー' to "ス"),
            "ð" to mapOf('ア' to "ザ", 'イ' to "ジ", 'ウ' to "ズ", 'エ' to "ゼ", 'オ' to "ゾ", 'ー' to "ズ"),
        )

        private fun splitCamel(s: String): String {
            return s
                .replace(Regex("([a-z])([A-Z])"), "$1 $2")
                .replace(Regex("([A-Z]+)([A-Z][a-z])"), "$1 $2")
                .replace(Regex("([0-9])([A-Za-z])"), "$1 $2")
        }

        private fun tryRomajiToKatakana(word: String): String? {
            val w = word.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
            if (w.length < 3) return null
            val out = StringBuilder()
            var i = 0
            val n = w.length
            while (i < n) {
                if (i + 1 < n && w[i] == w[i + 1] && w[i] in "kstpchfmgzdbjrw") {
                    out.append(if (w[i] == 'n') 'ン' else 'ッ')
                    i++
                    continue
                }
                var matched = false
                for (len in 3 downTo 1) {
                    if (i + len <= n) {
                        val kana = ROMAJI_TABLE[w.substring(i, i + len)]
                        if (kana != null) {
                            out.append(kana)
                            i += len
                            matched = true
                            break
                        }
                    }
                }
                if (matched) continue
                if (w[i] == 'n' && (i + 1 == n || w[i + 1] !in "aiueoy")) {
                    out.append('ン')
                    i++
                    continue
                }
                return null
            }
            val res = out.toString()
            return if (res.length >= 2) res else null
        }

        private fun ipaWordToKatakana(ipa: String): String {
            val s = ipa.replace(Regex("[ˈˌ̩̯̃ʰʔ\\-]"), "").trim()
            val out = StringBuilder()
            var i = 0
            val n = s.length
            while (i < n) {
                var cons: String? = null
                if (i + 2 <= n && (s.substring(i, i + 2) == "tʃ" || s.substring(i, i + 2) == "dʒ")) {
                    cons = s.substring(i, i + 2)
                    i += 2
                } else if (IPA_CV.containsKey(s[i].toString())) {
                    cons = s[i].toString()
                    i++
                }
                var glide = false
                if (cons != null && cons != "j" && i < n && s[i] == 'j') {
                    glide = true
                    i++
                }
                var vow: String? = null
                if (i + 2 <= n && IPA_VOWELS.containsKey(s.substring(i, i + 2))) {
                    vow = IPA_VOWELS[s.substring(i, i + 2)]
                    i += 2
                } else if (i < n && IPA_VOWELS.containsKey(s[i].toString())) {
                    vow = IPA_VOWELS[s[i].toString()]
                    i++
                }
                if (cons != null) {
                    val tbl = IPA_CV[cons]!!
                    if (vow != null) {
                        val v0 = vow[0]
                        val vrest = vow.substring(1)
                        val base = if (glide && (v0 == 'ア' || v0 == 'ウ' || v0 == 'オ')) {
                            val yk = when (v0) {
                                'ア' -> 'ヤ'
                                'ウ' -> 'ユ'
                                else -> 'ヨ'
                            }
                            tbl[yk] ?: tbl[v0] ?: tbl['ー']!!
                        } else {
                            tbl[v0] ?: (tbl['ー']!! + v0)
                        }
                        out.append(base).append(vrest)
                    } else {
                        // Word-final loanword clusters: -ts -> ツ (Sheets->シーツ), -dz -> ッズ/ズ (Goods->グッズ), -ks -> ックス (Docs->ドックス)
                        if (cons == "t" && i + 1 == n && s[i] == 's') {
                            out.append('ツ')
                            i++
                        } else if (cons == "d" && i + 1 == n && s[i] == 'z') {
                            if (out.isNotEmpty() && out.last() !in "ンーッ") {
                                out.append("ッズ")
                            } else {
                                out.append('ズ')
                            }
                            i++
                        } else if (cons == "k" && i + 1 == n && s[i] == 's') {
                            if (out.isNotEmpty() && out.last() !in "ンーッ") {
                                out.append("ックス")
                            } else {
                                out.append("クス")
                            }
                            i++
                        } else {
                            val tail = tbl['ー']!!
                            if ((cons == "k" || cons == "p" || cons == "t" || cons == "tʃ") &&
                                out.isNotEmpty() && out.last() !in "ンーッ" && i == n
                            ) {
                                out.append('ッ').append(tail)
                            } else {
                                out.append(tail)
                            }
                        }
                    }
                } else if (vow != null) {
                    out.append(vow)
                } else {
                    i++
                }
            }
            return out.toString().replace(Regex("ー{2,}"), "ー")
        }

        private fun hasKanjiOrHiragana(s: String): Boolean =
            s.any { it in '\u4E00'..'\u9FFF' || it in '\u3040'..'\u309F' }

        private fun isKatakanaWord(s: String): Boolean {
            var count = 0
            for (ch in s) {
                if (ch == ' ' || ch == '　' || ch == '・' || ch == 'ー') continue
                if (ch !in '\u30A0'..'\u30FF') return false
                count++
            }
            return count >= 2
        }

        private fun devoiceKatakana(s: String): String {
            val nfd = Normalizer.normalize(s, Normalizer.Form.NFD)
            val sb = StringBuilder(nfd.length)
            for (ch in nfd) {
                if (ch != '\u3099' && ch != '\u309A') sb.append(ch)
            }
            return sb.toString()
        }

        private val MIXED_PREFIX_REGEX = Regex("^([A-Za-z]{1,4})\\s*([\\u3040-\\u30FF\\u4E00-\\u9FFF].*)$")
        private val ROMAJI_EI_REGEX = Regex("([ケセテネヘメレゲゼデベペエ])イ")
        private val DIGIT_LETTER_REGEX = Regex("([0-9])([A-Za-z])")
        private val LETTER_DIGIT_REGEX = Regex("([A-Za-z])([0-9])")
    }
}
