package com.focusguard.app.data

import android.content.Context
import com.focusguard.app.core.AppCatalog
import com.focusguard.app.core.DomainAndYoutubeMatcher
import com.focusguard.app.core.OtpManager
import com.focusguard.app.core.RelayClient
import com.focusguard.app.core.SchedulerEngine
import com.focusguard.app.core.SecurityManager
import com.focusguard.app.model.FocusConfig
import com.focusguard.app.model.PartnerConfig
import com.focusguard.app.model.ProtectionMode
import com.focusguard.app.model.ScheduleRule
import com.focusguard.app.model.UsageLockoutRule
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.time.ZoneId

class ConfigRepository private constructor(context: Context) {

    companion object {
        private const val FILE_NAME = "focusguard_config.json"
        private const val UNLOCK_TTL_MS = 15 * 60_000L
        private const val EMERGENCY_DELAY_MS = 72L * 60L * 60L * 1000L

        @Volatile
        private var instance: ConfigRepository? = null

        fun getInstance(context: Context): ConfigRepository {
            return instance ?: synchronized(this) {
                instance ?: ConfigRepository(context.applicationContext).also { instance = it }
            }
        }
    }

    private val configFile = File(context.filesDir, FILE_NAME)
    private val otpManager = OtpManager()

    @Volatile
    private var unlockedUntilMs: Long = 0L

    @Volatile
    private var pendingPartnerSetup: PendingPartner? = null

    private data class PendingPartner(
        val mode: ProtectionMode,
        val partnerName: String,
        val target: String,
        val partnerToken: String
    )

    private val _config = MutableStateFlow(loadFromDisk())
    val config: StateFlow<FocusConfig> = _config.asStateFlow()

    private val _unlocked = MutableStateFlow(false)
    val unlocked: StateFlow<Boolean> = _unlocked.asStateFlow()

    init {
        pruneExpiredRules()
    }

