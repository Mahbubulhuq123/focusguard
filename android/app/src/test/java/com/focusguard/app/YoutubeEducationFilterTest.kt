package com.focusguard.app

import com.focusguard.app.core.AccessibilityNodeSnapshot
import com.focusguard.app.core.WatchEducationVerdict
import com.focusguard.app.core.YoutubeEducationFilter
import com.focusguard.app.core.YoutubeScanSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class YoutubeEducationFilterTest {

    @Test
    fun classifyChannelDistinguishesEducationalAndDistractingChannels() {
        assertTrue(YoutubeEducationFilter.classifyChannel("UC1", "@3blue1brown", "3Blue1Brown", "Animated math lessons").isEducational)
        assertTrue(YoutubeEducationFilter.classifyChannel("UC2", "@10msmain", "10 Minute School", "HSC & SSC classes").isEducational)
        assertTrue(YoutubeEducationFilter.classifyChannel("UC3", "@apnacollege", "Apna College", "Coding tutorials & DSA").isEducational)
        assertTrue(YoutubeEducationFilter.classifyChannel("UC4", "@sheikh", "Sheikh Ahmadullah", "Islamic Tafsir & Quran lectures").isEducational)

        assertFalse(YoutubeEducationFilter.classifyChannel("UC5", "@gaming", "Pro Gamer Esports", "Daily PUBG & Valorant gameplay").isEducational)
        assertFalse(YoutubeEducationFilter.classifyChannel("UC6", "@pranks", "Funny Pranks & Comedy Vlogs", "Roast and reaction videos").isEducational)
        assertFalse(YoutubeEducationFilter.classifyChannel("UC7", "@natok", "BD Bangla Natok Drama", "Full entertainment movies & songs").isEducational)
    }

    @Test
    fun parseScannedChannelsJsonDeduplicatesAndOrdersEducationalFirst() {
        val raw = """
            [
              {"id":"UC_g","handle":"@gamer","name":"Epic Gaming Vlogs","description":"Daily gaming"},
              {"id":"UC_m","handle":"@3blue1brown","name":"3Blue1Brown","description":"Math explained"},
              {"id":"UC_m","handle":"@3blue1brown","name":"3Blue1Brown Duplicate","description":"Math"}
            ]
        """.trimIndent()
        val parsed = YoutubeEducationFilter.parseScannedChannelsJson(raw)
        assertEquals(2, parsed.size)
        assertEquals("3Blue1Brown", parsed[0].name)
        assertTrue(parsed[0].isEducational)
        assertEquals("Epic Gaming Vlogs", parsed[1].name)
        assertFalse(parsed[1].isEducational)
    }

    @Test
    fun parseImportFileHandlesPcBackupJsonAndTakeoutCsv() {
        val backupJson = """
            {
              "format": "focusguard-backup",
              "youtube": {
                "whitelistedChannels": [
                  {"id":"UC1","handle":"@10msmain","name":"10 Minute School"},
                  {"id":"UC2","handle":"@3blue1brown","name":"3Blue1Brown"}
                ]
              }
            }
        """.trimIndent()
        val jsonRes = YoutubeEducationFilter.parseImportFile(backupJson)
        assertEquals(2, jsonRes.channels.size)
        assertTrue(jsonRes.channels.all { it.isEducational })

        val csv = """
            Channel Id,Channel Url,Channel Title
            UC111,http://www.youtube.com/channel/UC111,"Khan Academy, Math & Science"
            UC222,http://www.youtube.com/channel/UC222,Random Comedy Pranks
        """.trimIndent()
        val csvRes = YoutubeEducationFilter.parseImportFile(csv)
        assertEquals(2, csvRes.channels.size)
        assertEquals("Khan Academy, Math & Science", csvRes.channels[0].name)
        assertTrue(csvRes.channels[0].isEducational)
        assertFalse(csvRes.channels[1].isEducational)
    }

    @Test
    fun extractChannelsFromAccessibilityNodesCapturesChannelsAndFiltersUiNoise() {
        val nodes = listOf(
            AccessibilityNodeSnapshot("", "All subscriptions", "", false),
            AccessibilityNodeSnapshot("", "Most relevant", "", false),
            AccessibilityNodeSnapshot("", "Home", "", false),
            AccessibilityNodeSnapshot("", "Shorts", "", false),
            AccessibilityNodeSnapshot("com.google.android.youtube:id/channel_title", "3Blue1Brown", "", true),
            AccessibilityNodeSnapshot("", "Subscribed", "", true),
            AccessibilityNodeSnapshot("", "1.2M subscribers", "", true),
            AccessibilityNodeSnapshot("", "12:34", "", true),
            AccessibilityNodeSnapshot("", "", "10 Minute School, new content available", false),
            AccessibilityNodeSnapshot("", "Apna College", "", true),
            AccessibilityNodeSnapshot("", "Notification settings", "", true),
            AccessibilityNodeSnapshot("com.google.android.youtube:id/channel_title", "3blue1brown", "", true)
        )
        val extracted = YoutubeEducationFilter.extractChannelsFromAccessibilityNodes(nodes)
        assertEquals(listOf("3Blue1Brown", "10 Minute School", "Apna College"), extracted)
    }

    @Test
    fun youtubeScanSessionDeduplicatesAndExpiresCleanly() {
        val t0 = 1_700_000_000_000L
        YoutubeScanSession.start(t0)
        assertTrue(YoutubeScanSession.isActive(t0 + 1000L))
        assertEquals(2, YoutubeScanSession.recordCaptured(listOf("3Blue1Brown", "10 Minute School", "3blue1brown")))
        assertEquals(1, YoutubeScanSession.recordCaptured(listOf("Apna College", "10 Minute School")))
        assertEquals(listOf("3Blue1Brown", "10 Minute School", "Apna College"), YoutubeScanSession.capturedChannels.value)

        // Expires after 5 minutes
        assertFalse(YoutubeScanSession.isActive(t0 + 6 * 60_000L))

        // Matches official YouTube, patched ReVanced/RVX, and custom pinned package
        YoutubeScanSession.start(targetPkg = "org.custom.patchedtube", nowMs = t0)
        assertTrue(YoutubeScanSession.matchesPackage("org.custom.patchedtube"))
        assertTrue(YoutubeScanSession.matchesPackage("com.google.android.youtube"))
        assertTrue(YoutubeScanSession.matchesPackage("app.revanced.android.youtube"))
        assertTrue(YoutubeScanSession.matchesPackage("app.rvx.android.youtube"))
        assertFalse(YoutubeScanSession.matchesPackage("com.instagram.android"))

        YoutubeScanSession.clear()
        assertTrue(YoutubeScanSession.capturedChannels.value.isEmpty())
    }

    @Test
    fun watchClassifierSearchQueryAndCategoryAllowlistWork() {
        assertEquals(
            WatchEducationVerdict.EDUCATIONAL,
            YoutubeEducationFilter.classifyWatchTexts(listOf("Kotlin Jetpack Compose Tutorial", "DevMaster", "Subscribe"))
        )
        assertEquals(
            WatchEducationVerdict.EDUCATIONAL,
            YoutubeEducationFilter.classifyWatchTexts(listOf("HSC পদার্থবিজ্ঞান অধ্যায় ৩", "Random Teacher", "12K views"))
        )
        assertEquals(
            WatchEducationVerdict.DISTRACTION,
            YoutubeEducationFilter.classifyWatchTexts(listOf("New Bangla Natok Comedy", "Entertainment Hub", "Subscribe"))
        )
        assertEquals(
            WatchEducationVerdict.AMBIGUOUS,
            YoutubeEducationFilter.classifyWatchTexts(listOf("Inside the Box", "Mystery Creator", "Subscribe", "1.2M views"))
        )

        val q = YoutubeEducationFilter.buildWatchSearchQuery(
            listOf("Pause video", "Subscribe", "1.2M views", "Building a Raytracer", "Graphics Lab", "2 days ago")
        )
        assertEquals("Building a Raytracer Graphics Lab", q)

        assertTrue(YoutubeEducationFilter.isAllowedYoutubeCategory("Education"))
        assertTrue(YoutubeEducationFilter.isAllowedYoutubeCategory("Science \\u0026 Technology"))
        assertTrue(YoutubeEducationFilter.isAllowedYoutubeCategory("Science & Technology"))
        assertTrue(YoutubeEducationFilter.isAllowedYoutubeCategory("Science & Technology", "Building a Rust Compiler"))
        assertFalse(YoutubeEducationFilter.isAllowedYoutubeCategory("Science & Technology", "iPhone 17 Pro Unboxing"))
        assertFalse(YoutubeEducationFilter.isAllowedYoutubeCategory("Gaming"))
        assertFalse(YoutubeEducationFilter.isAllowedYoutubeCategory("Entertainment"))
        assertFalse(YoutubeEducationFilter.isAllowedYoutubeCategory("Music"))
    }

    @Test
    fun channelDisplayFormattingHtmlParsingAndAccessibilityHandlePairingWork() {
        assertEquals("Ayman Sadiq (@aymansadiq)", YoutubeEducationFilter.formatChannelEntry("Ayman Sadiq", "@aymansadiq"))
        assertEquals("10 Minute School (@10msmain)", YoutubeEducationFilter.formatChannelEntry("10 Minute School", "10msmain"))
        assertEquals("3Blue1Brown", YoutubeEducationFilter.formatChannelEntry("3Blue1Brown", ""))
        assertEquals("@mitocw", YoutubeEducationFilter.formatChannelEntry("", "@MITOCW"))

        val sampleHtml = """
            <html><head><meta property="og:title" content="Apna College"></head>
            <body>{"vanityChannelUrl":"http://www.youtube.com/@ApnaCollegeOfficial"}</body></html>
        """.trimIndent()
        assertEquals(
            "Apna College (@apnacollegeofficial)",
            YoutubeEducationFilter.parseChannelDisplayFromHtml(sampleHtml, "https://www.youtube.com/@ApnaCollegeOfficial")
        )

        val pairedNodes = listOf(
            AccessibilityNodeSnapshot("com.google.android.youtube:id/channel_title", "Ayman Sadiq", "", true),
            AccessibilityNodeSnapshot("", "@aymansadiq", "", true),
            AccessibilityNodeSnapshot("com.google.android.youtube:id/channel_title", "3Blue1Brown", "", true)
        )
        assertEquals(
            listOf("Ayman Sadiq (@aymansadiq)", "3Blue1Brown"),
            YoutubeEducationFilter.extractChannelsFromAccessibilityNodes(pairedNodes)
        )
    }
}
