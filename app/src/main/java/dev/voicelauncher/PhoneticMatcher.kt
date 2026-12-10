package dev.voicelauncher

import android.content.Context
import android.util.Log
import com.atilika.kuromoji.ipadic.Tokenizer
import java.io.File
import java.text.Normalizer
import java.util.Locale

object EspeakPhonemizer {
    init {
        System.loadLibrary("transcribe_jni")
    }

    external fun nativeInit(dataPath: String): Boolean
    external fun nativeTextToIpa(voice: String, text: String): String
}

class PhoneticMatcher(private val context: Context) {
    @Volatile
    private var ready = false
    private var cacheLoaded = false
    private val appIpaCache = mutableMapOf<String, List<Pair<String, String>>>() // pkg -> list of (rawText, broadIpa)
    private val cacheFile = File(context.filesDir, "app_ipa_v4.cache")
    private val jaTokenizer: Tokenizer by lazy {
        val t0 = System.currentTimeMillis()
        Tokenizer().also { Log.d(TAG, "Kuromoji IPADIC initialized in ${System.currentTimeMillis() - t0}ms") }
    }

    @Synchronized
    fun ensureInitialized(): Boolean {
        if (ready) return true
        val dataDir = File(context.filesDir, "espeak-ng-data")
        val marker = File(dataDir, ".ready_1_52")
        if (!marker.exists()) {
            Log.d(TAG, "Extracting espeak-ng-data to ${dataDir.absolutePath}...")
            val t0 = System.currentTimeMillis()
            if (dataDir.exists()) dataDir.deleteRecursively()
            copyAssetDir("espeak-ng-data", dataDir)
            marker.writeText("1.52.0")
            Log.d(TAG, "Extracted espeak-ng-data in ${System.currentTimeMillis() - t0}ms")
        }
        // espeak_Initialize expects the PARENT directory containing "espeak-ng-data/"
        ready = EspeakPhonemizer.nativeInit(context.filesDir.absolutePath)
        Log.d(TAG, "EspeakPhonemizer ready=$ready")
        return ready
    }

