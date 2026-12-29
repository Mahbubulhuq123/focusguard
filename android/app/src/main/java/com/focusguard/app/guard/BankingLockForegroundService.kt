package com.focusguard.app.guard

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.focusguard.app.R
import com.focusguard.app.data.ConfigRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

const val BANKING_NOTIFICATION_CHANNEL = "banking_pause"
const val BANKING_NOTIFICATION_ID = 10_042
const val ACTION_RESUME_FROM_BANKING = "com.focusguard.app.action.RESUME_FROM_BANKING"
const val ACTION_GO_HOME = "com.focusguard.app.action.GO_HOME"

/**
 * Minimal stub for FocusGuard's VPN/DNS blocker.
 */
object BankingVpnManager {
    fun isRunning(context: Context): Boolean = false
    fun stop(context: Context) = Unit
    fun start(context: Context) = Unit
}

class BankingLockForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pollingJob: Job? = null

    private lateinit var windowManager: WindowManager
    private lateinit var powerManager: PowerManager
    private lateinit var usageStats: android.app.usage.UsageStatsManager

    private var overlayView: View? = null
    private var currentForegroundPkg: String? = null
    private var lastQueryMs: Long = 0L
    private var lastEventTimestampMs: Long = 0L
    @Volatile
    private var ignoreBlockedUntilMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        usageStats = getSystemService(Context.USAGE_STATS_SERVICE) as android.app.usage.UsageStatsManager
        loadInitialEvents()
    }

    private fun loadInitialEvents() {
        val now = System.currentTimeMillis()
        val startMs = maxOf(0L, now - 300_000L)
        val events = usageStats.queryEvents(startMs, now)
        if (events != null) {
            val ev = android.app.usage.UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(ev)
                val pkg = ev.packageName ?: continue
                when (ev.eventType) {
                    android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED,
                    android.app.usage.UsageEvents.Event.MOVE_TO_FOREGROUND -> {
                        lastEventTimestampMs = ev.timeStamp
                        currentForegroundPkg = pkg
                    }
                }
            }
        }
        lastQueryMs = now
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForeground()
        when (intent?.action) {
            ACTION_RESUME_FROM_BANKING -> {
                removeOverlayImmediate()
                val resumed = BankingPauseManager.resumeFromBankingPause(this)
                if (resumed) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                } else {
                    openAccessibilitySettings()
                }
            }
            ACTION_GO_HOME -> goHome()
        }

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
        if (pollingJob?.isActive == true) return
        pollingJob = scope.launch {
            while (isActive) {
                runCatching { tick() }
                delay(pollIntervalMs())
            }
        }
    }

    private fun pollIntervalMs(): Long =
        if (powerManager.isInteractive) 250L else 1500L

    private fun tick() {
        val repo = ConfigRepository.getInstance(this@BankingLockForegroundService)
        // Check ONLY persisted banking_pause_active pref — never FocusAccessibilityService.isRunning.
        if (!repo.isBankingPauseActive(this@BankingLockForegroundService)) {
            mainHandler.post {
                removeOverlayImmediate()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return
        }

        if (!powerManager.isInteractive) {
            mainHandler.post { removeOverlayImmediate() }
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
                    android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED,
                    android.app.usage.UsageEvents.Event.MOVE_TO_FOREGROUND -> {
                        if (ev.timeStamp >= lastEventTimestampMs) {
                            foregroundPkg = pkg
                            lastEventTimestampMs = ev.timeStamp
                            currentForegroundPkg = pkg
                        }
                    }
                }
            }
        }
        if (foregroundPkg == null) {
            foregroundPkg = currentForegroundPkg
        }

        // One-time cold-start fallback if queryEvents had no recent foreground events.
        if (foregroundPkg == null && lastEventTimestampMs == 0L) {
            val coldNow = System.currentTimeMillis()
            val coldStartMs = coldNow - 300_000L
            val coldStats = usageStats.queryUsageStats(
                android.app.usage.UsageStatsManager.INTERVAL_DAILY,
                coldStartMs,
                coldNow
            )
            val latest = coldStats?.maxByOrNull { it.lastTimeUsed }
            if (latest != null && latest.lastTimeUsed >= coldStartMs) {
                foregroundPkg = latest.packageName
                lastEventTimestampMs = latest.lastTimeUsed
                currentForegroundPkg = latest.packageName
            }
        }

        foregroundPkg?.let { pkg ->
            val allowed = BankingPauseManager.isAllowedDuringBankingPause(pkg)
            if (allowed) {
                mainHandler.post { removeOverlayImmediate() }
            } else if (System.currentTimeMillis() >= ignoreBlockedUntilMs) {
                mainHandler.post { showOverlay() }
            }
        }
    }

    // ==================== overlay ====================

    private fun showOverlay() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { showOverlay() }
            return
        }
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
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            width = WindowManager.LayoutParams.MATCH_PARENT
            height = WindowManager.LayoutParams.MATCH_PARENT
            format = android.graphics.PixelFormat.TRANSLUCENT
            gravity = Gravity.TOP or Gravity.START
            windowAnimations = 0
        }

        try {
            windowManager.addView(view, params)
        } catch (_: Exception) {
            overlayView = null
        }
    }

    private fun removeOverlayImmediate() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { removeOverlayImmediate() }
            return
        }
        val view = overlayView ?: return
        overlayView = null
        try {
            windowManager.removeViewImmediate(view)
        } catch (_: Exception) {
            // already removed / not attached
        }
    }

    // ==================== resume / go home ====================

    private fun handleResumeFromBanking() {
        removeOverlayImmediate()
        val resumed = BankingPauseManager.resumeFromBankingPause(this)
        if (resumed) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } else {
            openAccessibilitySettings()
        }
    }

    private fun goHome() {
        val now = System.currentTimeMillis()
        lastEventTimestampMs = now
        currentForegroundPkg = null
        ignoreBlockedUntilMs = now + 600L
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        startActivity(intent)
        removeOverlayImmediate()
        // Never call stopSelf() here — keeping the service alive prevents bypassing banking lock.
    }

    private fun openAccessibilitySettings() {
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
            .addAction(android.R.drawable.ic_menu_directions, "Go Home", goHomePi)

        startForeground(BANKING_NOTIFICATION_ID, builder.build())
    }
}

