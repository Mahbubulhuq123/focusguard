package com.focusguard.app.core

import com.focusguard.app.model.YoutubeConfig
import java.util.Locale

enum class YoutubeDecision {
    ALLOW,
    BLOCK_SHORTS,
    BLOCK_VIDEO,
    CHECK_EDUCATIONAL
}

object DomainAndYoutubeMatcher {

    private val DOMAIN_RE = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+$")
    private val SHORTS_VIEW_IDS = listOf(
        "reel_recycler",
        "reel_watch_fragment_root",
        "reel_player_page_container",
        "shorts_player"
    )
    private val WATCH_VIEW_IDS = listOf(
        "watch_player",
        "player_view",
        "next_gen_watch_layout",
        "watch_while_time_bar_view",
        "player_fragment_container",
        "player_overlays",
        "youtube_controls_overlay",
        "watch_list",
        "watch_panel"
    )
    private val MINIPLAYER_VIEW_IDS = listOf(
        "floaty_bar",
        "miniplayer",
        "watch_while_miniplayer"
    )
    private val MINIPLAYER_WATCH_CUES = listOf(
        "subscribe",
        "subscribed",
        "subscribers",
        "comments",
        "share",
        "remix"
    )
    private val PLAYER_CONTROL_EXACT = setOf(
        "play", "play video", "pause", "pause video",
        "next", "next video", "previous", "previous video",
        "captions", "subtitles", "turn on captions", "turn off captions",
        "settings", "more options", "more actions", "video settings",
        "autoplay", "autoplay is on", "autoplay is off",
        "cast", "cast. disconnected", "connect to a device",
        "enter fullscreen", "exit fullscreen", "full screen", "enter full screen", "exit full screen",
        "collapse", "minimize", "close", "close player", "dismiss", "hide controls", "show controls",
        "replay", "replay video", "seek", "seek slider", "video player", "player",
        "forward", "rewind", "skip", "skip ad", "skip ads", "skip segment", "skip intro", "skip sponsor",
        "quality", "playback speed", "speed", "lock screen", "screen locked", "tap to unlock",
        "mute", "unmute", "volume", "loop", "loop video", "ambient mode", "stable volume",
        "chapters", "view chapters", "more videos", "suggested videos", "watch on tv",
        "copy timestamp", "copy video url", "download video", "save to playlist"
    )
    private val TIMESTAMP_RE = Regex("^\\d{1,2}:\\d{2}(?::\\d{2})?(?:\\s*(?:/|of)\\s*\\d{1,2}:\\d{2}(?::\\d{2})?)?$")
    private val SPOKEN_TIME_RE = Regex("^\\d+\\s+(?:hour|minute|second)s?(?:\\s+\\d+\\s+(?:hour|minute|second)s?)*(?:\\s+of\\s+\\d+\\s+(?:hour|minute|second)s?(?:\\s+\\d+\\s+(?:hour|minute|second)s?)*)?$")
    private val NUMERIC_SYMBOL_RE = Regex("^[\\d.,\\s/:%+-]+$")
    private val SPEED_RE = Regex("^\\d+(?:\\.\\d+)?x$")
    private val QUALITY_RE = Regex("^\\d{3,4}p(?:\\d{2})?(?:\\s*hdr)?$")
    private val WHITESPACE_RE = Regex("\\s+")
    private val NON_ALNUM_RE = Regex("[^\\p{L}\\p{N}]")

    fun normalizeDomain(raw: String): String? {
        var s = raw.trim().lowercase(Locale.US)
        if (s.isEmpty()) return null
        s = s.removePrefix("https://").removePrefix("http://")
        val slash = s.indexOfAny(charArrayOf('/', '?', '#', ':'))
        if (slash >= 0) s = s.substring(0, slash)
        s = s.removePrefix("www.").removePrefix("m.").trim('.')
        if (s.length > 253 || !DOMAIN_RE.matches(s)) return null
        return s
    }

