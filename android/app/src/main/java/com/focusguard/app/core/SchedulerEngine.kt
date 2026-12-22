package com.focusguard.app.core

import com.focusguard.app.model.ActiveMode
import com.focusguard.app.model.ActiveStatus
import com.focusguard.app.model.FocusConfig
import com.focusguard.app.model.ScheduleRule
import com.focusguard.app.model.ScheduleType
import com.focusguard.app.model.UsageLockoutRule
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

object SchedulerEngine {

    private val TIME_12H_FMT = DateTimeFormatter.ofPattern("h:mm a", Locale.US)
    private val DATE_TIME_12H_FMT = DateTimeFormatter.ofPattern("MMM d, h:mm a", Locale.US)

    fun dayOfWeekToIndex(dow: DayOfWeek): Int = when (dow) {
        DayOfWeek.SUNDAY -> 0
        DayOfWeek.MONDAY -> 1
        DayOfWeek.TUESDAY -> 2
        DayOfWeek.WEDNESDAY -> 3
        DayOfWeek.THURSDAY -> 4
        DayOfWeek.FRIDAY -> 5
        DayOfWeek.SATURDAY -> 6
    }

    fun formatMinute12h(minuteOfDay: Int): String {
        val clamped = ((minuteOfDay % 1440) + 1440) % 1440
        val h24 = clamped / 60
        val m = clamped % 60
        val ampm = if (h24 >= 12) "PM" else "AM"
        val h12 = when {
            h24 == 0 -> 12
            h24 > 12 -> h24 - 12
            else -> h24
        }
        return String.format(Locale.US, "%d:%02d %s", h12, m, ampm)
    }

    fun formatTimestamp12h(epochMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): String {
        if (epochMs <= 0L) return ""
        val dt = Instant.ofEpochMilli(epochMs).atZone(zoneId)
        val now = Instant.now().atZone(zoneId)
        return if (dt.toLocalDate() == now.toLocalDate()) {
            dt.format(TIME_12H_FMT)
        } else {
            dt.format(DATE_TIME_12H_FMT)
        }
    }

    fun evaluateActiveState(
        config: FocusConfig,
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault()
    ): ActiveStatus {
        var active = false
        var bestEnd = 0L
        var label = ""
        var allTargets = false
        val targetedDomains = LinkedHashSet<String>()
        val targetedPackages = LinkedHashSet<String>()

        fun absorbTargets(custom: Boolean, domains: List<String>, packages: List<String>) {
            if (!custom) {
                allTargets = true
                return
            }
            domains.forEach { d -> d.trim().lowercase(Locale.US).takeIf { it.isNotEmpty() }?.let { targetedDomains.add(it) } }
            packages.forEach { p -> p.trim().takeIf { it.isNotEmpty() }?.let { targetedPackages.add(it) } }
        }

        if (config.usageLockUntilMs > nowMs) {
            active = true
            bestEnd = config.usageLockUntilMs
            label = config.usageLockLabel.ifBlank { "Usage-Based Lockout" }
            absorbTargets(config.usageLockCustomTargets, config.usageLockDomains, config.usageLockPackages)
        }

        if (config.quickLockUntilMs > nowMs) {
            active = true
            absorbTargets(config.quickLockCustomTargets, config.quickLockDomains, config.quickLockPackages)
            if (config.quickLockUntilMs > bestEnd) {
                bestEnd = config.quickLockUntilMs
                label = "Regular Lockout"
            }
        }

        val zdt = Instant.ofEpochMilli(nowMs).atZone(zoneId)
        for (rule in config.schedules) {
            if (!rule.enabled) continue
            val endMs = matchScheduleWindowEndMs(rule, zdt, zoneId)
            if (endMs != null && endMs > nowMs) {
                active = true
                absorbTargets(rule.customTargets, rule.blockedDomains, rule.blockedPackages)
                if (endMs > bestEnd) {
                    bestEnd = endMs
                    label = rule.name
                }
            }
        }

        val effectiveDomains = if (!active) {
            emptyList()
        } else if (allTargets) {
            (config.blockedDomains + targetedDomains).distinct()
        } else {
            targetedDomains.toList()
        }

        val effectivePackages = if (!active) {
            emptyList()
        } else if (allTargets) {
            (config.blockedPackages + targetedPackages).distinct()
        } else {
            targetedPackages.toList()
        }

        return ActiveStatus(
            active = active,
            reasonLabel = label,
            endsAtMs = bestEnd,
            effectiveBlockedDomains = effectiveDomains,
            effectiveBlockedPackages = effectivePackages
        )
    }

