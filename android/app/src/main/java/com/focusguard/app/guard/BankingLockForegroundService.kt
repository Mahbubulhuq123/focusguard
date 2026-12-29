package com.focusguard.app.guard

import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.focusguard.app.R
import com.focusguard.app.data.ConfigRepository
import com.focusguard.app.service.FocusAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.concurrent.thread

const val BANKING_NOTIFICATION_CHANNEL = "banking_pause"
const val BANKING_NOTIFICATION_ID = 10_042
const val ACTION_RESUME_FROM_BANKING = "com.focusguard.app.action.RESUME_FROM_BANKING"
const val ACTION_GO_HOME = "com.focusguard.app.action.GO_HOME"

/**
 * Minimal stub for FocusGuard's VPN/DNS blocker. There is no existing VPN implementation in
 * this codebase, so these are no-op placeholders that must be wired to the real VPN/DNS
 * blocker (e.g. a VpnService / local DNS proxy) by the maintainer.
 */
object BankingVpnManager {
    fun isRunning(context: Context): Boolean = false
    fun stop(context: Context) {
        // TODO: wire to real VPN/DNS blocker stop
    }
    fun start(context: Context) {
        // TODO: wire to real VPN/DNS blocker start
    }
}

class BankingLockForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob())
    private var pollingJob: Job? = null

    private lateinit var windowManager: WindowManager
    private lateinit var powerManager: PowerManager
    private lateinit var usageStats: android.app.usage.UsageStatsManager

    private var overlayView: View? = null
    private var currentForegroundPkg: String? = null
    private var lastQueryMs: Long = 0L
    private var lastEventTimestampMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        usageStats = getSystemService(Context.USAGE_STATS_SERVICE) as android.app.usage.UsageStatsManager
        // On cold start, load previous events to seed tracking
        loadInitialEvents()
    }

    private fun loadInitialEvents() {
        val now = System.currentTimeMillis()
        val startMs = maxOf(0L, now - 300_000L) // last 5 minutes
        val events = usageStats.queryEvents(startMs, now)
        if (events != null) {
            val ev = android.app.usage.UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(ev)
                val pkg = ev.packageName ?: continue
                when (ev.eventType) {
                    android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED -> {
                        lastEventTimestampMs = ev.eventTimestamp
                        currentForegroundPkg = pkg
                    }
                    android.app.usage.UsageEvents.Event.MOVE_TO_FOREGROUND -> {
                        lastEventTimestampMs = ev.eventTimestamp
                        currentForegroundPkg = pkg
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        when (action) {
            ACTION_RESUME_FROM_BANKING -> handleResumeFromBanking()
            ACTION_GO_HOME -> goHome()
            null -> { /* foreground service start */ }
        }

        ensureForeground()
        startPollingIfNeeded()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        removeOverlayImmediate()
        super.onDestroy()
    }

    // ==================== polling loop ====================

    private fun startPollingIfNeeded() {
        if (pollingJob == null) {
            pollingJob = scope.launch {
                while (isActive) {
                    runCatching { tick() }
                    delay(pollIntervalMs())
                }
            }
        }
    }

    private fun pollIntervalMs(): Long =
        if (powerManager.isInteractive) 250L else 1500L

    private fun tick() {
        val repo = ConfigRepository.getInstance(this@BankingLockForegroundService)
        // Only the persisted pref gates the lock — never FocusAccessibilityService.isRunning
        // (disableSelf() leaves isRunning == true for 100–300 ms, which would kill the lock early).
        if (!repo.isBankingPauseActive(this@BankingLockForegroundService)) {
            return
        }

        val now = System.currentTimeMillis()
        val startMs = maxOf(0L, lastQueryMs - 3_000L)
        val events = usageStats.queryEvents(startMs, now)
        lastQueryMs = now

        var foregroundPkg: String? = null
        if (events != null) {
            val ev = android.app.usage.UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(ev)
                val pkg = ev.packageName ?: continue
                when (ev.eventType) {
                    android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED -> {
                        foregroundPkg = pkg
                        lastEventTimestampMs = ev.eventTimestamp
                        currentForegroundPkg = pkg
                    }
                    android.app.usage.UsageEvents.Event.MOVE_TO_FOREGROUND -> {
                        foregroundPkg = pkg
                        lastEventTimestampMs = ev.eventTimestamp
                        currentForegroundPkg = pkg
                    }
                }
            }
        }
        if (foregroundPkg == null) {
            foregroundPkg = currentForegroundPkg
        }

        // On cold start (no recent events), fall back to queryUsageStats
        if (foregroundPkg == null && lastEventTimestampMs == 0L) {
            val coldNow = System.currentTimeMillis()
            val coldStartMs = coldNow - 300_000L
            val coldEvents = usageStats.queryUsageStats(
                android.app.usage.UsageStats.INTERVAL_DAILY,
                coldStartMs,
                coldNow
            )
            if (coldEvents != null) {
                val coldEv = android.app.usage.UsageEvents.Event()
                while (coldEvents.hasNextEvent()) {
                    coldEvents.getNextEvent(coldEv)
                    val pkg = coldEv.packageName ?: continue
                    when (coldEv.eventType) {
                        android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED -> {
                            foregroundPkg = pkg
                            lastEventTimestampMs = coldEv.eventTimestamp
                            currentForegroundPkg = pkg
                        }
                        android.app.usage.UsageEvents.Event.MOVE_TO_FOREGROUND -> {
                            foregroundPkg = pkg
                            lastEventTimestampMs = coldEv.eventTimestamp
                            currentForegroundPkg = pkg
                        }
                    }
                }
            }
        }

        foregroundPkg?.let { pkg ->
            val repo2 = ConfigRepository.getInstance(this@BankingLockForegroundService)
            val allowed = BankingPauseManager.isAllowedDuringBankingPause(pkg)
            if (allowed) {
                // Remove overlay when the app is allowed (e.g., banking app)
                removeOverlayImmediate()
            } else {
                // Show overlay for blocked apps - must run on main thread
                Handler(Looper.getMainLooper()).post { showOverlay(pkg) }
            }
        }
    }

    // ==================== overlay ====================

    private fun showOverlay(blockedPkg: String) {
        if (overlayView != null) return
        val context = this@BankingLockForegroundService

        val view = BankingLockOverlayView(context) { action ->
            when (action) {
                BankingOverlayAction.ResumeFocusGuard -> handleResumeFromBanking()
                BankingOverlayAction.GoHome -> goHome()
            }
        }
        overlayView = view

        val params = WindowManager.LayoutParams().apply {
            type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                WindowManager.LayoutParams.TYPE_PHONE
            }
            flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_FULLSCREEN
            // Focusable, NOT FLAG_NOT_FOCUSABLE / FLAG_NOT_TOUCHABLE so touches cannot pass through.
            flags = flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            flags = flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            width = WindowManager.LayoutParams.MATCH_PARENT
            height = WindowManager.LayoutParams.MATCH_PARENT
            format = android.graphics.PixelFormat.TRANSLUCENT
            gravity = Gravity.TOP or Gravity.START
            windowAnimations = 0
        }

        try {
            windowManager.addView(view, params)
        } catch (e: Exception) {
            // Permission missing or window not available; ignore, overlay is best-effort UX.
            overlayView = null
        }
    }

    private fun removeOverlayImmediate() {
        val view = overlayView
        if (view != null) {
            overlayView = null
            try {
                windowManager.removeViewImmediate(view)
            } catch (e: Exception) {
                // already removed / not attached
            }
        }
    }

    // ==================== resume / go home ====================

    private fun handleResumeFromBanking() {
        val context = this@BankingLockForegroundService
        if (BankingPauseManager.canAutoResumeAccessibility(context)) {
            val ok = resumeFromBankingPause(context)
            if (!ok) {
                // Should not happen when permission granted, but fall back safely.
                openAccessibilitySettings(context)
            }
        } else {
            openAccessibilitySettings(context)
        }
        removeOverlayImmediate()
    }

    /**
     * 1-tap auto-resume: append FocusGuard to Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
     * preserving existing services verbatim, then set ACCESSIBILITY_ENABLED = 1.
     */
    private fun resumeFromBankingPause(context: Context): Boolean {
        // Read resumeVpn BEFORE clearing banking pause prefs
        val repo = ConfigRepository.getInstance(context)
        val resumeVpn = repo.getResumeVpnOnReconnect(context)

        if (!BankingPauseManager.canAutoResumeAccessibility(context)) return false

        val flat = ComponentName(context, FocusAccessibilityService::class.java).flattenToString()
        val current = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        val updated = BankingPauseManager.addAccessibilityService(current, flat)
        if (updated == null) return false

        context.contentResolver.putString(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated)
        context.contentResolver.putInt(Settings.Secure.ACCESSIBILITY_ENABLED, 1)

        BankingPauseManager.setBankingPauseActive(context, false)
        repo.setBankingPauseActive(context, false)
        repo.clearBankingPause(context)

        if (resumeVpn) {
            BankingVpnManager.start(context)
        }
        BankingPauseManager.setResumeVpnOnReconnect(context, false)
        return true
    }

    private fun goHome() {
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        startActivity(intent)
        removeOverlayImmediate()
        // Note: do NOT call stopSelf() here - that would bypass the banking lock!
    }

    private fun openAccessibilitySettings(context: Context) {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }

    // ==================== foreground service / notification ====================

    private fun ensureForeground() {
        val channelId = BANKING_NOTIFICATION_CHANNEL
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = android.app.NotificationChannel(
                channelId,
                "FocusGuard Banking Mode",
                android.app.NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Banking-only app lock is active while FocusGuard accessibility is paused."
                lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            nm.createNotificationChannel(channel)
        }

        val context = this@BankingLockForegroundService
        val resumeIntent = Intent(context, BankingLockForegroundService::class.java).apply {
            action = ACTION_RESUME_FROM_BANKING
        }
        val resumePi = if (BankingPauseManager.canAutoResumeAccessibility(context)) {
            PendingIntent.getService(
                context,
                1001,
                resumeIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else {
            PendingIntent.getActivity(
                context,
                1002,
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        val goHomeIntent = Intent(context, BankingLockForegroundService::class.java).apply {
            action = ACTION_GO_HOME
        }
        val goHomePi = PendingIntent.getService(
            context,
            1003,
            goHomeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("FocusGuard — Banking Mode Active")
            .setContentText("Only banking apps & system apps are allowed. Other apps are locked.")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(android.R.drawable.ic_menu_revert, "Resume FocusGuard", resumePi)
            .addAction(android.R.drawable.ic_menu_home, "Go Home", goHomePi)

        val notification = builder.build()
        startForeground(BANKING_NOTIFICATION_ID, notification)
    }
}

enum class BankingOverlayAction {
    ResumeFocusGuard,
    GoHome
}

/**
 * Full-screen dark overlay shown when a non-banking app is foregrounded during Banking Pause.
 * Built with programmatic Android Views (no Compose dependency) so it can be attached directly
 * to WindowManager from the foreground service.
 */
class BankingLockOverlayView(context: Context, private val onAction: (BankingOverlayAction) -> Unit) :
    FrameLayout(context) {

    init {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        setBackgroundColor(Color.argb(235, 0, 0, 0))

        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val title = TextView(context).apply {
            text = "Banking mode active"
            setTextColor(Color.WHITE)
            textSize = 20f
            setPadding(0, 0, 0, 24)
            gravity = Gravity.CENTER
        }

        val resumeBtn = Button(context).apply {
            text = "Resume FocusGuard"
            setTextColor(Color.WHITE)
            setBackgroundResource(android.R.drawable.btn_default)
            setPadding(24, 12, 24, 12)
            setOnClickListener { onAction(BankingOverlayAction.ResumeFocusGuard) }
        }

        val homeBtn = Button(context).apply {
            text = "Go Home"
            setTextColor(Color.WHITE)
            setBackgroundResource(android.R.drawable.btn_default)
            setPadding(24, 12, 24, 12)
            setOnClickListener { onAction(BankingOverlayAction.GoHome) }
        }

        column.addView(title)
        column.addView(resumeBtn)
        column.addView(homeBtn)
        addView(column)
    }

    /**
     * Intercept BACK so the user is sent Home rather than out of the overlay.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_BACK) {
            val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            context.startActivity(intent)
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}