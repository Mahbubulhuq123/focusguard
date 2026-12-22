'use strict';

const https = require('node:https');

const BACKWARD_TOLERANCE_MS = 90_000;
const NETWORK_DRIFT_TOLERANCE_MS = 180_000;

function parseMinutes(hhmm) {
  const [h, m] = String(hhmm).split(':').map(Number);
  return h * 60 + m;
}

function isTimeInWindow(nowMinutes, startStr, endStr) {
  const start = parseMinutes(startStr);
  const end = parseMinutes(endStr);
  if (start < end) {
    return nowMinutes >= start && nowMinutes < end;
  }
  // Overnight window (e.g., 22:00 -> 02:00)
  return nowMinutes >= start || nowMinutes < end;
}

function computeScheduleEndMs(nowDate, startStr, endStr) {
  const start = parseMinutes(startStr);
  const end = parseMinutes(endStr);
  const nowMin = nowDate.getHours() * 60 + nowDate.getMinutes();
  const target = new Date(nowDate.getTime());
  const endH = Math.floor(end / 60);
  const endM = end % 60;
  target.setHours(endH, endM, 0, 0);
  if (start > end && nowMin >= start) {
    target.setDate(target.getDate() + 1);
  }
  return target.getTime();
}

function toLocalDateKey(date) {
  const y = date.getFullYear();
  const m = String(date.getMonth() + 1).padStart(2, '0');
  const d = String(date.getDate()).padStart(2, '0');
  return `${y}-${m}-${d}`;
}

function parseLocalDateKey(str) {
  const m = String(str || '').trim().match(/^(\d{4})-(\d{2})-(\d{2})$/);
  if (!m) return null;
  const y = Number(m[1]);
  const mo = Number(m[2]);
  const d = Number(m[3]);
  const dt = new Date(y, mo - 1, d);
  if (dt.getFullYear() !== y || dt.getMonth() !== mo - 1 || dt.getDate() !== d) return null;
  return { y, m: mo, d };
}

function getScheduleExpirationMs(schedule) {
  if (!schedule || schedule.type !== 'date_range' || schedule.repeatMonthly) return null;
  const startKey = String(schedule.startDate || '').trim();
  const endKey = String(schedule.endDate || startKey).trim();
  const lastKey = endKey >= startKey ? endKey : startKey;
  const parsed = parseLocalDateKey(lastKey);
  if (!parsed) return null;
  const startMin = parseMinutes(schedule.start);
  const endMin = parseMinutes(schedule.end);
  if (!Number.isFinite(startMin) || !Number.isFinite(endMin)) return null;
  const endH = Math.floor(endMin / 60);
  const endM = endMin % 60;
  // Single-day overnight (e.g. Dec 20 - Dec 20, 22:00 -> 02:00) ends the next morning;
  // Multi-day overnight (e.g. Dec 21 - Dec 22, 17:15 -> 07:00) ends on endDate morning.
  const extraDay = (endMin <= startMin && lastKey === startKey) ? 1 : 0;
  return new Date(parsed.y, parsed.m - 1, parsed.d + extraDay, endH, endM, 0, 0).getTime();
}

function isScheduleExpired(schedule, nowMs = Date.now()) {
  const exp = getScheduleExpirationMs(schedule);
  return exp !== null && nowMs >= exp;
}

function isUsageRuleExpired(rule, nowMs = Date.now()) {
  if (!rule || rule.activeMode !== 'date_range' || rule.repeatMonthly) return false;
  const startKey = String(rule.startDate || '').trim();
  const endKey = String(rule.endDate || startKey).trim();
  const lastKey = endKey >= startKey ? endKey : startKey;
  const parsed = parseLocalDateKey(lastKey);
  if (!parsed) return false;
  const nextMidnightMs = new Date(parsed.y, parsed.m - 1, parsed.d + 1, 0, 0, 0, 0).getTime();
  return nowMs >= nextMidnightMs;
}

function pruneExpiredConfigRules(config, nowMs = Date.now()) {
  if (!config || typeof config !== 'object') {
    return { changed: false, removedSchedules: 0, removedUsageLockouts: 0, config };
  }
  const origScheds = Array.isArray(config.schedules) ? config.schedules : [];
  const nextScheds = origScheds.filter((s) => !isScheduleExpired(s, nowMs));
  const removedSchedules = origScheds.length - nextScheds.length;

  const origUsage = Array.isArray(config.usageLockouts) ? config.usageLockouts : [];
  const nextUsage = origUsage.filter((r) => !isUsageRuleExpired(r, nowMs));
  const removedUsageLockouts = origUsage.length - nextUsage.length;

  const changed = removedSchedules > 0 || removedUsageLockouts > 0;
  return {
    changed,
    removedSchedules,
    removedUsageLockouts,
    config: changed ? { ...config, schedules: nextScheds, usageLockouts: nextUsage } : config
  };
}

