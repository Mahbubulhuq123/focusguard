package com.focusguard.app.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.focusguard.app.service.FocusAccessibilityService
import java.util.Locale

data class InstalledApp(
    val label: String,
    val packageName: String
)

object AppCatalog {

    private const val SELF_PACKAGE = "com.focusguard.app"

    val KNOWN_YOUTUBE_PACKAGES = setOf(
        "com.google.android.youtube",
        "app.revanced.android.youtube",
        "app.rvx.android.youtube",
        "com.vanced.android.youtube",
        "app.morphe.android.youtube",
        "com.mgoogle.android.youtube",
        "com.google.android.youtube.revanced",
        "com.revanced.android.youtube"
    )

    private val EXCLUDED_YT_SUBAPPS = listOf(
        "music", "kids", "studio", "tv", "creator", "gaming", "manager", "microg", "gmscore"
    )

    fun isYoutubeApp(packageName: String, label: String = ""): Boolean {
        val pkg = packageName.trim().lowercase(Locale.US)
        if (pkg.isEmpty() || pkg == SELF_PACKAGE) return false
        if (pkg in KNOWN_YOUTUBE_PACKAGES) return true
        val lbl = label.trim().lowercase(Locale.US)
        val looksLikeYt = pkg.contains("youtube") || pkg.contains("revanced") || pkg.contains("rvx") ||
            lbl.contains("youtube") || lbl.contains("revanced") || lbl.contains("rvx")
        if (!looksLikeYt) return false
        val combined = "$pkg $lbl"
        return EXCLUDED_YT_SUBAPPS.none { combined.contains(it) }
    }

    fun detectYoutubeApps(apps: List<InstalledApp>): List<InstalledApp> {
        return apps
            .filter { isYoutubeApp(it.packageName, it.label) }
            .sortedWith(
                compareBy<InstalledApp>(
                    {
                        when (it.packageName.lowercase(Locale.US)) {
                            "com.google.android.youtube" -> 0
                            in KNOWN_YOUTUBE_PACKAGES -> 1
                            else -> 2
                        }
                    },
                    { it.label.lowercase(Locale.US) }
                )
            )
    }

    fun loadEnabledYoutubeApps(context: Context): List<InstalledApp> {
        val launchable = loadLaunchableApps(context)
        val detected = LinkedHashMap<String, InstalledApp>()
        for (app in detectYoutubeApps(launchable)) {
            detected[app.packageName] = app
        }
        // Also discover any custom-named YouTube client registered to handle youtube.com links
        val pm = context.packageManager
        val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/feed/channels"))
        val handlers = runCatching { pm.queryIntentActivities(viewIntent, 0) }.getOrDefault(emptyList())
        for (ri in handlers) {
            val pkg = ri.activityInfo?.packageName?.trim() ?: continue
            if (pkg.isEmpty() || pkg == context.packageName || pkg == SELF_PACKAGE) continue
            if (pkg in FocusAccessibilityService.BROWSER_PACKAGES || detected.containsKey(pkg)) continue
            val label = runCatching { ri.loadLabel(pm)?.toString()?.trim() }.getOrNull().orEmpty()
            val combined = "${pkg.lowercase(Locale.US)} ${label.lowercase(Locale.US)}"
            if (EXCLUDED_YT_SUBAPPS.any { combined.contains(it) }) continue
            detected[pkg] = InstalledApp(label.ifEmpty { pkg }, pkg)
        }
        return detected.values.toList()
    }