    fun isUsageRuleActiveNow(
        rule: UsageLockoutRule,
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Boolean {
        if (!rule.enabled) return false
        val date = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()
        return when (rule.activeMode) {
            ActiveMode.ALWAYS -> true
            ActiveMode.WEEKLY -> rule.days.contains(dayOfWeekToIndex(date.dayOfWeek))
            ActiveMode.DATE_RANGE -> dateMatchesRange(date, rule.startDate, rule.endDate, rule.repeatMonthly)
        }
    }

    fun getScheduleExpirationMs(
        rule: ScheduleRule,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Long? {
        if (rule.type != ScheduleType.DATE_RANGE || rule.repeatMonthly) return null
        val start = runCatching { LocalDate.parse(rule.startDate.trim()) }.getOrNull() ?: return null
        val end = runCatching {
            if (rule.endDate.isBlank()) start else LocalDate.parse(rule.endDate.trim())
        }.getOrNull() ?: return null
        val lastDate = if (start <= end) end else start
        val overnight = rule.endMinute <= rule.startMinute
        return if (overnight && start == end) {
            dateTimeMillis(lastDate.plusDays(1), rule.endMinute, zoneId)
        } else {
            dateTimeMillis(lastDate, rule.endMinute, zoneId)
        }
    }

    fun isScheduleExpired(
        rule: ScheduleRule,
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Boolean {
        val exp = getScheduleExpirationMs(rule, zoneId) ?: return false
        return nowMs >= exp
    }

    fun isUsageRuleExpired(
        rule: UsageLockoutRule,
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Boolean {
        if (rule.activeMode != ActiveMode.DATE_RANGE || rule.repeatMonthly) return false
        val start = runCatching { LocalDate.parse(rule.startDate.trim()) }.getOrNull() ?: return false
        val end = runCatching {
            if (rule.endDate.isBlank()) start else LocalDate.parse(rule.endDate.trim())
        }.getOrNull() ?: return false
        val lastDate = if (start <= end) end else start
        val nextDayStartMs = lastDate.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
        return nowMs >= nextDayStartMs
    }

    private fun matchScheduleWindowEndMs(
        rule: ScheduleRule,
        zdt: ZonedDateTime,
        zoneId: ZoneId
    ): Long? {
        val today = zdt.toLocalDate()
        val minuteOfDay = zdt.hour * 60 + zdt.minute
        val overnight = rule.endMinute <= rule.startMinute

        if (!overnight) {
            if (minuteOfDay in rule.startMinute until rule.endMinute &&
                dateMatchesSchedule(rule, today)
            ) {
                return dateTimeMillis(today, rule.endMinute, zoneId)
            }
            return null
        }

        // Overnight window (e.g., 10:00 PM -> 2:00 AM):
        // Part 1: started today at startMinute, ends tomorrow at endMinute
        if (minuteOfDay >= rule.startMinute && dateMatchesOvernightStart(rule, today)) {
            return dateTimeMillis(today.plusDays(1), rule.endMinute, zoneId)
        }
        // Part 2: started yesterday at startMinute, ends today at endMinute
        val yesterday = today.minusDays(1)
        if (minuteOfDay < rule.endMinute && dateMatchesOvernightStart(rule, yesterday)) {
            return dateTimeMillis(today, rule.endMinute, zoneId)
        }
        return null
    }

    private fun dateMatchesOvernightStart(rule: ScheduleRule, date: LocalDate): Boolean {
        if (rule.type == ScheduleType.DATE_RANGE && !rule.repeatMonthly) {
            val start = runCatching { LocalDate.parse(rule.startDate.trim()) }.getOrNull() ?: return false
            val end = runCatching {
                if (rule.endDate.isBlank()) start else LocalDate.parse(rule.endDate.trim())
            }.getOrNull() ?: return false
            val lo = if (start <= end) start else end
            val hi = if (start <= end) end else start
            val lastStart = if (hi.isAfter(lo)) hi.minusDays(1) else hi
            return !date.isBefore(lo) && !date.isAfter(lastStart)
        }
        return dateMatchesSchedule(rule, date)
    }

    private fun dateMatchesSchedule(rule: ScheduleRule, date: LocalDate): Boolean {
        return when (rule.type) {
            ScheduleType.WEEKLY -> rule.days.contains(dayOfWeekToIndex(date.dayOfWeek))
            ScheduleType.DATE_RANGE -> dateMatchesRange(date, rule.startDate, rule.endDate, rule.repeatMonthly)
        }
    }

    internal fun dateMatchesRange(
        date: LocalDate,
        startStr: String,
        endStr: String,
        repeatMonthly: Boolean
    ): Boolean {
        val start = runCatching { LocalDate.parse(startStr.trim()) }.getOrNull() ?: return false
        val end = runCatching {
            if (endStr.isBlank()) start else LocalDate.parse(endStr.trim())
        }.getOrNull() ?: return false

        if (!repeatMonthly) {
            val lo = if (start <= end) start else end
            val hi = if (start <= end) end else start
            return !date.isBefore(lo) && !date.isAfter(hi)
        }

        // Monthly repeat: compare day-of-month (clamped to current month length)
        val monthLen = date.lengthOfMonth()
        val sDay = start.dayOfMonth.coerceAtMost(monthLen)
        val eDay = end.dayOfMonth.coerceAtMost(monthLen)
        val day = date.dayOfMonth
        return if (sDay <= eDay) {
            day in sDay..eDay
        } else {
            // Wrap-around month range (e.g., day 28 -> day 3)
            day >= sDay || day <= eDay
        }
    }

    private fun dateTimeMillis(date: LocalDate, minuteOfDay: Int, zoneId: ZoneId): Long {
        val h = (minuteOfDay / 60).coerceIn(0, 23)
        val m = (minuteOfDay % 60).coerceIn(0, 59)
        return date.atTime(h, m).atZone(zoneId).toInstant().toEpochMilli()
    }
}
