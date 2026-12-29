package com.focusguard.app.ui

import android.app.Activity
import android.app.AppOpsManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Process
import android.os.UserManager
import android.provider.Settings
import androidx.core.content.FileProvider
import com.focusguard.app.admin.FocusDeviceAdminReceiver
import com.focusguard.app.guard.BankingPauseManager
import com.focusguard.app.model.FocusConfig
import com.focusguard.app.service.FocusAccessibilityService
import java.io.File

object PermissionHelper {

    private const val DEVICE_ADMIN_ACTIVATION_GRACE_MS = 45_000L

    @Volatile
    private var deviceAdminActivationGraceUntilMs: Long = 0L

    @Volatile
    private var lastForceRebindMs: Long = 0L

    fun markDeviceAdminActivationRequested(nowMs: Long = System.currentTimeMillis()) {
        deviceAdminActivationGraceUntilMs = nowMs + DEVICE_ADMIN_ACTIVATION_GRACE_MS
    }

    fun isWithinDeviceAdminActivationGrace(nowMs: Long = System.currentTimeMillis()): Boolean =
        nowMs <= deviceAdminActivationGraceUntilMs

    fun isAccessibilityEnabled(context: Context): Boolean {
        val comp = ComponentName(context, FocusAccessibilityService::class.java)
        val expectedFull = comp.flattenToString()
        val expectedShort = comp.flattenToShortString()
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any {
            it.equals(expectedFull, ignoreCase = true) ||
                it.equals(expectedShort, ignoreCase = true)
        }
    }

