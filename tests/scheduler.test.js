'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const {
  evaluateScheduleState,
  isScheduleExpired,
  isUsageRuleExpired,
  pruneExpiredConfigRules,
  ClockGuard
} = require('../daemon/scheduler');

test('regular daytime schedule activates inside window and stays idle outside', () => {
  const cfg = {
    quickFocusUntil: 0,
    schedules: [
      { id: 's1', name: 'Study', days: [1, 2, 3, 4, 5], start: '09:00', end: '17:00', enabled: true }
    ]
  };
  // Monday 10:30 local time (2026-12-07 is Monday)
  const monMorning = new Date(2026, 11, 7, 10, 30, 0).getTime();
  const s1 = evaluateScheduleState(cfg, monMorning);
  assert.equal(s1.active, true);
  assert.equal(s1.activeScheduleName, 'Study');
  assert.ok(s1.remainingMs > 0);

  // Monday 18:00 local time
  const monEvening = new Date(2026, 11, 7, 18, 0, 0).getTime();
  assert.equal(evaluateScheduleState(cfg, monEvening).active, false);

  // Sunday 10:30 local time (not in days)
  const sunMorning = new Date(2026, 11, 6, 10, 30, 0).getTime();
  assert.equal(evaluateScheduleState(cfg, sunMorning).active, false);
});

test('overnight schedule spans midnight cleanly into the next day', () => {
  const cfg = {
    quickFocusUntil: 0,
    schedules: [
      { id: 'night', name: 'Night Study', days: [1], start: '22:00', end: '02:00', enabled: true }
    ]
  };
  // Monday 23:15 -> active
  assert.equal(evaluateScheduleState(cfg, new Date(2026, 11, 7, 23, 15, 0).getTime()).active, true);
  // Tuesday 01:30 -> still active from Monday's overnight schedule
  assert.equal(evaluateScheduleState(cfg, new Date(2026, 11, 8, 1, 30, 0).getTime()).active, true);
  // Tuesday 02:05 -> ended
  assert.equal(evaluateScheduleState(cfg, new Date(2026, 11, 8, 2, 5, 0).getTime()).active, false);
  // Monday 01:00 -> NOT active (Sunday was not enabled)
  assert.equal(evaluateScheduleState(cfg, new Date(2026, 11, 7, 1, 0, 0).getTime()).active, false);
});

test('quick focus activates immediately and tamper flags force fail-closed lock', () => {
  const now = Date.now();
  const cfg = { quickFocusUntil: now + 600_000, schedules: [] };
  const s = evaluateScheduleState(cfg, now);
  assert.equal(s.active, true);
  assert.equal(s.reason, 'quick_focus');

  const tampered = evaluateScheduleState({ quickFocusUntil: 0, schedules: [] }, now, { clockTampered: true });
  assert.equal(tampered.active, true);
  assert.equal(tampered.reason, 'clock_tampered');

  const cfgTampered = evaluateScheduleState({ quickFocusUntil: 0, schedules: [] }, now, { configTampered: true });
  assert.equal(cfgTampered.active, true);
  assert.equal(cfgTampered.reason, 'config_tampered');
});

test('ClockGuard detects backward clock rollback and large network time drift', () => {
  let wall = 1_800_000_000_000;
  let mono = 10_000_000_000n; // 10s
  const guard = new ClockGuard({ nowFn: () => wall, monoFn: () => mono });

  // Advance normally by 30s
  wall += 30_000;
  mono += 30_000_000_000n;
  assert.equal(guard.checkMonotonic(), false);

  // Roll clock backward by 5 minutes
  wall -= 300_000;
  mono += 5_000_000_000n;
  assert.equal(guard.checkMonotonic(), true);
  assert.match(guard.tamperReason, /rolled back/i);

  // Clear tamper & verify forward jump detection against network time
  guard.clearTamper();
  assert.equal(guard.tampered, false);
  assert.equal(guard.evaluateNetworkTime(wall - 600_000), true);
  assert.match(guard.tamperReason, /network time/i);
});

