package com.focusguard.app

import com.focusguard.app.core.DomainAndYoutubeMatcher
import com.focusguard.app.core.PositionedWatchText
import com.focusguard.app.core.YoutubeDecision
import com.focusguard.app.model.YoutubeConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DomainAndYoutubeMatcherTest {

    @Test
    fun domainMatchingHandlesSubdomainsAndAvoidsFalsePositives() {
        val blocked = listOf("facebook.com", "reddit.com")
        assertEquals("facebook.com", DomainAndYoutubeMatcher.urlMatchesBlockedDomains("https://m.facebook.com/home", blocked))
        assertEquals("reddit.com", DomainAndYoutubeMatcher.urlMatchesBlockedDomains("old.reddit.com/r/all", blocked))
        assertNull(DomainAndYoutubeMatcher.urlMatchesBlockedDomains("notfacebook.com/page", blocked))
        assertNull(DomainAndYoutubeMatcher.urlMatchesBlockedDomains("https://khanacademy.org/math", blocked))
    }

    @Test
    fun youtubeMatcherBlocksShortsAllowsWhitelistedAndEnforcesBlocklist() {
        val cfg = YoutubeConfig(
            enabled = true,
            blockShorts = true,
            strictWhitelist = true,
            whitelistedChannels = listOf("3Blue1Brown", "@mitocw"),
            blockedChannels = listOf("DistractingGaming")
        )

        assertEquals(
            YoutubeDecision.BLOCK_SHORTS,
            DomainAndYoutubeMatcher.evaluateYoutubeScreen(
                nodeTexts = listOf("Shorts"),
                viewIds = listOf("com.google.android.youtube:id/reel_recycler"),
                config = cfg
            )
        )

        assertEquals(
            YoutubeDecision.ALLOW,
            DomainAndYoutubeMatcher.evaluateYoutubeScreen(
                nodeTexts = listOf("Linear Algebra", "3Blue1Brown", "Subscribe"),
                viewIds = listOf("com.google.android.youtube:id/watch_player"),
                config = cfg
            )
        )

        assertEquals(
            YoutubeDecision.BLOCK_VIDEO,
            DomainAndYoutubeMatcher.evaluateYoutubeScreen(
                nodeTexts = listOf("Random Prank", "SomeOtherCreator"),
                viewIds = listOf("com.google.android.youtube:id/watch_player"),
                config = cfg
            )
        )

        // Explicit blocklist overrides whitelist
        assertEquals(
            YoutubeDecision.BLOCK_VIDEO,
            DomainAndYoutubeMatcher.evaluateYoutubeScreen(
                nodeTexts = listOf("3Blue1Brown", "DistractingGaming"),
                viewIds = listOf("com.google.android.youtube:id/watch_player"),
                config = cfg
            )
        )
    }

    @Test
    fun youtubeMatcherHandlesNormalizedChannelNamesFullscreenAndMiniplayer() {
        val cfg = YoutubeConfig(
            enabled = true,
            blockShorts = true,
            strictWhitelist = true,
            whitelistedChannels = listOf("10 Minute School", "Dr. Zakir Naik", "https://www.youtube.com/@MITOCW"),
            blockedChannels = emptyList()
        )

        // Normalized spacing & punctuation matches whitelisted educational channels
        assertEquals(
            YoutubeDecision.ALLOW,
            DomainAndYoutubeMatcher.evaluateYoutubeScreen(
                nodeTexts = listOf("HSC Physics Lecture", "10MinuteSchool", "Subscribe"),
                viewIds = listOf("app.revanced.android.youtube:id/watch_player"),
                config = cfg
            )
        )
        assertEquals(
            YoutubeDecision.ALLOW,
            DomainAndYoutubeMatcher.evaluateYoutubeScreen(
                nodeTexts = listOf("Q&A Session", "Dr Zakir Naik", "Subscribed"),
                viewIds = listOf("app.revanced.android.youtube:id/next_gen_watch_layout"),
                config = cfg
            )
        )

        // Loading frame or Fullscreen mode with only player controls must NOT false-block
        assertEquals(
            YoutubeDecision.ALLOW,
            DomainAndYoutubeMatcher.evaluateYoutubeScreen(
                nodeTexts = listOf("Pause video", "Settings", "Captions", "1:05 / 12:34", "Enter fullscreen", "1080p60", "1.5x"),
                viewIds = listOf("app.revanced.android.youtube:id/watch_player"),
                config = cfg
            )
        )

        // Minimized miniplayer bar on Home/Subscriptions feed without expanded watch metadata must NOT false-block
        assertEquals(
            YoutubeDecision.ALLOW,
            DomainAndYoutubeMatcher.evaluateYoutubeScreen(
                nodeTexts = listOf("Home", "Subscriptions", "Random Feed Title"),
                viewIds = listOf("app.revanced.android.youtube:id/player_view", "app.revanced.android.youtube:id/floaty_bar"),
                config = cfg
            )
        )
    }

    @Test
    fun youtubeMatcherAutoAllowsNonWhitelistedEducationalAndCodingVideos() {
        val cfg = YoutubeConfig(
            enabled = true,
            blockShorts = true,
            strictWhitelist = true,
            allowEducationalVideos = true,
            whitelistedChannels = listOf("3Blue1Brown"),
            blockedChannels = listOf("FakeCoder")
        )

        // Non-subscribed, non-whitelisted coding video -> ALLOW immediately
        assertEquals(
            YoutubeDecision.ALLOW,
            DomainAndYoutubeMatcher.evaluateYoutubeScreen(
                nodeTexts = listOf("Python Full Course for Beginners", "CodeWithRandom", "Subscribe"),
                viewIds = listOf("app.revanced.android.youtube:id/watch_player"),
                config = cfg
            )
        )

        // Non-whitelisted distraction video -> BLOCK_VIDEO immediately
        assertEquals(
            YoutubeDecision.BLOCK_VIDEO,
            DomainAndYoutubeMatcher.evaluateYoutubeScreen(
                nodeTexts = listOf("PUBG Funny Gameplay", "GamerBro", "Subscribe"),
                viewIds = listOf("app.revanced.android.youtube:id/watch_player"),
                config = cfg
            )
        )

        // Ambiguous non-whitelisted video -> CHECK_EDUCATIONAL (triggers live category lookup)
        assertEquals(
            YoutubeDecision.CHECK_EDUCATIONAL,
            DomainAndYoutubeMatcher.evaluateYoutubeScreen(
                nodeTexts = listOf("Inside the Box", "Mystery Channel", "Subscribe"),
                viewIds = listOf("app.revanced.android.youtube:id/watch_player"),
                config = cfg
            )
        )

        // Explicit blocklist still blocks even if title says Python Tutorial
        assertEquals(
            YoutubeDecision.BLOCK_VIDEO,
            DomainAndYoutubeMatcher.evaluateYoutubeScreen(
                nodeTexts = listOf("Python Tutorial", "FakeCoder", "Subscribe"),
                viewIds = listOf("app.revanced.android.youtube:id/watch_player"),
                config = cfg
            )
        )

        // When allowEducationalVideos is OFF, non-whitelisted coding videos are strictly blocked
        val strictCfg = cfg.copy(allowEducationalVideos = false)
        assertEquals(
            YoutubeDecision.BLOCK_VIDEO,
            DomainAndYoutubeMatcher.evaluateYoutubeScreen(
                nodeTexts = listOf("Python Full Course for Beginners", "CodeWithRandom", "Subscribe"),
                viewIds = listOf("app.revanced.android.youtube:id/watch_player"),
                config = strictCfg
            )
        )

        // Distraction videos with loose words ("school", "college", "class", "podcast", "how to", "unboxing") MUST block!
        val distractingCases = listOf(
            listOf("High School Funny Prank", "RandomChannel"),
            listOf("College Romance Natok", "BD Drama"),
            listOf("World Class Football Goals", "Sports Zone"),
            listOf("Best Comedy Podcast Ep 5", "Talk Show"),
            listOf("iPhone 17 Pro Unboxing", "Gadget Guy"),
            listOf("How to Make Biryani", "Kitchen Channel")
        )
        for (texts in distractingCases) {
            assertEquals(
                "Expected BLOCK_VIDEO for $texts",
                YoutubeDecision.BLOCK_VIDEO,
                DomainAndYoutubeMatcher.evaluateYoutubeScreen(
                    nodeTexts = texts,
                    viewIds = listOf("app.revanced.android.youtube:id/watch_player", "app.revanced.android.youtube:id/floaty_bar"),
                    config = cfg
                )
            )
        }

        // Genuine non-whitelisted coding & STEM lectures auto-allow immediately
        for (eduTexts in listOf(
            listOf("Docker & Kubernetes Crash Course", "DevOps Guy"),
            listOf("Kotlin Coroutines Tutorial", "Android Coder"),
            listOf("HSC পদার্থবিজ্ঞান অধ্যায় ৩", "Physics Teacher")
        )) {
            assertEquals(
                "Expected ALLOW for $eduTexts",
                YoutubeDecision.ALLOW,
                DomainAndYoutubeMatcher.evaluateYoutubeScreen(
                    nodeTexts = eduTexts,
                    viewIds = listOf("app.revanced.android.youtube:id/watch_player", "app.revanced.android.youtube:id/floaty_bar"),
                    config = cfg
                )
            )
        }
    }

    @Test
    fun watchHeaderExtractionPreventsRecommendationFilterChipAndWatchLaterLeakage() {
        val cfg = YoutubeConfig(
            enabled = true,
            blockShorts = true,
            strictWhitelist = true,
            allowEducationalVideos = true,
            whitelistedChannels = listOf("3Blue1Brown", "10 Minute School", "CS", "AI"),
            blockedChannels = emptyList()
        )
        val screenHeight = 2400
        val bandTop = 780

        // 1. Playing a non-educational recommended video after an educational video:
        //    Educational topic chips ("Python", "Lectures") and a whitelisted recommendation ("3Blue1Brown")
        //    appear right below the Action Bar — MUST NOT leak into header texts!
        val postEduNodes = listOf(
            PositionedWatchText(800, 24, "Late Night Dhaka Street Food"),
            PositionedWatchText(880, 24, "85K views • 2 days ago ...more"),
            PositionedWatchText(960, 24, "Foodie Vlogger"),
            PositionedWatchText(965, 300, "210K subscribers"),
            PositionedWatchText(965, 780, "Subscribe"),
            PositionedWatchText(1060, 24, "Like this video along with 3,420 other people"),
            PositionedWatchText(1060, 260, "Share"),
            PositionedWatchText(1140, 24, "All"),
            PositionedWatchText(1140, 120, "Python"),
            PositionedWatchText(1140, 260, "Lectures"),
            PositionedWatchText(1220, 24, "Essence of Linear Algebra"),
            PositionedWatchText(1280, 24, "3Blue1Brown")
        )
        val extracted = DomainAndYoutubeMatcher.extractWatchHeaderTexts(postEduNodes, bandTop, screenHeight)
        assertTrue(extracted.hasHeaderCues)
        assertFalse(extracted.texts.any { it.contains("3Blue1Brown") || it.contains("Python") || it.contains("Lectures") })
        assertEquals(
            YoutubeDecision.BLOCK_VIDEO,
            DomainAndYoutubeMatcher.evaluateYoutubeScreen(
                nodeTexts = extracted.texts,
                viewIds = listOf("app.revanced.android.youtube:id/watch_player", "app.revanced.android.youtube:id/watch_list"),
                config = cfg
            )
        )

        // 2. ReVanced with Remix/Download/Save AND Comments hidden: only Subscribe row separates
        //    current video from an educational recommendation below -> Channel Row cutoff stops cleanly!
        val revancedMinimalNodes = listOf(
            PositionedWatchText(800, 24, "Inside the Mystery House"),
            PositionedWatchText(870, 24, "Random Creator"),
            PositionedWatchText(875, 750, "Subscribe"),
            PositionedWatchText(1020, 24, "Python Full Course for Beginners"),
            PositionedWatchText(1080, 24, "10 Minute School")
        )
        val extractedRevanced = DomainAndYoutubeMatcher.extractWatchHeaderTexts(revancedMinimalNodes, bandTop, screenHeight)
        assertTrue(extractedRevanced.hasHeaderCues)
        assertFalse(extractedRevanced.texts.any { it.contains("10 Minute School") || it.contains("Python") })
        assertEquals(
            YoutubeDecision.CHECK_EDUCATIONAL,
            DomainAndYoutubeMatcher.evaluateYoutubeScreen(
                nodeTexts = extractedRevanced.texts,
                viewIds = listOf("app.revanced.android.youtube:id/watch_player"),
                config = cfg
            )
        )

        // 3. Collapsed Watch Later bar ("Next: Python Full Course", "Watch later • 1 / 15") -> excluded
        val watchLaterNodes = listOf(
            PositionedWatchText(800, 24, "Funny Prank Compilation"),
            PositionedWatchText(870, 24, "Prankster Bro"),
            PositionedWatchText(875, 750, "Subscribe"),
            PositionedWatchText(960, 24, "Next: Python Full Course"),
            PositionedWatchText(1000, 24, "Watch later • 1 / 15")
        )
        val extractedWl = DomainAndYoutubeMatcher.extractWatchHeaderTexts(watchLaterNodes, bandTop, screenHeight)
        assertFalse(extractedWl.texts.any { it.contains("Python") || it.contains("Watch later") })
        assertEquals(
            YoutubeDecision.BLOCK_VIDEO,
            DomainAndYoutubeMatcher.evaluateYoutubeScreen(
                nodeTexts = extractedWl.texts,
                viewIds = listOf("app.revanced.android.youtube:id/watch_player"),
                config = cfg
            )
        )

        // 4. Scrolled-down watch_list showing only comments/recommendations has hasHeaderCues == false
        val scrolledNodes = listOf(
            PositionedWatchText(810, 24, "Great explanation!"),
            PositionedWatchText(900, 24, "Awesome video bro")
        )
        val extractedScrolled = DomainAndYoutubeMatcher.extractWatchHeaderTexts(scrolledNodes, bandTop, screenHeight)
        assertFalse(extractedScrolled.hasHeaderCues)

        // 5. Short whitelisted tokens ("CS", "AI") use word boundaries — must NOT match "daily" or "comics"
        assertEquals(
            YoutubeDecision.CHECK_EDUCATIONAL,
            DomainAndYoutubeMatcher.evaluateYoutubeScreen(
                nodeTexts = listOf("My Daily Routine", "Comics World", "Subscribe"),
                viewIds = listOf("app.revanced.android.youtube:id/watch_player"),
                config = cfg
            )
        )
        assertEquals(
            YoutubeDecision.ALLOW,
            DomainAndYoutubeMatcher.evaluateYoutubeScreen(
                nodeTexts = listOf("Graph Theory", "CS", "Subscribe"),
                viewIds = listOf("app.revanced.android.youtube:id/watch_player"),
                config = cfg
            )
        )

        // 6. Display Name (@handle) entries match watch screens showing EITHER the display name OR @handle
        val pairedCfg = YoutubeConfig(
            enabled = true,
            blockShorts = true,
            strictWhitelist = true,
            allowEducationalVideos = false,
            whitelistedChannels = listOf("10 Minute School (@10msmain)", "3Blue1Brown (@3blue1brown)"),
            blockedChannels = listOf("SamZone (@samzonebd)")
        )
        assertEquals(
            YoutubeDecision.ALLOW,
            DomainAndYoutubeMatcher.evaluateYoutubeScreen(
                nodeTexts = listOf("Physics Class", "10 Minute School", "Subscribe"),
                viewIds = listOf("app.revanced.android.youtube:id/watch_player"),
                config = pairedCfg
            )
        )
        assertEquals(
            YoutubeDecision.ALLOW,
            DomainAndYoutubeMatcher.evaluateYoutubeScreen(
                nodeTexts = listOf("Linear Algebra", "@3blue1brown", "Subscribe"),
                viewIds = listOf("app.revanced.android.youtube:id/watch_player"),
                config = pairedCfg
            )
        )
        assertEquals(
            YoutubeDecision.BLOCK_VIDEO,
            DomainAndYoutubeMatcher.evaluateYoutubeScreen(
                nodeTexts = listOf("Phone Review", "SamZone", "Subscribe"),
                viewIds = listOf("app.revanced.android.youtube:id/watch_player"),
                config = pairedCfg
            )
        )
    }
}
