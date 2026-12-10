package dev.voicelauncher

import java.text.Normalizer
import java.util.Locale

// Purely structural, language-agnostic alias generator (no hand-crafted dictionaries).
// Multilingual readings come automatically from APK resources (AppCatalog) and user self-learning (AppMatcher).
object AppAliasGenerator {
    fun generateForAll(rawApps: List<Pair<String, String>>): Map<String, List<String>> {
        val exactLabels = mutableSetOf<String>()
        val claimed = mutableSetOf<String>()
        val firstWordApps = mutableMapOf<String, MutableList<Pair<String, String>>>()

        rawApps.forEach { (pkg, label) ->
            val norm = normalizeWidth(label).trim()
            exactLabels.add(label.lowercase(Locale.ROOT))
            exactLabels.add(norm.lowercase(Locale.ROOT))
            claimed.add(label.lowercase(Locale.ROOT))
            claimed.add(norm.lowercase(Locale.ROOT))

            val parts = norm.split(Regex("\\s+"))
            if (parts.size >= 2 && parts[0].length >= 3) {
                firstWordApps
                    .getOrPut(parts[0].lowercase(Locale.ROOT)) { mutableListOf() }
                    .add(pkg to parts[0])
            }
        }

        val result = mutableMapOf<String, MutableList<String>>()
        for ((pkg, rawLabel) in rawApps) {
            val aliases = mutableListOf<String>()
            val label = normalizeWidth(rawLabel).trim()
            if (label != rawLabel) {
                aliases.add(label)
            }

            // Strip parentheticals (e.g. "App (Beta)" -> "App")
            val noParen = label.replace(Regex("\\s*[（(][^）)]*[）)]\\s*"), " ").trim()
            if (noParen.length >= 2 && noParen != label && claimed.add(noParen.lowercase(Locale.ROOT))) {
                aliases.add(noParen)
            }

            // Strip trailing version numbers (e.g. "povo2.0" -> "povo", "mixi2" -> "mixi")
            val versionStripped = label.replace(Regex("\\s*[0-9]+(\\.[0-9]+)*\\s*$"), "").trim()
            if (versionStripped.length >= 2 &&
                versionStripped != label &&
                claimed.add(versionStripped.lowercase(Locale.ROOT))
            ) {
                aliases.add(versionStripped)
            }

            // Strip subtitle after " - " or " – " (e.g. "Mosaic & Blur - Photo Editor" -> "Mosaic & Blur")
            val dashIdx = label.indexOf(" - ").takeIf { it >= 0 } ?: label.indexOf(" – ")
            if (dashIdx >= 2) {
                val mainPart = label.substring(0, dashIdx).trim()
                if (mainPart.length >= 2 && mainPart != label && claimed.add(mainPart.lowercase(Locale.ROOT))) {
                    aliases.add(mainPart)
                }
            }

            // Strip internal separator punctuation on single-word names (e.g. "Twin:te" -> "Twinte")
            if (!label.contains(' ')) {
                val noSep = label.replace(Regex("[:：・/]"), "").trim()
                if (noSep.length >= 3 && noSep != label && claimed.add(noSep.lowercase(Locale.ROOT))) {
                    aliases.add(noSep)
                }
                // Word/CAPS -> Initial+CAPS (e.g. "Fate/GO" -> "FGO")
                val slashParts = label.split('/')
                if (slashParts.size == 2 &&
                    slashParts[0].length >= 2 &&
                    slashParts[0][0].isLetter() &&
                    slashParts[1].length in 2..4 &&
                    slashParts[1].all { it in 'A'..'Z' }
                ) {
                    val abbr = slashParts[0][0].uppercaseChar() + slashParts[1]
                    if (claimed.add(abbr.lowercase(Locale.ROOT))) {
                        aliases.add(abbr)
                    }
                }
            }

            result[pkg] = aliases
        }

        // Attach leading brand/short word for multi-word apps:
        // - Shared leading word (members >= 2, e.g. "Amazon", "Proton"): triggers disambiguation picker & remembers pick.
        // - Unique leading word (members == 1, e.g. "Arc Search" -> "Arc", "Keep Notes" -> "Keep"): direct short alias.
        for ((key, members) in firstWordApps) {
            if (key in exactLabels) continue
            val displayWord = members.first().second
            if (!displayWord.any { it.isLetter() }) continue
            if (members.size >= 2) {
                for ((pkg, _) in members) {
                    val list = result.getOrPut(pkg) { mutableListOf() }
                    if (displayWord !in list) list.add(displayWord)
                }
            } else if (members.size == 1 && claimed.add(key)) {
                val (pkg, _) = members.first()
                val list = result.getOrPut(pkg) { mutableListOf() }
                if (displayWord !in list) list.add(displayWord)
            }
        }

        return result
    }

    private fun normalizeWidth(s: String): String {
        return Normalizer.normalize(s, Normalizer.Form.NFKC)
    }
}
