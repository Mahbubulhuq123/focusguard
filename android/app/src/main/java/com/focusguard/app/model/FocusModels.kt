package com.focusguard.app.model

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

const val DEFAULT_RELAY_URL = "https://focusguard-otp-relay.focusguard-app.workers.dev"

enum class ProtectionMode {
    MASTER_PASSWORD,
    TELEGRAM,
    EMAIL
}

enum class ScheduleType {
    WEEKLY,
    DATE_RANGE
}

enum class UsageScope {
    DISTRACTING_APPS,
    ALL_BROWSERS
}

enum class ActiveMode {
    ALWAYS,
    WEEKLY,
    DATE_RANGE
}

data class ScheduleRule(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val enabled: Boolean = true,
    val type: ScheduleType = ScheduleType.WEEKLY,
    val days: Set<Int> = setOf(1, 2, 3, 4, 5), // 0=Sun..6=Sat
    val startDate: String = "", // YYYY-MM-DD
    val endDate: String = "",   // YYYY-MM-DD
    val repeatMonthly: Boolean = false,
    val startMinute: Int = 9 * 60,
    val endMinute: Int = 17 * 60,
    val customTargets: Boolean = false,
    val blockedDomains: List<String> = emptyList(),
    val blockedPackages: List<String> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("enabled", enabled)
        put("type", type.name)
        put("days", JSONArray(days.sorted()))
        put("startDate", startDate)
        put("endDate", endDate)
        put("repeatMonthly", repeatMonthly)
        put("startMinute", startMinute)
        put("endMinute", endMinute)
        put("customTargets", customTargets)
        put("blockedDomains", JSONArray(blockedDomains))
        put("blockedPackages", JSONArray(blockedPackages))
    }

    companion object {
        fun fromJson(obj: JSONObject): ScheduleRule {
            val daysArr = obj.optJSONArray("days")
            val daySet = mutableSetOf<Int>()
            if (daysArr != null) {
                for (i in 0 until daysArr.length()) {
                    val d = daysArr.optInt(i, -1)
                    if (d in 0..6) daySet.add(d)
                }
            }
            val type = runCatching { ScheduleType.valueOf(obj.optString("type", "WEEKLY")) }
                .getOrDefault(ScheduleType.WEEKLY)
            return ScheduleRule(
                id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
                name = obj.optString("name", "Study Window").ifBlank { "Study Window" },
                enabled = obj.optBoolean("enabled", true),
                type = type,
                days = daySet,
                startDate = obj.optString("startDate", ""),
                endDate = obj.optString("endDate", ""),
                repeatMonthly = obj.optBoolean("repeatMonthly", false),
                startMinute = obj.optInt("startMinute", 9 * 60).coerceIn(0, 1439),
                endMinute = obj.optInt("endMinute", 17 * 60).coerceIn(0, 1439),
                customTargets = obj.optBoolean("customTargets", false),
                blockedDomains = jsonStringList(obj.optJSONArray("blockedDomains")),
                blockedPackages = jsonStringList(obj.optJSONArray("blockedPackages"))
            )
        }
    }
}

