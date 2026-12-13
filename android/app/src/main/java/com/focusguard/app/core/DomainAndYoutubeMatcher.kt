package com.focusguard.app.core

import com.focusguard.app.model.YoutubeConfig
import java.util.Locale

enum class YoutubeDecision {
    ALLOW,
    BLOCK_SHORTS,
    BLOCK_VIDEO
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
        "watch_while_time_bar_view"
    )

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

        // Explicit blocklist always overrides whitelist
        for (blocked in config.blockedChannels) {
            val needle = cleanChannelToken(blocked)
            if (needle.isNotEmpty() && lowerTexts.any { it.contains(needle) }) {
                return YoutubeDecision.BLOCK_VIDEO
            }
        }

        if (!config.strictWhitelist || config.whitelistedChannels.isEmpty()) {
            return YoutubeDecision.ALLOW
        }

        for (allowed in config.whitelistedChannels) {
            val needle = cleanChannelToken(allowed)
            if (needle.isNotEmpty() && lowerTexts.any { it.contains(needle) }) {
                return YoutubeDecision.ALLOW
            }
        }

        // Only block once channel/video metadata texts are visible to avoid false blocks during loading
        return if (lowerTexts.isNotEmpty()) YoutubeDecision.BLOCK_VIDEO else YoutubeDecision.ALLOW
    }

    private fun cleanChannelToken(raw: String): String {
        val cleaned = raw.trim().lowercase(Locale.US)
            .removePrefix("https://www.youtube.com/")
            .removePrefix("https://youtube.com/")
            .removePrefix("@")
            .trim('/')
        return cleaned
    }
}
