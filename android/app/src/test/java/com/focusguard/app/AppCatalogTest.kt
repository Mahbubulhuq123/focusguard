package com.focusguard.app

import com.focusguard.app.core.AppCatalog
import com.focusguard.app.core.InstalledApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppCatalogTest {

    private val sampleApps = listOf(
        InstalledApp("FocusGuard", "com.focusguard.app"),
        InstalledApp("Instagram", "com.instagram.android"),
        InstalledApp("Instagram Lite", "com.instagram.lite"),
        InstalledApp("Tik Tok", "com.zhiliaoapp.musically"),
        InstalledApp("Facebook", "com.facebook.katana"),
        InstalledApp("WhatsApp", "com.whatsapp"),
        InstalledApp("YouTube", "com.google.android.youtube"),
        InstalledApp("PUBG Mobile", "com.tencent.ig"),
        InstalledApp("Snapchat", "com.snapchat.android")
    )

    @Test
    fun filterSuggestionsMatchesPrefixPartialNormalizedAcronymAndTypos() {
        // Prefix match ranks Instagram and Instagram Lite first
        val insta = AppCatalog.filterSuggestions(sampleApps, "insta")
        assertEquals(listOf("Instagram", "Instagram Lite"), insta.map { it.label })

        // Normalized spacing: "tiktok" matches "Tik Tok"
        val tiktok = AppCatalog.filterSuggestions(sampleApps, "tiktok")
        assertEquals("com.zhiliaoapp.musically", tiktok.first().packageName)

        // Substring match: "tube" matches "YouTube"
        val tube = AppCatalog.filterSuggestions(sampleApps, "tube")
        assertEquals("com.google.android.youtube", tube.first().packageName)

        // Acronym / shortcut match: "fb" -> Facebook
        val fb = AppCatalog.filterSuggestions(sampleApps, "fb")
        assertTrue(fb.any { it.packageName == "com.facebook.katana" })

        // 1-edit typo similarity: "instgram" -> Instagram
        val typo = AppCatalog.filterSuggestions(sampleApps, "instgram")
        assertEquals("com.instagram.android", typo.first().packageName)
    }

    @Test
    fun filterSuggestionsExcludesSelfAndAlreadyBlockedApps() {
        val selfSearch = AppCatalog.filterSuggestions(sampleApps, "focus")
        assertTrue(selfSearch.isEmpty())

        val afterBlock = AppCatalog.filterSuggestions(
            sampleApps,
            "insta",
            alreadyBlocked = setOf("com.instagram.android")
        )
        assertEquals(listOf("Instagram Lite"), afterBlock.map { it.label })
    }

    @Test
    fun resolveInputToPackageSupportsDisplayNamePartialAndRawPackage() {
        assertEquals("com.snapchat.android", AppCatalog.resolveInputToPackage("Snapchat", sampleApps))
        assertEquals("com.tencent.ig", AppCatalog.resolveInputToPackage("pubg", sampleApps))
        assertEquals("com.example.customapp", AppCatalog.resolveInputToPackage("com.example.customapp", sampleApps))
        assertNull(AppCatalog.resolveInputToPackage("nonexistentappxyz", sampleApps))
    }

    @Test
    fun detectYoutubeAppsSupportsOfficialAndPatchedAndExcludesSubApps() {
        val mixed = listOf(
            InstalledApp("YouTube Music", "com.google.android.apps.youtube.music"),
            InstalledApp("YouTube Kids", "com.google.android.apps.youtube.kids"),
            InstalledApp("YouTube Studio", "com.google.android.apps.youtube.creator"),
            InstalledApp("ReVanced Manager", "app.revanced.manager.flutter"),
            InstalledApp("YouTube ReVanced", "app.revanced.android.youtube"),
            InstalledApp("YouTube", "com.google.android.youtube"),
            InstalledApp("RVX Extended", "app.rvx.android.youtube"),
            InstalledApp("Custom Mod YouTube", "org.custom.myyoutube"),
            InstalledApp("Instagram", "com.instagram.android")
        )
        val detected = AppCatalog.detectYoutubeApps(mixed)
        assertEquals(
            listOf(
                "com.google.android.youtube",
                "app.rvx.android.youtube",
                "app.revanced.android.youtube",
                "org.custom.myyoutube"
            ),
            detected.map { it.packageName }
        )

        // When official YouTube is disabled/absent, patched clients are still detected
        val patchedOnly = AppCatalog.detectYoutubeApps(mixed.filterNot { it.packageName == "com.google.android.youtube" })
        assertEquals("app.rvx.android.youtube", patchedOnly.first().packageName)
        assertTrue(patchedOnly.any { it.packageName == "app.revanced.android.youtube" })
    }
}
