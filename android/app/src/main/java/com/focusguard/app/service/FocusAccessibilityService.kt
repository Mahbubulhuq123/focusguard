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
import com.focusguard.app.core.SchedulerEngine
import com.focusguard.app.core.YoutubeDecision
import com.focusguard.app.core.YoutubeEducationFilter
import com.focusguard.app.core.YoutubeScanSession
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

        private const val THROTTLE_MS = 350L
        private const val ALERT_COOLDOWN_MS = 120_000L
        private const val BLOCK_DEBOUNCE_MS = 1200L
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
            "watch_panel"
        )
        private val BROWSE_SKIP_VIEW_IDS = listOf(
            "pane_fragment_container",
            "pivot_bar",
            "bottom_bar_container"
        )
        private val ACTION_BAR_MARKERS = setOf(
            "share", "remix", "download", "save", "clip", "thanks"
        )
    }

    private data class PositionedText(val top: Int, val left: Int, val text: String)

    private data class YoutubeWatchSnapshot(
        val isShorts: Boolean,
        val isActiveWatch: Boolean,
        val isFullscreen: Boolean,
        val texts: List<String>,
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
    private var lastApprovedWatchMs = 0L
    @Volatile
    private var pendingBlockCheckKey = ""
    private var activeAudioFocusRequest: AudioFocusRequest? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val verifyExecutor = Executors.newFixedThreadPool(2)
    private val videoVerifyCache = ConcurrentHashMap<String, Pair<Boolean, Long>>()
    private val inFlightVideoChecks = ConcurrentHashMap.newKeySet<String>()

    override fun onServiceConnected() {
        super.onServiceConnected()
        refreshDiscoveredYoutubePackagesIfNeeded(System.currentTimeMillis())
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
            return
        }
        lastCheckMs = now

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
            performGlobalAction(GLOBAL_ACTION_HOME)
            launchBlockedScreen(
                target = pkg,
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

        // 2c. YouTube Educational-Only Mode (Official & Patched/Modded YouTube: Shorts & Non-Whitelisted Channels)
        if (isYtApp && config.youtube.enabled) {
            val root = rootInActiveWindow ?: return
            val screenHeight = resources.displayMetrics.heightPixels.coerceAtLeast(1000)
            val snap = inspectYoutubeWatchScreen(root, screenHeight)
            if (snap.isShorts && config.youtube.blockShorts) {
                lastApprovedWatchMs = 0L
                pendingBlockCheckKey = ""
                stopPlaybackAndBlock(
                    root = root,
                    target = "YouTube Shorts",
                    reason = "YouTube Educational-Only Mode",
                    endsAtMs = status.endsAtMs
                )
                return
            }
            if (!snap.isActiveWatch) {
                pendingBlockCheckKey = ""
                return
            }
            if (snap.isFullscreen) {
                val pendKey = pendingBlockCheckKey
                if (pendKey.isNotEmpty()) {
                    val cached = videoVerifyCache[pendKey]
                    if (cached != null && cached.second > now && !cached.first) {
                        lastApprovedWatchMs = 0L
                        pendingBlockCheckKey = ""
                        stopPlaybackAndBlock(
                            root = root,
                            target = "Non-Educational YouTube Video",
                            reason = "YouTube Educational-Only Mode",
                            endsAtMs = status.endsAtMs
                        )
                    }
                }
                return
            }

            when (DomainAndYoutubeMatcher.evaluateYoutubeScreen(snap.texts, snap.viewIds, config.youtube)) {
                YoutubeDecision.BLOCK_SHORTS -> {
                    lastApprovedWatchMs = 0L
                    pendingBlockCheckKey = ""
                    stopPlaybackAndBlock(
                        root = root,
                        target = "YouTube Shorts",
                        reason = "YouTube Educational-Only Mode",
                        endsAtMs = status.endsAtMs
                    )
                }
                YoutubeDecision.BLOCK_VIDEO -> {
                    lastApprovedWatchMs = 0L
                    pendingBlockCheckKey = ""
                    stopPlaybackAndBlock(
                        root = root,
                        target = "Non-Whitelisted YouTube Channel",
                        reason = "YouTube Educational-Only Mode",
                        endsAtMs = status.endsAtMs
                    )
                }
                YoutubeDecision.CHECK_EDUCATIONAL -> {
                    handleAmbiguousYoutubeVideo(root, snap.texts, status.endsAtMs)
                }
                YoutubeDecision.ALLOW -> {
                    lastApprovedWatchMs = now
                    pendingBlockCheckKey = ""
                }
            }
        }
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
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
                lastApprovedWatchMs = 0L
                pendingBlockCheckKey = ""
                stopPlaybackAndBlock(
                    root = root,
                    target = "Non-Educational YouTube Video",
                    reason = "YouTube Educational-Only Mode",
                    endsAtMs = endsAtMs
                )
            } else {
                lastApprovedWatchMs = now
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
                        lastApprovedWatchMs = System.currentTimeMillis()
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
                            curDecision == YoutubeDecision.BLOCK_VIDEO || curDecision == YoutubeDecision.CHECK_EDUCATIONAL
                        }
                        if (stillUnapproved) {
                            lastApprovedWatchMs = 0L
                            pendingBlockCheckKey = ""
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

        // Pause FIRST while YouTube is still foreground so Auto-PiP & background playback never trigger
        tryClickPauseButton(root)
        pauseMediaAndGrabAudioFocus()

        mainHandler.postDelayed({
            dispatchMediaPauseAndStop()
            performGlobalAction(GLOBAL_ACTION_BACK)
            tryClickClosePlayerButton(rootInActiveWindow)
            launchBlockedScreen(target = target, reason = reason, endsAtMs = endsAtMs)
        }, PAUSE_BEFORE_LEAVE_MS)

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

    private fun inspectYoutubeWatchScreen(
        root: AccessibilityNodeInfo,
        screenHeight: Int
    ): YoutubeWatchSnapshot {
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        var visited = 0
        var isShorts = false
        var maxPlayerHeight = 0
        var portraitPlayerBottom = 0
        var hasVisibleWatchList = false
        var watchListTop = Int.MAX_VALUE
        val activeWatchIds = mutableListOf<String>()
        val visibleTexts = mutableListOf<PositionedText>()
        val rect = Rect()

        while (stack.isNotEmpty() && visited < 600) {
            val cur = stack.removeLast()
            visited++
            // Skip invisible/background subtrees (hidden Home/Subscriptions fragments & GONE miniplayer bars)
            if (cur !== root && !cur.isVisibleToUser) continue

            val viewId = cur.viewIdResourceName?.lowercase() ?: ""
            if (viewId.isNotEmpty() && BROWSE_SKIP_VIEW_IDS.any { viewId.contains(it) }) {
                continue
            }

            cur.getBoundsInScreen(rect)
            val h = rect.height()
            val w = rect.width()

            if (viewId.isNotEmpty()) {
                if (SHORTS_VIEW_IDS.any { viewId.contains(it) } && h >= (screenHeight * 0.35f)) {
                    isShorts = true
                }
                if (PLAYER_SURFACE_VIEW_IDS.any { viewId.contains(it) } && h > 0) {
                    if (h > maxPlayerHeight) maxPlayerHeight = h
                    if (h >= (screenHeight * 0.16f) && h < (screenHeight * 0.72f) && rect.top < (screenHeight * 0.45f)) {
                        if (rect.bottom > portraitPlayerBottom) portraitPlayerBottom = rect.bottom
                        activeWatchIds.add(viewId)
                    } else if (h >= (screenHeight * 0.72f)) {
                        activeWatchIds.add(viewId)
                    }
                }
                if (WATCH_CONTAINER_VIEW_IDS.any { viewId.contains(it) } && h >= (screenHeight * 0.20f)) {
                    hasVisibleWatchList = true
                    if (rect.top < watchListTop) watchListTop = rect.top
                    activeWatchIds.add(viewId)
                }
            }

            if (h > 0 && w > 0) {
                val txt = cur.text?.toString()?.trim() ?: ""
                val desc = cur.contentDescription?.toString()?.trim() ?: ""
                if (txt.isNotEmpty()) {
                    visibleTexts.add(PositionedText(rect.top, rect.left, txt))
                }
                if (desc.isNotEmpty() && !desc.equals(txt, ignoreCase = true)) {
                    visibleTexts.add(PositionedText(rect.top, rect.left, desc))
                }
            }

            for (i in cur.childCount - 1 downTo 0) {
                cur.getChild(i)?.let { stack.addLast(it) }
            }
        }

        val isFullscreen = maxPlayerHeight >= (screenHeight * 0.72f)
        val isMiniplayerOnly = maxPlayerHeight in 1 until (screenHeight * 0.16f).toInt()
        val isPortraitWatch = !isMiniplayerOnly && (portraitPlayerBottom > 0 || hasVisibleWatchList)
        val isActiveWatch = isFullscreen || isPortraitWatch

        if (!isActiveWatch || isFullscreen) {
            return YoutubeWatchSnapshot(
                isShorts = isShorts,
                isActiveWatch = isActiveWatch,
                isFullscreen = isFullscreen,
                texts = emptyList(),
                viewIds = activeWatchIds
            )
        }

        // Scope metadata strictly to visible nodes directly below the video player (Title + Channel + Action Bar)
        val bandTop = when {
            portraitPlayerBottom > 0 -> portraitPlayerBottom - 24
            watchListTop < Int.MAX_VALUE -> watchListTop - 10
            else -> 0
        }
        val bandBottom = bandTop + (screenHeight * 0.36f).toInt()
        val sortedMeta = visibleTexts
            .filter { it.top in bandTop..bandBottom }
            .sortedWith(compareBy<PositionedText>({ it.top }, { it.left }))

        val metadataTexts = mutableListOf<String>()
        var meaningfulCount = 0
        var actionBarRemaining = -1

        for (item in sortedMeta) {
            val lower = item.text.lowercase()
            val isBoundary = meaningfulCount >= 1 && (
                lower == "comments" ||
                    lower.startsWith("comments ") ||
                    lower.startsWith("add a comment") ||
                    lower == "up next" ||
                    lower == "related" ||
                    lower.startsWith("related ") ||
                    lower == "suggested" ||
                    lower == "live chat" ||
                    lower == "for you" ||
                    lower == "recently uploaded" ||
                    lower == "watched" ||
                    lower.startsWith("from ")
                )
            if (isBoundary) break

            metadataTexts.add(item.text)
            if (!DomainAndYoutubeMatcher.isPlayerControlOnlyText(item.text)) {
                meaningfulCount++
            }
            if (actionBarRemaining < 0 && meaningfulCount >= 2 && lower in ACTION_BAR_MARKERS) {
                actionBarRemaining = 4
            } else if (actionBarRemaining >= 0) {
                actionBarRemaining--
                if (actionBarRemaining <= 0) break
            }
        }

        return YoutubeWatchSnapshot(
            isShorts = isShorts,
            isActiveWatch = true,
            isFullscreen = false,
            texts = metadataTexts,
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
