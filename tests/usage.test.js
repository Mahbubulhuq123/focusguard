'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { domainMatchesList, UsageTracker } = require('../daemon/usage');

test('domainMatchesList matches exact domains and subdomains without false positives', () => {
  const list = ['facebook.com', 'reddit.com'];
  assert.equal(domainMatchesList('facebook.com', list), true);
  assert.equal(domainMatchesList('www.facebook.com', list), true);
  assert.equal(domainMatchesList('old.reddit.com', list), true);
  assert.equal(domainMatchesList('notfacebook.com', list), false);
  assert.equal(domainMatchesList('github.com', list), false);
});

test('UsageTracker accumulates usage, triggers Usage-Based Lockout once, resets after lockout, and persists to disk', () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'fg-usage-test-'));
  let now = new Date(2026, 11, 13, 10, 0, 0).getTime();

  try {
    const tracker = new UsageTracker({ dataDir: tmpDir, nowFn: () => now });
    const rules = [
      {
        id: 'r1',
        name: 'Social Cap',
        scope: 'distracting_sites',
        limitMinutes: 2,
        windowMinutes: 60,
        lockoutMinutes: 30,
        enabled: true
      }
    ];

    // Record 90 seconds of distracting usage across 2 minutes -> not yet at 120s
    tracker.recordTick({ deltaSec: 30, anyBrowserActive: true, distractingActive: true });
    now += 30_000;
    tracker.recordTick({ deltaSec: 30, anyBrowserActive: true, distractingActive: true });
    now += 60_000;
    tracker.recordTick({ deltaSec: 30, anyBrowserActive: true, distractingActive: true });
    assert.equal(tracker.evaluateRules(rules, false), null);

    // Record another 30 seconds -> hits 120s -> triggers 30-min lockout
    now += 30_000;
    tracker.recordTick({ deltaSec: 30, anyBrowserActive: true, distractingActive: true });
    const trig = tracker.evaluateRules(rules, false);
    assert.ok(trig);
    assert.equal(trig.rule.id, 'r1');
    assert.equal(trig.untilMs, now + 30 * 60_000);

    // Reload from persisted usage.json after lockout expires -> must NOT re-trigger immediately
    now = trig.untilMs + 60_000;
    const reloaded = new UsageTracker({ dataDir: tmpDir, nowFn: () => now });
    assert.equal(reloaded.evaluateRules(rules, false), null);
    assert.equal(reloaded.getSnapshot(rules).ruleProgress.r1.usedSec, 0);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('UsageTracker enforces activeMode (weekly days, date_range, and repeatMonthly monthdays)', () => {
  // 2026-12-13 is Sunday (day = 0, date = 13)
  let now = new Date(2026, 11, 13, 11, 0, 0).getTime();
  const tracker = new UsageTracker({ nowFn: () => now });

  // Accumulate 60s of distracting site usage
  tracker.recordTick({ deltaSec: 30, anyBrowserActive: true, distractingActive: true });
  now += 30_000;
  tracker.recordTick({ deltaSec: 30, anyBrowserActive: true, distractingActive: true });

  // Rule active only on Monday-Friday (1..5) must NOT trigger on Sunday (0)
  const weekdayRule = {
    id: 'w1',
    name: 'Workdays Cap',
    scope: 'distracting_sites',
    limitMinutes: 1,
    windowMinutes: 60,
    lockoutMinutes: 30,
    activeMode: 'weekly',
    days: [1, 2, 3, 4, 5],
    enabled: true
  };
  assert.equal(tracker.evaluateRules([weekdayRule], false), null);

  // Rule active on Dec 14-19 must NOT trigger on Dec 13
  const futureRangeRule = {
    id: 'd1',
    name: 'Future Range',
    scope: 'distracting_sites',
    limitMinutes: 1,
    windowMinutes: 60,
    lockoutMinutes: 30,
    activeMode: 'date_range',
    startDate: '2026-12-14',
    endDate: '2026-12-19',
    repeatMonthly: false,
    enabled: true
  };
  assert.equal(tracker.evaluateRules([futureRangeRule], false), null);

  // Rule active on Monthdays 10-15 (repeatMonthly) MUST trigger on Dec 13!
  const monthlyRule = {
    id: 'm1',
    name: 'Monthly Mid Cap',
    scope: 'distracting_sites',
    limitMinutes: 1,
    windowMinutes: 60,
    lockoutMinutes: 20,
    activeMode: 'date_range',
    startDate: '2026-01-10',
    endDate: '2026-01-15',
    repeatMonthly: true,
    enabled: true
  };
  const trig = tracker.evaluateRules([monthlyRule], false);
  assert.ok(trig);
  assert.equal(trig.rule.id, 'm1');
});

test('UsageTracker tracks per-rule website usage separately when rule specifies blockedDomains', () => {
  let now = new Date(2026, 11, 13, 12, 0, 0).getTime();
  const tracker = new UsageTracker({ nowFn: () => now });
  const tracked = ['facebook.com', 'reddit.com'];
  const redditOnlyRule = {
    id: 'reddit-cap',
    name: 'Reddit 1m Cap',
    scope: 'distracting_sites',
    limitMinutes: 1,
    windowMinutes: 60,
    lockoutMinutes: 30,
    blockedDomains: ['reddit.com'],
    enabled: true
  };

  // Spend 60s on facebook.com -> must NOT trigger reddit-only rule
  tracker.recordTick({ deltaSec: 30, anyBrowserActive: true, distractingActive: true, activeDomain: 'www.facebook.com', trackedDomains: tracked });
  now += 30_000;
  tracker.recordTick({ deltaSec: 30, anyBrowserActive: true, distractingActive: true, activeDomain: 'www.facebook.com', trackedDomains: tracked });
  assert.equal(tracker.evaluateRules([redditOnlyRule], false), null);
  assert.equal(tracker.getSnapshot([redditOnlyRule]).ruleProgress['reddit-cap'].usedSec, 0);

  // Spend 60s on old.reddit.com -> triggers reddit-only rule!
  now += 60_000;
  tracker.recordTick({ deltaSec: 30, anyBrowserActive: true, distractingActive: true, activeDomain: 'old.reddit.com', trackedDomains: tracked });
  now += 30_000;
  tracker.recordTick({ deltaSec: 30, anyBrowserActive: true, distractingActive: true, activeDomain: 'old.reddit.com', trackedDomains: tracked });
  const trig = tracker.evaluateRules([redditOnlyRule], false);
  assert.ok(trig);
  assert.equal(trig.rule.id, 'reddit-cap');
});
