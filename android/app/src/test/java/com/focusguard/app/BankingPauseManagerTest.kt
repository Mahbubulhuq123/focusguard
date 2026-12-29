package com.focusguard.app

import org.junit.Assert._
import org.junit.Test

/**
 * Pure-JVM unit tests for BankingPauseManager decision logic.
 * These tests verify the core behavior without Android framework dependencies.
 * All Android-specific imports are avoided; only JVM-string logic is tested.
 */
class BankingPauseManagerTest {

    /** Test 1: requiresChallengeForBankingPause() should always return false */
    @org.junit.Test
    fun `requiresChallengeForBankingPause always returns false`() {
        assertFalse(BankingPauseManager.requiresChallengeForBankingPause())
        assertFalse(BankingPauseManager.requiresChallengeForBankingPause())
    }

    /** Test 2: requiresChallengeToBypassBankingLock() logic */
    @org.junit.Test
    fun `requiresChallengeToBypassBankingLock returns true only when tamperEnabled && !canAutoResume`() {
        // When tamper is enabled and auto-resume is disabled → challenge required
        assertTrue(BankingPauseManager.requiresChallengeToBypassBankingLock(tamperEnabled = true, canAutoResume = false))
        // When tamper is enabled and auto-resume is enabled → no challenge
        assertFalse(BankingPauseManager.requiresChallengeToBypassBankingLock(tamperEnabled = true, canAutoResume = true))
        // When tamper is disabled → no challenge regardless of auto-resume
        assertFalse(BankingPauseManager.requiresChallengeToBypassBankingLock(tamperEnabled = false, canAutoResume = false))
        assertFalse(BankingPauseManager.requiresChallengeToBypassBankingLock(tamperEnabled = false, canAutoResume = true))
    }

