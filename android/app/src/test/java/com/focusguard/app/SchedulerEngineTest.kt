package com.focusguard.app

import com.focusguard.app.core.SchedulerEngine
import com.focusguard.app.model.ActiveMode
import com.focusguard.app.model.FocusConfig
import com.focusguard.app.model.ScheduleRule
import com.focusguard.app.model.ScheduleType
import com.focusguard.app.model.UsageLockoutRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset

class SchedulerEngineTest {

    private val utc = ZoneOffset.UTC

    private fun ms(y: Int, mo: Int, d: Int, h: Int, m: Int): Long =
        LocalDateTime.of(y, mo, d, h, m).toInstant(utc).toEpochMilli()

    @Test
    fun formatMinute12hCoversMidnightNoonAndAmPm() {
        assertEquals("12:00 AM", SchedulerEngine.formatMinute12h(0))
        assertEquals("10:05 AM", SchedulerEngine.formatMinute12h(10 * 60 + 5))
        assertEquals("12:00 PM", SchedulerEngine.formatMinute12h(12 * 60))
        assertEquals("1:30 PM", SchedulerEngine.formatMinute12h(13 * 60 + 30))
        assertEquals("11:59 PM", SchedulerEngine.formatMinute12h(23 * 60 + 59))
    }

    @Test
    fun weeklyDaytimeAndOvernightSchedulesWork() {
        // 2026-12-14 is Monday (index 1)
        val daytime = ScheduleRule(
            name = "Morning Study",
            type = ScheduleType.WEEKLY,
            days = setOf(1),
            startMinute = 9 * 60,
            endMinute = 12 * 60
        )
        val overnight = ScheduleRule(
            name = "Night Block",
            type = ScheduleType.WEEKLY,
            days = setOf(1),
            startMinute = 22 * 60,
            endMinute = 2 * 60
        )
        val cfg = FocusConfig(schedules = listOf(daytime, overnight))

        assertTrue(SchedulerEngine.evaluateActiveState(cfg, ms(2026, 12, 14, 10, 30), utc).active)
        assertFalse(SchedulerEngine.evaluateActiveState(cfg, ms(2026, 12, 14, 15, 0), utc).active)
        assertTrue(SchedulerEngine.evaluateActiveState(cfg, ms(2026, 12, 14, 23, 15), utc).active)
        // Spills over into Tuesday 1:30 AM
        assertTrue(SchedulerEngine.evaluateActiveState(cfg, ms(2026, 12, 15, 1, 30), utc).active)
        assertFalse(SchedulerEngine.evaluateActiveState(cfg, ms(2026, 12, 15, 2, 5), utc).active)
    }

    @Test
    fun dateRangeAndMonthlyRepeatWorkIncludingShortMonthClamping() {
        val exactRange = ScheduleRule(
            name = "Dec Exams",
            type = ScheduleType.DATE_RANGE,
            startDate = "2026-12-13",
            endDate = "2026-12-19",
            repeatMonthly = false,
            startMinute = 10 * 60,
            endMinute = 13 * 60
        )
        val monthly = ScheduleRule(
            name = "Monthly Closing",
            type = ScheduleType.DATE_RANGE,
            startDate = "2026-01-28",
            endDate = "2026-01-31",
            repeatMonthly = true,
            startMinute = 14 * 60,
            endMinute = 16 * 60
        )
        val cfg = FocusConfig(schedules = listOf(exactRange, monthly))

        assertTrue(SchedulerEngine.evaluateActiveState(cfg, ms(2026, 12, 15, 11, 0), utc).active)
        assertFalse(SchedulerEngine.evaluateActiveState(cfg, ms(2026, 12, 20, 11, 0), utc).active)
        // February 28 matches clamped 28..31 monthly repeat
        assertTrue(SchedulerEngine.evaluateActiveState(cfg, ms(2026, 2, 28, 15, 0), utc).active)
        assertFalse(SchedulerEngine.evaluateActiveState(cfg, ms(2026, 2, 27, 15, 0), utc).active)
    }

    @Test
    fun regularAndUsageLockoutsActivateAndUsageRuleModesFilterCorrectly() {
        val now = ms(2026, 12, 15, 12, 0)
        val cfg = FocusConfig(
            quickLockUntilMs = now + 30 * 60_000L,
            usageLockUntilMs = now + 60 * 60_000L,
            usageLockLabel = "Usage Lockout: Social Cap"
        )
        val st = SchedulerEngine.evaluateActiveState(cfg, now, utc)
        assertTrue(st.active)
        assertEquals("Usage Lockout: Social Cap", st.reasonLabel)

        val monthlyUsage = UsageLockoutRule(
            name = "Exam Days Cap",
            activeMode = ActiveMode.DATE_RANGE,
            startDate = "2026-12-13",
            endDate = "2026-12-19",
            repeatMonthly = true
        )
        assertTrue(SchedulerEngine.isUsageRuleActiveNow(monthlyUsage, ms(2027, 1, 15, 9, 0), utc))
        assertFalse(SchedulerEngine.isUsageRuleActiveNow(monthlyUsage, ms(2027, 1, 22, 9, 0), utc))
    }