test('date_range schedule activates on specific day and multi-day date intervals (including overnight)', () => {
  const cfg = {
    quickFocusUntil: 0,
    usageLockoutUntil: 0,
    schedules: [
      {
        id: 'dec-exams',
        name: 'December Exam Prep',
        type: 'date_range',
        startDate: '2026-12-13',
        endDate: '2026-12-19',
        days: [],
        start: '10:00',
        end: '13:00',
        enabled: true
      },
      {
        id: 'dec-night',
        name: 'Dec 20 Night',
        type: 'date_range',
        startDate: '2026-12-20',
        endDate: '2026-12-20',
        days: [],
        start: '22:00',
        end: '02:00',
        enabled: true
      }
    ]
  };

  // Dec 12 at 11:00 AM -> before range
  assert.equal(evaluateScheduleState(cfg, new Date(2026, 11, 12, 11, 0, 0).getTime()).active, false);
  // Dec 13 at 10:00 AM -> start boundary active
  const dec13 = evaluateScheduleState(cfg, new Date(2026, 11, 13, 10, 0, 0).getTime());
  assert.equal(dec13.active, true);
  assert.equal(dec13.activeScheduleName, 'December Exam Prep');
  // Dec 19 at 12:59 PM -> end day active
  assert.equal(evaluateScheduleState(cfg, new Date(2026, 11, 19, 12, 59, 0).getTime()).active, true);
  // Dec 19 at 1:00 PM -> ended
  assert.equal(evaluateScheduleState(cfg, new Date(2026, 11, 19, 13, 0, 0).getTime()).active, false);
  // Dec 20 at 11:00 AM -> outside range
  assert.equal(evaluateScheduleState(cfg, new Date(2026, 11, 20, 11, 0, 0).getTime()).active, false);

  // Overnight single-day schedule on Dec 20 (22:00 -> Dec 21 02:00)
  assert.equal(evaluateScheduleState(cfg, new Date(2026, 11, 20, 23, 0, 0).getTime()).active, true);
  assert.equal(evaluateScheduleState(cfg, new Date(2026, 11, 21, 1, 30, 0).getTime()).active, true);
  assert.equal(evaluateScheduleState(cfg, new Date(2026, 11, 21, 2, 0, 0).getTime()).active, false);
});

test('usageLockoutUntil activates blocking with Usage-Based Lockout label', () => {
  const now = Date.now();
  const cfg = {
    quickFocusUntil: 0,
    usageLockoutUntil: now + 900_000,
    usageLockoutName: 'Usage Lockout: Social Cap',
    schedules: []
  };
  const s = evaluateScheduleState(cfg, now);
  assert.equal(s.active, true);
  assert.equal(s.reason, 'usage_lockout');
  assert.equal(s.activeScheduleName, 'Usage Lockout: Social Cap');
});

test('repeatMonthly date_range activates on matching monthdays across different months', () => {
  const cfg = {
    quickFocusUntil: 0,
    usageLockoutUntil: 0,
    schedules: [
      {
        id: 'monthly-study',
        name: 'Monthly 13-19 Block',
        type: 'date_range',
        startDate: '2026-12-13',
        endDate: '2026-12-19',
        repeatMonthly: true,
        days: [],
        start: '10:00',
        end: '13:00',
        enabled: true
      }
    ]
  };

  // Dec 15 at 11:00 AM -> active
  assert.equal(evaluateScheduleState(cfg, new Date(2026, 11, 15, 11, 0, 0).getTime()).active, true);
  // Jan 13 (next month!) at 10:30 AM -> active because repeatMonthly is true
  assert.equal(evaluateScheduleState(cfg, new Date(2027, 0, 13, 10, 30, 0).getTime()).active, true);
  // Jan 20 at 11:00 AM -> inactive
  assert.equal(evaluateScheduleState(cfg, new Date(2027, 0, 20, 11, 0, 0).getTime()).active, false);
});

