package com.focusguard.app

import com.focusguard.app.core.OtpManager
import com.focusguard.app.core.SecurityManager
import com.focusguard.app.model.FocusConfig
import com.focusguard.app.service.FocusAccessibilityService
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityManagerTest {

    @Test
    fun pbkdf2PasswordVerificationWork() {
        val hashed = SecurityManager.hashSecret("StudyHard!2026")
        assertTrue(SecurityManager.verifySecret("StudyHard!2026", hashed.hashHex, hashed.saltHex))
        assertFalse(SecurityManager.verifySecret("WrongPass", hashed.hashHex, hashed.saltHex))
    }

    @Test
    fun otpManagerEnforcesPurposeSingleUseCooldownExpiryAndLockout() {
        var now = 1_700_000_000_000L
        val mgr = OtpManager { now }

        val issued = mgr.issue("unlock")
        assertTrue(issued.ok)
        assertTrue(issued.code.matches(Regex("^\\d{6}$")))

        // Cooldown blocks immediate re-issue
        assertFalse(mgr.issue("unlock").ok)

        // Purpose mismatch rejected
        assertFalse(mgr.verify("uninstall", issued.code).ok)

        // Wrong code decrements attempts; valid code succeeds once
        assertFalse(mgr.verify("unlock", "000000").ok)
        assertTrue(mgr.verify("unlock", issued.code).ok)

        // Replay rejected (single-use)
        assertFalse(mgr.verify("unlock", issued.code).ok)

        // Expiry check
        now += 31_000L
        val issued2 = mgr.issue("setup")
        assertTrue(issued2.ok)
        now += OtpManager.OTP_TTL_MS + 1000L
        assertFalse(mgr.verify("setup", issued2.code).ok)

        // 5-attempt lockout
        now += 31_000L
        val issued3 = mgr.issue("unlock")
        assertTrue(issued3.ok)
        val wrong = if (issued3.code == "111111") "222222" else "111111"
        repeat(5) { assertFalse(mgr.verify("unlock", wrong).ok) }
        // Even correct code fails after lockout cleared pending OTP
        assertFalse(mgr.verify("unlock", issued3.code).ok)
    }

    @Test
    fun maskingHelpersHideSensitiveParts() {
        assertEquals("pa***@gmail.com", SecurityManager.maskEmail("partner@gmail.com"))
        assertEquals("****6789", SecurityManager.maskChatId("123456789"))
    }

    @Test
    fun focusConfigDefaultsToProtectionOffAndPreservesLegacyInstalls() {
        val fresh = FocusConfig()
        assertFalse(fresh.uninstallProtectionEnabled)
        assertFalse(fresh.protectionLocked)
        assertFalse(fresh.blockAdbWhenLocked)

        val roundTrip = FocusConfig.fromJson(fresh.toJson())
        assertFalse(roundTrip.uninstallProtectionEnabled)
        assertFalse(roundTrip.blockAdbWhenLocked)

        val withAdbBlocked = FocusConfig.fromJson(fresh.copy(blockAdbWhenLocked = true).toJson())
        assertTrue(withAdbBlocked.blockAdbWhenLocked)

        // Legacy v1.1.x config without uninstallProtectionEnabled key (and with old recoveryHash/recoverySalt) stays protected
        val legacyJson = JSONObject(
            """{"setupCompleted":true,"passwordHash":"abc123","recoveryHash":"legacyHash","recoverySalt":"legacySalt","protectionLocked":true}"""
        )
        val migrated = FocusConfig.fromJson(legacyJson)
        assertTrue(migrated.uninstallProtectionEnabled)
        assertTrue(migrated.protectionLocked)
    }

    @Test
    fun tamperShieldAllowsDeviceAdminActivationOnlyWhenInactive() {
        // Allowing Device Admin activation screen while Device Admin is not yet active
        assertFalse(
            FocusAccessibilityService.shouldBlockSettingsTamper(
                pkg = "com.android.settings",
                className = "com.android.settings.applications.specialaccess.deviceadmin.DeviceAdminAdd",
                joinedLowerText = "activate device admin app? focusguard uninstall shield cannot be uninstalled while active",
                isDeviceAdminActive = false,
                inDeviceAdminActivationGrace = false
            )
        )
        // Allowing OEM activation screen during activation grace window when inactive
        assertFalse(
            FocusAccessibilityService.shouldBlockSettingsTamper(
                pkg = "com.android.settings",
                className = "android.widget.ScrollView",
                joinedLowerText = "phone administrator focusguard activate cancel",
                isDeviceAdminActive = false,
                inDeviceAdminActivationGrace = true
            )
        )
        // Once Device Admin is active, opening DeviceAdminAdd / deactivate must be blocked
        assertTrue(
            FocusAccessibilityService.shouldBlockSettingsTamper(
                pkg = "com.android.settings",
                className = "com.android.settings.applications.specialaccess.deviceadmin.DeviceAdminAdd",
                joinedLowerText = "device admin app focusguard deactivate this device admin app",
                isDeviceAdminActive = true,
                inDeviceAdminActivationGrace = true
            )
        )
        // App Info (force stop / uninstall), Package Installer, and Accessibility stay blocked even during grace
        assertTrue(
            FocusAccessibilityService.shouldBlockSettingsTamper(
                pkg = "com.android.settings",
                className = "com.android.settings.applications.InstalledAppDetails",
                joinedLowerText = "app info focusguard open uninstall force stop",
                isDeviceAdminActive = false,
                inDeviceAdminActivationGrace = true
            )
        )
        assertTrue(
            FocusAccessibilityService.shouldBlockSettingsTamper(
                pkg = "com.google.android.packageinstaller",
                className = "com.android.packageinstaller.UninstallerActivity",
                joinedLowerText = "focusguard do you want to uninstall this app?",
                isDeviceAdminActive = false,
                inDeviceAdminActivationGrace = true
            )
        )
        assertTrue(
            FocusAccessibilityService.shouldBlockSettingsTamper(
                pkg = "com.android.settings",
                className = "com.android.settings.SubSettings",
                joinedLowerText = "accessibility focusguard blocker shield on",
                isDeviceAdminActive = false,
                inDeviceAdminActivationGrace = true
            )
        )
    }
}
