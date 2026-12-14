package dev.voicelauncher.agent

import java.text.Normalizer
import java.util.Locale

/**
 * Language-agnostic Unicode text matcher used to verify and ground coordinate taps against
 * Android AccessibilityNodeInfo labels (preventing spatial/column mis-taps on grids and lists
 * without any hardcoded per-language keyword dictionaries).
 */
internal object TapLabelMatcher {

    data class MatchScore(
        val tier: Int,
        val extraLen: Int,
    ) : Comparable<MatchScore> {
        val isMatch: Boolean
            get() = tier > 0

        override fun compareTo(other: MatchScore): Int {
            if (tier != other.tier) return tier.compareTo(other.tier)
            // Smaller extra text is a better match.
            return other.extraLen.compareTo(extraLen)
        }
    }

    val NO_MATCH = MatchScore(tier = 0, extraLen = Int.MAX_VALUE)

    const val TIER_EXACT = 4
    const val TIER_SEGMENT = 3
    const val TIER_SUBSTRING = 2

    private val WHITESPACE_REGEX = Regex("\\s+")
    // Universal currency/price tokens (Unicode currency symbols \p{Sc} plus optional +/- and digits).
    private val CURRENCY_PRICE_REGEX = Regex("[+\\-−]?\\s*\\p{Sc}\\s*[0-9][0-9,.]*(?=\\s|$|[)\\]])")
    private val TRAILING_PRICE_CURRENCY_REGEX = Regex("(^|\\s)[+\\-−]?[0-9][0-9,.]*\\s*\\p{Sc}(?=\\s|$|[)\\]])")
    private val TOKEN_SPLIT_REGEX = Regex("[\\s\\p{Z}()\\[\\]{}【】「」『』,;:]+")

    fun normalize(raw: String): String {
        if (raw.isBlank()) return ""
        return Normalizer.normalize(raw, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT)
            .replace(WHITESPACE_REGEX, " ")
            .trim()
    }

    fun compact(normalized: String): String =
        normalized.replace(" ", "")

    fun stripPriceTokens(normalized: String): String {
        if (normalized.isEmpty()) return ""
        var s = CURRENCY_PRICE_REGEX.replace(normalized, " ")
        s = TRAILING_PRICE_CURRENCY_REGEX.replace(s, " ")
        return s.replace(WHITESPACE_REGEX, " ").trim()
    }

    /**
     * Scores how well [candidateText] (and optional direct [subLabels] inside the same clickable
     * control) matches [expectedLabel]. Higher [MatchScore] is strictly better.
     */
    fun scoreMatch(
        expectedLabel: String,
        candidateText: String,
        subLabels: List<String> = emptyList(),
    ): MatchScore {
        val expNorm = normalize(expectedLabel)
        val expCompact = compact(expNorm)
        if (expCompact.isEmpty()) return NO_MATCH
        val expCore = stripPriceTokens(expNorm)
        val expCoreCompact = compact(expCore)

        var best = scoreSingleCandidate(
            expNorm = expNorm,
            expCompact = expCompact,
            expCore = expCore,
            expCoreCompact = expCoreCompact,
            candRaw = candidateText,
        )
        for (sub in subLabels) {
            val s = scoreSingleCandidate(
                expNorm = expNorm,
                expCompact = expCompact,
                expCore = expCore,
                expCoreCompact = expCoreCompact,
                candRaw = sub,
            )
            if (s > best) best = s
        }
        return best
    }