test('per-schedule and per-lockout blockedDomains compute targeted sets and overlapping unions', () => {
  const baseCfg = {
    blockedDomains: ['facebook.com', 'instagram.com', 'reddit.com', 'tiktok.com'],
    quickFocusUntil: 0,
    quickFocusDomains: [],
    usageLockoutUntil: 0,
    usageLockoutDomains: [],
    schedules: [
      {
        id: 'fb-only',
        name: 'Facebook Only Morning',
        type: 'weekly',
        days: [1],
        start: '09:00',
        end: '12:00',
        blockedDomains: ['facebook.com'],
        enabled: true
      },
      {
        id: 'reddit-only',
        name: 'Reddit Overlap',
        type: 'weekly',
        days: [1],
        start: '11:00',
        end: '14:00',
        blockedDomains: ['reddit.com'],
        enabled: true
      },
      {
        id: 'all-evening',
        name: 'All Sites Evening',
        type: 'weekly',
        days: [1],
        start: '13:00',
        end: '16:00',
        blockedDomains: [],
        enabled: true
      }
    ]
  };

  // Monday 10:00 -> only Facebook Only Morning active
  const s1 = evaluateScheduleState(baseCfg, new Date(2026, 11, 7, 10, 0, 0).getTime());
  assert.equal(s1.active, true);
  assert.equal(s1.allDomainsActive, false);
  assert.deepEqual(s1.effectiveBlockedDomains, ['facebook.com']);

  // Monday 11:30 -> Facebook Only + Reddit Overlap -> union of both targeted sites
  const s2 = evaluateScheduleState(baseCfg, new Date(2026, 11, 7, 11, 30, 0).getTime());
  assert.equal(s2.active, true);
  assert.equal(s2.allDomainsActive, false);
  assert.deepEqual(s2.effectiveBlockedDomains.sort(), ['facebook.com', 'reddit.com']);

  // Monday 13:30 -> Reddit Overlap + All Sites Evening -> allDomainsActive true (all global sites)
  const s3 = evaluateScheduleState(baseCfg, new Date(2026, 11, 7, 13, 30, 0).getTime());
  assert.equal(s3.active, true);
  assert.equal(s3.allDomainsActive, true);
  assert.deepEqual(s3.effectiveBlockedDomains.sort(), ['facebook.com', 'instagram.com', 'reddit.com', 'tiktok.com']);
});