data class UsageLockoutRule(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val enabled: Boolean = true,
    val scope: UsageScope = UsageScope.DISTRACTING_APPS,
    val limitMinutes: Int = 20,
    val windowMinutes: Int = 60,
    val lockoutMinutes: Int = 30,
    val activeMode: ActiveMode = ActiveMode.ALWAYS,
    val days: Set<Int> = setOf(0, 1, 2, 3, 4, 5, 6),
    val startDate: String = "",
    val endDate: String = "",
    val repeatMonthly: Boolean = false,
    val customTargets: Boolean = false,
    val blockedDomains: List<String> = emptyList(),
    val blockedPackages: List<String> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("enabled", enabled)
        put("scope", scope.name)
        put("limitMinutes", limitMinutes)
        put("windowMinutes", windowMinutes)
        put("lockoutMinutes", lockoutMinutes)
        put("activeMode", activeMode.name)
        put("days", JSONArray(days.sorted()))
        put("startDate", startDate)
        put("endDate", endDate)
        put("repeatMonthly", repeatMonthly)
        put("customTargets", customTargets)
        put("blockedDomains", JSONArray(blockedDomains))
        put("blockedPackages", JSONArray(blockedPackages))
    }

    companion object {
        fun fromJson(obj: JSONObject): UsageLockoutRule {
            val daysArr = obj.optJSONArray("days")
            val daySet = mutableSetOf<Int>()
            if (daysArr != null) {
                for (i in 0 until daysArr.length()) {
                    val d = daysArr.optInt(i, -1)
                    if (d in 0..6) daySet.add(d)
                }
            }
            val scope = runCatching { UsageScope.valueOf(obj.optString("scope", "DISTRACTING_APPS")) }
                .getOrDefault(UsageScope.DISTRACTING_APPS)
            val activeMode = runCatching { ActiveMode.valueOf(obj.optString("activeMode", "ALWAYS")) }
                .getOrDefault(ActiveMode.ALWAYS)
            return UsageLockoutRule(
                id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
                name = obj.optString("name", "Social Limit").ifBlank { "Social Limit" },
                enabled = obj.optBoolean("enabled", true),
                scope = scope,
                limitMinutes = obj.optInt("limitMinutes", 20).coerceIn(1, 720),
                windowMinutes = obj.optInt("windowMinutes", 60).coerceIn(5, 1440),
                lockoutMinutes = obj.optInt("lockoutMinutes", 30).coerceIn(1, 1440),
                activeMode = activeMode,
                days = daySet,
                startDate = obj.optString("startDate", ""),
                endDate = obj.optString("endDate", ""),
                repeatMonthly = obj.optBoolean("repeatMonthly", false),
                customTargets = obj.optBoolean("customTargets", false),
                blockedDomains = jsonStringList(obj.optJSONArray("blockedDomains")),
                blockedPackages = jsonStringList(obj.optJSONArray("blockedPackages"))
            )
        }
    }
}

data class YoutubeConfig(
    val enabled: Boolean = true,
    val blockShorts: Boolean = true,
    val strictWhitelist: Boolean = true,
    val allowEducationalVideos: Boolean = true,
    val whitelistedChannels: List<String> = emptyList(),
    val blockedChannels: List<String> = emptyList(),
    val extraYoutubePackages: List<String> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("enabled", enabled)
        put("blockShorts", blockShorts)
        put("strictWhitelist", strictWhitelist)
        put("allowEducationalVideos", allowEducationalVideos)
        put("whitelistedChannels", JSONArray(whitelistedChannels))
        put("blockedChannels", JSONArray(blockedChannels))
        put("extraYoutubePackages", JSONArray(extraYoutubePackages))
    }

    companion object {
        fun fromJson(obj: JSONObject?): YoutubeConfig {
            if (obj == null) return YoutubeConfig()
            return YoutubeConfig(
                enabled = obj.optBoolean("enabled", true),
                blockShorts = obj.optBoolean("blockShorts", true),
                strictWhitelist = obj.optBoolean("strictWhitelist", true),
                allowEducationalVideos = obj.optBoolean("allowEducationalVideos", true),
                whitelistedChannels = jsonStringList(obj.optJSONArray("whitelistedChannels")),
                blockedChannels = jsonStringList(obj.optJSONArray("blockedChannels")),
                extraYoutubePackages = jsonStringList(obj.optJSONArray("extraYoutubePackages"))
            )
        }
    }
}