function matchesDateRule(rule, date) {
  if (!rule || !date) return false;
  const mode = rule.type || rule.activeMode || 'always';
  if (mode === 'always') return true;

  if (mode === 'weekly') {
    return Array.isArray(rule.days) && rule.days.includes(date.getDay());
  }

  if (mode === 'date_range') {
    const startDate = String(rule.startDate || '').trim();
    const endDate = String(rule.endDate || startDate).trim();
    if (!startDate || !endDate) return false;
    if (rule.repeatMonthly) {
      const sDay = Number(startDate.slice(8, 10));
      const eDay = Number(endDate.slice(8, 10));
      if (!Number.isInteger(sDay) || !Number.isInteger(eDay)) return false;
      const dom = date.getDate();
      return sDay <= eDay ? (dom >= sDay && dom <= eDay) : (dom >= sDay || dom <= eDay);
    }
    const todayKey = toLocalDateKey(date);
    return todayKey >= startDate && todayKey <= endDate;
  }

  return false;
}

function isScheduleActiveAt(schedule, nowDate) {
  if (!schedule || !schedule.enabled) return false;
  const start = parseMinutes(schedule.start);
  const end = parseMinutes(schedule.end);
  const nowMin = nowDate.getHours() * 60 + nowDate.getMinutes();
  const normalized = {
    type: schedule.type === 'date_range' ? 'date_range' : 'weekly',
    days: schedule.days,
    startDate: schedule.startDate,
    endDate: schedule.endDate,
    repeatMonthly: Boolean(schedule.repeatMonthly)
  };

  if (start < end) {
    return matchesDateRule(normalized, nowDate) && nowMin >= start && nowMin < end;
  }
  // Overnight window: started today >= start OR started yesterday and < end.
  // For non-repeating multi-day date_range (e.g. Dec 21 - Dec 22, 17:15 -> 07:00),
  // endDate is the end morning, not a new start date.
  const startRule = (normalized.type === 'date_range' && !normalized.repeatMonthly &&
    normalized.startDate && normalized.endDate && normalized.endDate > normalized.startDate)
    ? (() => {
        const p = parseLocalDateKey(normalized.endDate);
        if (!p) return normalized;
        const prevEnd = toLocalDateKey(new Date(p.y, p.m - 1, p.d - 1));
        return { ...normalized, endDate: prevEnd };
      })()
    : normalized;
  const yest = new Date(nowDate.getFullYear(), nowDate.getMonth(), nowDate.getDate() - 1);
  return (matchesDateRule(startRule, nowDate) && nowMin >= start) ||
    (matchesDateRule(startRule, yest) && nowMin < end);
}

function evaluateScheduleState(config, nowMs = Date.now(), flags = {}) {
  const { clockTampered = false, configTampered = false } = flags;
  const globalDomains = Array.isArray(config?.blockedDomains) ? config.blockedDomains : [];
  const globalApps = Array.isArray(config?.blockedApps) ? config.blockedApps : [];

  if (configTampered) {
    return {
      active: true,
      reason: 'config_tampered',
      activeScheduleName: 'Config Integrity Lock',
      endsAt: 0,
      remainingMs: 0,
      allDomainsActive: true,
      allTargetsActive: true,
      effectiveBlockedDomains: [...globalDomains],
      effectiveBlockedApps: [...globalApps]
    };
  }

  if (clockTampered) {
    return {
      active: true,
      reason: 'clock_tampered',
      activeScheduleName: 'Clock Tamper Lock',
      endsAt: 0,
      remainingMs: 0,
      allDomainsActive: true,
      allTargetsActive: true,
      effectiveBlockedDomains: [...globalDomains],
      effectiveBlockedApps: [...globalApps]
    };
  }

  let active = false;
  let reason = 'idle';
  let activeScheduleName = '';
  let endsAt = 0;
  let allTargetsActive = false;
  const targetedDomains = new Set();
  const targetedApps = new Set();

  function absorbRuleTargets(customTargetsFlag, domainsList, appsList) {
    const dList = Array.isArray(domainsList) ? domainsList : [];
    const aList = Array.isArray(appsList) ? appsList : [];
    const isCustom = typeof customTargetsFlag === 'boolean'
      ? customTargetsFlag
      : (dList.length > 0 || aList.length > 0);
    if (!isCustom) {
      allTargetsActive = true;
      return;
    }
    for (const d of dList) {
      const clean = String(d || '').trim().toLowerCase();
      if (clean) targetedDomains.add(clean);
    }
    for (const a of aList) {
      const clean = String(a || '').trim().toLowerCase();
      if (clean) targetedApps.add(clean);
    }
  }

  if (config && Number(config.quickFocusUntil) > nowMs) {
    active = true;
    reason = 'quick_focus';
    activeScheduleName = 'Regular Lockout';
    endsAt = Number(config.quickFocusUntil);
    absorbRuleTargets(config.quickFocusCustomTargets, config.quickFocusDomains, config.quickFocusApps);
  }

  if (config && Number(config.usageLockoutUntil) > nowMs) {
    const uEnd = Number(config.usageLockoutUntil);
    absorbRuleTargets(config.usageLockoutCustomTargets, config.usageLockoutDomains, config.usageLockoutApps);
    if (!active || uEnd > endsAt) {
      active = true;
      reason = reason === 'quick_focus' ? 'quick_focus_and_usage' : 'usage_lockout';
      activeScheduleName = config.usageLockoutName || 'Usage-Based Lockout';
      endsAt = Math.max(endsAt, uEnd);
    }
  }

  const nowDate = new Date(nowMs);
  for (const s of (config?.schedules || [])) {
    if (isScheduleActiveAt(s, nowDate)) {
      const schedEnd = computeScheduleEndMs(nowDate, s.start, s.end);
      absorbRuleTargets(s.customTargets, s.blockedDomains, s.blockedApps);
      if (!active || schedEnd > endsAt) {
        active = true;
        reason = reason === 'quick_focus' ? 'quick_focus_and_schedule' : 'schedule';
        activeScheduleName = s.name;
        endsAt = Math.max(endsAt, schedEnd);
      }
    }
  }

  let effectiveBlockedDomains = [];
  let effectiveBlockedApps = [];
  if (active) {
    if (allTargetsActive) {
      effectiveBlockedDomains = [...new Set([...globalDomains, ...targetedDomains])];
      effectiveBlockedApps = [...new Set([...globalApps, ...targetedApps])];
    } else {
      effectiveBlockedDomains = [...targetedDomains];
      effectiveBlockedApps = [...targetedApps];
    }
  }

  return {
    active,
    reason,
    activeScheduleName,
    endsAt,
    remainingMs: active && endsAt > nowMs ? endsAt - nowMs : 0,
    allDomainsActive: allTargetsActive,
    allTargetsActive,
    effectiveBlockedDomains,
    effectiveBlockedApps
  };
}