enum class BankingOverlayAction {
    ResumeFocusGuard,
    GoHome
}

class BankingLockOverlayView(
    context: Context,
    private val onAction: (BankingOverlayAction) -> Unit
) : FrameLayout(context) {

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        setBackgroundColor(Color.argb(242, 11, 17, 32))

        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(28), dp(28), dp(28))
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val title = TextView(context).apply {
            text = "Banking-Only Mode Active"
            setTextColor(Color.WHITE)
            textSize = 22f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(10))
        }

        val subtitle = TextView(context).apply {
            text = "FocusGuard is paused for banking. Only banking & essential system apps can be used right now."
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(28))
        }

        val resumeBtn = Button(context).apply {
            text = "Resume FocusGuard"
            isAllCaps = false
            textSize = 15f
            setTextColor(Color.parseColor("#0B1120"))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#14B8A6"))
            }
            setPadding(dp(24), dp(14), dp(24), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(12)
            }
            setOnClickListener { onAction(BankingOverlayAction.ResumeFocusGuard) }
        }

        val homeBtn = Button(context).apply {
            text = "Go Home"
            isAllCaps = false
            textSize = 15f
            setTextColor(Color.parseColor("#E2E8F0"))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#1E293B"))
                setStroke(dp(1), Color.parseColor("#334155"))
            }
            setPadding(dp(24), dp(14), dp(24), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { onAction(BankingOverlayAction.GoHome) }
        }

        column.addView(title)
        column.addView(subtitle)
        column.addView(resumeBtn)
        column.addView(homeBtn)
        addView(column)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_BACK) {
            onAction(BankingOverlayAction.GoHome)
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}
