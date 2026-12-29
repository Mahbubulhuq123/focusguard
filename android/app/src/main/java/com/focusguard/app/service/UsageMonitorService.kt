package com.focusguard.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.focusguard.app.R
import com.focusguard.app.core.SchedulerEngine
import com.focusguard.app.data.ConfigRepository
import com.focusguard.app.model.UsageScope
import com.focusguard.app.ui.MainActivity
import com.focusguard.app.ui.PermissionHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class UsageMonitorService : Service() {

    companion object {
        private const val CHANNEL_ID = "focusguard_shield"
        private const val NOTIFICATION_ID = 1042
        private const val POLL_INTERVAL_MS = 30_000L
        private const val WATCHDOG_INTERVAL_MS = 5_000L
        private const val FORCE_REBIND_GRACE_MS = 20_000L

        fun start(context: Context) {
            val intent = Intent(context, UsageMonitorService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        startForeground(NOTIFICATION_ID, buildNotification("FocusGuard Shield monitoring"))
        scope.launch {
            while (isActive) {
                runCatching { tickUsageAndStatus() }
                delay(POLL_INTERVAL_MS)
            }
        }
        val startedAtMs = System.currentTimeMillis()
        scope.launch {
            while (isActive) {
                runCatching {
                    val repo = ConfigRepository.getInstance(this@UsageMonitorService)
                    val cfg = repo.config.value
                    val unlocked = repo.isUnlockedNow()
                    val bankingPaused = repo.isBankingPauseActive(this@UsageMonitorService)
                    PermissionHelper.syncUninstallHardening(this@UsageMonitorService, cfg, unlocked)
                    PermissionHelper.ensureAccessibilitySelfHeal(
                        context = this@UsageMonitorService,
                        config = cfg,
                        unlocked = unlocked,
                        bankingPauseActive = bankingPaused,
                        allowForceRebind = System.currentTimeMillis() - startedAtMs >= FORCE_REBIND_GRACE_MS
                    )
                }
                delay(WATCHDOG_INTERVAL_MS)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun tickUsageAndStatus() {
        val repo = ConfigRepository.getInstance(this)
        val now = System.currentTimeMillis()
        repo.pruneExpiredRules(now)
        val config = repo.config.value

        val usm = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
        if (usm != null && config.usageLockouts.isNotEmpty()) {
            for (rule in config.usageLockouts) {
                if (!SchedulerEngine.isUsageRuleActiveNow(rule, now)) continue
                val targets = when (rule.scope) {
                    UsageScope.DISTRACTING_APPS -> if (rule.customTargets && rule.blockedPackages.isNotEmpty()) {
                        rule.blockedPackages.toSet()
                    } else {
                        config.blockedPackages.toSet()
                    }
                    UsageScope.ALL_BROWSERS -> FocusAccessibilityService.BROWSER_PACKAGES
                }
                if (targets.isEmpty()) continue
                val startMs = now - rule.windowMinutes * 60_000L
                val usedMs = computeForegroundUsageMs(usm, startMs, now, targets)
                if (usedMs >= rule.limitMinutes * 60_000L) {
                    repo.triggerUsageLockout(rule, now)
                }
            }
        }

        val status = SchedulerEngine.evaluateActiveState(repo.config.value, now)
        val text = if (status.active) {
            val endTxt = SchedulerEngine.formatTimestamp12h(status.endsAtMs)
            "Active: ${status.reasonLabel} (until $endTxt)"
        } else {
            "Shield armed — schedules & usage caps monitored"
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun computeForegroundUsageMs(
        usm: UsageStatsManager,
        startMs: Long,
        endMs: Long,
        targetPackages: Set<String>
    ): Long {
        val events = usm.queryEvents(startMs, endMs) ?: return 0L
        val ev = UsageEvents.Event()
        val activeSince = mutableMapOf<String, Long>()
        var totalMs = 0L
        while (events.hasNextEvent()) {
            events.getNextEvent(ev)
            val pkg = ev.packageName ?: continue
            if (pkg !in targetPackages) continue
            when (ev.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> activeSince[pkg] = ev.timeStamp
                UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED -> {
                    val started = activeSince.remove(pkg)
                    if (started != null && ev.timeStamp > started) {
                        totalMs += (ev.timeStamp - started)
                    }
                }
            }
        }
        // Account for an app currently in foreground right now
        for ((_, started) in activeSince) {
            if (endMs > started) totalMs += (endMs - started)
        }
        return totalMs
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "FocusGuard Shield",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps FocusGuard schedules and usage-based lockouts running."
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("FocusGuard")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }
}
