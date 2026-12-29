package com.focusguard.app.guard

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.focusguard.app.data.ConfigRepository
import com.focusguard.app.service.FocusAccessibilityService

/**
 * Pure-JVM decision logic + SharedPreferences helpers for "Pause for Banking" (Banking-Only Mode).
 * All allowance/anti-bypass rules are testable on pure JVM; Android bits are confined to
 * SharedPreferences / Settings.Secure accessors used by callers.
 */
object BankingPauseManager {

    private const val PREFS_NAME = "focusguard_banking_pause"
    private const val KEY_PAUSE_ACTIVE = "banking_pause_active"
    private const val KEY_RESUME_VPN = "resume_vpn_on_reconnect"

    /** One-time allow-listed banking / MFS packages (com.*.bank, wallets, UPI, etc.) */
    private val BANKING_PACKAGES = setOf(
        "com.bkash.customerapp",
        "com.konasl.nagad",
        "com.dbbl.mbs.apps.main",
        "com.dbbl.nexus.pay",
        "com.ucb.upay",
        "com.thecitybank.citytouch",
        "com.ibbl.cellfin",
        "com.islamibank.cellfin",
        "com.bracbank.astha",
        "com.ebl.skybanking",
        "com.mtb.mtbsmartbanking",
        "com.primebank.myprime",
        "com.abbl.abdirect",
        "com.trustbank.tap",
        "com.tap.customer",
        "com.onebank.okwallet",
        "com.islamicbank.mcash",
        "com.bankasia.smartapp",
        "com.pubalibank.pi",
        "com.sonalibank.ewallet",
        "com.ucb.unet",
        "com.sc.mobile.bd",
        "com.sc.scmobile",
        "com.google.android.apps.walletnfcrel",
        "com.google.android.apps.nbu.paisa.user",
        "com.paypal.android.p2pmobile",
        "com.samsung.android.spay",
        "com.phonepe.app",
        "net.one97.paytm",
        "in.org.npci.upiapp",
        "com.rocketbank.app" // Rocket (strict banking app named in the request)
    )

    private val FOCUSGUARD_PKG = "com.focusguard.app"
    private val SAVEGAZE_PKG = "com.savegaze"

    private val LAUNCHER_PACKAGES = setOf(
        "com.android.launcher",
        "com.android.launcher3",
        "com.miui.home",
        "com.oneplus.launcher",
        "com.samsung.android.onehome",
        "trebuchet",
        "launcher",
        "galaxyfinder",
        "com.samsung.android.app.galaxyfinder"
    )

    private val SYSTEM_PACKAGES = setOf(
        "com.android.systemui",
        "com.android.settings",
        "com.samsung.accessibility",
        "com.android.permissioncontroller",
        "com.android.inputmethod.latin",
        "com.google.android.inputmethod.latin",
        "com.touchtype.swiftkey",
        "com.samsung.android.honeyboard",
        "com.android.biometrics",
        "com.samsung.android.biometrics",
        "com.google.android.gms",
        "com.android.intentresolver",
        "com.samsung.android.messaging",
        "com.google.android.apps.messaging",
        "com.android.mms",
        "com.android.phone",
        "com.android.server.telecom",
        "com.samsung.android.incallui",
        "com.android.contacts",
        "com.android.dialer"
    )

    // --- Android SharedPreferences accessors (called from Android code) ---

    fun bankingPrefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isBankingPauseActive(context: Context): Boolean =
        bankingPrefs(context).getBoolean(KEY_PAUSE_ACTIVE, false)

    fun setBankingPauseActive(context: Context, active: Boolean) {
        bankingPrefs(context).edit().putBoolean(KEY_PAUSE_ACTIVE, active).apply()
    }

    fun getResumeVpnOnReconnect(context: Context): Boolean =
        bankingPrefs(context).getBoolean(KEY_RESUME_VPN, false)

    fun setResumeVpnOnReconnect(context: Context, resume: Boolean) {
        bankingPrefs(context).edit().putBoolean(KEY_RESUME_VPN, resume).apply()
    }

    fun clearBankingPause(context: Context) {
        bankingPrefs(context).edit()
            .remove(KEY_PAUSE_ACTIVE)
            .remove(KEY_RESUME_VPN)
            .apply()
    }

    // --- Pure-JVM decision logic ---

    /** Pause for Banking never triggers FocusGuard's Uninstall Protection challenge. */
    fun requiresChallengeForBankingPause(): Boolean = false

    /**
     * Bypass ("Turn off without resuming") requires the Unlock Challenge ONLY when
     * Uninstall Protection is ON and we cannot auto-resume Accessibility in 1 tap.
     */
    fun requiresChallengeToBypassBankingLock(tamperEnabled: Boolean, canAutoResume: Boolean): Boolean =
        tamperEnabled && !canAutoResume