data class PartnerConfig(
    val mode: ProtectionMode = ProtectionMode.MASTER_PASSWORD,
    val partnerName: String = "",
    val target: String = "",        // Email or Telegram chatId
    val partnerToken: String = "",  // HMAC-signed token from relay for Telegram
    val relayUrl: String = DEFAULT_RELAY_URL,
    val tamperAlerts: Boolean = true,
    val emergencyUnlockAt: Long = 0L
) {
    fun isPartnerActive(): Boolean =
        (mode == ProtectionMode.TELEGRAM || mode == ProtectionMode.EMAIL) && target.isNotBlank()

    fun toJson(): JSONObject = JSONObject().apply {
        put("mode", mode.name)
        put("partnerName", partnerName)
        put("target", target)
        put("partnerToken", partnerToken)
        put("relayUrl", relayUrl)
        put("tamperAlerts", tamperAlerts)
        put("emergencyUnlockAt", emergencyUnlockAt)
    }

    companion object {
        fun fromJson(obj: JSONObject?): PartnerConfig {
            if (obj == null) return PartnerConfig()
            val mode = runCatching { ProtectionMode.valueOf(obj.optString("mode", "MASTER_PASSWORD")) }
                .getOrDefault(ProtectionMode.MASTER_PASSWORD)
            return PartnerConfig(
                mode = mode,
                partnerName = obj.optString("partnerName", ""),
                target = obj.optString("target", ""),
                partnerToken = obj.optString("partnerToken", ""),
                relayUrl = obj.optString("relayUrl", DEFAULT_RELAY_URL).ifBlank { DEFAULT_RELAY_URL },
                tamperAlerts = obj.optBoolean("tamperAlerts", true),
                emergencyUnlockAt = obj.optLong("emergencyUnlockAt", 0L)
            )
        }
    }
}

