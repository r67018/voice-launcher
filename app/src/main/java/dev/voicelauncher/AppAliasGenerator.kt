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

            result[pkg] = aliases
        }

        // Attach shared leading brand word (e.g. "Amazon", "Proton", "Nintendo") to all apps
        // in that group so saying the brand triggers the disambiguation picker & remembers the pick.
        for ((key, members) in firstWordApps) {
            if (members.size >= 2 && key !in exactLabels) {
                val displayWord = members.first().second
                for ((pkg, _) in members) {
                    val list = result.getOrPut(pkg) { mutableListOf() }
                    if (displayWord !in list) list.add(displayWord)
                }
            }
        }

        return result
    }

    private fun normalizeWidth(s: String): String {
        return Normalizer.normalize(s, Normalizer.Form.NFKC)
    }
}