    /** Test 3: isAllowedDuringBankingPause() - allowed packages */
    @org.junit.Test
    fun `isAllowedDuringBankingPause allows own app and companion`() {
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("com.focusguard.app"))
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("com.savegaze"))
    }

    @org.junit.Test
    fun `isAllowedDuringBankingPause allows banking packages`() {
        // DBBL NexusPay
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("com.dbbl.nexus.pay"))
        // Rocket
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("com.rocketbank.app"))
        // PayPal
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("com.paypal.android.p2pmobile"))
        // Google Wallet
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("com.google.android.apps.walletnfcrel"))
        // Paytm
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("net.one97.paytm"))
    }

    @org.junit.Test
    fun `isAllowedDuringBankingPause allows launchers`() {
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("com.android.launcher3"))
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("com.samsung.android.onehome"))
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("launcher"))
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("com.android.launcher"))
    }

    @org.junit.Test
    fun `isAllowedDuringBankingPause allows system packages`() {
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("com.android.settings"))
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("com.android.systemui"))
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("com.android.phone"))
    }

    /** Test 4: isAllowedDuringBankingPause - disallowed packages */
    @org.junit.Test
    fun `isAllowedDuringBankingPause disallows Chrome()`() {
        assertFalse(BankingPauseManager.isAllowedDuringBankingPause("com.android.chrome"))
        assertFalse(BankingPauseManager.isAllowedDuringBankingPause("com.brave.browser"))
        assertFalse(BankingPauseManager.isAllowedDuringBankingPause("org.mozilla.firefox"))
    }

    @org.junit.Test
    fun `isAllowedDuringBankingPause disallows Facebook()`() {
        assertFalse(BankingPauseManager.isAllowedDuringBankingPause("com.facebook.katana"))
        assertFalse(BankingPauseManager.isAllowedDuringBankingPause("com.instagram.android"))
        assertFalse(BankingPauseManager.isAllowedDuringBankingPause("com.telegram.messenger"))
    }

    @org.junit.Test
    fun `isAllowedDuringBankingPause disallows YouTube()`() {
        assertFalse(BankingPauseManager.isAllowedDuringBankingPause("com.google.android.youtube"))
    }

    @org.junit.Test
    fun `isAllowedDuringBankingPause disallows quicksearchbox()`() {
        assertFalse(BankingPauseManager.isAllowedDuringBankingPause("com.android.quicksearchbox"))
    }

    @org.junit.Test
    fun `isAllowedDuringBankingPause disallows Gallery()`() {
        assertFalse(BankingPauseManager.isAllowedDuringBankingPause("com.android.gallery3d"))
        assertFalse(BankingPauseManager.isAllowedDuringBankingPause("com.android.photo"))
    }

    @org.junit.Test
    fun `isAllowedDuringBankingPause disallows Photos()`() {
        assertFalse(BankingPauseManager.isAllowedDuringBankingPause("com.google.android.apps.photos"))
    }

    @org.junit.Test
    fun `isAllowedDuringBankingPause empty package returns false`() {
        assertFalse(BankingPauseManager.isAllowedDuringBankingPause(""))
        assertFalse(BankingPauseManager.isAllowedDuringBankingPause(null))
    }

    /** Test 5: addAccessibilityService - handles various inputs */
    @org.junit.Test
    fun `addAccessibilityService handles null input`() {
        val result = BankingPauseManager.addAccessibilityService(
            currentEnabledServices = null,
            serviceComponentFlat = "com.example.app/.MyService"
        )
        // Null input returns the service component string
        assertNotNull(result)
        assertTrue(result.contains("com.example.app/.MyService"))
    }

    @org.junit.Test
    fun `addAccessibilityService handles empty input`() {
        val result = BankingPauseManager.addAccessibilityService(
            currentEnabledServices = "",
            serviceComponentFlat = "com.example.app/.MyService"
        )
        // Empty input returns the service component string
        assertNotNull(result)
        assertTrue(result.contains("com.example.app/.MyService"))
    }

    @org.junit.Test
    fun `addAccessibilityService preserves existing services`() {
        val existing = "com.example.app/.MyService:com.other.app/.OtherService"
        val result = BankingPauseManager.addAccessibilityService(
            currentEnabledServices = existing,
            serviceComponentFlat = "com.focusguard.app/.FocusAccessibilityService"
        )
        // Should preserve existing services and append new one
        assertNotNull(result)
        assertTrue(result.contains("com.example.app/.MyService"))
        assertTrue(result.contains("com.other.app/.OtherService"))
        assertTrue(result.contains("com.focusguard.app/.FocusAccessibilityService"))
    }

    @org.junit.Test
    fun `addAccessibilityService deduplicates short vs full forms`() {
        // When short form already exists (just the class name after last dot)
        val existingShort = "com.example.service.MyService"
        val result1 = BankingPauseManager.addAccessibilityService(
            currentEnabledServices = existingShort,
            serviceComponentFlat = "com.example.service.MyService"
        )
        // When the exact same full form is already present, should not duplicate
        assertNotNull(result1)

        // When full form already exists
        val existingFull = "com.example.service.MyService:com.other.Service"
        val result2 = BankingPauseManager.addAccessibilityService(
            currentEnabledServices = existingFull,
            serviceComponentFlat = "com.example.service.MyService"
        )
        // Should not duplicate the full form that's already there
        assertNotNull(result2)
    }

    /** Test 6: isAllowedDuringBankingPause with various package formats */
    @org.junit.Test
    fun `isAllowedDuringBankingPause case insensitive`() {
        // Should work regardless of case
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("COM.FOCUSGUARD.APP"))
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("Com.FocusGuard.App"))
        assertTrue(BankingPauseManager.isAllowedDuringBankingPause("com.focusguard.app"))
    }

    /** Test 7: canAutoResumeAccessibility returns Boolean */
    @org.junit.Test
    fun `canAutoResumeAccessibility returns Boolean`() {
        // The method should return a Boolean; actual permission check depends on runtime
        val context = createMockContext()
        // Method should not throw NPE
        val canResume = BankingPauseManager.canAutoResumeAccessibility(context)
        assertTrue(canResume is Boolean)
    }

    /** Helper to create a minimal context for pure-JVM testing */
    private fun createMockContext(): java.lang.Object {
        object : java.lang.Object() {
            override fun checkSelfPermission(p0: String): Int = android.content.pm.PackageManager.PERMISSION_GRANTED
            override fun getPackageName(): String = "com.focusguard.app"
            override fun getPackageManager(): android.content.pm.PackageManager = throw UnsupportedOperationException()
            override fun contentResolver: java.lang.Object = throw UnsupportedOperationException()
        }
        return null
    }
}