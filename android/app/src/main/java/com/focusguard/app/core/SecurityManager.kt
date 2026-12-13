package com.focusguard.app.core

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

object SecurityManager {

    private const val ITERATIONS = 100_000
    private const val KEY_LENGTH_BITS = 256
    private const val RECOVERY_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
    private val secureRandom = SecureRandom()

    data class HashedSecret(val hashHex: String, val saltHex: String)

    fun hashSecret(plain: String, saltHex: String? = null): HashedSecret {
        val saltBytes = if (saltHex != null) {
            hexToBytes(saltHex)
        } else {
            ByteArray(16).also { secureRandom.nextBytes(it) }
        }
        val spec = PBEKeySpec(plain.toCharArray(), saltBytes, ITERATIONS, KEY_LENGTH_BITS)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val derived = factory.generateSecret(spec).encoded
        spec.clearPassword()
        return HashedSecret(bytesToHex(derived), bytesToHex(saltBytes))
    }

    fun verifySecret(plain: String, expectedHashHex: String, saltHex: String): Boolean {
        if (plain.isEmpty() || expectedHashHex.isBlank() || saltHex.isBlank()) return false
        val actual = runCatching { hashSecret(plain, saltHex).hashHex }.getOrNull() ?: return false
        return MessageDigest.isEqual(
            actual.toByteArray(Charsets.UTF_8),
            expectedHashHex.toByteArray(Charsets.UTF_8)
        )
    }

    fun generateRecoveryCode(): String {
        val sb = StringBuilder()
        for (group in 0 until 6) {
            if (group > 0) sb.append('-')
            for (c in 0 until 4) {
                sb.append(RECOVERY_ALPHABET[secureRandom.nextInt(RECOVERY_ALPHABET.length)])
            }
        }
        return sb.toString()
    }

    fun normalizeRecoveryInput(raw: String): String =
        raw.trim().uppercase().replace(" ", "")

    fun maskEmail(email: String): String {
        val clean = email.trim()
        val at = clean.indexOf('@')
        if (at <= 1) return "****"
        return clean.substring(0, 2) + "***" + clean.substring(at)
    }

    fun maskChatId(chatId: String): String {
        val clean = chatId.trim()
        if (clean.length <= 4) return "****"
        return "****" + clean.takeLast(4)
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    private fun hexToBytes(hex: String): ByteArray {
        val len = hex.length
        require(len % 2 == 0) { "Invalid hex length" }
        return ByteArray(len / 2) { i ->
            ((Character.digit(hex[i * 2], 16) shl 4) + Character.digit(hex[i * 2 + 1], 16)).toByte()
        }
    }
}

class OtpManager(
    private val nowFn: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val OTP_TTL_MS = 5 * 60_000L
        const val RESEND_COOLDOWN_MS = 30_000L
        const val MAX_ATTEMPTS = 5
    }

    private data class PendingOtp(
        val code: String,
        val purpose: String,
        val createdAtMs: Long,
        val expiresAtMs: Long,
        var attempts: Int = 0
    )

    private val random = SecureRandom()
    private var pending: PendingOtp? = null

    data class IssueResult(val ok: Boolean, val code: String = "", val error: String = "")
    data class VerifyResult(val ok: Boolean, val error: String = "")

    @Synchronized
    fun issue(purpose: String): IssueResult {
        val now = nowFn()
        val cur = pending
        if (cur != null && now - cur.createdAtMs < RESEND_COOLDOWN_MS) {
            val waitSec = ((RESEND_COOLDOWN_MS - (now - cur.createdAtMs) + 999) / 1000).coerceAtLeast(1)
            return IssueResult(ok = false, error = "Please wait ${waitSec}s before requesting another code.")
        }
        val code = String.format("%06d", random.nextInt(1_000_000))
        pending = PendingOtp(
            code = code,
            purpose = purpose,
            createdAtMs = now,
            expiresAtMs = now + OTP_TTL_MS
        )
        return IssueResult(ok = true, code = code)
    }

    @Synchronized
    fun verify(purpose: String, inputCode: String): VerifyResult {
        val now = nowFn()
        val cur = pending ?: return VerifyResult(false, "No active 6-digit code. Request a new code first.")
        if (now > cur.expiresAtMs) {
            pending = null
            return VerifyResult(false, "Code expired. Request a new 6-digit code.")
        }
        if (cur.purpose != purpose) {
            return VerifyResult(false, "This code was requested for a different action.")
        }
        val clean = inputCode.trim()
        val matches = MessageDigest.isEqual(
            clean.toByteArray(Charsets.UTF_8),
            cur.code.toByteArray(Charsets.UTF_8)
        )
        if (!matches) {
            cur.attempts += 1
            if (cur.attempts >= MAX_ATTEMPTS) {
                pending = null
                return VerifyResult(false, "Too many wrong attempts. Request a new code.")
            }
            return VerifyResult(false, "Incorrect 6-digit code (${MAX_ATTEMPTS - cur.attempts} attempts left).")
        }
        pending = null
        return VerifyResult(true)
    }

    @Synchronized
    fun clear() {
        pending = null
    }
}