    private fun copyAssetDir(assetPath: String, outDir: File) {
        val list = context.assets.list(assetPath) ?: return
        if (list.isEmpty()) {
            outDir.parentFile?.mkdirs()
            context.assets.open(assetPath).use { input ->
                outDir.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
        } else {
            outDir.mkdirs()
            for (child in list) {
                copyAssetDir("$assetPath/$child", File(outDir, child))
            }
        }
    }

    @Synchronized
    fun indexApps(apps: List<LaunchableApp>) {
        if (!cacheLoaded) {
            loadDiskCache()
            cacheLoaded = true
        }
        val missing = apps.filter { app ->
            val key = "${app.packageName}:${app.label}:${app.aliases.size}"
            !appIpaCache.containsKey(key)
        }
        if (missing.isEmpty()) return
        if (!ensureInitialized()) return
        val t0 = System.currentTimeMillis()
        for (app in missing) {
            val key = "${app.packageName}:${app.label}:${app.aliases.size}"
            appIpaCache[key] = buildAppPairs(app)
        }
        saveDiskCache()
        Log.d(TAG, "Indexed IPA for ${missing.size} apps in ${System.currentTimeMillis() - t0}ms (total cached=${appIpaCache.size})")
    }

    private fun buildAppPairs(app: LaunchableApp): List<Pair<String, String>> {
        val texts = (listOf(app.label) + app.aliases).distinct()
        val pairs = mutableListOf<Pair<String, String>>()
        val seenIpa = mutableSetOf<String>()
        for (t in texts) {
            val ipa = toBroadIpa(t)
            pairs.add(t to ipa)
            seenIpa.add(ipa)

            // espeak-ng spells ALL-CAPS tokens letter-by-letter (e.g. "JAL" -> J-A-L, "DAM" -> D-A-M).
            // For pronounceable all-caps tokens (len 3..8 with both vowel & consonant), also index
            // their lowercase word pronunciation (e.g. "jal" -> ジャル, "dam" -> ダム).
            val capsTokens = ALL_CAPS_WORD_REGEX.findAll(t)
                .map { it.value }
                .filter { tok -> tok.any { it in "AEIOU" } && tok.any { it !in "AEIOU" } }
                .toList()
            if (capsTokens.isNotEmpty()) {
                val lowered = ALL_CAPS_WORD_REGEX.replace(t) { m ->
                    val v = m.value
                    if (v.any { it in "AEIOU" } && v.any { it !in "AEIOU" }) {
                        " ${v.lowercase(Locale.ROOT)} "
                    } else {
                        v
                    }
                }.trim()
                val loweredIpa = toBroadIpa(lowered)
                if (loweredIpa.isNotEmpty() && seenIpa.add(loweredIpa)) {
                    pairs.add(t to loweredIpa)
                }
                for (tok in capsTokens) {
                    val tokLower = tok.lowercase(Locale.ROOT)
                    val tokIpa = toBroadIpa(tokLower)
                    if (tokIpa.isNotEmpty() && seenIpa.add(tokIpa)) {
                        pairs.add(tokLower to tokIpa)
                    }
                }
            }
        }
        return pairs
    }

    private fun loadDiskCache() {
        if (!cacheFile.exists()) return
        val t0 = System.currentTimeMillis()
        runCatching {
            val loaded = mutableMapOf<String, MutableList<Pair<String, String>>>()
            cacheFile.forEachLine { line ->
                val parts = line.split('\t')
                if (parts.size >= 3) {
                    loaded.getOrPut(parts[0]) { mutableListOf() }.add(parts[1] to parts[2])
                }
            }
            appIpaCache.putAll(loaded)
            Log.d(TAG, "Loaded IPA disk cache for ${loaded.size} apps in ${System.currentTimeMillis() - t0}ms")
        }.onFailure { Log.w(TAG, "Failed to load IPA disk cache", it) }
    }

    private fun saveDiskCache() {
        runCatching {
            val tmp = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
            tmp.bufferedWriter().use { w ->
                for ((key, pairs) in appIpaCache) {
                    val safeKey = key.replace('\t', ' ').replace('\n', ' ')
                    for ((raw, ipa) in pairs) {
                        val safeRaw = raw.replace('\t', ' ').replace('\n', ' ')
                        w.write("$safeKey\t$safeRaw\t$ipa\n")
                    }
                }
            }
            tmp.renameTo(cacheFile)
        }.onFailure { Log.w(TAG, "Failed to save IPA disk cache", it) }
    }

    fun toBroadIpa(text: String): String {
        if (!ensureInitialized()) return ""
        var clean = CAMEL_REGEX.replace(text, "$1 $2")
        clean = PUNCT_REGEX.replace(clean, " ").trim()
        if (clean.isEmpty()) return ""

        val voice: String
        if (hasKana(clean) || hasKanji(clean)) {
            val converted = if (hasKanji(clean)) kanjiToKana(clean) else clean
            val noKanji = KANJI_REGEX.replace(converted, " ").trim()
            if (noKanji.isEmpty()) return ""
            voice = if (hasKana(noKanji)) "ja" else "en"
            clean = noKanji
        } else if (clean.any { it in '\uAC00'..'\uD7AF' }) {
            voice = "ko"
        } else if (clean.any { it in '\u0400'..'\u04FF' }) {
            voice = "ru"
        } else if (clean.any { it in '\u0600'..'\u06FF' }) {
            voice = "ar"
        } else {
            voice = "en"
        }

        val rawIpa = EspeakPhonemizer.nativeTextToIpa(voice, clean)
        val noLangTag = LANG_TAG_REGEX.replace(rawIpa, "")
        return broadIpa(noLangTag)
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

    fun scoreApp(queryRaw: String, queryIpa: String, app: LaunchableApp): Double {
        val key = "${app.packageName}:${app.label}:${app.aliases.size}"
        val pairs = appIpaCache[key] ?: buildAppPairs(app).also { appIpaCache[key] = it }
        var best = 0.0
        for ((tRaw, tIpa) in pairs) {
            val iSim = ipaSimilarity(queryIpa, tIpa)
            val tSim = textSimilarity(queryRaw, tRaw)
            val s = maxOf(iSim, tSim)
            if (s > best) best = s
        }
        return best
    }

    // Finds OTHER apps whose IPA ends with the same consonant skeleton + similar vowel tail
    // (cross-script suffix detection, e.g. 'パスワード' -> '1Password', 'ドライブ' -> 'OneDrive').
    fun findPhoneticSuffixSuperstringApps(
        matchedText: String,
        target: LaunchableApp,
        apps: List<LaunchableApp>,
    ): List<LaunchableApp> {
        if (!ensureInitialized()) return emptyList()
        val kIpa = toBroadIpa(matchedText)
        val kCons = normalizedConsonants(kIpa)
        if (kCons.length < 3) return emptyList()
        return apps.filter { app ->
            if (app.packageName == target.packageName) return@filter false
            val key = "${app.packageName}:${app.label}:${app.aliases.size}"
            val pairs = appIpaCache[key] ?: buildAppPairs(app).also { appIpaCache[key] = it }
            pairs.any { (_, cIpa) ->
                val cCons = normalizedConsonants(cIpa)
                if (cCons.length < kCons.length + 1 || !cCons.endsWith(kCons)) {
                    false
                } else {
                    val tailLen = minOf(cIpa.length, maxOf(kIpa.length, kCons.length + 2))
                    val tail = cIpa.substring(cIpa.length - tailLen)
                    ipaSimilarity(kIpa, tail) >= 0.72
                }
            }
        }
    }

    private fun normalizedConsonants(ipa: String): String {
        val c = ipa.filter { it !in VOWELS }
        return if (c.length >= 4 && (c.endsWith('s') || c.endsWith('z'))) c.dropLast(1) else c
    }

    private fun broadIpa(ipa: String): String {
        if (ipa.isEmpty()) return ""
        var s = Normalizer.normalize(ipa, Normalizer.Form.NFD)
        // Nasalized vowels in Japanese (e.g. ũ -> un)
        s = NASAL_VOWEL_REGEX.replace(s, "$1n")
        val stripped = StringBuilder(s.length)
        for (c in s) {
            val type = Character.getType(c)
            if (type == Character.NON_SPACING_MARK.toInt()) continue
            if (c in "ˈˌːˑᵝ ̩̯‿͡\n\r\t") continue
            stripped.append(c)
        }
        val str = stripped.toString()
        val mapped = StringBuilder(str.length)
        var i = 0
        while (i < str.length) {
            var matched = false
            for ((src, dst) in IPA_MAP) {
                if (str.startsWith(src, i)) {
                    if (mapped.isEmpty() || mapped[mapped.length - 1] != dst) {
                        mapped.append(dst)
                    }
                    i += src.length
                    matched = true
                    break
                }
            }
            if (!matched) i++
        }
        return mapped.toString()
    }

    fun ipaSimilarity(q: String, t: String): Double {
        if (q.isEmpty() || t.isEmpty()) return 0.0
        if (q == t) return 1.0
        val dFull = weightedLev(q, t)
        val sFull = (1.0 - dFull / maxOf(q.length, t.length).toDouble()).coerceAtLeast(0.0)

        var sSub = 0.0
        if (q.length in 3 until t.length) {
            var bestD = 999.0
            val startEnd = maxOf(2, q.length - 2)
            val maxEnd = minOf(t.length, q.length + 3)
            for (end in startEnd..maxEnd) {
                val d = weightedLev(q, t.substring(0, end))
                if (d < bestD) bestD = d
            }
            sSub = (1.0 - bestD / q.length.toDouble()).coerceAtLeast(0.0) * 0.92
        }

        val qc = q.filter { it !in VOWELS }
        val tc = t.filter { it !in VOWELS }
        var sCons = 0.0
        if (qc.length >= 2 && tc.length >= 2) {
            val dc = weightedLev(qc, tc)
            sCons = (1.0 - dc / maxOf(qc.length, tc.length).toDouble()).coerceAtLeast(0.0)
        }

        return maxOf(sFull, sSub, 0.55 * sFull + 0.45 * sCons)
    }

    fun textSimilarity(qRaw: String, tRaw: String): Double {
        val qn = NORM_STRIP_REGEX.replace(qRaw.lowercase(Locale.ROOT), "")
        val tn = NORM_STRIP_REGEX.replace(tRaw.lowercase(Locale.ROOT), "")
        if (qn.isEmpty() || tn.isEmpty()) return 0.0
        if (qn == tn) return 1.0
        if (qn.length >= 2 && tn.contains(qn)) return 0.92
        if (hasKanji(qn) || hasKanji(tn)) {
            val qs = qn.toSet()
            val ts = tn.toSet()
            val common = qs.count { it in ts }
            return 0.85 * (2.0 * common / (qs.size + ts.size).toDouble())
        }
        return 0.0
    }

    private fun subCost(a: Char, b: Char): Double {
        if (a == b) return 0.0
        if (a in VOWELS && b in VOWELS) return 0.40
        for (g in CONFUSABLE) {
            if (a in g && b in g) return 0.30
        }
        return 1.0
    }

    private fun weightedLev(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return maxOf(a.length, b.length).toDouble()
        var prev = DoubleArray(b.length + 1)
        for (j in 1..b.length) {
            prev[j] = prev[j - 1] + if (b[j - 1] in VOWELS) 0.35 else 1.0
        }
        var cur = DoubleArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = prev[0] + if (a[i - 1] in VOWELS) 0.35 else 1.0
            val delW = if (a[i - 1] in VOWELS) 0.35 else 1.0
            for (j in 1..b.length) {
                val insW = if (b[j - 1] in VOWELS) 0.35 else 1.0
                val delC = prev[j] + delW
                val insC = cur[j - 1] + insW
                val repC = prev[j - 1] + subCost(a[i - 1], b[j - 1])
                cur[j] = minOf(delC, insC, repC)
            }
            val tmp = prev
            prev = cur
            cur = tmp
        }
        return prev[b.length]
    }

    private fun hasKanji(s: String): Boolean = s.any { it in '\u4E00'..'\u9FFF' }
    private fun hasKana(s: String): Boolean = s.any { it in '\u3040'..'\u30FF' }

    companion object {
        private const val TAG = "VoiceLauncher"
        private const val VOWELS = "aeiou"
        private val CONFUSABLE = listOf("pbfvhw", "kg", "td", "szSZCJ", "mn", "r")
        private val CAMEL_REGEX = Regex("([a-z])([A-Z])")
        private val ALL_CAPS_WORD_REGEX = Regex("(?<![A-Za-z])[A-Z]{3,8}(?![A-Za-z])")
        private val PUNCT_REGEX = Regex("[。、.,!?・@:：/_+~〜\\-()（）\\[\\]]+")
        private val KANJI_REGEX = Regex("[\\u4E00-\\u9FFF]+")
        private val LANG_TAG_REGEX = Regex("\\([a-z\\-]+\\)")
        private val NASAL_VOWEL_REGEX = Regex("([aeiouɯɪʊəɐɑɒɔɛ])\u0303")
        private val NORM_STRIP_REGEX = Regex("[\\s。、.,!?・@:：/_+~〜\\-]+")

        private val IPA_MAP = listOf(
            "tʃ" to 'C', "tɕ" to 'C', "dʒ" to 'J', "dʑ" to 'J', "ts" to 'S', "dz" to 'Z',
            "ʃ" to 'S', "ɕ" to 'S', "ʒ" to 'Z', "ʑ" to 'Z', "θ" to 's', "ð" to 'z',
            "ɸ" to 'f', "β" to 'b', "v" to 'b', "f" to 'f', "h" to 'h', "ç" to 'h',
            "ɾ" to 'r', "ɹ" to 'r', "ɺ" to 'r', "l" to 'r', "ʀ" to 'r', "ʁ" to 'r', "r" to 'r',
            "ŋ" to 'n', "ɲ" to 'n', "ɴ" to 'n', "m" to 'm', "n" to 'n',
            "ɡ" to 'g', "g" to 'g', "k" to 'k', "p" to 'p', "b" to 'b', "t" to 't', "d" to 'd',
            "s" to 's', "z" to 'z', "j" to 'y', "w" to 'w',
            "a" to 'a', "ɑ" to 'a', "æ" to 'a', "ɐ" to 'a', "ʌ" to 'a', "ə" to 'a', "ɜ" to 'a', "ɒ" to 'o',
            "e" to 'e', "ɛ" to 'e', "i" to 'i', "ɪ" to 'i', "ɨ" to 'i',
            "o" to 'o', "ɔ" to 'o', "u" to 'u', "ʊ" to 'u', "ɯ" to 'u',
        )
    }
}