    fun isUsageAccessGranted(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = appOps.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    /** Returns true if the user has granted "Draw over other apps" permission. */
    fun isOverlayPermissionGranted(context: Context): Boolean =
        Settings.canDrawOverlays(context)

    /** Opens the system settings page for managing "Draw over other apps" permission. */
    fun openOverlaySettings(context: Context) {
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                .setData(Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    fun isDeviceAdminActive(context: Context): Boolean {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
        return dpm.isAdminActive(ComponentName(context, FocusDeviceAdminReceiver::class.java))
    }

    fun isDeviceOwner(context: Context): Boolean {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
        return dpm.isDeviceOwnerApp(context.packageName)
    }

    fun isUninstallBlockedByDeviceOwner(context: Context): Boolean {
        if (!isDeviceOwner(context)) return false
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
        val comp = ComponentName(context, FocusDeviceAdminReceiver::class.java)
        return runCatching { dpm.isUninstallBlocked(comp, context.packageName) }.getOrDefault(false)
    }

    fun deactivateDeviceOwner(context: Context): Boolean {
        if (!isDeviceOwner(context)) return false
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
        val comp = ComponentName(context, FocusDeviceAdminReceiver::class.java)
        runCatching { dpm.setUninstallBlocked(comp, context.packageName, false) }
        runCatching { dpm.clearUserRestriction(comp, UserManager.DISALLOW_SAFE_BOOT) }
        runCatching { dpm.clearUserRestriction(comp, UserManager.DISALLOW_DEBUGGING_FEATURES) }
        @Suppress("DEPRECATION")
        return runCatching {
            dpm.clearDeviceOwnerApp(context.packageName)
            true
        }.getOrDefault(false)
    }

    /**
     * Synchronizes OS-level uninstall/safe-boot/ADB hardening with the current lock state.
     * - When Device Owner: applies setUninstallBlocked, DISALLOW_SAFE_BOOT, and optionally DISALLOW_DEBUGGING_FEATURES.
     * - When not Device Owner and blockAdbWhenLocked is ON: disables ADB / wireless ADB / dev options via WRITE_SECURE_SETTINGS.
     */
    fun syncUninstallHardening(context: Context, config: FocusConfig, unlocked: Boolean) {
        val shouldLock = config.setupCompleted &&
            config.uninstallProtectionEnabled &&
            config.protectionLocked &&
            !unlocked

        if (isDeviceOwner(context)) {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
            val comp = ComponentName(context, FocusDeviceAdminReceiver::class.java)
            if (shouldLock) {
                runCatching { dpm?.setUninstallBlocked(comp, context.packageName, true) }
                runCatching { dpm?.addUserRestriction(comp, UserManager.DISALLOW_SAFE_BOOT) }
                if (config.blockAdbWhenLocked) {
                    runCatching { dpm?.addUserRestriction(comp, UserManager.DISALLOW_DEBUGGING_FEATURES) }
                } else {
                    runCatching { dpm?.clearUserRestriction(comp, UserManager.DISALLOW_DEBUGGING_FEATURES) }
                }
            } else {
                runCatching { dpm?.setUninstallBlocked(comp, context.packageName, false) }
                runCatching { dpm?.clearUserRestriction(comp, UserManager.DISALLOW_SAFE_BOOT) }
                runCatching { dpm?.clearUserRestriction(comp, UserManager.DISALLOW_DEBUGGING_FEATURES) }
            }
        }

        if (shouldLock && config.blockAdbWhenLocked && BankingPauseManager.canAutoResumeAccessibility(context)) {
            val cr = context.contentResolver
            runCatching { Settings.Global.putInt(cr, Settings.Global.ADB_ENABLED, 0) }
            runCatching { Settings.Global.putInt(cr, "adb_wifi_enabled", 0) }
            runCatching { Settings.Global.putInt(cr, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) }
        }
    }

    /**
     * Re-enables FocusGuard's Accessibility Service when locked and not paused for banking.
     * If enabled in Settings but unbound, optionally triggers a rate-limited rebind (once per 60s).
     */
    fun ensureAccessibilitySelfHeal(
        context: Context,
        config: FocusConfig,
        unlocked: Boolean,
        bankingPauseActive: Boolean,
        allowForceRebind: Boolean
    ) {
        val canAutoResume = BankingPauseManager.canAutoResumeAccessibility(context)
        val accEnabled = isAccessibilityEnabled(context)
        if (BankingPauseManager.shouldSelfHealAccessibility(
                setupCompleted = config.setupCompleted,
                uninstallProtectionEnabled = config.uninstallProtectionEnabled,
                protectionLocked = config.protectionLocked,
                unlocked = unlocked,
                bankingPauseActive = bankingPauseActive,
                canAutoResume = canAutoResume,
                accessibilityEnabled = accEnabled
            )
        ) {
            BankingPauseManager.enableAccessibilityDirect(context, forceRebind = false)
        } else if (allowForceRebind &&
            config.setupCompleted &&
            config.uninstallProtectionEnabled &&
            config.protectionLocked &&
            !unlocked &&
            !bankingPauseActive &&
            canAutoResume &&
            accEnabled &&
            FocusAccessibilityService.instance == null
        ) {
            val now = System.currentTimeMillis()
            if (now - lastForceRebindMs >= 60_000L) {
                lastForceRebindMs = now
                BankingPauseManager.enableAccessibilityDirect(context, forceRebind = true)
            }
        }
    }

    fun openAccessibilitySettings(context: Context) {
        context.startActivity(
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    fun openUsageAccessSettings(context: Context) {
        context.startActivity(
            Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    fun buildDeviceAdminIntent(context: Context): Intent {
        markDeviceAdminActivationRequested()
        val comp = ComponentName(context, FocusDeviceAdminReceiver::class.java)
        return Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, comp)
            putExtra(
                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "Protects FocusGuard settings and prevents unauthorized removal while Shield Protection is active."
            )
        }
    }

    fun requestDeviceAdmin(context: Context): Boolean {
        val intent = buildDeviceAdminIntent(context).apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val opened = runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
        if (opened) return true
        return runCatching {
            val fallback = Intent(Settings.ACTION_SECURITY_SETTINGS).apply {
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(fallback)
            true
        }.getOrDefault(false)
    }

    fun deactivateDeviceAdmin(context: Context) {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return
        val comp = ComponentName(context, FocusDeviceAdminReceiver::class.java)
        if (dpm.isAdminActive(comp)) {
            dpm.removeActiveAdmin(comp)
        }
    }

    fun shareInviteLink(context: Context, inviteUrl: String) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(
                Intent.EXTRA_TEXT,
                "Please be my FocusGuard Accountability Partner! Tap this link and press Start in Telegram: $inviteUrl"
            )
        }
        context.startActivity(Intent.createChooser(send, "Share FocusGuard Partner Link"))
    }

    /** Returns true if system installer opened, false if user must first grant Install Unknown Apps permission. */
    fun installApk(context: Context, apkFile: File): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(permIntent)
            return false
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(installIntent)
        return true
    }
}