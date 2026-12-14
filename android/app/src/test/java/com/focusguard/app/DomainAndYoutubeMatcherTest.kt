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
}