    /** Whether the package is allowed to run without an overlay during Banking Pause. */
    fun isAllowedDuringBankingPause(packageName: String): Boolean {
        val lower = packageName.trim().lowercase()
        if (lower.isEmpty()) return false

        // Own app + companion guard app + core Android OS
        if (lower == FOCUSGUARD_PKG || lower == SAVEGAZE_PKG || lower == "android") return true

        // Trusted banking / MFS packages
        if (lower in BANKING_PACKAGES) return true

        // Launchers & Samsung app finder (never quicksearchbox)
        return LAUNCHER_PACKAGES.any { lower.contains(it) } ||
            SYSTEM_PACKAGES.any { lower.contains(it) }
    }

    /** True when Android Settings' "Usage data access" screen is being opened (no danger words). */
    fun isUsageDataAccessSettingsScreen(pkg: String, joinedText: String): Boolean {
        if (pkg != "com.android.settings") return false
        val text = joinedText.lowercase()
        return text.contains("usage data") ||
            text.contains("usage access") ||
            text.contains("allow usage tracking") ||
            text.contains("app usage")
    }

    /** Danger words that must still trigger tamper-block in Settings. */
    fun isDangerousSettingsText(joinedText: String): Boolean {
        val text = joinedText.lowercase()
        return text.contains("uninstall") ||
            text.contains("force stop") ||
            text.contains("deactivate") ||
            text.contains("accessibility") ||
            text.contains("vpn") ||
            text.contains("clear data")
    }

    /**
     * Append FocusGuard's accessibility service to the existing enabled-services string,
     * preserving everything verbatim and deduplicating short (.service.Foo) vs full forms.
     *
     * Pure-JVM version: takes the already-flattened component string (no Context needed).
     * Accepts both full form (pkg/.Svc or pkg/cls) and short form (.Svc/.cls).
     * Returns null if input is null/empty (caller decides).
     */
    fun addAccessibilityService(
        currentEnabledServices: String?,
        componentFlat: String
    ): String {
        val cur = currentEnabledServices?.trim().orEmpty()
        if (cur.isEmpty()) return componentFlat

        fun canonical(entry: String): String {
            val slash = entry.indexOf('/')
            if (slash <= 0 || slash == entry.length - 1) return entry
            val pkg = entry.substring(0, slash)
            val cls = entry.substring(slash + 1)
            val fullCls = if (cls.startsWith(".")) "$pkg$cls" else cls
            return "$pkg/$fullCls"
        }

        val targetCanon = canonical(componentFlat)
        val existing = cur.split(":").map { it.trim() }.filter { it.isNotEmpty() }
        if (existing.any { canonical(it) == targetCanon }) {
            return cur
        }
        return existing.joinToString(":") + ":$componentFlat"
    }

    /** Overload that accepts a ComponentName (Android API wrapper). */
    fun addAccessibilityService(
        currentEnabledServices: String?,
        serviceComponent: ComponentName
    ): String = addAccessibilityService(currentEnabledServices, serviceComponent.flattenToString())

    fun canAutoResumeAccessibility(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.WRITE_SECURE_SETTINGS
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    /**
     * 1-tap in-app auto-resume: appends FocusGuard to ENABLED_ACCESSIBILITY_SERVICES,
     * enables accessibility, stops BankingLockForegroundService, clears pause prefs,
     * and restores VPN if it was running before pause.
     */
    fun resumeFromBankingPause(context: Context): Boolean {
        if (!canAutoResumeAccessibility(context)) return false

        val repo = ConfigRepository.getInstance(context)
        val resumeVpn = repo.getResumeVpnOnReconnect(context)

        val flat = ComponentName(context, FocusAccessibilityService::class.java).flattenToString()
        val current = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
        }.getOrNull()
        val updated = addAccessibilityService(current, flat) ?: return false

        val wrote = runCatching {
            val okServices = Settings.Secure.putString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                updated
            )
            val okEnabled = Settings.Secure.putInt(
                context.contentResolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                1
            )
            okServices && okEnabled
        }.getOrDefault(false)
        if (!wrote) return false

        setBankingPauseActive(context, false)
        repo.setBankingPauseActive(context, false)
        repo.clearBankingPause(context)

        runCatching {
            context.stopService(Intent(context, BankingLockForegroundService::class.java))
            NotificationManagerCompat.from(context).cancel(BANKING_NOTIFICATION_ID)
        }

        if (resumeVpn) {
            BankingVpnManager.start(context)
        }
        setResumeVpnOnReconnect(context, false)
        return true
    }
}