    private fun scoreSingleCandidate(
        expNorm: String,
        expCompact: String,
        expCore: String,
        expCoreCompact: String,
        candRaw: String,
    ): MatchScore {
        val candNorm = normalize(candRaw)
        val candCompact = compact(candNorm)
        if (candCompact.isEmpty()) return NO_MATCH

        // Tier 4: Exact match (with or without whitespace/price formatting differences).
        if (candCompact == expCompact) {
            return MatchScore(tier = TIER_EXACT, extraLen = 0)
        }
        val candCore = stripPriceTokens(candNorm)
        val candCoreCompact = compact(candCore)
        if (expCoreCompact.isNotEmpty() && candCoreCompact == expCoreCompact) {
            val extra = kotlin.math.abs(candCompact.length - expCompact.length)
            return MatchScore(tier = TIER_EXACT, extraLen = extra)
        }
        if (candCoreCompact == expCompact) {
            val extra = kotlin.math.abs(candCompact.length - expCompact.length)
            return MatchScore(tier = TIER_EXACT, extraLen = extra)
        }

        // Tier 3: Clean segment/boundary match (start/end of string, whitespace, brackets, or currency).
        // Deliberately excludes compound joiners (e.g. '・', '-', '/', '+', '&') so base labels
        // outrank compound variants.
        val needle = if (expCore.isNotEmpty()) expCore else expNorm
        val haystack = if (candCore.isNotEmpty()) candCore else candNorm
        if (containsAtCleanBoundary(haystack, needle) || containsAtCleanBoundary(candNorm, expNorm)) {
            val baseLen = if (candCoreCompact.isNotEmpty()) candCoreCompact.length else candCompact.length
            val targetLen = if (expCoreCompact.isNotEmpty()) expCoreCompact.length else expCompact.length
            return MatchScore(
                tier = TIER_SEGMENT,
                extraLen = (baseLen - targetLen).coerceAtLeast(0),
            )
        }

        // Single-character labels (e.g. "並", "S", "M", "L") only match at Tier 4 or Tier 3
        // clean boundaries to prevent accidental hits inside unrelated words.
        if (expCompact.length < 2) return NO_MATCH

        // Tier 2: Substring match (with ASCII word-boundary protection for short ASCII labels).
        val targetCompact = if (expCoreCompact.length >= 2) expCoreCompact else expCompact
        val isAsciiAlphaNum = targetCompact.all { isAsciiAlnum(it) }
        val subMatched = if (isAsciiAlphaNum) {
            containsWithAsciiWordBoundaries(candNorm, if (expCore.length >= 2) expCore else expNorm)
        } else {
            candCompact.contains(targetCompact)
        }
        if (subMatched) {
            val baseLen = if (candCoreCompact.isNotEmpty()) candCoreCompact.length else candCompact.length
            return MatchScore(
                tier = TIER_SUBSTRING,
                extraLen = (baseLen - targetCompact.length).coerceAtLeast(0),
            )
        }

        // Tier 2 (multi-token): All expected tokens (len >= 2) appear in order in candidate
        // (e.g. "8297 VISA" matching "************8297(VISA)" or "Name M" matching "Name(M)").
        val tokens = (if (expCore.isNotEmpty()) expCore else expNorm)
            .split(TOKEN_SPLIT_REGEX)
            .filter { it.isNotEmpty() }
        if (tokens.size >= 2 && tokens.any { it.length >= 2 }) {
            var pos = 0
            var allFoundInOrder = true
            for (tok in tokens) {
                val found = findTokenIndex(candNorm, tok, pos)
                if (found < 0) {
                    allFoundInOrder = false
                    break
                }
                pos = found + tok.length
            }
            if (allFoundInOrder) {
                val tokenSumLen = tokens.sumOf { it.length }
                val baseLen = if (candCoreCompact.isNotEmpty()) candCoreCompact.length else candCompact.length
                return MatchScore(
                    tier = TIER_SUBSTRING,
                    extraLen = (baseLen - tokenSumLen).coerceAtLeast(0),
                )
            }
        }

        return NO_MATCH
    }

    private fun containsAtCleanBoundary(haystack: String, needle: String): Boolean {
        if (needle.isEmpty() || needle.length > haystack.length) return false
        var idx = haystack.indexOf(needle)
        while (idx >= 0) {
            val beforeOk = idx == 0 || isCleanStartBoundary(haystack[idx - 1])
            val afterIdx = idx + needle.length
            val afterOk = afterIdx == haystack.length || isCleanEndBoundary(haystack[afterIdx])
            if (beforeOk && afterOk) return true
            idx = haystack.indexOf(needle, idx + 1)
        }
        return false
    }

    private fun isCleanStartBoundary(ch: Char): Boolean {
        return ch.isWhitespace() || ch == '(' || ch == '[' || ch == '【' ||
            ch == '「' || ch == '『' || ch == ',' || ch == ':' || ch == ';'
    }

    private fun isCleanEndBoundary(ch: Char): Boolean {
        return ch.isWhitespace() || ch == '(' || ch == ')' || ch == '[' || ch == ']' ||
            ch == '【' || ch == '】' || ch == '「' || ch == '」' || ch == '『' || ch == '』' ||
            ch == ',' || ch == ':' || ch == ';' ||
            Character.getType(ch) == Character.CURRENCY_SYMBOL.toInt()
    }

    private fun findTokenIndex(haystack: String, token: String, fromIndex: Int): Int {
        val isAsciiWord = token.all { isAsciiAlnum(it) }
        var idx = haystack.indexOf(token, fromIndex)
        while (idx >= 0) {
            if (!isAsciiWord) return idx
            val beforeOk = idx == 0 || !isAsciiLetter(haystack[idx - 1])
            val afterIdx = idx + token.length
            val afterOk = afterIdx == haystack.length || !isAsciiLetter(haystack[afterIdx])
            if (beforeOk && afterOk) return idx
            idx = haystack.indexOf(token, idx + 1)
        }
        return -1
    }

    private fun containsWithAsciiWordBoundaries(haystack: String, needle: String): Boolean {
        if (needle.isEmpty() || needle.length > haystack.length) return false
        var idx = haystack.indexOf(needle)
        while (idx >= 0) {
            val beforeOk = idx == 0 || !isAsciiAlnum(haystack[idx - 1])
            val afterIdx = idx + needle.length
            val afterOk = afterIdx == haystack.length || !isAsciiAlnum(haystack[afterIdx])
            if (beforeOk && afterOk) return true
            idx = haystack.indexOf(needle, idx + 1)
        }
        return false
    }

    private fun isAsciiAlnum(ch: Char): Boolean = ch in 'a'..'z' || ch in '0'..'9'

    private fun isAsciiLetter(ch: Char): Boolean = ch in 'a'..'z'
}