data class FocusConfig(
    val setupCompleted: Boolean = false,
    val uninstallProtectionEnabled: Boolean = false,
    val passwordHash: String = "",
    val passwordSalt: String = "",
    val recoveryHash: String = "",
    val recoverySalt: String = "",
    val protectionLocked: Boolean = false,
    val quickLockUntilMs: Long = 0L,
    val quickLockCustomTargets: Boolean = false,
    val quickLockDomains: List<String> = emptyList(),
    val quickLockPackages: List<String> = emptyList(),
    val usageLockUntilMs: Long = 0L,
    val usageLockLabel: String = "",
    val usageLockCustomTargets: Boolean = false,
    val usageLockDomains: List<String> = emptyList(),
    val usageLockPackages: List<String> = emptyList(),
    val blockedDomains: List<String> = DEFAULT_BLOCKED_DOMAINS,
    val blockedPackages: List<String> = DEFAULT_BLOCKED_PACKAGES,
    val schedules: List<ScheduleRule> = emptyList(),
    val usageLockouts: List<UsageLockoutRule> = emptyList(),
    val youtube: YoutubeConfig = YoutubeConfig(),
    val partner: PartnerConfig = PartnerConfig()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("setupCompleted", setupCompleted)
        put("uninstallProtectionEnabled", uninstallProtectionEnabled)
        put("passwordHash", passwordHash)
        put("passwordSalt", passwordSalt)
        put("recoveryHash", recoveryHash)
        put("recoverySalt", recoverySalt)
        put("protectionLocked", protectionLocked)
        put("quickLockUntilMs", quickLockUntilMs)
        put("quickLockCustomTargets", quickLockCustomTargets)
        put("quickLockDomains", JSONArray(quickLockDomains))
        put("quickLockPackages", JSONArray(quickLockPackages))
        put("usageLockUntilMs", usageLockUntilMs)
        put("usageLockLabel", usageLockLabel)
        put("usageLockCustomTargets", usageLockCustomTargets)
        put("usageLockDomains", JSONArray(usageLockDomains))
        put("usageLockPackages", JSONArray(usageLockPackages))
        put("blockedDomains", JSONArray(blockedDomains))
        put("blockedPackages", JSONArray(blockedPackages))
        put("schedules", JSONArray().apply { schedules.forEach { put(it.toJson()) } })
        put("usageLockouts", JSONArray().apply { usageLockouts.forEach { put(it.toJson()) } })
        put("youtube", youtube.toJson())
        put("partner", partner.toJson())
    }

    companion object {
        val DEFAULT_BLOCKED_DOMAINS = listOf(
            "facebook.com",
            "instagram.com",
            "tiktok.com",
            "reddit.com",
            "x.com",
            "twitter.com"
        )

        val DEFAULT_BLOCKED_PACKAGES = listOf(
            "com.instagram.android",
            "com.zhiliaoapp.musically",
            "com.facebook.katana",
            "com.reddit.frontpage",
            "com.twitter.android"
        )

        fun fromJson(obj: JSONObject): FocusConfig {
            val schedArr = obj.optJSONArray("schedules")
            val schedules = mutableListOf<ScheduleRule>()
            if (schedArr != null) {
                for (i in 0 until schedArr.length()) {
                    schedArr.optJSONObject(i)?.let { schedules.add(ScheduleRule.fromJson(it)) }
                }
            }
            val usageArr = obj.optJSONArray("usageLockouts")
            val usageLockouts = mutableListOf<UsageLockoutRule>()
            if (usageArr != null) {
                for (i in 0 until usageArr.length()) {
                    usageArr.optJSONObject(i)?.let { usageLockouts.add(UsageLockoutRule.fromJson(it)) }
                }
            }
            val hasDomains = obj.has("blockedDomains")
            val hasPackages = obj.has("blockedPackages")
            val setupCompleted = obj.optBoolean("setupCompleted", false)
            val passwordHash = obj.optString("passwordHash", "")
            val partner = PartnerConfig.fromJson(obj.optJSONObject("partner"))
            val uninstallProtectionEnabled = if (obj.has("uninstallProtectionEnabled")) {
                obj.optBoolean("uninstallProtectionEnabled", false)
            } else {
                setupCompleted && (partner.isPartnerActive() || passwordHash.isNotBlank())
            }
            return FocusConfig(
                setupCompleted = setupCompleted,
                uninstallProtectionEnabled = uninstallProtectionEnabled,
                passwordHash = passwordHash,
                passwordSalt = obj.optString("passwordSalt", ""),
                recoveryHash = obj.optString("recoveryHash", ""),
                recoverySalt = obj.optString("recoverySalt", ""),
                protectionLocked = obj.optBoolean("protectionLocked", uninstallProtectionEnabled),
                quickLockUntilMs = obj.optLong("quickLockUntilMs", 0L),
                quickLockCustomTargets = obj.optBoolean("quickLockCustomTargets", false),
                quickLockDomains = jsonStringList(obj.optJSONArray("quickLockDomains")),
                quickLockPackages = jsonStringList(obj.optJSONArray("quickLockPackages")),
                usageLockUntilMs = obj.optLong("usageLockUntilMs", 0L),
                usageLockLabel = obj.optString("usageLockLabel", ""),
                usageLockCustomTargets = obj.optBoolean("usageLockCustomTargets", false),
                usageLockDomains = jsonStringList(obj.optJSONArray("usageLockDomains")),
                usageLockPackages = jsonStringList(obj.optJSONArray("usageLockPackages")),
                blockedDomains = if (hasDomains) jsonStringList(obj.optJSONArray("blockedDomains")) else DEFAULT_BLOCKED_DOMAINS,
                blockedPackages = if (hasPackages) jsonStringList(obj.optJSONArray("blockedPackages")) else DEFAULT_BLOCKED_PACKAGES,
                schedules = schedules,
                usageLockouts = usageLockouts,
                youtube = YoutubeConfig.fromJson(obj.optJSONObject("youtube")),
                partner = partner
            )
        }
    }
}

data class ActiveStatus(
    val active: Boolean,
    val reasonLabel: String = "",
    val endsAtMs: Long = 0L,
    val effectiveBlockedDomains: List<String> = emptyList(),
    val effectiveBlockedPackages: List<String> = emptyList()
)

private fun jsonStringList(arr: JSONArray?): List<String> {
    if (arr == null) return emptyList()
    val out = mutableListOf<String>()
    for (i in 0 until arr.length()) {
        val s = arr.optString(i, "").trim()
        if (s.isNotEmpty()) out.add(s)
    }
    return out
}