    @Test
    fun perRuleCustomAppsAndWebsitesComputeTargetedSetsAndOverlappingUnions() {
        val appsOnly = ScheduleRule(
            name = "Instagram Only",
            type = ScheduleType.WEEKLY,
            days = setOf(1),
            startMinute = 9 * 60,
            endMinute = 12 * 60,
            customTargets = true,
            blockedDomains = emptyList(),
            blockedPackages = listOf("com.instagram.android")
        )
        val sitesOnly = ScheduleRule(
            name = "Reddit Only",
            type = ScheduleType.WEEKLY,
            days = setOf(1),
            startMinute = 11 * 60,
            endMinute = 14 * 60,
            customTargets = true,
            blockedDomains = listOf("reddit.com"),
            blockedPackages = emptyList()
        )
        val allRule = ScheduleRule(
            name = "Full Focus",
            type = ScheduleType.WEEKLY,
            days = setOf(1),
            startMinute = 13 * 60,
            endMinute = 15 * 60,
            customTargets = false
        )
        val cfg = FocusConfig(
            blockedDomains = listOf("facebook.com", "reddit.com"),
            blockedPackages = listOf("com.instagram.android", "com.facebook.katana"),
            schedules = listOf(appsOnly, sitesOnly, allRule)
        )

        // Monday 10:00 -> apps-only schedule: blocks ONLY Instagram, 0 websites
        val stApps = SchedulerEngine.evaluateActiveState(cfg, ms(2026, 12, 14, 10, 0), utc)
        assertTrue(stApps.active)
        assertEquals(listOf("com.instagram.android"), stApps.effectiveBlockedPackages)
        assertTrue(stApps.effectiveBlockedDomains.isEmpty())

        // Monday 11:30 -> apps-only + sites-only overlap -> union of both
        val stUnion = SchedulerEngine.evaluateActiveState(cfg, ms(2026, 12, 14, 11, 30), utc)
        assertTrue(stUnion.active)
        assertEquals(listOf("com.instagram.android"), stUnion.effectiveBlockedPackages)
        assertEquals(listOf("reddit.com"), stUnion.effectiveBlockedDomains)

        // Monday 12:30 -> sites-only schedule: blocks ONLY reddit.com, 0 apps
        val stSites = SchedulerEngine.evaluateActiveState(cfg, ms(2026, 12, 14, 12, 30), utc)
        assertTrue(stSites.active)
        assertTrue(stSites.effectiveBlockedPackages.isEmpty())
        assertEquals(listOf("reddit.com"), stSites.effectiveBlockedDomains)

        // Monday 13:30 -> sites-only + Full Focus overlap -> includes ALL global apps & sites
        val stAll = SchedulerEngine.evaluateActiveState(cfg, ms(2026, 12, 14, 13, 30), utc)
        assertTrue(stAll.active)
        assertEquals(setOf("com.instagram.android", "com.facebook.katana"), stAll.effectiveBlockedPackages.toSet())
        assertEquals(setOf("facebook.com", "reddit.com"), stAll.effectiveBlockedDomains.toSet())
    }

    @Test
    fun oneTimeSchedulesAndUsageRulesExpireWhileRepeatingRulesStayActive() {
        val daytimeOneTime = ScheduleRule(
            name = "Dec 14 Morning",
            type = ScheduleType.DATE_RANGE,
            startDate = "2026-12-14",
            endDate = "2026-12-14",
            repeatMonthly = false,
            startMinute = 10 * 60,
            endMinute = 13 * 60
        )
        val overnightOneTime = ScheduleRule(
            name = "Dec 14 Overnight",
            type = ScheduleType.DATE_RANGE,
            startDate = "2026-12-14",
            endDate = "2026-12-14",
            repeatMonthly = false,
            startMinute = 22 * 60,
            endMinute = 2 * 60
        )
        val weekly = ScheduleRule(
            name = "Weekly",
            type = ScheduleType.WEEKLY,
            days = setOf(1, 2, 3, 4, 5),
            startMinute = 9 * 60,
            endMinute = 17 * 60
        )
        val monthly = ScheduleRule(
            name = "Monthly Repeat",
            type = ScheduleType.DATE_RANGE,
            startDate = "2026-12-13",
            endDate = "2026-12-14",
            repeatMonthly = true,
            startMinute = 10 * 60,
            endMinute = 13 * 60
        )
        val oneTimeUsage = UsageLockoutRule(
            name = "Dec 14 Cap",
            activeMode = ActiveMode.DATE_RANGE,
            startDate = "2026-12-14",
            endDate = "2026-12-14",
            repeatMonthly = false
        )
        val monthlyUsage = oneTimeUsage.copy(name = "Monthly Cap", repeatMonthly = true)

        assertFalse(SchedulerEngine.isScheduleExpired(daytimeOneTime, ms(2026, 12, 14, 12, 59), utc))
        assertTrue(SchedulerEngine.isScheduleExpired(daytimeOneTime, ms(2026, 12, 14, 13, 0), utc))

        assertFalse(SchedulerEngine.isScheduleExpired(overnightOneTime, ms(2026, 12, 14, 23, 30), utc))
        assertFalse(SchedulerEngine.isScheduleExpired(overnightOneTime, ms(2026, 12, 15, 1, 59), utc))
        assertTrue(SchedulerEngine.isScheduleExpired(overnightOneTime, ms(2026, 12, 15, 2, 0), utc))

        assertFalse(SchedulerEngine.isScheduleExpired(weekly, ms(2027, 6, 1, 12, 0), utc))
        assertFalse(SchedulerEngine.isScheduleExpired(monthly, ms(2027, 6, 1, 12, 0), utc))

        assertFalse(SchedulerEngine.isUsageRuleExpired(oneTimeUsage, ms(2026, 12, 14, 23, 59), utc))
        assertTrue(SchedulerEngine.isUsageRuleExpired(oneTimeUsage, ms(2026, 12, 15, 0, 0), utc))
        assertFalse(SchedulerEngine.isUsageRuleExpired(monthlyUsage, ms(2027, 6, 1, 0, 0), utc))
    }
}
