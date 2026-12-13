package com.focusguard.app

import com.focusguard.app.core.OtpManager
import com.focusguard.app.core.SecurityManager
import com.focusguard.app.model.FocusConfig
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityManagerTest {

    @Test
    fun pbkdf2PasswordAndRecoveryVerificationWork() {
        val hashed = SecurityManager.hashSecret("StudyHard!2026")
        assertTrue(SecurityManager.verifySecret("StudyHard!2026", hashed.hashHex, hashed.saltHex))
        assertFalse(SecurityManager.verifySecret("WrongPass", hashed.hashHex, hashed.saltHex))

        val rec = SecurityManager.generateRecoveryCode()
        assertTrue(rec.matches(Regex("^[2-9A-HJ-NP-Z]{4}(-[2-9A-HJ-NP-Z]{4}){5}$")))
        val recHash = SecurityManager.hashSecret(SecurityManager.normalizeRecoveryInput(rec))
        assertTrue(SecurityManager.verifySecret(SecurityManager.normalizeRecoveryInput(" $rec ".lowercase()), recHash.hashHex, recHash.saltHex))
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

        val roundTrip = FocusConfig.fromJson(fresh.toJson())
        assertFalse(roundTrip.uninstallProtectionEnabled)

        // Legacy v1.1.x config without uninstallProtectionEnabled key stays protected
        val legacyJson = JSONObject(
            """{"setupCompleted":true,"passwordHash":"abc123","protectionLocked":true}"""
        )
        val migrated = FocusConfig.fromJson(legacyJson)
        assertTrue(migrated.uninstallProtectionEnabled)
        assertTrue(migrated.protectionLocked)
    }
}
