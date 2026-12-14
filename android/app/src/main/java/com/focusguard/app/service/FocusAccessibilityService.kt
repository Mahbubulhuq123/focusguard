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
    }

    private fun isYoutubeClientPackage(pkg: String): Boolean =
        AppCatalog.isYoutubeApp(pkg) || YoutubeScanSession.matchesPackage(pkg)

    private var lastCheckMs = 0L
    private var lastTamperAlertMs = 0L
    private var lastScanToastMs = 0L
    private var lastBlockTriggeredMs = 0L
    private var activeAudioFocusRequest: AudioFocusRequest? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val verifyExecutor = Executors.newFixedThreadPool(2)
    private val videoVerifyCache = ConcurrentHashMap<String, Pair<Boolean, Long>>()
    private val inFlightVideoChecks = ConcurrentHashMap.newKeySet<String>()

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName) return

        val now = System.currentTimeMillis()
        val isYtApp = isYoutubeClientPackage(pkg)
        val scanningYt = isYtApp && YoutubeScanSession.isActive(now)
        val throttle = if (scanningYt) 200L else THROTTLE_MS
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && now - lastCheckMs < throttle) {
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
        val status = SchedulerEngine.evaluateActiveState(config, now)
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
            val texts = mutableListOf<String>()
            val viewIds = mutableListOf<String>()
            collectYoutubeWatchTextsAndIds(root, texts, viewIds, maxNodes = 450)
            when (DomainAndYoutubeMatcher.evaluateYoutubeScreen(texts, viewIds, config.youtube)) {
                YoutubeDecision.BLOCK_SHORTS -> {
                    stopPlaybackAndBlock(
                        root = root,
                        target = "YouTube Shorts",
                        reason = "YouTube Educational-Only Mode",
                        endsAtMs = status.endsAtMs
                    )
                }
                YoutubeDecision.BLOCK_VIDEO -> {
                    stopPlaybackAndBlock(
                        root = root,
                        target = "Non-Whitelisted YouTube Channel",
                        reason = "YouTube Educational-Only Mode",
                        endsAtMs = status.endsAtMs
                    )
                }
                YoutubeDecision.CHECK_EDUCATIONAL -> {
                    handleAmbiguousYoutubeVideo(root, texts, status.endsAtMs)
                }
                YoutubeDecision.ALLOW -> Unit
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
                stopPlaybackAndBlock(
                    root = root,
                    target = "Non-Educational YouTube Video",
                    reason = "YouTube Educational-Only Mode",
                    endsAtMs = endsAtMs
                )
            }
            return
        }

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
                if (!allowed) {
                    mainHandler.post {
                        val curRoot = rootInActiveWindow ?: return@post
                        val curPkg = curRoot.packageName?.toString() ?: return@post
                        if (!isYoutubeClientPackage(curPkg)) return@post
                        val repo = ConfigRepository.getInstance(this)
                        val curCfg = repo.config.value
                        val curStatus = SchedulerEngine.evaluateActiveState(curCfg)
                        if (!curStatus.active || !curCfg.youtube.enabled) return@post
                        val curTexts = mutableListOf<String>()
                        val curIds = mutableListOf<String>()
                        collectYoutubeWatchTextsAndIds(curRoot, curTexts, curIds, maxNodes = 450)
                        val curDecision = DomainAndYoutubeMatcher.evaluateYoutubeScreen(curTexts, curIds, curCfg.youtube)
                        if (curDecision == YoutubeDecision.BLOCK_VIDEO || curDecision == YoutubeDecision.CHECK_EDUCATIONAL) {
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
            for (win in allWindows) {
                if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val winRoot = win.root ?: continue
                val winPkg = winRoot.packageName?.toString() ?: continue
                if (!isYoutubeClientPackage(winPkg)) continue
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

    private fun collectYoutubeWatchTextsAndIds(
        node: AccessibilityNodeInfo?,
        texts: MutableList<String>,
        viewIds: MutableList<String>,
        maxNodes: Int
    ) {
        if (node == null) return
        // Pre-order DFS walks YouTube top-to-bottom (Player -> Title -> Channel Row -> Action Bar -> Comments -> Up Next)
        // so stopping text collection at "Comments" / "Up next" / "Related" never misses the channel row above it
        // and prevents recommended channels below a distracting video from falsely whitelisting it.
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(node)
        var visited = 0
        var seenWatchContent = false
        var nonControlCount = 0
        var stopCollectingTexts = false
        while (stack.isNotEmpty() && visited < maxNodes) {
            val cur = stack.removeLast()
            visited++
            cur.viewIdResourceName?.takeIf { it.isNotBlank() }?.let { viewIds.add(it) }

            if (!stopCollectingTexts) {
                val txt = cur.text?.toString()?.trim() ?: ""
                val desc = cur.contentDescription?.toString()?.trim() ?: ""
                val lowerTxt = txt.lowercase()
                val lowerDesc = desc.lowercase()

                val isFeedBoundary = seenWatchContent && (
                    lowerTxt == "comments" ||
                        lowerTxt.startsWith("comments ") ||
                        lowerTxt == "up next" ||
                        lowerTxt == "related" ||
                        lowerTxt.startsWith("related ") ||
                        lowerDesc == "comments" ||
                        lowerDesc == "up next"
                    )
                if (isFeedBoundary) {
                    stopCollectingTexts = true
                } else {
                    if (txt.isNotEmpty()) {
                        texts.add(txt)
                        if (!DomainAndYoutubeMatcher.isPlayerControlOnlyText(txt)) {
                            nonControlCount++
                        }
                        if (lowerTxt.contains("subscribe") || lowerTxt.contains("views") || nonControlCount >= 2) {
                            seenWatchContent = true
                        }
                    }
                    if (desc.isNotEmpty()) {
                        texts.add(desc)
                        if (!DomainAndYoutubeMatcher.isPlayerControlOnlyText(desc)) {
                            nonControlCount++
                        }
                        if (lowerDesc.contains("subscribe") || lowerDesc.contains("views") || nonControlCount >= 2) {
                            seenWatchContent = true
                        }
                    }
                }
            }

            if (stopCollectingTexts && viewIds.isNotEmpty()) {
                break
            }
            for (i in cur.childCount - 1 downTo 0) {
                cur.getChild(i)?.let { stack.addLast(it) }
            }
        }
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
