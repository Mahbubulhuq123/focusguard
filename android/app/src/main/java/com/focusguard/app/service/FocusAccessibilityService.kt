package com.focusguard.app.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import com.focusguard.app.core.AccessibilityNodeSnapshot
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import com.focusguard.app.core.AppCatalog
import com.focusguard.app.core.DomainAndYoutubeMatcher
import com.focusguard.app.core.PositionedWatchText
import com.focusguard.app.core.SchedulerEngine
import com.focusguard.app.core.YoutubeDecision
import com.focusguard.app.core.YoutubeEducationFilter
import com.focusguard.app.core.YoutubeScanSession
import com.focusguard.app.data.ConfigRepository
import com.focusguard.app.guard.BankingLockForegroundService
import com.focusguard.app.guard.BankingPauseManager
import com.focusguard.app.guard.BankingVpnManager
import com.focusguard.app.model.ActiveStatus
import com.focusguard.app.model.FocusConfig
import com.focusguard.app.ui.BlockedActivity
import com.focusguard.app.ui.MainActivity
import com.focusguard.app.ui.PermissionHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class FocusAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: FocusAccessibilityService? = null

        private val _isRunningFlow = MutableStateFlow(false)
        val isRunningFlow: StateFlow<Boolean> = _isRunningFlow.asStateFlow()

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
            "com.samsung.accessibility",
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

        private const val THROTTLE_MS = 350L
        private const val WATCHDOG_INTERVAL_MS = 1000L
        private const val CLICK_RECHECK_DELAY_MS = 450L
        private const val MAX_INSPECT_NODES = 1500
        private const val MAX_PANEL_OVERLAY_NODES = 250
        private const val ALERT_COOLDOWN_MS = 120_000L
        private const val BLOCK_DEBOUNCE_MS = 1200L
        private const val APP_BLOCK_DEBOUNCE_MS = 450L
        private const val PAUSE_BEFORE_LEAVE_MS = 220L
        private const val VERIFY_CACHE_TTL_MS = 30 * 60_000L
        private const val VERIFY_FAIL_TTL_MS = 60_000L
        private const val YT_PACKAGE_REFRESH_MS = 5 * 60_000L

        private val SHORTS_VIEW_IDS = listOf(
            "reel_recycler",
            "reel_watch_fragment_root",
            "reel_player_page_container",
            "shorts_player"
        )
        private val CORE_PLAYER_BOUNDS_IDS = listOf(
            "watch_player",
            "player_view",
            "player_fragment_container"
        )
        private val PLAYER_SURFACE_VIEW_IDS = listOf(
            "watch_player",
            "player_view",
            "player_fragment_container",
            "player_overlays",
            "youtube_controls_overlay",
            "watch_while_time_bar_view"
        )
        private val WATCH_CONTAINER_VIEW_IDS = listOf(
            "watch_list",
            "watch_metadata_cards",
            "watch_panel",
            "watch_while_watch_metadata"
        )
        private val BROWSE_SKIP_VIEW_IDS = listOf(
            "pane_fragment_container",
            "pivot_bar",
            "bottom_bar_container",
            "toolbar",
            "action_bar_container"
        )
        private val PANEL_OVERLAY_VIEW_IDS = listOf(
            "engagement_panel",
            "playlist_panel",
            "set_bar",
            "watch_next_panel",
            "playlist_entry_point",
            "floaty_bar",
            "miniplayer",
            "watch_while_miniplayer",
            "related_chip_cloud",
            "chip_cloud"
        )
        private val PLAYER_TITLE_VIEW_ID_HINTS = listOf(
            "player_video_title",
            "video_title",
            "player_title"
        )

        internal fun shouldBlockSettingsTamper(
            pkg: String,
            className: String,
            joinedLowerText: String,
            isDeviceAdminActive: Boolean,
            inDeviceAdminActivationGrace: Boolean
        ): Boolean {
            if (pkg !in SETTINGS_PACKAGES) return false

            val cls = className.lowercase()
            if (pkg == "com.android.settings") {
                val isDevSettingsClass = cls.contains("developmentsettings") ||
                    cls.contains("devopts") ||
                    cls.contains("wirelessdebugging") ||
                    cls.contains("adbwireless")
                val hasAdbDangerText = joinedLowerText.contains("usb debugging") ||
                    joinedLowerText.contains("wireless debugging") ||
                    joinedLowerText.contains("revoke usb debugging") ||
                    joinedLowerText.contains("adb debugging") ||
                    joinedLowerText.contains("oem unlocking")
                if (isDevSettingsClass || hasAdbDangerText) return true
            }

            if (!joinedLowerText.contains("focusguard")) return false

            // Allow Android Settings' "Usage data access" / "Allow usage tracking" screen when
            // no danger words are present, so users can grant Usage access while Uninstall
            // Protection is ON (needed before pausing for banking).
            if (BankingPauseManager.isUsageDataAccessSettingsScreen(pkg, joinedLowerText) &&
                !BankingPauseManager.isDangerousSettingsText(joinedLowerText)
            ) {
                return false
            }
            // Never block activating Device Admin when it is NOT yet active (tightening protection).
            if (!isDeviceAdminActive && pkg == "com.android.settings") {
                val isAdminActivateActivity = cls.contains("deviceadminadd") || cls.contains("deviceadminsettings")
                val hasDeactivate = joinedLowerText.contains("deactivate")
                val hasOtherDanger = joinedLowerText.contains("force stop") ||
                    hasDeactivate ||
                    joinedLowerText.contains("accessibility")
                if (isAdminActivateActivity && !hasDeactivate) return false
                if (inDeviceAdminActivationGrace && !hasOtherDanger &&
                    (joinedLowerText.contains("device admin") ||
                        joinedLowerText.contains("admin app") ||
                        joinedLowerText.contains("activate"))
                ) {
                    return false
                }
            }
            return joinedLowerText.contains("uninstall") ||
                joinedLowerText.contains("force stop") ||
                joinedLowerText.contains("deactivate") ||
                joinedLowerText.contains("device admin") ||
                joinedLowerText.contains("accessibility") ||
                joinedLowerText.contains("clear data") ||
                joinedLowerText.contains("clear storage")
        }

        internal fun shouldBlockSafeModePrompt(pkg: String, joinedLowerText: String): Boolean {
            if (pkg != "com.android.systemui" && pkg != "android") return false
            return joinedLowerText.contains("safe mode") ||
                joinedLowerText.contains("reboot to safe mode") ||
                joinedLowerText.contains("restart in safe mode")
        }
    }

    private data class WatchTreeNode(
        val node: AccessibilityNodeInfo,
        val inWatchContainer: Boolean,
        val inPlayerSurface: Boolean,
        val inPanelOverlay: Boolean,
        val inSelectedPlaylistRow: Boolean
    )

    private data class YoutubeWatchSnapshot(
        val isShorts: Boolean,
        val isActiveWatch: Boolean,
        val isFullscreen: Boolean,
        val isWatchListScrolledDown: Boolean,
        val hasHeaderCues: Boolean,
        val texts: List<String>,
        val playerOverlayTitles: List<String>,
        val viewIds: List<String>
    )

    @Volatile
    private var cachedYoutubePackages: Set<String> = emptySet()
    private var lastYoutubePackagesRefreshMs = 0L

    private fun refreshDiscoveredYoutubePackagesIfNeeded(now: Long) {
        if (now - lastYoutubePackagesRefreshMs < YT_PACKAGE_REFRESH_MS && cachedYoutubePackages.isNotEmpty()) return
        lastYoutubePackagesRefreshMs = now
        verifyExecutor.execute {
            runCatching {
                val pkgs = AppCatalog.loadEnabledYoutubeApps(this).map { it.packageName.lowercase() }.toSet()
                if (pkgs.isNotEmpty()) cachedYoutubePackages = pkgs
            }
        }
    }

    private fun isYoutubeClientPackage(pkg: String, extraPackages: List<String> = emptyList()): Boolean {
        val lower = pkg.trim().lowercase()
        if (lower.isEmpty()) return false
        if (AppCatalog.isYoutubeApp(lower) || YoutubeScanSession.matchesPackage(lower)) return true
        if (lower in cachedYoutubePackages) return true
        return extraPackages.any { it.equals(lower, ignoreCase = true) }
    }

    private var lastCheckMs = 0L
    private var lastPruneMs = 0L
    private var lastTamperAlertMs = 0L
    private var lastScanToastMs = 0L
    private var lastBlockTriggeredMs = 0L
    private var lastAppOrSiteBlockMs = 0L
    private var lastApprovedWatchMs = 0L
    private var hasApprovedCurrentWatch = false
    private var lastApprovedVideoTitle = ""
    private var lastSettingsWindowClassName = ""
    private var trailingCheckScheduled = false
    private var watchdogScheduled = false
    @Volatile
    private var pendingBlockCheckKey = ""
    private var activeAudioFocusRequest: AudioFocusRequest? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val verifyExecutor = Executors.newFixedThreadPool(2)
    private val videoVerifyCache = ConcurrentHashMap<String, Pair<Boolean, Long>>()
    private val inFlightVideoChecks = ConcurrentHashMap.newKeySet<String>()

    private val trailingCheckRunnable = Runnable {
        trailingCheckScheduled = false
        runScheduledYoutubeCheck(fromWatchdog = false)
    }

    private val youtubeWatchdogRunnable = Runnable {
        watchdogScheduled = false
        runScheduledYoutubeCheck(fromWatchdog = true)
    }

    private fun scheduleTrailingYoutubeCheck(delayMs: Long) {
        if (trailingCheckScheduled) return
        trailingCheckScheduled = true
        mainHandler.postDelayed(trailingCheckRunnable, delayMs)
    }

    private fun ensureYoutubeWatchdogRunning() {
        if (watchdogScheduled) return
        watchdogScheduled = true
        mainHandler.postDelayed(youtubeWatchdogRunnable, WATCHDOG_INTERVAL_MS)
    }

    private fun cancelYoutubeTimers() {
        mainHandler.removeCallbacks(trailingCheckRunnable)
        mainHandler.removeCallbacks(youtubeWatchdogRunnable)
        trailingCheckScheduled = false
        watchdogScheduled = false
    }

    private fun runScheduledYoutubeCheck(fromWatchdog: Boolean) {
        val curRoot = rootInActiveWindow ?: return
        val curPkg = curRoot.packageName?.toString() ?: return
        val repo = ConfigRepository.getInstance(this)
        val cfg = repo.config.value
        if (!isYoutubeClientPackage(curPkg, cfg.youtube.extraYoutubePackages)) {
            cancelYoutubeTimers()
            return
        }
        val now = System.currentTimeMillis()
        if (YoutubeScanSession.isActive(now)) return
        val status = SchedulerEngine.evaluateActiveState(cfg, now)
        if (!status.active || !cfg.youtube.enabled) {
            cancelYoutubeTimers()
            return
        }
        val triggeredBlock = evaluateActiveYoutubeRoot(curRoot, cfg, status, now)
        if (!triggeredBlock && fromWatchdog) {
            ensureYoutubeWatchdogRunning()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isRunningFlow.value = true
        refreshDiscoveredYoutubePackagesIfNeeded(System.currentTimeMillis())

        // When accessibility comes back after a Banking Pause, stop the lock service,
        // clear the banking-pause flag/notification, and restore VPN if it was active.
        // IMPORTANT: Read resumeVpn BEFORE clearing banking pause prefs.
        val repo = ConfigRepository.getInstance(this)
        if (repo.isBankingPauseActive(this)) {
            val resumeVpn = repo.getResumeVpnOnReconnect(this)
            repo.setBankingPauseActive(this, false)
            repo.clearBankingPause(this)
            if (resumeVpn) {
                BankingVpnManager.start(this)
            }
            repo.setResumeVpnOnReconnect(this, false)
            // Stop the BankingLockForegroundService when accessibility reconnects
            stopService(Intent(this, BankingLockForegroundService::class.java))
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName) return

        val now = System.currentTimeMillis()
        val repo = ConfigRepository.getInstance(this)
        val config = repo.config.value
        refreshDiscoveredYoutubePackagesIfNeeded(now)

        val isYtApp = isYoutubeClientPackage(pkg, config.youtube.extraYoutubePackages)
        val scanningYt = isYtApp && YoutubeScanSession.isActive(now)
        val throttle = if (scanningYt) 200L else THROTTLE_MS
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && now - lastCheckMs < throttle) {
            if (isYtApp && !scanningYt && config.youtube.enabled) {
                scheduleTrailingYoutubeCheck(throttle)
            }
            return
        }
        lastCheckMs = now

        if (!isYtApp && pkg != "com.android.systemui") {
            cancelYoutubeTimers()
        } else if (isYtApp && !scanningYt && event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            scheduleTrailingYoutubeCheck(CLICK_RECHECK_DELAY_MS)
        }

        val eventClassName = event.className?.toString().orEmpty()
        if (pkg in SETTINGS_PACKAGES && event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            lastSettingsWindowClassName = eventClassName
        } else if (pkg !in SETTINGS_PACKAGES && pkg != "com.android.systemui") {
            lastSettingsWindowClassName = ""
        }

        // 1. Uninstall & Settings Tamper Shield when uninstall protection is enabled & locked
        if (config.setupCompleted && config.uninstallProtectionEnabled && config.protectionLocked && !repo.isUnlockedNow(now)) {
            if (pkg == "com.android.systemui" || pkg == "android") {
                val root = rootInActiveWindow
                if (root != null) {
                    val texts = mutableListOf<String>()
                    collectNodeTexts(root, texts, maxNodes = 40)
                    val joined = texts.joinToString(" ").lowercase()
                    if (shouldBlockSafeModePrompt(pkg, joined)) {
                        performGlobalAction(GLOBAL_ACTION_BACK)
                        performGlobalAction(GLOBAL_ACTION_HOME)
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
            } else if (pkg in SETTINGS_PACKAGES) {
                val root = rootInActiveWindow ?: return
                val texts = mutableListOf<String>()
                collectNodeTexts(root, texts, maxNodes = 80)
                val joined = texts.joinToString(" ").lowercase()
                val effectiveClassName = if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                    eventClassName
                } else {
                    lastSettingsWindowClassName.ifEmpty { eventClassName }
                }
                if (shouldBlockSettingsTamper(
                        pkg = pkg,
                        className = effectiveClassName,
                        joinedLowerText = joined,
                        isDeviceAdminActive = PermissionHelper.isDeviceAdminActive(this),
                        inDeviceAdminActivationGrace = PermissionHelper.isWithinDeviceAdminActivationGrace(now)
                    )
                ) {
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
        }

        // 1b. Zero-Sign-In Official YouTube App Subscription Scanner (works during Free Time & Focus Time)
        if (scanningYt) {
            val root = rootInActiveWindow
            if (root != null) {
                val snapshots = mutableListOf<AccessibilityNodeSnapshot>()
                collectYoutubeScanSnapshots(root, snapshots, maxNodes = 200)
                val found = YoutubeEducationFilter.extractChannelsFromAccessibilityNodes(snapshots)
                val newlyAdded = YoutubeScanSession.recordCaptured(found)
                if (newlyAdded > 0 && now - lastScanToastMs > 3500L) {
                    lastScanToastMs = now
                    val total = YoutubeScanSession.capturedChannels.value.size
                    mainHandler.post {
                        Toast.makeText(
                            applicationContext,
                            "FocusGuard: $total YouTube channels scanned...",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }

        // 2. Active Schedule / Lockout Enforcement
        if (now - lastPruneMs >= 60_000L) {
            lastPruneMs = now
            repo.pruneExpiredRules(now)
        }
        val activeConfig = repo.config.value
        val status = SchedulerEngine.evaluateActiveState(activeConfig, now)
        if (!status.active) return

        // 2a. Blocked Distracting Apps (uses active rule's effective target apps)
        if (status.effectiveBlockedPackages.contains(pkg)) {
            if (now - lastAppOrSiteBlockMs < APP_BLOCK_DEBOUNCE_MS) return
            lastAppOrSiteBlockMs = now
            val displayName = AppCatalog.resolveAppDisplayName(this, pkg)
            launchBlockedScreen(
                target = displayName,
                reason = status.reasonLabel.ifBlank { "Focus Mode Active" },
                endsAtMs = status.endsAtMs
            )
            return
        }

        // 2b. Browser Website Blocking (uses active rule's effective target websites)
        if (pkg in BROWSER_PACKAGES && status.effectiveBlockedDomains.isNotEmpty()) {
            val root = rootInActiveWindow ?: return
            val urls = mutableListOf<String>()
            collectUrlBarTexts(root, urls, maxNodes = 80)
            for (rawUrl in urls) {
                val matched = DomainAndYoutubeMatcher.urlMatchesBlockedDomains(rawUrl, status.effectiveBlockedDomains)
                if (matched != null) {
                    if (now - lastAppOrSiteBlockMs < APP_BLOCK_DEBOUNCE_MS) return
                    lastAppOrSiteBlockMs = now
                    launchBlockedScreen(
                        target = matched,
                        reason = status.reasonLabel.ifBlank { "Blocked Website" },
                        endsAtMs = status.endsAtMs
                    )
                    return
                }
            }
        }

        // 2c. YouTube Educational-Only Mode (Official & Patched/Modded YouTube: Shorts & Non-Whitelisted Channels)
        if (isYtApp && activeConfig.youtube.enabled) {
            val root = rootInActiveWindow ?: return
            val blocked = evaluateActiveYoutubeRoot(root, activeConfig, status, now)
            if (!blocked) {
                ensureYoutubeWatchdogRunning()
            }
        }
    }

    private fun evaluateActiveYoutubeRoot(
        root: AccessibilityNodeInfo,
        activeConfig: FocusConfig,
        status: ActiveStatus,
        now: Long
    ): Boolean {
        val screenHeight = resources.displayMetrics.heightPixels.coerceAtLeast(1000)
        val snap = inspectYoutubeWatchScreen(root, screenHeight)
        if (snap.isShorts && activeConfig.youtube.blockShorts) {
            resetApprovedWatchState()
            cancelYoutubeTimers()
            stopPlaybackAndBlock(
                root = root,
                target = "YouTube Shorts",
                reason = "YouTube Educational-Only Mode",
                endsAtMs = status.endsAtMs
            )
            return true
        }
        if (!snap.isActiveWatch) {
            resetApprovedWatchState()
            return false
        }
        if (snap.isFullscreen) {
            val pendKey = pendingBlockCheckKey
            if (pendKey.isNotEmpty()) {
                val cached = videoVerifyCache[pendKey]
                if (cached != null && cached.second > now && !cached.first) {
                    resetApprovedWatchState()
                    cancelYoutubeTimers()
                    stopPlaybackAndBlock(
                        root = root,
                        target = "Non-Educational YouTube Video",
                        reason = "YouTube Educational-Only Mode",
                        endsAtMs = status.endsAtMs
                    )
                    return true
                }
            }
            if (snap.playerOverlayTitles.isNotEmpty()) {
                val fsTitle = normalizeTitleForComparison(snap.playerOverlayTitles.first())
                val sameApproved = hasApprovedCurrentWatch &&
                    lastApprovedVideoTitle.isNotEmpty() &&
                    titlesLikelySame(fsTitle, lastApprovedVideoTitle)
                if (fsTitle.length >= 3 && !sameApproved) {
                    return evaluateYoutubeOverlayTitles(root, snap.playerOverlayTitles, snap.viewIds, activeConfig, status, now, fsTitle)
                }
            }
            return false
        }

        // Keep already-approved video allowed while the user scrolls down through comments or recommendations
        if (hasApprovedCurrentWatch && snap.isWatchListScrolledDown && !snap.hasHeaderCues) {
            if (snap.playerOverlayTitles.isNotEmpty()) {
                val overlayTitle = normalizeTitleForComparison(snap.playerOverlayTitles.first())
                if (overlayTitle.length >= 3 && (lastApprovedVideoTitle.isEmpty() || !titlesLikelySame(overlayTitle, lastApprovedVideoTitle))) {
                    return evaluateYoutubeOverlayTitles(root, snap.playerOverlayTitles, snap.viewIds, activeConfig, status, now, overlayTitle)
                }
            }
            return false
        }

        when (DomainAndYoutubeMatcher.evaluateYoutubeScreen(snap.texts, snap.viewIds, activeConfig.youtube)) {
            YoutubeDecision.BLOCK_SHORTS -> {
                resetApprovedWatchState()
                cancelYoutubeTimers()
                stopPlaybackAndBlock(
                    root = root,
                    target = "YouTube Shorts",
                    reason = "YouTube Educational-Only Mode",
                    endsAtMs = status.endsAtMs
                )
                return true
            }
            YoutubeDecision.BLOCK_VIDEO -> {
                resetApprovedWatchState()
                cancelYoutubeTimers()
                stopPlaybackAndBlock(
                    root = root,
                    target = "Non-Whitelisted YouTube Channel",
                    reason = "YouTube Educational-Only Mode",
                    endsAtMs = status.endsAtMs
                )
                return true
            }
            YoutubeDecision.CHECK_EDUCATIONAL -> {
                handleAmbiguousYoutubeVideo(root, snap.texts, status.endsAtMs)
                return false
            }
            YoutubeDecision.ALLOW -> {
                if (snap.texts.any { !DomainAndYoutubeMatcher.isPlayerControlOnlyText(it) }) {
                    hasApprovedCurrentWatch = true
                    lastApprovedWatchMs = now
                    val primary = extractPrimaryTitle(snap.texts)
                    if (primary.isNotEmpty()) lastApprovedVideoTitle = primary
                    pendingBlockCheckKey = ""
                }
                return false
            }
        }
    }

    private fun evaluateYoutubeOverlayTitles(
        root: AccessibilityNodeInfo,
        overlayTitles: List<String>,
        viewIds: List<String>,
        activeConfig: FocusConfig,
        status: ActiveStatus,
        now: Long,
        normalizedTitle: String
    ): Boolean {
        when (DomainAndYoutubeMatcher.evaluateYoutubeScreen(overlayTitles, viewIds, activeConfig.youtube)) {
            YoutubeDecision.BLOCK_SHORTS -> {
                resetApprovedWatchState()
                cancelYoutubeTimers()
                stopPlaybackAndBlock(
                    root = root,
                    target = "YouTube Shorts",
                    reason = "YouTube Educational-Only Mode",
                    endsAtMs = status.endsAtMs
                )
                return true
            }
            YoutubeDecision.BLOCK_VIDEO -> {
                resetApprovedWatchState()
                cancelYoutubeTimers()
                stopPlaybackAndBlock(
                    root = root,
                    target = "Non-Whitelisted YouTube Channel",
                    reason = "YouTube Educational-Only Mode",
                    endsAtMs = status.endsAtMs
                )
                return true
            }
            YoutubeDecision.CHECK_EDUCATIONAL -> {
                handleAmbiguousYoutubeVideo(root, overlayTitles, status.endsAtMs)
                return false
            }
            YoutubeDecision.ALLOW -> {
                hasApprovedCurrentWatch = true
                lastApprovedWatchMs = now
                lastApprovedVideoTitle = normalizedTitle
                pendingBlockCheckKey = ""
                return false
            }
        }
    }

    private fun resetApprovedWatchState() {
        lastApprovedWatchMs = 0L
        hasApprovedCurrentWatch = false
        lastApprovedVideoTitle = ""
        pendingBlockCheckKey = ""
    }

    private fun normalizeTitleForComparison(raw: String): String =
        raw.trim().lowercase().replace(Regex("\\s+"), " ")

    private fun titlesLikelySame(a: String, b: String): Boolean =
        a == b || (a.length >= 8 && b.contains(a)) || (b.length >= 8 && a.contains(b))

    private fun extractPrimaryTitle(texts: List<String>): String {
        val first = texts.firstOrNull { !DomainAndYoutubeMatcher.isPlayerControlOnlyText(it) && it.trim().length >= 3 }
            ?: return ""
        return normalizeTitleForComparison(first)
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) {
            instance = null
            _isRunningFlow.value = false
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
            _isRunningFlow.value = false
        }
        cancelYoutubeTimers()
        mainHandler.removeCallbacksAndMessages(null)
        verifyExecutor.shutdownNow()
        abandonServiceAudioFocus()
        super.onDestroy()
    }

    private fun handleAmbiguousYoutubeVideo(
        root: AccessibilityNodeInfo,
        texts: List<String>,
        endsAtMs: Long
    ) {
        val query = YoutubeEducationFilter.buildWatchSearchQuery(texts)
        if (query.length < 3) return
        val key = query.lowercase()
        val now = System.currentTimeMillis()
        val cached = videoVerifyCache[key]
        if (cached != null && cached.second > now) {
            if (!cached.first) {
                resetApprovedWatchState()
                cancelYoutubeTimers()
                stopPlaybackAndBlock(
                    root = root,
                    target = "Non-Educational YouTube Video",
                    reason = "YouTube Educational-Only Mode",
                    endsAtMs = endsAtMs
                )
            } else {
                hasApprovedCurrentWatch = true
                lastApprovedWatchMs = now
                val primary = extractPrimaryTitle(texts)
                if (primary.isNotEmpty()) lastApprovedVideoTitle = primary
                pendingBlockCheckKey = ""
            }
            return
        }

        pendingBlockCheckKey = key
        if (!inFlightVideoChecks.add(key)) return
        if (videoVerifyCache.size > 120) {
            videoVerifyCache.clear()
        }
        verifyExecutor.execute {
            try {
                val onlineAllowed = YoutubeEducationFilter.verifyVideoCategoryOnline(query)
                val allowed = onlineAllowed == true
                val ttl = if (onlineAllowed != null) VERIFY_CACHE_TTL_MS else VERIFY_FAIL_TTL_MS
                videoVerifyCache[key] = allowed to (System.currentTimeMillis() + ttl)
                if (allowed) {
                    if (pendingBlockCheckKey == key) {
                        hasApprovedCurrentWatch = true
                        lastApprovedWatchMs = System.currentTimeMillis()
                        val primary = extractPrimaryTitle(texts)
                        if (primary.isNotEmpty()) lastApprovedVideoTitle = primary
                        pendingBlockCheckKey = ""
                    }
                } else {
                    mainHandler.post {
                        val curRoot = rootInActiveWindow ?: return@post
                        val curPkg = curRoot.packageName?.toString() ?: return@post
                        val repo = ConfigRepository.getInstance(this)
                        val curCfg = repo.config.value
                        if (!isYoutubeClientPackage(curPkg, curCfg.youtube.extraYoutubePackages)) return@post
                        val curStatus = SchedulerEngine.evaluateActiveState(curCfg)
                        if (!curStatus.active || !curCfg.youtube.enabled) return@post
                        val curScreenH = resources.displayMetrics.heightPixels.coerceAtLeast(1000)
                        val curSnap = inspectYoutubeWatchScreen(curRoot, curScreenH)
                        if (!curSnap.isActiveWatch) return@post
                        val stillUnapproved = if (curSnap.isFullscreen) {
                            pendingBlockCheckKey == key
                        } else {
                            val curDecision = DomainAndYoutubeMatcher.evaluateYoutubeScreen(curSnap.texts, curSnap.viewIds, curCfg.youtube)
                            val curQuery = YoutubeEducationFilter.buildWatchSearchQuery(curSnap.texts).lowercase()
                            curDecision == YoutubeDecision.BLOCK_VIDEO ||
                                (curDecision == YoutubeDecision.CHECK_EDUCATIONAL && (pendingBlockCheckKey == key || curQuery == key))
                        }
                        if (stillUnapproved) {
                            resetApprovedWatchState()
                            cancelYoutubeTimers()
                            stopPlaybackAndBlock(
                                root = curRoot,
                                target = "Non-Educational YouTube Video",
                                reason = "YouTube Educational-Only Mode",
                                endsAtMs = curStatus.endsAtMs
                            )
                        }
                    }
                }
            } finally {
                inFlightVideoChecks.remove(key)
            }
        }
    }

    private fun stopPlaybackAndBlock(
        root: AccessibilityNodeInfo,
        target: String,
        reason: String,
        endsAtMs: Long
    ) {
        val now = System.currentTimeMillis()
        if (now - lastBlockTriggeredMs < BLOCK_DEBOUNCE_MS) return
        lastBlockTriggeredMs = now
        resetApprovedWatchState()
        cancelYoutubeTimers()

        // Pause FIRST while YouTube is still foreground so Auto-PiP & background playback never trigger
        tryClickPauseButton(root)
        pauseMediaAndGrabAudioFocus()

        mainHandler.postDelayed({
            dispatchMediaPauseAndStop()
            performGlobalAction(GLOBAL_ACTION_BACK)
            tryClickClosePlayerButton(rootInActiveWindow)
        }, PAUSE_BEFORE_LEAVE_MS)

        mainHandler.postDelayed({
            launchBlockedScreen(target = target, reason = reason, endsAtMs = endsAtMs)
        }, PAUSE_BEFORE_LEAVE_MS + 120L)

        // Follow-up sweeps to kill any delayed background audio resume or floating PiP window
        mainHandler.postDelayed({
            dispatchMediaPauseAndStop()
            dismissFloatingYoutubePipWindows()
        }, 550L)

        mainHandler.postDelayed({
            dispatchMediaPauseAndStop()
            dismissFloatingYoutubePipWindows()
        }, 1200L)

        mainHandler.postDelayed({
            abandonServiceAudioFocus()
        }, 2500L)
    }

    private fun pauseMediaAndGrabAudioFocus() {
        dispatchMediaPauseAndStop()
        runCatching {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            activeAudioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener {}
                .build()
            am.requestAudioFocus(req)
            activeAudioFocusRequest = req
        }
    }

    private fun abandonServiceAudioFocus() {
        runCatching {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            activeAudioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
            activeAudioFocusRequest = null
        }
    }

    private fun dispatchMediaPauseAndStop() {
        runCatching {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val t = SystemClock.uptimeMillis()
            am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
            am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
            am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_STOP, 0))
            am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_STOP, 0))
        }
    }

    private fun tryClickPauseButton(root: AccessibilityNodeInfo?): Boolean {
        if (root == null) return false
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 160) {
            val cur = queue.removeFirst()
            visited++
            val desc = cur.contentDescription?.toString()?.trim()?.lowercase() ?: ""
            val txt = cur.text?.toString()?.trim()?.lowercase() ?: ""
            val isPause = desc == "pause" || desc == "pause video" || txt == "pause" || txt == "pause video"
            if (isPause && clickNodeOrParent(cur)) {
                return true
            }
            for (i in 0 until cur.childCount) {
                cur.getChild(i)?.let { queue.add(it) }
            }
        }
        return false
    }

    private fun tryClickClosePlayerButton(root: AccessibilityNodeInfo?): Boolean {
        if (root == null) return false
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 120) {
            val cur = queue.removeFirst()
            visited++
            val id = cur.viewIdResourceName?.lowercase() ?: ""
            val desc = cur.contentDescription?.toString()?.trim()?.lowercase() ?: ""
            val isClose = desc == "close player" ||
                desc == "dismiss" ||
                desc == "close" ||
                id.contains("miniplayer_close") ||
                id.contains("close_button")
            if (isClose && clickNodeOrParent(cur)) {
                return true
            }
            for (i in 0 until cur.childCount) {
                cur.getChild(i)?.let { queue.add(it) }
            }
        }
        return false
    }

    private fun dismissFloatingYoutubePipWindows() {
        runCatching {
            val screenHeight = resources.displayMetrics.heightPixels
            if (screenHeight <= 0) return
            val allWindows = windows ?: return
            val extraPkgs = ConfigRepository.getInstance(this).config.value.youtube.extraYoutubePackages
            for (win in allWindows) {
                if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val winRoot = win.root ?: continue
                val winPkg = winRoot.packageName?.toString() ?: continue
                if (!isYoutubeClientPackage(winPkg, extraPkgs)) continue
                val bounds = Rect()
                win.getBoundsInScreen(bounds)
                if (bounds.height() <= 0 || bounds.height() >= (screenHeight * 0.65f)) continue

                // Floating PiP window detected — click Close/Dismiss or Pause inside it
                if (!tryClickClosePlayerButton(winRoot)) {
                    tryClickPauseButton(winRoot)
                }
            }
        }
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        var target: AccessibilityNodeInfo? = node
        var depth = 0
        while (target != null && depth < 4) {
            if (target.isClickable && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            target = target.parent
            depth++
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun launchBlockedScreen(target: String, reason: String, endsAtMs: Long) {
        val intent = Intent(this, BlockedActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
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

    private fun inspectYoutubeWatchScreen(
        root: AccessibilityNodeInfo,
        screenHeight: Int
    ): YoutubeWatchSnapshot {
        val stack = ArrayDeque<WatchTreeNode>()
        stack.addLast(WatchTreeNode(root, inWatchContainer = false, inPlayerSurface = false, inPanelOverlay = false, inSelectedPlaylistRow = false))
        var visited = 0
        var panelVisited = 0
        var isShorts = false
        var maxPlayerHeight = 0
        var corePlayerBottom = 0
        var portraitPlayerBottom = 0
        var hasVisibleWatchList = false
        var isWatchListScrolledDown = false
        var watchListTop = Int.MAX_VALUE
        val activeWatchIds = mutableListOf<String>()
        val watchContainerTexts = mutableListOf<PositionedWatchText>()
        val fallbackTexts = mutableListOf<PositionedWatchText>()
        val selectedPlaylistTexts = mutableListOf<String>()
        val playerOverlayTitles = mutableListOf<String>()
        val rect = Rect()

        while (stack.isNotEmpty() && visited < MAX_INSPECT_NODES) {
            val entry = stack.removeLast()
            val cur = entry.node
            visited++
            // Skip invisible/background subtrees (hidden Home/Subscriptions/History fragments & GONE bars)
            if (cur !== root && !cur.isVisibleToUser) continue

            val viewId = cur.viewIdResourceName?.lowercase() ?: ""
            if (viewId.isNotEmpty() && BROWSE_SKIP_VIEW_IDS.any { viewId.contains(it) }) {
                continue
            }

            val isPanelNode = entry.inPanelOverlay || (viewId.isNotEmpty() && PANEL_OVERLAY_VIEW_IDS.any { viewId.contains(it) })
            if (isPanelNode) {
                panelVisited++
                if (panelVisited > MAX_PANEL_OVERLAY_NODES) continue
            }

            cur.getBoundsInScreen(rect)
            val h = rect.height()
            val w = rect.width()

            val isPlayerNode = entry.inPlayerSurface || (viewId.isNotEmpty() && PLAYER_SURFACE_VIEW_IDS.any { viewId.contains(it) })
            val isWatchNode = !isPanelNode && !isPlayerNode &&
                (entry.inWatchContainer || (viewId.isNotEmpty() && WATCH_CONTAINER_VIEW_IDS.any { viewId.contains(it) }))

            if (viewId.isNotEmpty()) {
                if (SHORTS_VIEW_IDS.any { viewId.contains(it) } && h >= (screenHeight * 0.35f)) {
                    isShorts = true
                }
                if (PLAYER_SURFACE_VIEW_IDS.any { viewId.contains(it) } && h > 0) {
                    if (h > maxPlayerHeight) maxPlayerHeight = h
                    if (h >= (screenHeight * 0.16f) && h < (screenHeight * 0.72f) && rect.top < (screenHeight * 0.45f)) {
                        if (CORE_PLAYER_BOUNDS_IDS.any { viewId.contains(it) } && rect.bottom > corePlayerBottom) {
                            corePlayerBottom = rect.bottom
                        }
                        if (rect.bottom > portraitPlayerBottom) portraitPlayerBottom = rect.bottom
                        activeWatchIds.add(viewId)
                    } else if (h >= (screenHeight * 0.72f)) {
                        activeWatchIds.add(viewId)
                    }
                }
                if (!isPanelNode && WATCH_CONTAINER_VIEW_IDS.any { viewId.contains(it) } && h >= (screenHeight * 0.20f)) {
                    hasVisibleWatchList = true
                    if (rect.top < watchListTop) watchListTop = rect.top
                    if (cur.actionList.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD.id }) {
                        isWatchListScrolledDown = true
                    }
                    activeWatchIds.add(viewId)
                }
            }

            val txt = cur.text?.toString()?.trim() ?: ""
            val desc = cur.contentDescription?.toString()?.trim() ?: ""
            val isSelectedRow = entry.inSelectedPlaylistRow ||
                (isPanelNode && (cur.isSelected || desc.lowercase().contains("now playing")))

            if (h > 0 && w > 0) {
                when {
                    isPanelNode -> {
                        if (isSelectedRow) {
                            if (txt.isNotEmpty() && !DomainAndYoutubeMatcher.isPlayerControlOnlyText(txt)) {
                                selectedPlaylistTexts.add(txt)
                            }
                            if (desc.isNotEmpty() && !desc.equals(txt, ignoreCase = true) && !DomainAndYoutubeMatcher.isPlayerControlOnlyText(desc)) {
                                selectedPlaylistTexts.add(desc)
                            }
                        }
                    }
                    isPlayerNode -> {
                        val isExplicitTitle = viewId.isNotEmpty() && PLAYER_TITLE_VIEW_ID_HINTS.any { viewId.contains(it) }
                        val isTopOverlayTitle = rect.top < (screenHeight * 0.25f) && txt.length >= 6 &&
                            !DomainAndYoutubeMatcher.isPlayerControlOnlyText(txt) &&
                            !txt.equals("sponsored", ignoreCase = true)
                        if (isExplicitTitle && txt.isNotEmpty() && !DomainAndYoutubeMatcher.isPlayerControlOnlyText(txt)) {
                            playerOverlayTitles.add(txt)
                        } else if (isTopOverlayTitle) {
                            playerOverlayTitles.add(txt)
                        }
                    }
                    isWatchNode -> {
                        if (txt.isNotEmpty()) {
                            watchContainerTexts.add(PositionedWatchText(rect.top, rect.left, txt))
                        }
                        if (desc.isNotEmpty() && !desc.equals(txt, ignoreCase = true)) {
                            watchContainerTexts.add(PositionedWatchText(rect.top, rect.left, desc))
                        }
                    }
                    else -> {
                        if (txt.isNotEmpty()) {
                            fallbackTexts.add(PositionedWatchText(rect.top, rect.left, txt))
                        }
                        if (desc.isNotEmpty() && !desc.equals(txt, ignoreCase = true)) {
                            fallbackTexts.add(PositionedWatchText(rect.top, rect.left, desc))
                        }
                    }
                }
            }

            for (i in cur.childCount - 1 downTo 0) {
                cur.getChild(i)?.let {
                    stack.addLast(
                        WatchTreeNode(
                            node = it,
                            inWatchContainer = isWatchNode,
                            inPlayerSurface = isPlayerNode,
                            inPanelOverlay = isPanelNode,
                            inSelectedPlaylistRow = isSelectedRow
                        )
                    )
                }
            }
        }

        val isFullscreen = maxPlayerHeight >= (screenHeight * 0.72f)
        val isMiniplayerOnly = maxPlayerHeight in 1 until (screenHeight * 0.16f).toInt()
        val isPortraitWatch = !isMiniplayerOnly && (corePlayerBottom > 0 || portraitPlayerBottom > 0 || hasVisibleWatchList)
        val isActiveWatch = isFullscreen || isPortraitWatch

        if (!isActiveWatch || isFullscreen) {
            return YoutubeWatchSnapshot(
                isShorts = isShorts,
                isActiveWatch = isActiveWatch,
                isFullscreen = isFullscreen,
                isWatchListScrolledDown = isWatchListScrolledDown,
                hasHeaderCues = false,
                texts = emptyList(),
                playerOverlayTitles = playerOverlayTitles.distinct(),
                viewIds = activeWatchIds
            )
        }

        // Scope metadata strictly to visible nodes directly below the video player (Title + Channel only)
        val bandTop = when {
            watchListTop in (screenHeight * 0.14f).toInt()..(screenHeight * 0.65f).toInt() -> watchListTop - 10
            corePlayerBottom > 0 -> corePlayerBottom - 24
            portraitPlayerBottom > 0 -> portraitPlayerBottom - 24
            else -> 0
        }

        val primaryExtraction = if (watchContainerTexts.isNotEmpty()) {
            DomainAndYoutubeMatcher.extractWatchHeaderTexts(watchContainerTexts, bandTop, screenHeight)
        } else {
            null
        }
        val extraction = when {
            primaryExtraction != null && primaryExtraction.texts.isNotEmpty() -> primaryExtraction
            fallbackTexts.isNotEmpty() -> DomainAndYoutubeMatcher.extractWatchHeaderTexts(fallbackTexts, bandTop, screenHeight)
            else -> null
        }

        val finalTexts = when {
            extraction != null && extraction.texts.isNotEmpty() -> extraction.texts
            selectedPlaylistTexts.isNotEmpty() -> selectedPlaylistTexts.distinct()
            playerOverlayTitles.isNotEmpty() -> playerOverlayTitles.distinct()
            else -> emptyList()
        }

        return YoutubeWatchSnapshot(
            isShorts = isShorts,
            isActiveWatch = true,
            isFullscreen = false,
            isWatchListScrolledDown = isWatchListScrolledDown,
            hasHeaderCues = extraction?.hasHeaderCues == true,
            texts = finalTexts,
            playerOverlayTitles = playerOverlayTitles.distinct(),
            viewIds = activeWatchIds
        )
    }

    private fun collectYoutubeScanSnapshots(
        node: AccessibilityNodeInfo?,
        out: MutableList<AccessibilityNodeSnapshot>,
        maxNodes: Int
    ) {
        if (node == null) return
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Boolean>>()
        queue.add(node to false)
        var visited = 0
        while (queue.isNotEmpty() && visited < maxNodes) {
            val (cur, inRow) = queue.removeFirst()
            visited++
            val viewId = cur.viewIdResourceName?.trim() ?: ""
            val txt = cur.text?.toString()?.trim() ?: ""
            val desc = cur.contentDescription?.toString()?.trim() ?: ""
            if (txt.isNotEmpty() || desc.isNotEmpty() || viewId.isNotEmpty()) {
                out.add(AccessibilityNodeSnapshot(viewId, txt, desc, inRow))
            }

            // Detect if this container holds a Subscribe / Notification / Channel cue for its children
            var childInRow = inRow
            val childCount = cur.childCount
            if (!childInRow && childCount in 2..8) {
                for (i in 0 until childCount) {
                    val ch = cur.getChild(i) ?: continue
                    val cId = ch.viewIdResourceName?.lowercase() ?: ""
                    val cTxt = ch.text?.toString()?.lowercase() ?: ""
                    val cDesc = ch.contentDescription?.toString()?.lowercase() ?: ""
                    if (cId.contains("subscribe") ||
                        cId.contains("notification") ||
                        cId.contains("channel_avatar") ||
                        cTxt == "subscribed" ||
                        cDesc.contains("notification") ||
                        cDesc.contains("subscribed") ||
                        cDesc.contains("unsubscribe")
                    ) {
                        childInRow = true
                        break
                    }
                }
            }
            for (i in 0 until childCount) {
                cur.getChild(i)?.let { queue.add(it to childInRow) }
            }
        }
    }
}
