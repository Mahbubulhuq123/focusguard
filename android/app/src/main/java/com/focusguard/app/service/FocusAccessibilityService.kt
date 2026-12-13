package com.focusguard.app.service

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.focusguard.app.core.DomainAndYoutubeMatcher
import com.focusguard.app.core.SchedulerEngine
import com.focusguard.app.core.YoutubeDecision
import com.focusguard.app.data.ConfigRepository
import com.focusguard.app.ui.BlockedActivity
import com.focusguard.app.ui.MainActivity

class FocusAccessibilityService : AccessibilityService() {

    companion object {
        val BROWSER_PACKAGES = setOf(
            "com.android.chrome",
            "com.brave.browser",
            "com.microsoft.emmx",
            "org.mozilla.firefox",
            "com.sec.android.app.sbrowser",
            "com.opera.browser",
            "com.vivaldi.browser",
            "com.kiwibrowser.browser"
        )

        private val SETTINGS_PACKAGES = setOf(
            "com.android.settings",
            "com.google.android.packageinstaller",
            "com.android.packageinstaller"
        )

        private val URL_BAR_ID_HINTS = listOf(
            "url_bar",
            "location_bar",
            "mozac_browser_toolbar_url_view",
            "url_field",
            "addressbar",
            "search_box_text"
        )

        private const val YOUTUBE_PKG = "com.google.android.youtube"
        private const val THROTTLE_MS = 350L
        private const val ALERT_COOLDOWN_MS = 120_000L
    }

    private var lastCheckMs = 0L
    private var lastTamperAlertMs = 0L

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName) return

        val now = System.currentTimeMillis()
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && now - lastCheckMs < THROTTLE_MS) {
            return
        }
        lastCheckMs = now

        val repo = ConfigRepository.getInstance(this)
        val config = repo.config.value

        // 1. Uninstall & Settings Tamper Shield when uninstall protection is enabled & locked
        if (config.setupCompleted && config.uninstallProtectionEnabled && config.protectionLocked && !repo.isUnlockedNow(now) && pkg in SETTINGS_PACKAGES) {
            val root = rootInActiveWindow ?: return
            val texts = mutableListOf<String>()
            collectNodeTexts(root, texts, maxNodes = 80)
            val joined = texts.joinToString(" ").lowercase()
            val touchesFocusGuard = joined.contains("focusguard")
            val dangerousAction = joined.contains("uninstall") ||
                joined.contains("force stop") ||
                joined.contains("deactivate") ||
                joined.contains("device admin") ||
                joined.contains("accessibility")
            if (touchesFocusGuard && dangerousAction) {
                performGlobalAction(GLOBAL_ACTION_BACK)
                if (now - lastTamperAlertMs > ALERT_COOLDOWN_MS) {
                    lastTamperAlertMs = now
                    repo.sendAlertAsync("uninstall")
                }
                val unlockIntent = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra("open_unlock", true)
                }
                startActivity(unlockIntent)
                return
            }
        }

        // 2. Active Schedule / Lockout Enforcement
        val status = SchedulerEngine.evaluateActiveState(config, now)
        if (!status.active) return

        // 2a. Blocked Distracting Apps
        if (config.blockedPackages.contains(pkg)) {
            performGlobalAction(GLOBAL_ACTION_HOME)
            launchBlockedScreen(
                target = pkg,
                reason = status.reasonLabel.ifBlank { "Focus Mode Active" },
                endsAtMs = status.endsAtMs
            )
            return
        }

        // 2b. Browser Website Blocking
        if (pkg in BROWSER_PACKAGES && config.blockedDomains.isNotEmpty()) {
            val root = rootInActiveWindow ?: return
            val urls = mutableListOf<String>()
            collectUrlBarTexts(root, urls, maxNodes = 80)
            for (rawUrl in urls) {
                val matched = DomainAndYoutubeMatcher.urlMatchesBlockedDomains(rawUrl, config.blockedDomains)
                if (matched != null) {
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    launchBlockedScreen(
                        target = matched,
                        reason = status.reasonLabel.ifBlank { "Blocked Website" },
                        endsAtMs = status.endsAtMs
                    )
                    return
                }
            }
        }

        // 2c. YouTube Educational-Only Mode (Shorts & Non-Whitelisted Channels)
        if (pkg == YOUTUBE_PKG && config.youtube.enabled) {
            val root = rootInActiveWindow ?: return
            val texts = mutableListOf<String>()
            val viewIds = mutableListOf<String>()
            collectTextsAndIds(root, texts, viewIds, maxNodes = 120)
            when (DomainAndYoutubeMatcher.evaluateYoutubeScreen(texts, viewIds, config.youtube)) {
                YoutubeDecision.BLOCK_SHORTS -> {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    launchBlockedScreen(
                        target = "YouTube Shorts",
                        reason = "YouTube Educational-Only Mode",
                        endsAtMs = status.endsAtMs
                    )
                }
                YoutubeDecision.BLOCK_VIDEO -> {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    launchBlockedScreen(
                        target = "Non-Whitelisted YouTube Channel",
                        reason = "YouTube Educational-Only Mode",
                        endsAtMs = status.endsAtMs
                    )
                }
                YoutubeDecision.ALLOW -> Unit
            }
        }
    }

    override fun onInterrupt() = Unit

    private fun launchBlockedScreen(target: String, reason: String, endsAtMs: Long) {
        val intent = Intent(this, BlockedActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(BlockedActivity.EXTRA_TARGET, target)
            putExtra(BlockedActivity.EXTRA_REASON, reason)
            putExtra(BlockedActivity.EXTRA_ENDS_AT_MS, endsAtMs)
        }
        startActivity(intent)
    }

    private fun collectUrlBarTexts(node: AccessibilityNodeInfo?, out: MutableList<String>, maxNodes: Int) {
        if (node == null || out.size >= 6) return
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(node)
        var visited = 0
        while (stack.isNotEmpty() && visited < maxNodes) {
            val cur = stack.removeFirst()
            visited++
            val id = cur.viewIdResourceName?.lowercase() ?: ""
            val txt = cur.text?.toString()?.trim() ?: ""
            if (txt.isNotEmpty() && URL_BAR_ID_HINTS.any { id.contains(it) }) {
                out.add(txt)
            }
            for (i in 0 until cur.childCount) {
                cur.getChild(i)?.let { stack.add(it) }
            }
        }
    }

    private fun collectNodeTexts(node: AccessibilityNodeInfo?, out: MutableList<String>, maxNodes: Int) {
        if (node == null) return
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(node)
        var visited = 0
        while (stack.isNotEmpty() && visited < maxNodes) {
            val cur = stack.removeFirst()
            visited++
            cur.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
            cur.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
            for (i in 0 until cur.childCount) {
                cur.getChild(i)?.let { stack.add(it) }
            }
        }
    }

    private fun collectTextsAndIds(
        node: AccessibilityNodeInfo?,
        texts: MutableList<String>,
        viewIds: MutableList<String>,
        maxNodes: Int
    ) {
        if (node == null) return
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(node)
        var visited = 0
        while (stack.isNotEmpty() && visited < maxNodes) {
            val cur = stack.removeFirst()
            visited++
            cur.viewIdResourceName?.takeIf { it.isNotBlank() }?.let { viewIds.add(it) }
            cur.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { texts.add(it) }
            cur.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { texts.add(it) }
            for (i in 0 until cur.childCount) {
                cur.getChild(i)?.let { stack.add(it) }
            }
        }
    }
}