test('expired one-time date_range schedules & usage rules auto-prune while repeating rules stay intact', () => {
  const daytimeOneTime = {
    id: 'one-day',
    name: 'Dec 14 Morning',
    type: 'date_range',
    startDate: '2026-12-14',
    endDate: '2026-12-14',
    repeatMonthly: false,
    start: '10:00',
    end: '13:00',
    enabled: true
  };
  const overnightOneTime = {
    id: 'one-night',
    name: 'Dec 14 Overnight',
    type: 'date_range',
    startDate: '2026-12-14',
    endDate: '2026-12-14',
    repeatMonthly: false,
    start: '22:00',
    end: '02:00',
    enabled: true
  };
  const weekly = {
    id: 'wk',
    name: 'Weekly Study',
    type: 'weekly',
    days: [1, 2, 3, 4, 5],
    start: '09:00',
    end: '17:00',
    enabled: true
  };
  const monthly = {
    id: 'mo',
    name: 'Monthly 13-14',
    type: 'date_range',
    startDate: '2026-12-13',
    endDate: '2026-12-14',
    repeatMonthly: true,
    start: '10:00',
    end: '13:00',
    enabled: true
  };
  const oneTimeUsage = {
    id: 'u-one',
    name: 'Dec 14 Cap',
    activeMode: 'date_range',
    startDate: '2026-12-14',
    endDate: '2026-12-14',
    repeatMonthly: false,
    enabled: true
  };
  const monthlyUsage = {
    id: 'u-mo',
    name: 'Monthly Cap',
    activeMode: 'date_range',
    startDate: '2026-12-14',
    endDate: '2026-12-14',
    repeatMonthly: true,
    enabled: true
  };

  // Dec 14 at 12:59 PM -> daytimeOneTime NOT expired yet
  assert.equal(isScheduleExpired(daytimeOneTime, new Date(2026, 11, 14, 12, 59, 0).getTime()), false);
  // Dec 14 at 1:00 PM -> daytimeOneTime EXPIRED!
  assert.equal(isScheduleExpired(daytimeOneTime, new Date(2026, 11, 14, 13, 0, 0).getTime()), true);

  // Overnight one-time on Dec 14 (22:00 -> Dec 15 02:00) stays alive past midnight, expires at Dec 15 02:00
  assert.equal(isScheduleExpired(overnightOneTime, new Date(2026, 11, 14, 23, 30, 0).getTime()), false);
  assert.equal(isScheduleExpired(overnightOneTime, new Date(2026, 11, 15, 1, 59, 0).getTime()), false);
  assert.equal(isScheduleExpired(overnightOneTime, new Date(2026, 11, 15, 2, 0, 0).getTime()), true);

  // Weekly & repeatMonthly NEVER expire
  assert.equal(isScheduleExpired(weekly, new Date(2027, 5, 1, 12, 0, 0).getTime()), false);
  assert.equal(isScheduleExpired(monthly, new Date(2027, 5, 1, 12, 0, 0).getTime()), false);

  // One-time usage lockout expires at midnight on Dec 15
  assert.equal(isUsageRuleExpired(oneTimeUsage, new Date(2026, 11, 14, 23, 59, 0).getTime()), false);
  assert.equal(isUsageRuleExpired(oneTimeUsage, new Date(2026, 11, 15, 0, 0, 0).getTime()), true);
  assert.equal(isUsageRuleExpired(monthlyUsage, new Date(2027, 5, 1, 0, 0, 0).getTime()), false);

  const pruned = pruneExpiredConfigRules(
    { schedules: [daytimeOneTime, overnightOneTime, weekly, monthly], usageLockouts: [oneTimeUsage, monthlyUsage] },
    new Date(2026, 11, 15, 2, 5, 0).getTime()
  );
  assert.equal(pruned.changed, true);
  assert.equal(pruned.removedSchedules, 2);
  assert.equal(pruned.removedUsageLockouts, 1);
  assert.deepEqual(pruned.config.schedules.map((s) => s.id), ['wk', 'mo']);
  assert.deepEqual(pruned.config.usageLockouts.map((r) => r.id), ['u-mo']);
});