    @Synchronized
    fun pruneExpiredRules(
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Boolean {
        val cur = _config.value
        val nextScheds = cur.schedules.filterNot { SchedulerEngine.isScheduleExpired(it, nowMs, zoneId) }
        val nextUsage = cur.usageLockouts.filterNot { SchedulerEngine.isUsageRuleExpired(it, nowMs, zoneId) }
        if (nextScheds.size == cur.schedules.size && nextUsage.size == cur.usageLockouts.size) {
            return false
        }
        save(cur.copy(schedules = nextScheds, usageLockouts = nextUsage))
        return true
    }

    private fun loadFromDisk(): FocusConfig {
        if (!configFile.exists()) return FocusConfig()
        return runCatching {
            val raw = configFile.readText(Charsets.UTF_8)
            FocusConfig.fromJson(JSONObject(raw))
        }.getOrDefault(FocusConfig())
    }

    @Synchronized
    private fun save(next: FocusConfig) {
        val tmp = File(configFile.parentFile, "$FILE_NAME.tmp")
        tmp.writeText(next.toJson().toString(), Charsets.UTF_8)
        if (!tmp.renameTo(configFile)) {
            configFile.writeText(next.toJson().toString(), Charsets.UTF_8)
            tmp.delete()
        }
        _config.value = next
    }

    fun isUnlockedNow(nowMs: Long = System.currentTimeMillis()): Boolean {
        val cfg = _config.value
        if (!cfg.setupCompleted || !cfg.uninstallProtectionEnabled) return true
        if (cfg.partner.emergencyUnlockAt in 1..nowMs) {
            return true
        }
        val active = unlockedUntilMs > nowMs
        if (_unlocked.value != active) _unlocked.value = active
        return active
    }

    fun lockNow() {
        unlockedUntilMs = 0L
        _unlocked.value = false
    }

    private fun markUnlocked(nowMs: Long = System.currentTimeMillis()) {
        unlockedUntilMs = nowMs + UNLOCK_TTL_MS
        _unlocked.value = true
    }

    private fun requireUnlocked() {
        if (!isUnlockedNow()) {
            throw SecurityException("Settings are locked. Unlock with your active protection mode first.")
        }
    }

    /** Step 1 of onboarding: sets Master Password and returns one-time 24-char Recovery Code. */
    fun initializeMasterPassword(password: String): String {
        require(password.length >= 8) { "Master Password must be at least 8 characters." }
        val passHashed = SecurityManager.hashSecret(password)
        val recoveryCode = SecurityManager.generateRecoveryCode()
        val recHashed = SecurityManager.hashSecret(SecurityManager.normalizeRecoveryInput(recoveryCode))
        val cur = _config.value
        save(
            cur.copy(
                passwordHash = passHashed.hashHex,
                passwordSalt = passHashed.saltHex,
                recoveryHash = recHashed.hashHex,
                recoverySalt = recHashed.saltHex
            )
        )
        markUnlocked()
        return recoveryCode
    }

    fun completeQuickOnboarding() {
        val cur = _config.value
        save(cur.copy(setupCompleted = true, uninstallProtectionEnabled = false, protectionLocked = false))
    }

    fun completeOnboarding() {
        val cur = _config.value
        save(cur.copy(setupCompleted = true, uninstallProtectionEnabled = true, protectionLocked = true))
        lockNow()
    }

    /** Activates Uninstall Protection with Master Password. Returns a newly generated Recovery Code if none existed. */
    fun enableMasterPasswordProtection(password: String): String {
        val cur = _config.value
        if (cur.uninstallProtectionEnabled) requireUnlocked()
        val rawPass = password.trim()
        val nextPassHash: String
        val nextPassSalt: String
        if (rawPass.isNotEmpty()) {
            require(rawPass.length >= 8) { "Master Password must be at least 8 characters." }
            val hashed = SecurityManager.hashSecret(rawPass)
            nextPassHash = hashed.hashHex
            nextPassSalt = hashed.saltHex
        } else {
            require(cur.passwordHash.isNotBlank() && cur.passwordSalt.isNotBlank()) {
                "Set a Master Password (min 8 characters) to enable protection."
            }
            nextPassHash = cur.passwordHash
            nextPassSalt = cur.passwordSalt
        }
        var newRecoveryCode = ""
        var nextRecHash = cur.recoveryHash
        var nextRecSalt = cur.recoverySalt
        if (nextRecHash.isBlank() || nextRecSalt.isBlank()) {
            newRecoveryCode = SecurityManager.generateRecoveryCode()
            val recHashed = SecurityManager.hashSecret(SecurityManager.normalizeRecoveryInput(newRecoveryCode))
            nextRecHash = recHashed.hashHex
            nextRecSalt = recHashed.saltHex
        }
        if (cur.partner.isPartnerActive()) sendAlertAsync("disabled")
        save(
            cur.copy(
                setupCompleted = true,
                uninstallProtectionEnabled = true,
                protectionLocked = true,
                passwordHash = nextPassHash,
                passwordSalt = nextPassSalt,
                recoveryHash = nextRecHash,
                recoverySalt = nextRecSalt,
                partner = PartnerConfig(
                    mode = ProtectionMode.MASTER_PASSWORD,
                    relayUrl = cur.partner.relayUrl
                )
            )
        )
        lockNow()
        return newRecoveryCode
    }

    /** Turns Uninstall Protection OFF completely (requires active unlock). */
    fun disableUninstallProtection() {
        requireUnlocked()
        val cur = _config.value
        if (cur.partner.isPartnerActive()) sendAlertAsync("disabled")
        save(
            cur.copy(
                setupCompleted = true,
                uninstallProtectionEnabled = false,
                protectionLocked = false,
                partner = PartnerConfig(
                    mode = ProtectionMode.MASTER_PASSWORD,
                    relayUrl = cur.partner.relayUrl
                )
            )
        )
        lockNow()
    }

    /** Sends a 6-digit OTP to the active Accountability Partner for unlock or uninstall. */
    fun requestActivePartnerOtp(purpose: String): String {
        val cfg = _config.value
        require(cfg.partner.isPartnerActive()) { "No Accountability Partner is configured." }
        val issued = otpManager.issue(purpose)
        if (!issued.ok) throw IllegalStateException(issued.error)
        val provider = if (cfg.partner.mode == ProtectionMode.TELEGRAM) "telegram" else "email"
        RelayClient.sendOtpOrAlert(
            relayUrl = cfg.partner.relayUrl,
            provider = provider,
            target = cfg.partner.target,
            partnerToken = cfg.partner.partnerToken,
            kind = "approval_otp",
            action = purpose,
            code = issued.code,
            partnerName = cfg.partner.partnerName.ifBlank { "Partner" }
        )
        val masked = if (provider == "telegram") {
            SecurityManager.maskChatId(cfg.partner.target)
        } else {
            SecurityManager.maskEmail(cfg.partner.target)
        }
        return "6-digit code sent to $masked (valid 5 min)."
    }

    /** Unlocks settings using the CURRENTLY ACTIVE protection mode (or Emergency Recovery Code). */
    fun unlock(secretInput: String, useRecoveryCode: Boolean = false): String {
        val cfg = _config.value
        if (useRecoveryCode) {
            val norm = SecurityManager.normalizeRecoveryInput(secretInput)
            if (!SecurityManager.verifySecret(norm, cfg.recoveryHash, cfg.recoverySalt)) {
                throw SecurityException("Invalid Emergency Recovery Code.")
            }
            markUnlocked()
            return "Unlocked with Emergency Recovery Code."
        }
        if (cfg.partner.isPartnerActive()) {
            val res = otpManager.verify("unlock", secretInput)
            if (!res.ok) throw SecurityException(res.error)
            markUnlocked()
            return "Unlocked via Partner OTP."
        }
        if (!SecurityManager.verifySecret(secretInput, cfg.passwordHash, cfg.passwordSalt)) {
            throw SecurityException("Incorrect Master Password.")
        }
        markUnlocked()
        return "Unlocked with Master Password."
    }

    /** Starts Zero-Setup Email or Telegram Partner verification (requires active unlock if setupCompleted). */
    fun startPartnerSetup(
        mode: ProtectionMode,
        partnerName: String,
        target: String,
        partnerToken: String = ""
    ): String {
        requireUnlocked()
        require(mode == ProtectionMode.EMAIL || mode == ProtectionMode.TELEGRAM) { "Choose Email or Telegram." }
        val cleanTarget = target.trim()
        if (mode == ProtectionMode.EMAIL) {
            require(cleanTarget.contains('@') && cleanTarget.contains('.')) { "Enter a valid partner email address." }
        } else {
            require(cleanTarget.matches(Regex("^-?\\d{5,20}$")) && partnerToken.isNotBlank()) {
                "Pair your partner via the 1-click Telegram invite link first."
            }
        }
        val issued = otpManager.issue("setup")
        if (!issued.ok) throw IllegalStateException(issued.error)
        val provider = if (mode == ProtectionMode.TELEGRAM) "telegram" else "email"
        RelayClient.sendOtpOrAlert(
            relayUrl = _config.value.partner.relayUrl,
            provider = provider,
            target = cleanTarget,
            partnerToken = partnerToken,
            kind = "setup_otp",
            action = "setup",
            code = issued.code,
            partnerName = partnerName.ifBlank { "Partner" }
        )
        pendingPartnerSetup = PendingPartner(mode, partnerName.ifBlank { "Partner" }, cleanTarget, partnerToken)
        return "6-digit verification code sent to ${if (mode == ProtectionMode.EMAIL) SecurityManager.maskEmail(cleanTarget) else partnerName}."
    }

    /** Confirms 6-digit setup code and activates the new Partner Protection mode. Returns Recovery Code if newly created. */
    fun confirmPartnerSetup(code: String): String {
        requireUnlocked()
        val pending = pendingPartnerSetup ?: throw IllegalStateException("Send a setup code first.")
        val verified = otpManager.verify("setup", code)
        if (!verified.ok) throw SecurityException(verified.error)
        val cur = _config.value
        val wasOff = !cur.uninstallProtectionEnabled
        var newRecoveryCode = ""
        var nextRecHash = cur.recoveryHash
        var nextRecSalt = cur.recoverySalt
        if (nextRecHash.isBlank() || nextRecSalt.isBlank()) {
            newRecoveryCode = SecurityManager.generateRecoveryCode()
            val recHashed = SecurityManager.hashSecret(SecurityManager.normalizeRecoveryInput(newRecoveryCode))
            nextRecHash = recHashed.hashHex
            nextRecSalt = recHashed.saltHex
        }
        save(
            cur.copy(
                setupCompleted = true,
                uninstallProtectionEnabled = true,
                protectionLocked = true,
                recoveryHash = nextRecHash,
                recoverySalt = nextRecSalt,
                partner = PartnerConfig(
                    mode = pending.mode,
                    partnerName = pending.partnerName,
                    target = pending.target,
                    partnerToken = pending.partnerToken,
                    relayUrl = cur.partner.relayUrl,
                    tamperAlerts = cur.partner.tamperAlerts,
                    emergencyUnlockAt = 0L
                )
            )
        )
        pendingPartnerSetup = null
        if (wasOff) lockNow()
        sendAlertAsync("setup_complete")
        return newRecoveryCode
    }

    /** Switches protection mode back to Master Password (requires active unlock!). */
    fun switchToMasterPassword() {
        requireUnlocked()
        val cur = _config.value
        require(cur.passwordHash.isNotBlank() && cur.passwordSalt.isNotBlank()) {
            "No Master Password set yet. Set one in the Master Password tab first."
        }
        val wasPartner = cur.partner.isPartnerActive()
        if (wasPartner) sendAlertAsync("disabled")
        save(
            cur.copy(
                uninstallProtectionEnabled = true,
                protectionLocked = true,
                partner = PartnerConfig(
                    mode = ProtectionMode.MASTER_PASSWORD,
                    relayUrl = cur.partner.relayUrl
                )
            )
        )
    }

    fun startEmergencyEscape(nowMs: Long = System.currentTimeMillis()) {
        val cur = _config.value
        val unlockAt = nowMs + EMERGENCY_DELAY_MS
        save(cur.copy(partner = cur.partner.copy(emergencyUnlockAt = unlockAt)))
        sendAlertAsync("emergency_start")
    }

    fun cancelEmergencyEscape() {
        val cur = _config.value
        save(cur.copy(partner = cur.partner.copy(emergencyUnlockAt = 0L)))
        sendAlertAsync("emergency_cancel")
    }

    fun sendAlertAsync(action: String) {
        val cfg = _config.value
        if (!cfg.partner.isPartnerActive() || !cfg.partner.tamperAlerts) return
        val provider = if (cfg.partner.mode == ProtectionMode.TELEGRAM) "telegram" else "email"
        Thread {
            runCatching {
                RelayClient.sendOtpOrAlert(
                    relayUrl = cfg.partner.relayUrl,
                    provider = provider,
                    target = cfg.partner.target,
                    partnerToken = cfg.partner.partnerToken,
                    kind = "alert",
                    action = action,
                    partnerName = cfg.partner.partnerName.ifBlank { "Partner" }
                )
            }
        }.start()
    }

    // --- UNLOCK-FREE ADDITIVE ACTIONS (never require partner OTP!) ---

    fun startRegularLockout(
        untilMs: Long,
        customTargets: Boolean = false,
        domains: List<String> = emptyList(),
        packages: List<String> = emptyList(),
        nowMs: Long = System.currentTimeMillis()
    ) {
        require(untilMs > nowMs + 30_000L) { "Lockout end time must be in the future." }
        val cleanDomains = domains.mapNotNull { DomainAndYoutubeMatcher.normalizeDomain(it) }.distinct()
        val cleanPackages = packages.map { it.trim() }.filter { it.contains('.') && it.length >= 4 }.distinct()
        if (customTargets) {
            require(cleanDomains.isNotEmpty() || cleanPackages.isNotEmpty()) {
                "Select at least one app or website, or choose All Blocked Apps & Sites."
            }
        }
        val cur = _config.value
        val wasActive = cur.quickLockUntilMs > nowMs
        // Anti-loosening merge: never weaken an active All-Targets lockout or drop already-locked targets.
        val nextCustom = if (wasActive) (cur.quickLockCustomTargets && customTargets) else customTargets
        val nextDomains = if (!nextCustom) emptyList() else if (wasActive) (cur.quickLockDomains + cleanDomains).distinct() else cleanDomains
        val nextPackages = if (!nextCustom) emptyList() else if (wasActive) (cur.quickLockPackages + cleanPackages).distinct() else cleanPackages
        save(
            cur.copy(
                quickLockUntilMs = maxOf(cur.quickLockUntilMs, untilMs),
                quickLockCustomTargets = nextCustom,
                quickLockDomains = nextDomains,
                quickLockPackages = nextPackages
            )
        )
    }

    fun triggerUsageLockout(rule: UsageLockoutRule, nowMs: Long = System.currentTimeMillis()) {
        val untilMs = nowMs + rule.lockoutMinutes * 60_000L
        val cur = _config.value
        val wasActive = cur.usageLockUntilMs > nowMs
        val nextCustom = if (wasActive) (cur.usageLockCustomTargets && rule.customTargets) else rule.customTargets
        val nextDomains = if (!nextCustom) emptyList() else if (wasActive) (cur.usageLockDomains + rule.blockedDomains).distinct() else rule.blockedDomains
        val nextPackages = if (!nextCustom) emptyList() else if (wasActive) (cur.usageLockPackages + rule.blockedPackages).distinct() else rule.blockedPackages
        if (untilMs > cur.usageLockUntilMs || (wasActive && (nextCustom != cur.usageLockCustomTargets || nextDomains != cur.usageLockDomains || nextPackages != cur.usageLockPackages))) {
            save(
                cur.copy(
                    usageLockUntilMs = maxOf(cur.usageLockUntilMs, untilMs),
                    usageLockLabel = "Usage Lockout: ${rule.name}",
                    usageLockCustomTargets = nextCustom,
                    usageLockDomains = nextDomains,
                    usageLockPackages = nextPackages
                )
            )
        }
    }

    fun addSchedule(rule: ScheduleRule) {
        val cur = _config.value
        save(cur.copy(schedules = cur.schedules + rule))
    }

    fun addUsageLockout(rule: UsageLockoutRule) {
        val cur = _config.value
        save(cur.copy(usageLockouts = cur.usageLockouts + rule))
    }

    fun addBlockedDomain(rawDomain: String) {
        val clean = DomainAndYoutubeMatcher.normalizeDomain(rawDomain)
            ?: throw IllegalArgumentException("Invalid domain (example: reddit.com).")
        val cur = _config.value
        if (cur.blockedDomains.contains(clean)) return
        save(cur.copy(blockedDomains = cur.blockedDomains + clean))
    }

    fun addBlockedPackage(pkg: String) {
        val clean = pkg.trim()
        require(clean.contains('.') && clean.length >= 4) { "Invalid Android package name." }
        val cur = _config.value
        if (cur.blockedPackages.contains(clean)) return
        save(cur.copy(blockedPackages = cur.blockedPackages + clean))
    }

    private fun mergeYoutubeChannelEntry(existing: List<String>, rawEntry: String): List<String>? {
        val clean = rawEntry.trim()
        if (clean.isEmpty()) return null
        val incomingTokens = extractChannelMatchKeys(clean)
        val matchIdx = existing.indexOfFirst { cur ->
            cur.equals(clean, ignoreCase = true) ||
                extractChannelMatchKeys(cur).any { it in incomingTokens }
        }
        if (matchIdx >= 0) {
            val current = existing[matchIdx]
            // Upgrade a bare name or @handle to "Display Name (@handle)" when richer info arrives
            if (clean.contains("(@") && !current.contains("(@")) {
                return existing.toMutableList().apply { this[matchIdx] = clean }
            }
            return null
        }
        return existing + clean
    }

    private fun extractChannelMatchKeys(entry: String): Set<String> {
        val trimmed = entry.trim()
        val m = Regex("^(.+?)\\s*\\((@[^()\\s]+)\\)$").matchEntire(trimmed)
        if (m != null) {
            return setOf(
                trimmed.lowercase(),
                m.groupValues[1].trim().lowercase(),
                m.groupValues[2].trim().lowercase()
            )
        }
        return setOf(trimmed.lowercase())
    }

    fun addYoutubeWhitelist(channel: String) {
        val clean = channel.trim()
        require(clean.isNotEmpty()) { "Enter a YouTube channel name or @handle." }
        val cur = _config.value
        val nextList = mergeYoutubeChannelEntry(cur.youtube.whitelistedChannels, clean) ?: return
        save(cur.copy(youtube = cur.youtube.copy(whitelistedChannels = nextList)))
    }

    fun addYoutubeWhitelistBatch(channels: List<String>): Int {
        val cur = _config.value
        var working = cur.youtube.whitelistedChannels
        var addedOrUpdated = 0
        for (raw in channels) {
            val nextList = mergeYoutubeChannelEntry(working, raw)
            if (nextList != null) {
                working = nextList
                addedOrUpdated++
            }
        }
        if (addedOrUpdated == 0) return 0
        save(cur.copy(youtube = cur.youtube.copy(whitelistedChannels = working)))
        return addedOrUpdated
    }

    fun addYoutubeBlocklist(channel: String) {
        val clean = channel.trim()
        require(clean.isNotEmpty()) { "Enter a YouTube channel name or @handle." }
        val cur = _config.value
        val nextList = mergeYoutubeChannelEntry(cur.youtube.blockedChannels, clean) ?: return
        save(cur.copy(youtube = cur.youtube.copy(blockedChannels = nextList)))
    }

    // Removing a channel from the YouTube whitelist only tightens blocking, so it never requires Settings Unlock / Partner OTP.
    fun removeYoutubeWhitelist(channel: String) {
        val cur = _config.value
        save(cur.copy(youtube = cur.youtube.copy(whitelistedChannels = cur.youtube.whitelistedChannels.filterNot { it == channel })))
    }

    fun registerYoutubePackage(pkg: String) {
        val clean = pkg.trim()
        if (clean.isEmpty() || !clean.contains('.') || clean == "com.focusguard.app") return
        if (AppCatalog.isYoutubeApp(clean)) return
        val cur = _config.value
        if (cur.youtube.extraYoutubePackages.any { it.equals(clean, ignoreCase = true) }) return
        save(cur.copy(youtube = cur.youtube.copy(extraYoutubePackages = cur.youtube.extraYoutubePackages + clean)))
    }

    // --- PROTECTED ACTIONS (require active unlock!) ---

    fun removeSchedule(id: String) {
        requireUnlocked()
        val cur = _config.value
        save(cur.copy(schedules = cur.schedules.filterNot { it.id == id }))
    }

    fun toggleSchedule(id: String, enabled: Boolean) {
        if (!enabled) requireUnlocked()
        val cur = _config.value
        save(cur.copy(schedules = cur.schedules.map { if (it.id == id) it.copy(enabled = enabled) else it }))
    }

    fun removeUsageLockout(id: String) {
        requireUnlocked()
        val cur = _config.value
        save(cur.copy(usageLockouts = cur.usageLockouts.filterNot { it.id == id }))
    }

    fun removeBlockedDomain(domain: String) {
        requireUnlocked()
        val cur = _config.value
        save(cur.copy(blockedDomains = cur.blockedDomains.filterNot { it == domain }))
    }

    fun removeBlockedPackage(pkg: String) {
        requireUnlocked()
        val cur = _config.value
        save(cur.copy(blockedPackages = cur.blockedPackages.filterNot { it == pkg }))
    }

    fun removeYoutubeBlocklist(channel: String) {
        requireUnlocked()
        val cur = _config.value
        save(cur.copy(youtube = cur.youtube.copy(blockedChannels = cur.youtube.blockedChannels.filterNot { it == channel })))
    }

    fun updateYoutubeFlags(
        enabled: Boolean? = null,
        blockShorts: Boolean? = null,
        strictWhitelist: Boolean? = null,
        allowEducationalVideos: Boolean? = null
    ) {
        val cur = _config.value.youtube
        val loosening = (enabled == false && cur.enabled) ||
            (blockShorts == false && cur.blockShorts) ||
            (strictWhitelist == false && cur.strictWhitelist) ||
            (allowEducationalVideos == true && !cur.allowEducationalVideos)
        if (loosening) requireUnlocked()
        save(
            _config.value.copy(
                youtube = cur.copy(
                    enabled = enabled ?: cur.enabled,
                    blockShorts = blockShorts ?: cur.blockShorts,
                    strictWhitelist = strictWhitelist ?: cur.strictWhitelist,
                    allowEducationalVideos = allowEducationalVideos ?: cur.allowEducationalVideos
                )
            )
        )
    }

    fun cancelActiveLockouts() {
        requireUnlocked()
        val cur = _config.value
        save(
            cur.copy(
                quickLockUntilMs = 0L,
                quickLockCustomTargets = false,
                quickLockDomains = emptyList(),
                quickLockPackages = emptyList(),
                usageLockUntilMs = 0L,
                usageLockLabel = "",
                usageLockCustomTargets = false,
                usageLockDomains = emptyList(),
                usageLockPackages = emptyList()
            )
        )
    }
}
