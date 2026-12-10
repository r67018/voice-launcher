package dev.voicelauncher

import android.content.Context
import android.icu.text.Transliterator
import android.os.Build
import android.util.Log
import dev.voicelauncher.lang.LanguageProfile
import java.io.Closeable
import java.util.Locale

data class MatchOutcome(
    val app: LaunchableApp?,
    val debugInfo: String,
    val candidates: List<LaunchableApp> = emptyList(),
    val matchedKey: String = "",
)

data class FallbackClassification(
    val autoLaunchApp: LaunchableApp?,
    val candidates: List<LaunchableApp>,
    val topScore: Double,
    val margin: Double,
)

class AppMatcher(
    private val context: Context,
    private val languageProfile: LanguageProfile,
) : Closeable {
    private val prefs = context.getSharedPreferences("voice_launcher_prefs", Context.MODE_PRIVATE)
    private val usagePrefs = context.getSharedPreferences("voice_launcher_usage", Context.MODE_PRIVATE)
    private val usageCounts = java.util.concurrent.ConcurrentHashMap<String, Int>().apply {
        for ((k, v) in usagePrefs.all) {
            if (v is Int && v > 0) put(k, v)
        }
    }
    private val phoneticMatcher = PhoneticMatcher(context, languageProfile)

    fun recordLaunch(packageName: String) {
        val next = (usageCounts[packageName] ?: 0) + 1
        usageCounts[packageName] = next
        usagePrefs.edit().putInt(packageName, next).apply()
    }

    /** Small bounded log-frequency prior (max +0.35 logp) to break close N-best ties without overriding clear acoustic winners. */
    fun usageBonus(packageName: String): Float {
        val count = usageCounts[packageName] ?: return 0f
        return minOf(0.35f, (0.12 * kotlin.math.ln(1.0 + count)).toFloat())
    }

    fun expandAppsForLanguage(apps: List<LaunchableApp>): List<LaunchableApp> {
        return languageProfile.expandApps(apps, phoneticMatcher)
    }

    fun clearAllLearnedAliases() {
        val editor = prefs.edit()
        for (k in prefs.all.keys) {
            if (k.startsWith(LEARNED_PREFIX) || k.startsWith(PREF_PREFIX)) {
                editor.remove(k)
            }
        }
        editor.apply()
        Log.d(TAG, "Cleared all learned aliases and disambiguation choices")
    }

    fun rememberChoice(matchedKey: String, candidates: List<LaunchableApp>, packageName: String) {
        val keys = mutableSetOf<String>()
        if (matchedKey.isNotEmpty()) keys.add(matchedKey)
        if (candidates.size >= 2) {
            val shared = candidates
                .map { it.normalizedAliases }
                .reduce { acc, set -> acc.intersect(set) }
            keys.addAll(shared)
        }
        val editor = prefs.edit()
        for (k in keys) {
            editor.putString("$PREF_PREFIX$k", packageName)
        }
        editor.apply()
        Log.d(TAG, "Remembered disambiguation for $keys -> $packageName")
    }

    fun learnAlias(alias: String, packageName: String, apps: List<LaunchableApp> = emptyList()) {
        val cleaned = alias.trim().trimEnd('。', '、', '.', ',', '!', '?', '！', '？', ' ', '　')
        if (cleaned.isEmpty()) return
        if (!languageProfile.isAllowedLearnedAlias(cleaned)) {
            Log.w(TAG, "Skipped foreign-script alias '$cleaned' -> $packageName")
            return
        }
        val normCleaned = AppCatalog.normalize(cleaned)
        if (normCleaned.length < 2) {
            Log.w(TAG, "Skipped too-short alias '$cleaned' -> $packageName")
            return
        }
        if (apps.isNotEmpty()) {
            val targetApp = apps.firstOrNull { it.packageName == packageName }
            if (targetApp != null) {
                val labelTokens = targetApp.label
                    .split(WORD_SPLIT_REGEX)
                    .map { AppCatalog.normalize(it) }
                    .filter { it.isNotEmpty() }
                val isExactWordToken = normCleaned in labelTokens
                val isSubstringOfLabel = targetApp.normalizedLabel.contains(normCleaned) ||
                    targetApp.normalizedAliases.any { it.contains(normCleaned) }
                val ipaReady = runCatching {
                    phoneticMatcher.indexApps(apps)
                    true
                }.getOrDefault(false)
                if (ipaReady) {
                    val qIpa = phoneticMatcher.toBroadIpa(cleaned)
                    val targetScore = phoneticMatcher.scoreApp(cleaned, qIpa, targetApp)
                    // Language-independent phonetic poison guard:
                    // 1. Very short utterances (<= 4 IPA symbols: fillers, grunts, breaths in any language)
                    //    must be an exact word token of the app label or have high phonetic similarity (>= 0.68).
                    if (!isExactWordToken && qIpa.length <= 4 && targetScore < 0.68) {
                        Log.w(
                            TAG,
                            "Skipped short low-similarity alias '$cleaned' (ipa='$qIpa', score=${"%.2f".format(targetScore)}) -> ${targetApp.label}",
                        )
                        return
                    }
                    // 2. Any non-substring alias must have meaningful phonetic similarity (>= 0.42)
                    //    so unrelated ASR hallucinations are never memorized into the Trie.
                    if (!isSubstringOfLabel && targetScore < 0.42) {
                        Log.w(
                            TAG,
                            "Skipped phonetically unrelated alias '$cleaned' (ipa='$qIpa', score=${"%.2f".format(targetScore)}) -> ${targetApp.label}",
                        )
                        return
                    }
                    var bestOtherScore = 0.0
                    var bestOtherLabel = ""
                    for (other in apps) {
                        if (other.packageName == packageName) continue
                        val s = phoneticMatcher.scoreApp(cleaned, qIpa, other)
                        if (s > bestOtherScore) {
                            bestOtherScore = s
                            bestOtherLabel = other.label
                        }
                    }
                    if (bestOtherScore >= 0.88 && bestOtherScore > targetScore + 0.35) {
                        Log.w(
                            TAG,
                            "Skipped conflicting alias '$cleaned' -> ${targetApp.label} " +
                                "(target=${"%.2f".format(targetScore)}, conflicts with $bestOtherLabel=${"%.2f".format(bestOtherScore)})",
                        )
                        return
                    }
                }
            }
        }
        val key = "$LEARNED_PREFIX$packageName"
        val existing = prefs.getStringSet(key, emptySet())?.toMutableSet() ?: mutableSetOf()
        existing.add(cleaned)
        prefs.edit().putStringSet(key, existing).apply()
        Log.d(TAG, "Learned custom alias: '$cleaned' -> $packageName (total=${existing.size})")
    }

    fun getLearnedAliases(): Map<String, Set<String>> {
        val out = mutableMapOf<String, Set<String>>()
        var editor: android.content.SharedPreferences.Editor? = null
        for ((k, v) in prefs.all) {
            if (k.startsWith(LEARNED_PREFIX) && v is Set<*>) {
                val pkg = k.removePrefix(LEARNED_PREFIX)
                val raw = v.filterIsInstance<String>()
                val clean = raw.filter { languageProfile.isAllowedLearnedAlias(it) }.toSet()
                if (clean.size != raw.size) {
                    val ed = editor ?: prefs.edit().also { editor = it }
                    if (clean.isEmpty()) ed.remove(k) else ed.putStringSet(k, clean)
                    Log.w(TAG, "Pruned foreign-script learned aliases for $pkg: ${raw - clean}")
                }
                if (clean.isNotEmpty()) out[pkg] = clean
            }
        }
        editor?.apply()
        return out
    }

    fun getRememberedPackage(matchedKey: String): String? {
        if (matchedKey.isEmpty()) return null
        return prefs.getString("$PREF_PREFIX$matchedKey", null)
    }

    fun resolveRemembered(matchedKey: String, candidates: List<LaunchableApp>): LaunchableApp? {
        val pkg = getRememberedPackage(matchedKey) ?: return null
        return candidates.firstOrNull { it.packageName == pkg }
    }

    @Synchronized
    fun prepare(apps: List<LaunchableApp>, onStatus: (String) -> Unit = {}) {
        runCatching { phoneticMatcher.indexApps(apps) }
            .onFailure { Log.e(TAG, "PhoneticMatcher init failed", it) }
    }

    // Classifies an unconstrained fallback utterance using multilingual IPA phoneme similarity
    // (eSpeak NG) as the primary signal, with ICU lexical/consonant similarity as tie-breaker.
    // Returns an autoLaunchApp when phonetic confidence & margin are both high.
    @Synchronized
    fun classifyFallback(
        query: String,
        apps: List<LaunchableApp>,
        limit: Int = 6,
    ): FallbackClassification {
        val cleaned = query.trim().trimEnd('。', '、', '.', ',', '!', '?', '！', '？', ' ', '　')
        if (cleaned.isEmpty() || apps.isEmpty()) {
            return FallbackClassification(null, apps.take(limit), 0.0, 0.0)
        }

        val ipaReady = runCatching {
            phoneticMatcher.indexApps(apps)
            true
        }.getOrDefault(false)
        val qIpa = if (ipaReady) phoneticMatcher.toBroadIpa(cleaned) else ""

        // Pure IPA + surface text ranking for high-confidence auto-launch decision
        val ipaScored = apps.map { app ->
            val s = if (ipaReady) phoneticMatcher.scoreApp(cleaned, qIpa, app) else 0.0
            app to s
        }.sortedByDescending { it.second }

        val topIpa = ipaScored.firstOrNull()?.second ?: 0.0
        val secondIpa = ipaScored.getOrNull(1)?.second ?: 0.0
        val margin = topIpa - secondIpa
        val autoApp = if (topIpa >= 0.82 && margin >= 0.08) ipaScored.first().first else null

        // Combine IPA (primary) + ICU lexical/consonant tie-breaker for picker
        val normQuery = AppCatalog.normalize(cleaned)
        val qBigrams = charBigrams(normQuery)
        val qLatin = toAsciiLatin(cleaned)
        val qCons = consonantSkeleton(qLatin)

        val combined = ipaScored.map { (app, ipaScore) ->
            val lex = lexicalScore(normQuery, qBigrams, qLatin, qCons, app)
            app to (ipaScore + 0.20 * lex)
        }.sortedByDescending { it.second }

        val topIpaDbg = ipaScored.take(4).joinToString(", ") { (a, s) -> "${a.label}=${"%.2f".format(s)}" }
        val topCombDbg = combined.take(4).joinToString(", ") { (a, s) -> "${a.label}=${"%.2f".format(s)}" }
        Log.d(
            TAG,
            "IPA classify '$cleaned' (ipa='$qIpa', auto=${autoApp?.label ?: "none"}, margin=${"%.2f".format(margin)}): " +
                "IPA=[$topIpaDbg] | Picker=[$topCombDbg]",
        )
        return FallbackClassification(
            autoLaunchApp = autoApp,
            candidates = combined.take(limit).map { it.first },
            topScore = topIpa,
            margin = margin,
        )
    }

    @Synchronized
    fun findPhoneticSuffixSuperstringApps(
        matchedText: String,
        target: LaunchableApp,
        apps: List<LaunchableApp>,
    ): List<LaunchableApp> = runCatching {
        phoneticMatcher.findPhoneticSuffixSuperstringApps(matchedText, target, apps)
    }.getOrDefault(emptyList())

    // Ranks the most plausible candidate apps for an unrecognized utterance using
    // multilingual EmbeddingGemma 2 semantic similarity + lexical/bigram overlap.
    @Synchronized
    fun rankCandidates(
        query: String,
        apps: List<LaunchableApp>,
        limit: Int = 6,
    ): List<LaunchableApp> = classifyFallback(query, apps, limit).candidates

    private fun lexicalScore(
        normQuery: String,
        qBigrams: Set<String>,
        qLatin: String,
        qCons: String,
        app: LaunchableApp,
    ): Double {
        if (normQuery.isEmpty()) return 0.0
        var boost = 0.0
        val targets = listOf(app.normalizedLabel) + app.normalizedAliases
        for (t in targets) {
            if (t.isEmpty()) continue
            if (t == normQuery) return 1.0
            if (t.contains(normQuery)) {
                boost = maxOf(boost, 0.45)
            }
            val tBigrams = charBigrams(t)
            if (qBigrams.isNotEmpty() && tBigrams.isNotEmpty()) {
                val inter = qBigrams.intersect(tBigrams).size
                val union = qBigrams.union(tBigrams).size
                if (union > 0) {
                    boost = maxOf(boost, 0.30 * inter.toDouble() / union.toDouble())
                }
            }
            // Universal cross-script similarity via Android ICU Any-Latin + semi-global alignment
            // + language-agnostic consonant skeleton (handles loanword epenthetic vowels without per-language rules).
            if (qLatin.length >= 2) {
                val tLatin = toAsciiLatin(t)
                if (tLatin.length >= 2) {
                    val sim = asymmetricSimilarity(qLatin, tLatin)
                    if (sim >= 0.50) {
                        boost = maxOf(boost, 0.65 * sim)
                    }
                    val tCons = consonantSkeleton(tLatin)
                    if (qCons.length >= 3 && tCons.length >= 3) {
                        val cSim = asymmetricSimilarity(qCons, tCons)
                        if (cSim >= 0.55) {
                            boost = maxOf(boost, 0.50 * cSim)
                        }
                    }
                }
            }
        }
        val pkgLower = app.packageName.lowercase(Locale.ROOT)
        if (normQuery.length >= 3 && pkgLower.contains(normQuery)) {
            boost = maxOf(boost, 0.20)
        }
        if (qLatin.length >= 4 && asymmetricSimilarity(qLatin, pkgLower) >= 0.78) {
            boost = maxOf(boost, 0.25)
        }
        return boost
    }

    // Universal script-to-Latin transliteration via Android's built-in ICU (zero language-specific tables).
    private fun toAsciiLatin(s: String): String {
        val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            icuTransliterator?.transliterate(s) ?: s
        } else {
            s
        }
        return raw.lowercase(Locale.ROOT).filter { it in 'a'..'z' || it in '0'..'9' }
    }

    // Language-agnostic consonant skeleton: collapse adjacent duplicates first, then strip vowels.
    private fun consonantSkeleton(latin: String): String {
        val sb = StringBuilder(latin.length)
        var prev = '\u0000'
        for (c in latin) {
            if (c == prev) continue
            prev = c
            if (c in "aeiouy") continue
            sb.append(c)
        }
        return sb.toString()
    }

    // Asymmetric similarity: aligns full `query` anywhere inside `target` when query <= target
    // (handles "suika" inside "mobairusuica" with insertions/deletions), and compares full strings
    // when query > target (prevents short apps like "GU" from falsely matching inside long queries).
    private fun asymmetricSimilarity(query: String, target: String): Double {
        if (query.isEmpty() || target.isEmpty()) return 0.0
        if (query == target) return 1.0
        val ql = query.length
        val tl = target.length
        return if (ql <= tl) {
            val d = semiGlobalDist(query, target)
            val sim = (1.0 - d / ql.toDouble()).coerceAtLeast(0.0)
            val lenRatio = ql.toDouble() / tl.toDouble()
            sim * (0.85 + 0.15 * lenRatio)
        } else {
            val d = weightedLevenshtein(query, target)
            (1.0 - d / ql.toDouble()).coerceAtLeast(0.0)
        }
    }

    private fun semiGlobalDist(query: String, target: String): Double {
        val n = query.length
        val m = target.length
        var prev = DoubleArray(m + 1) // free leading gap in target
        var curr = DoubleArray(m + 1)
        for (i in 1..n) {
            curr[0] = i.toDouble()
            for (j in 1..m) {
                val cost = phoneticSubCost(query[i - 1], target[j - 1])
                curr[j] = minOf(prev[j] + 1.0, curr[j - 1] + 1.0, prev[j - 1] + cost)
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        var best = prev[0]
        for (j in 1..m) {
            if (prev[j] < best) best = prev[j] // free trailing gap in target
        }
        return best
    }

    private fun weightedLevenshtein(a: String, b: String): Double {
        val n = a.length
        val m = b.length
        var prev = DoubleArray(m + 1) { it.toDouble() }
        var curr = DoubleArray(m + 1)
        for (i in 1..n) {
            curr[0] = i.toDouble()
            for (j in 1..m) {
                val cost = phoneticSubCost(a[i - 1], b[j - 1])
                curr[j] = minOf(prev[j] + 1.0, curr[j - 1] + 1.0, prev[j - 1] + cost)
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[m]
    }

    // Universal IPA articulatory substitution cost (language-agnostic):
    // identical = 0.0, same articulatory class (labial p/b/f/v, velar k/g/c/q, alveolar t/d, s/z, liquid l/r) = 0.35.
    private fun phoneticSubCost(x: Char, y: Char): Double {
        if (x == y) return 0.0
        for (group in PHONETIC_GROUPS) {
            if (x in group && y in group) return 0.35
        }
        return 1.0
    }

    private fun charBigrams(s: String): Set<String> {
        if (s.length < 2) return if (s.isEmpty()) emptySet() else setOf(s)
        val out = HashSet<String>(s.length)
        for (i in 0 until s.length - 1) {
            out.add(s.substring(i, i + 2))
        }
        return out
    }

    fun match(
        utterance: String,
        apps: List<LaunchableApp>,
        minSimilarity: Double = 0.62,
        minMargin: Double = 0.04,
    ): MatchOutcome {
        val cleaned = utterance.trim().trimEnd('。', '、', '.', ',', '!', '?', '！', '？', ' ', '　')
        if (cleaned.isEmpty() || apps.isEmpty()) {
            return MatchOutcome(null, "empty")
        }

        val exactMatches = AppCatalog.findExactMatches(cleaned, apps)
        if (exactMatches.size == 1) {
            val single = exactMatches.first()
            Log.d(TAG, "Exact match: '$cleaned' -> ${single.label}")
            return MatchOutcome(single, "exact")
        }
        if (exactMatches.size >= 2) {
            val key = AppCatalog.normalize(cleaned)
            val rememberedPkg = getRememberedPackage(key)
            val rememberedApp = rememberedPkg?.let { pkg -> exactMatches.firstOrNull { it.packageName == pkg } }
            if (rememberedApp != null) {
                Log.d(TAG, "Remembered match: '$cleaned' ($key) -> ${rememberedApp.label}")
                return MatchOutcome(rememberedApp, "remembered")
            }
            Log.d(TAG, "Ambiguous match for '$cleaned' ($key): ${exactMatches.map { it.label }}")
            return MatchOutcome(
                app = null,
                debugInfo = "ambiguous(${exactMatches.size})",
                candidates = exactMatches,
                matchedKey = key,
            )
        }

        return MatchOutcome(null, "no exact match")
    }

    override fun close() {
        // PhoneticMatcher holds no external native handles requiring explicit close.
    }

    companion object {
        private const val TAG = "VoiceLauncher"
        private const val PREF_PREFIX = "disambig:"
        private const val LEARNED_PREFIX = "learned:"
        private val WORD_SPLIT_REGEX = Regex("[\\s\\p{Punct}・：:　]+")

        // Universal IPA articulatory consonant classes (labial, velar, alveolar, sibilant, liquid).
        private val PHONETIC_GROUPS = listOf("pbfvh", "kgcq", "td", "szj", "lr", "mn")

        private val icuTransliterator: Transliterator? by lazy {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching { Transliterator.getInstance("Any-Latin; Latin-ASCII") }.getOrNull()
            } else {
                null
            }
        }
    }
}