test('per-schedule and per-lockout blockedApps + customTargets isolate software-only, site-only, mixed, and all-target rules', () => {
  const cfg = {
    blockedDomains: ['facebook.com', 'reddit.com'],
    blockedApps: ['vlc.exe', 'discord.exe'],
    quickFocusUntil: 0,
    quickFocusCustomTargets: false,
    quickFocusDomains: [],
    quickFocusApps: [],
    usageLockoutUntil: 0,
    usageLockoutCustomTargets: false,
    usageLockoutDomains: [],
    usageLockoutApps: [],
    schedules: [
      {
        id: 'app-only',
        name: 'VLC Only Morning',
        type: 'weekly',
        days: [1],
        start: '09:00',
        end: '11:00',
        customTargets: true,
        blockedDomains: [],
        blockedApps: ['vlc.exe'],
        enabled: true
      },
      {
        id: 'site-only',
        name: 'Reddit Only Overlap',
        type: 'weekly',
        days: [1],
        start: '10:00',
        end: '12:00',
        customTargets: true,
        blockedDomains: ['reddit.com'],
        blockedApps: [],
        enabled: true
      },
      {
        id: 'all-targets',
        name: 'Full Focus Afternoon',
        type: 'weekly',
        days: [1],
        start: '13:00',
        end: '15:00',
        customTargets: false,
        blockedDomains: [],
        blockedApps: [],
        enabled: true
      }
    ]
  };

  // Monday 09:30 -> software-only schedule MUST NOT block websites
  const sAppOnly = evaluateScheduleState(cfg, new Date(2026, 11, 7, 9, 30, 0).getTime());
  assert.equal(sAppOnly.active, true);
  assert.equal(sAppOnly.allTargetsActive, false);
  assert.deepEqual(sAppOnly.effectiveBlockedDomains, []);
  assert.deepEqual(sAppOnly.effectiveBlockedApps, ['vlc.exe']);

  // Monday 10:30 -> app-only + site-only union
  const sUnion = evaluateScheduleState(cfg, new Date(2026, 11, 7, 10, 30, 0).getTime());
  assert.equal(sUnion.active, true);
  assert.equal(sUnion.allTargetsActive, false);
  assert.deepEqual(sUnion.effectiveBlockedDomains, ['reddit.com']);
  assert.deepEqual(sUnion.effectiveBlockedApps, ['vlc.exe']);

  // Monday 11:30 -> site-only schedule MUST NOT block software
  const sSiteOnly = evaluateScheduleState(cfg, new Date(2026, 11, 7, 11, 30, 0).getTime());
  assert.equal(sSiteOnly.active, true);
  assert.deepEqual(sSiteOnly.effectiveBlockedDomains, ['reddit.com']);
  assert.deepEqual(sSiteOnly.effectiveBlockedApps, []);

  // Monday 14:00 -> all-targets blocks ALL configured domains + ALL configured apps
  const sAll = evaluateScheduleState(cfg, new Date(2026, 11, 7, 14, 0, 0).getTime());
  assert.equal(sAll.active, true);
  assert.equal(sAll.allTargetsActive, true);
  assert.deepEqual(sAll.effectiveBlockedDomains.sort(), ['facebook.com', 'reddit.com']);
  assert.deepEqual(sAll.effectiveBlockedApps.sort(), ['discord.exe', 'vlc.exe']);

  // Tamper fail-closed blocks ALL configured domains + ALL configured apps
  const sTamper = evaluateScheduleState(cfg, new Date(2026, 11, 7, 16, 0, 0).getTime(), { clockTampered: true });
  assert.equal(sTamper.active, true);
  assert.equal(sTamper.allTargetsActive, true);
  assert.deepEqual(sTamper.effectiveBlockedApps.sort(), ['discord.exe', 'vlc.exe']);
});

test('multi-day overnight date_range (Dec 21 - Dec 22, 5:15 PM - 7:00 AM) ends and expires on Dec 22 at 7:00 AM', () => {
  const sched = {
    id: 'pom-break',
    name: 'POM Break Study',
    type: 'date_range',
    startDate: '2026-12-21',
    endDate: '2026-12-22',
    repeatMonthly: false,
    days: [],
    start: '17:15',
    end: '07:00',
    enabled: true
  };
  const cfg = { quickFocusUntil: 0, usageLockoutUntil: 0, schedules: [sched] };

  // Dec 21 6:00 PM -> active
  assert.equal(evaluateScheduleState(cfg, new Date(2026, 11, 21, 18, 0, 0).getTime()).active, true);
  // Dec 22 6:30 AM -> active
  assert.equal(evaluateScheduleState(cfg, new Date(2026, 11, 22, 6, 30, 0).getTime()).active, true);
  // Dec 22 7:00 AM -> ended & expired!
  const dec22End = new Date(2026, 11, 22, 7, 0, 0).getTime();
  assert.equal(evaluateScheduleState(cfg, dec22End).active, false);
  assert.equal(isScheduleExpired(sched, dec22End), true);
  // Dec 22 8:13 PM / 10:23 PM -> must NOT re-activate!
  assert.equal(evaluateScheduleState(cfg, new Date(2026, 11, 22, 20, 13, 0).getTime()).active, false);
  assert.equal(evaluateScheduleState(cfg, new Date(2026, 11, 22, 22, 23, 0).getTime()).active, false);
});
