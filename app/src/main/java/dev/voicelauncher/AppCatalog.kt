package dev.voicelauncher

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.res.Configuration
import java.text.Normalizer
import java.util.Locale

data class LaunchableApp(
    val packageName: String,
    val label: String,
    val normalizedLabel: String,
    val aliases: List<String> = emptyList(),
    val normalizedAliases: Set<String> = emptySet(),
)

object AppCatalog {
    fun load(
        context: Context,
        learnedAliases: Map<String, Set<String>> = emptyMap(),
        catalogLocales: List<Locale> = listOf(Locale.getDefault(), Locale.ENGLISH),
    ): List<LaunchableApp> {
        val pm = context.packageManager
        val selfPackage = context.packageName
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)

        val resolved = pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
            .filter { it.activityInfo.packageName != selfPackage }
            .distinctBy { it.activityInfo.packageName }

        val targetLocales = (listOf(Locale.getDefault()) + catalogLocales)
            .distinctBy { it.language }

        val entries = resolved
            .mapNotNull { info ->
                val pkg = info.activityInfo.packageName
                val defaultLabel = info.loadLabel(pm).toString().trim()
                if (defaultLabel.isBlank()) return@mapNotNull null
                val localized = extractLocalizedLabels(context, info, defaultLabel, targetLocales)
                Triple(pkg, defaultLabel, localized)
            }
            .sortedBy { it.second.lowercase(Locale.ROOT) }

        val rawApps = entries.map { it.first to it.second }
        val structuralMap = AppAliasGenerator.generateForAll(rawApps)

        return entries.map { (pkg, label, localizedLabels) ->
            val combined = linkedSetOf<String>()
            for (loc in localizedLabels) {
                if (!loc.equals(label, ignoreCase = true)) {
                    combined.add(loc)
                }
            }
            structuralMap[pkg]?.let { combined.addAll(it) }
            learnedAliases[pkg]?.let { combined.addAll(it) }
            val aliasList = combined.toList()
            LaunchableApp(
                packageName = pkg,
                label = label,
                normalizedLabel = normalize(label),
                aliases = aliasList,
                normalizedAliases = aliasList.map { normalize(it) }.filter { it.isNotEmpty() }.toSet(),
            )
        }
    }

    // Automatically reads alternate-language app names bundled inside each APK's resources
    // (e.g. "Settings" <-> "設定", "Camera" <-> "カメラ", "Photos" <-> "フォト").
    private fun extractLocalizedLabels(
        context: Context,
        info: ResolveInfo,
        defaultLabel: String,
        locales: List<Locale>,
    ): List<String> {
        val labelRes = info.activityInfo.labelRes.takeIf { it != 0 }
            ?: info.activityInfo.applicationInfo.labelRes.takeIf { it != 0 }
            ?: return emptyList()

        val pkg = info.activityInfo.packageName
        val pkgCtx = runCatching { context.createPackageContext(pkg, 0) }.getOrNull() ?: return emptyList()
        val out = linkedSetOf<String>()
        for (locale in locales) {
            runCatching {
                val cfg = Configuration(pkgCtx.resources.configuration).apply { setLocale(locale) }
                val locCtx = pkgCtx.createConfigurationContext(cfg)
                val locLabel = locCtx.resources.getString(labelRes).trim()
                if (locLabel.isNotEmpty() && !locLabel.equals(defaultLabel, ignoreCase = true)) {
                    out.add(locLabel)
                }
            }
        }
        return out.toList()
    }

    fun findExactMatches(query: String, apps: List<LaunchableApp>): List<LaunchableApp> {
        val normalizedQuery = normalize(query)
        if (normalizedQuery.isEmpty()) return emptyList()
        val labelMatches = apps.filter { it.normalizedLabel == normalizedQuery }
        if (labelMatches.isNotEmpty()) return labelMatches
        return apps.filter { normalizedQuery in it.normalizedAliases }
    }

    fun normalize(text: String): String {
        val nfkc = Normalizer.normalize(text, Normalizer.Form.NFKC)
        return nfkc
            .lowercase(Locale.ROOT)
            .replace(Regex("[\\s\\p{Punct}]+"), "")
    }
}
