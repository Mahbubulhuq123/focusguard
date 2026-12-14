package com.focusguard.app

import com.focusguard.app.core.DomainAndYoutubeMatcher
import com.focusguard.app.core.YoutubeDecision
import com.focusguard.app.model.YoutubeConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