class ClockGuard {
  constructor({ nowFn = () => Date.now(), monoFn = () => process.hrtime.bigint() } = {}) {
    this.nowFn = nowFn;
    this.monoFn = monoFn;
    this.tampered = false;
    this.tamperReason = '';
    this.lastNetCheckMs = 0;
    this.resetAnchor();
  }

  resetAnchor() {
    this.anchorWallMs = this.nowFn();
    this.anchorMonoNs = this.monoFn();
  }

  clearTamper() {
    this.tampered = false;
    this.tamperReason = '';
    this.resetAnchor();
  }

  checkMonotonic() {
    const wallNow = this.nowFn();
    const monoElapsedMs = Number(this.monoFn() - this.anchorMonoNs) / 1e6;
    const wallElapsedMs = wallNow - this.anchorWallMs;
    const delta = wallElapsedMs - monoElapsedMs;

    // Sleep advances wall clock forward, never backward; rollback is always tamper.
    if (delta < -BACKWARD_TOLERANCE_MS) {
      this.tampered = true;
      this.tamperReason = `System clock rolled back by ${Math.round(-delta / 1000)}s`;
    } else if (delta > BACKWARD_TOLERANCE_MS) {
      // Re-anchor after system sleep/resume; network check catches forward tampering.
      this.resetAnchor();
    }
    return this.tampered;
  }

  evaluateNetworkTime(networkEpochMs) {
    if (!Number.isFinite(networkEpochMs)) return this.tampered;
    const drift = Math.abs(this.nowFn() - networkEpochMs);
    if (drift > NETWORK_DRIFT_TOLERANCE_MS) {
      this.tampered = true;
      this.tamperReason = `System clock differs from network time by ${Math.round(drift / 1000)}s`;
    }
    return this.tampered;
  }

  pollNetworkTime() {
    const now = this.nowFn();
    if (now - this.lastNetCheckMs < 300_000) return Promise.resolve(this.tampered);
    this.lastNetCheckMs = now;

    return new Promise((resolve) => {
      const req = https.request(
        { method: 'HEAD', host: 'www.google.com', path: '/generate_204', timeout: 4000 },
        (res) => {
          res.resume();
          const dateHeader = res.headers.date;
          if (dateHeader) {
            const parsed = Date.parse(dateHeader);
            if (Number.isFinite(parsed)) this.evaluateNetworkTime(parsed);
          }
          resolve(this.tampered);
        }
      );
      req.on('timeout', () => {
        req.destroy();
        resolve(this.tampered);
      });
      req.on('error', () => resolve(this.tampered));
      req.end();
    });
  }
}

module.exports = {
  BACKWARD_TOLERANCE_MS,
  NETWORK_DRIFT_TOLERANCE_MS,
  parseMinutes,
  toLocalDateKey,
  parseLocalDateKey,
  getScheduleExpirationMs,
  isScheduleExpired,
  isUsageRuleExpired,
  pruneExpiredConfigRules,
  matchesDateRule,
  isTimeInWindow,
  isScheduleActiveAt,
  evaluateScheduleState,
  ClockGuard
};
