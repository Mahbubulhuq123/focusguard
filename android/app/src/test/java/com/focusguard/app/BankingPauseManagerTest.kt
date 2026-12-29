package com.focusguard.app

import com.focusguard.app.guard.BankingPauseManager
import com.focusguard.app.service.FocusAccessibilityService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BankingPauseManagerTest {

    @Test
    fun `requiresChallengeForBankingPause always returns false`() {
        assertFalse(BankingPauseManager.requiresChallengeForBankingPause())
    }

    @Test
    fun `requiresChallengeToBypassBankingLock covers all four combinations`() {
        assertTrue(BankingPauseManager.requiresChallengeToBypassBankingLock(tamperEnabled = true, canAutoResume = false))
        assertFalse(BankingPauseManager.requiresChallengeToBypassBankingLock(tamperEnabled = true, canAutoResume = true))
        assertFalse(BankingPauseManager.requiresChallengeToBypassBankingLock(tamperEnabled = false, canAutoResume = false))
        assertFalse(BankingPauseManager.requiresChallengeToBypassBankingLock(tamperEnabled = false, canAutoResume = true))
    }

    @Test
    fun `isAllowedDuringBankingPause allows banking, own app, launchers, and essential system packages`() {
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("com.focusguard.app"))
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("com.savegaze"))
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("android"))
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("com.dbbl.nexus.pay"))
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("com.rocketbank.app"))
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("com.bkash.customerapp"))
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("com.konasl.nagad"))
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("com.android.launcher3"))
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("com.samsung.android.onehome"))
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("com.samsung.android.app.galaxyfinder"))
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("com.android.settings"))
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("com.android.systemui"))
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("com.android.phone"))
    }

    @Test
    fun `isAllowedDuringBankingPause blocks browsers, social, video, gallery, photos, and quicksearchbox`() {
        assertFalse(BankingPauseManager.isAllowedDuringBankingPause(""))
        assertFalse(BankingPauseManager.isAllowedDuringBankingPause("com.google.android.googlequicksearchbox"))
        assertFalse(BankingPauseManager.isAllowedDuringBankingPause("com.android.quicksearchbox"))
        assertFalse(BankingPauseManager.isAllowedDuringBankingPause("com.android.chrome"))
        assertFalse(BankingPauseManager.isAllowedDuringBankingPause("com.brave.browser"))
        assertFalse(BankingPauseManager.isAllowedDuringBankingPause("com.facebook.katana"))
        assertFalse(BankingPauseManager.isAllowedDuringBankingPause("com.instagram.android"))
        assertFalse(BankingPauseManager.isAllowedDuringBankingPause("com.google.android.youtube"))
        assertFalse(BankingPauseManager.isAllowedDuringBankingPause("org.telegram.messenger"))
        assertFalse(BankingPauseManager.isAllowedDuringBankingPause("com.nuvio.app"))
        assertFalse(BankingPauseManager.isAllowedDuringBankingPause("com.sec.android.gallery3d"))
        assertFalse(BankingPauseManager.isAllowedDuringBankingPause("com.google.android.apps.photos"))
    }

    @Test
    fun `addAccessibilityService handles null, empty, preserves existing verbatim, and deduplicates short and full forms`() {
        val full = "com.focusguard.app/com.focusguard.app.service.FocusAccessibilityService"
        val short = "com.focusguard.app/.service.FocusAccessibilityService"

        assertEquals(full, BankingPauseManager.addAccessibilityService(null, full))
        assertEquals(full, BankingPauseManager.addAccessibilityService("   ", full))

        val existing = "com.example.app/.MyService:com.other.app/com.other.app.OtherService"
        assertEquals(
            "$existing:$full",
            BankingPauseManager.addAccessibilityService(existing, full)
        )

        // Deduplicates when short form is already present
        assertEquals(
            "$existing:$short",
            BankingPauseManager.addAccessibilityService("$existing:$short", full)
        )

        // Deduplicates when full form is already present
        assertEquals(
            "$existing:$full",
            BankingPauseManager.addAccessibilityService("$existing:$full", short)
        )
    }

    @Test
    fun `tamper guard allows Usage data access screen without danger words`() {
        val allowed = FocusAccessibilityService.shouldBlockSettingsTamper(
            pkg = "com.android.settings",
            className = "com.android.settings.Settings\$UsageAccessSettingsActivity",
            joinedLowerText = "usage data access focusguard allow usage tracking",
            isDeviceAdminActive = true,
            inDeviceAdminActivationGrace = false
        )
        assertFalse(allowed)

        val blockedWithDanger = FocusAccessibilityService.shouldBlockSettingsTamper(
            pkg = "com.android.settings",
            className = "com.android.settings.applications.InstalledAppDetails",
            joinedLowerText = "focusguard uninstall force stop",
            isDeviceAdminActive = true,
            inDeviceAdminActivationGrace = false
        )
        assertTrue(blockedWithDanger)
    }
}