    fun loadLaunchableApps(context: Context): List<InstalledApp> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { pm.queryIntentActivities(intent, 0) }.getOrDefault(emptyList())
        val seen = LinkedHashMap<String, InstalledApp>()
        for (ri in resolved) {
            val pkg = ri.activityInfo?.packageName?.trim() ?: continue
            if (pkg.isEmpty() || pkg == context.packageName || pkg == SELF_PACKAGE) continue
            if (seen.containsKey(pkg)) continue
            val label = runCatching { ri.loadLabel(pm)?.toString()?.trim() }.getOrNull().orEmpty()
            seen[pkg] = InstalledApp(
                label = label.ifEmpty { pkg },
                packageName = pkg
            )
        }
        return seen.values.sortedBy { it.label.lowercase(Locale.US) }
    }

    fun resolveAppDisplayName(context: Context, packageName: String): String {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return pkg
        return runCatching {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(appInfo)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        }.getOrNull() ?: pkg
    }

    fun filterSuggestions(
        apps: List<InstalledApp>,
        query: String,
        alreadyBlocked: Set<String> = emptySet(),
        limit: Int = 8
    ): List<InstalledApp> {
        val q = query.trim().lowercase(Locale.US)
        if (q.isEmpty()) return emptyList()
        val qCompact = normalizeCompact(q)

        val scored = mutableListOf<Pair<Int, InstalledApp>>()
        for (app in apps) {
            if (app.packageName == SELF_PACKAGE || app.packageName in alreadyBlocked) continue
            val rank = matchRank(app, q, qCompact)
            if (rank != null) {
                scored.add(rank to app)
            }
        }
        return scored
            .sortedWith(compareBy<Pair<Int, InstalledApp>>({ it.first }, { it.second.label.lowercase(Locale.US) }))
            .take(limit)
            .map { it.second }
    }

    fun resolveInputToPackage(
        input: String,
        apps: List<InstalledApp>,
        alreadyBlocked: Set<String> = emptySet()
    ): String? {
        val clean = input.trim()
        if (clean.isEmpty()) return null

        // 1. Exact display name match (case-insensitive)
        val exactLabel = apps.firstOrNull {
            it.packageName != SELF_PACKAGE &&
                it.packageName !in alreadyBlocked &&
                it.label.equals(clean, ignoreCase = true)
        }
        if (exactLabel != null) return exactLabel.packageName

        // 2. Raw package name entered directly (e.g. com.snapchat.android)
        if (clean.contains('.') && !clean.contains(' ') && clean.length >= 4) {
            return clean
        }

        // 3. Top autocomplete match by partial or similar app name
        return filterSuggestions(apps, clean, alreadyBlocked, limit = 1).firstOrNull()?.packageName
    }

    private fun matchRank(app: InstalledApp, q: String, qCompact: String): Int? {
        val labelLower = app.label.lowercase(Locale.US)
        val labelCompact = normalizeCompact(labelLower)
        val pkgLower = app.packageName.lowercase(Locale.US)
        val pkgCompact = normalizeCompact(pkgLower)
        val words = labelLower.split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }

        if (labelLower.startsWith(q)) return 0
        if (words.any { it.startsWith(q) }) return 1
        if (labelLower.contains(q) || (qCompact.length >= 2 && labelCompact.contains(qCompact))) return 2
        if (pkgLower.contains(q) || (qCompact.length >= 2 && pkgCompact.contains(qCompact))) return 3

        // Acronym / initials match (e.g. "yt" -> "YouTube", "fb" -> "Facebook", "wa" -> "WhatsApp")
        if (qCompact.length in 2..5) {
            val acronym = buildString {
                for (w in words) append(w[0])
            }
            val camelAcronym = buildString {
                app.label.forEachIndexed { idx, ch ->
                    if (ch.isLetter() && (idx == 0 || ch.isUpperCase() || !app.label[idx - 1].isLetterOrDigit())) {
                        append(ch.lowercaseChar())
                    }
                }
            }
            if ((acronym.length >= 2 && acronym.startsWith(qCompact)) ||
                (camelAcronym.length >= 2 && camelAcronym.startsWith(qCompact))
            ) {
                return 4
            }
            // Common single-word 2-letter shortcuts (fb -> facebook, yt -> youtube, ig -> instagram)
            if (qCompact == "fb" && labelCompact.startsWith("facebook")) return 4
            if (qCompact == "ig" && labelCompact.startsWith("instagram")) return 4
            if (qCompact == "yt" && labelCompact.startsWith("youtube")) return 4
            if (qCompact == "wa" && labelCompact.startsWith("whatsapp")) return 4
            if (qCompact == "tt" && labelCompact.startsWith("tiktok")) return 4
        }

        // Typo similarity: Levenshtein distance <= 1 for queries >= 4 chars (e.g. "instgram" -> "Instagram")
        if (qCompact.length >= 4) {
            if (isWithinOneEdit(qCompact, labelCompact)) return 4
            for (w in words) {
                if (w.length >= 4 && isWithinOneEdit(qCompact, w)) return 4
            }
        }
        return null
    }

    private fun normalizeCompact(s: String): String =
        s.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "")

    private fun isWithinOneEdit(a: String, b: String): Boolean {
        val lenDiff = kotlin.math.abs(a.length - b.length)
        if (lenDiff > 1) return false
        var i = 0
        var j = 0
        var edits = 0
        while (i < a.length && j < b.length) {
            if (a[i] == b[j]) {
                i++
                j++
            } else {
                edits++
                if (edits > 1) return false
                if (a.length > b.length) i++
                else if (b.length > a.length) j++
                else {
                    i++
                    j++
                }
            }
        }
        if (i < a.length || j < b.length) edits++
        return edits <= 1
    }
}