    fun extractHostFromText(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.contains(' ')) return null
        return normalizeDomain(trimmed)
    }

    fun urlMatchesBlockedDomains(rawUrl: String, blockedDomains: List<String>): String? {
        val host = extractHostFromText(rawUrl) ?: return null
        for (entry in blockedDomains) {
            val blocked = normalizeDomain(entry) ?: continue
            if (host == blocked || host.endsWith(".$blocked")) {
                return blocked
            }
        }
        return null
    }

    fun evaluateYoutubeScreen(
        nodeTexts: List<String>,
        viewIds: List<String>,
        config: YoutubeConfig
    ): YoutubeDecision {
        if (!config.enabled) return YoutubeDecision.ALLOW

        val lowerIds = viewIds.map { it.lowercase(Locale.US) }
        val lowerTexts = nodeTexts.map { it.trim().lowercase(Locale.US) }.filter { it.isNotEmpty() }

        if (config.blockShorts && lowerIds.any { id -> SHORTS_VIEW_IDS.any { id.contains(it) } }) {
            return YoutubeDecision.BLOCK_SHORTS
        }

        val isWatchScreen = lowerIds.any { id -> WATCH_VIEW_IDS.any { id.contains(it) } }
        if (!isWatchScreen) return YoutubeDecision.ALLOW

        // Only treat as a minimized miniplayer bar when Home/Subscriptions browse nav tabs are visible
        // AND no expanded watch metadata cues exist (floaty_bar stays in next_gen_watch_layout even during playback).
        val hasMiniplayer = lowerIds.any { id -> MINIPLAYER_VIEW_IDS.any { id.contains(it) } }
        val hasExpandedWatchCue = lowerTexts.any { t -> MINIPLAYER_WATCH_CUES.any { cue -> t.contains(cue) } }
        val hasBrowseNavTabs = lowerTexts.any { it == "home" } && lowerTexts.any { it == "subscriptions" }
        if (hasMiniplayer && !hasExpandedWatchCue && hasBrowseNavTabs) {
            return YoutubeDecision.ALLOW
        }

        // Ignore player-control-only overlays (loading frame or Fullscreen mode where channel metadata is hidden)
        val contentTexts = lowerTexts.filterNot { isPlayerControlOnlyText(it) }
        if (contentTexts.isEmpty()) {
            return YoutubeDecision.ALLOW
        }

        // Explicit blocklist always overrides whitelist
        for (blocked in config.blockedChannels) {
            if (contentTexts.any { matchesChannelToken(it, blocked) }) {
                return YoutubeDecision.BLOCK_VIDEO
            }
        }

        if (!config.strictWhitelist || (config.whitelistedChannels.isEmpty() && !config.allowEducationalVideos)) {
            return YoutubeDecision.ALLOW
        }

        for (allowed in config.whitelistedChannels) {
            if (contentTexts.any { matchesChannelToken(it, allowed) }) {
                return YoutubeDecision.ALLOW
            }
        }

        if (config.allowEducationalVideos) {
            return when (YoutubeEducationFilter.classifyWatchTexts(contentTexts)) {
                WatchEducationVerdict.EDUCATIONAL -> YoutubeDecision.ALLOW
                WatchEducationVerdict.DISTRACTION -> YoutubeDecision.BLOCK_VIDEO
                WatchEducationVerdict.AMBIGUOUS -> YoutubeDecision.CHECK_EDUCATIONAL
            }
        }

        return YoutubeDecision.BLOCK_VIDEO
    }

    internal fun isPlayerControlOnlyText(raw: String): Boolean {
        val t = normalizeText(raw)
        if (t.isEmpty()) return true
        if (t in PLAYER_CONTROL_EXACT) return true
        if (TIMESTAMP_RE.matches(t) || SPOKEN_TIME_RE.matches(t) || NUMERIC_SYMBOL_RE.matches(t)) return true
        if (SPEED_RE.matches(t) || QUALITY_RE.matches(t)) return true
        if (t.startsWith("seek to ") ||
            t.startsWith("double tap to seek") ||
            t.startsWith("fast forward ") ||
            t.startsWith("rewind ") ||
            t.startsWith("skip ") ||
            t.startsWith("autoplay ") ||
            t.startsWith("playback speed")
        ) {
            return true
        }
        return false
    }

    internal fun matchesChannelToken(screenText: String, rawToken: String): Boolean {
        val needle = cleanChannelToken(rawToken)
        if (needle.isEmpty()) return false
        val hay = normalizeText(screenText)
        if (hay.isEmpty()) return false
        if (hay.contains(needle)) return true
        val compactNeedle = compactAlnum(needle)
        if (compactNeedle.length >= 4) {
            val compactHay = compactAlnum(hay)
            if (compactHay.contains(compactNeedle)) return true
        }
        return false
    }

    private fun normalizeText(raw: String): String {
        return raw.trim()
            .lowercase(Locale.US)
            .replace('\u2019', '\'')
            .replace('\u2018', '\'')
            .replace('\u2013', '-')
            .replace('\u2014', '-')
            .replace(WHITESPACE_RE, " ")
    }

    private fun compactAlnum(text: String): String = NON_ALNUM_RE.replace(text, "")

    private fun cleanChannelToken(raw: String): String {
        var cleaned = normalizeText(raw)
            .removePrefix("https://")
            .removePrefix("http://")
            .removePrefix("www.")
            .removePrefix("m.")
            .removePrefix("youtube.com/")
            .removePrefix("youtu.be/")
            .removePrefix("c/")
            .removePrefix("channel/")
            .removePrefix("user/")
            .removePrefix("@")
            .trim('/')
        val queryIdx = cleaned.indexOfAny(charArrayOf('?', '#'))
        if (queryIdx >= 0) cleaned = cleaned.substring(0, queryIdx).trim('/')
        return cleaned
    }
}
