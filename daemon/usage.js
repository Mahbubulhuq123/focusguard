'use strict';

const fs = require('node:fs');
const path = require('node:path');
const { matchesDateRule } = require('./scheduler');

const MAX_BUCKET_AGE_MIN = 25 * 60; // Keep 25 hours of 1-minute buckets
const FLUSH_INTERVAL_MS = 30_000;

function domainMatchesList(hostname, domains) {
  const host = String(hostname || '').trim().toLowerCase().replace(/\.$/, '');
  if (!host || !Array.isArray(domains) || domains.length === 0) return false;
  for (const raw of domains) {
    const d = String(raw || '').trim().toLowerCase().replace(/\.$/, '');
    if (!d) continue;
    if (host === d || host.endsWith('.' + d)) return true;
  }
  return false;
}

class UsageTracker {
  constructor({ dataDir = '', dryRun = false, nowFn = () => Date.now() } = {}) {
    this.dataDir = dataDir;
    this.dryRun = dryRun;
    this.nowFn = nowFn;
    this.filePath = dataDir ? path.join(dataDir, 'usage.json') : '';
    this.buckets = {}; // minuteEpochStr -> { b: browserSec, d: distractingSec }
    this.ruleResetAfter = {}; // ruleId -> epochMs
    this.dirty = false;
    this.lastFlushMs = 0;
    this.load();
  }

  load() {
    if (!this.filePath || !fs.existsSync(this.filePath)) return;
    try {
      const raw = JSON.parse(fs.readFileSync(this.filePath, 'utf8'));
      if (raw && typeof raw === 'object') {
        if (raw.buckets && typeof raw.buckets === 'object') this.buckets = raw.buckets;
        if (raw.ruleResetAfter && typeof raw.ruleResetAfter === 'object') this.ruleResetAfter = raw.ruleResetAfter;
      }
      this.prune();
    } catch {
      this.buckets = {};
      this.ruleResetAfter = {};
    }
  }

  save(force = false) {
    if (!this.filePath || !this.dataDir) return;
    if (this.dryRun && !fs.existsSync(this.dataDir)) return;
    const now = this.nowFn();
    if (!force && (!this.dirty || (now - this.lastFlushMs) < FLUSH_INTERVAL_MS)) return;
    try {
      const tmp = `${this.filePath}.tmp`;
      const payload = JSON.stringify({
        version: 1,
        updatedAt: now,
        buckets: this.buckets,
        ruleResetAfter: this.ruleResetAfter
      });
      fs.writeFileSync(tmp, payload, 'utf8');
      fs.renameSync(tmp, this.filePath);
      this.dirty = false;
      this.lastFlushMs = now;
    } catch {
      // Non-fatal; keep tracking in memory.
    }
  }

  prune() {
    const curMin = Math.floor(this.nowFn() / 60_000);
    const cutoff = curMin - MAX_BUCKET_AGE_MIN;
    for (const key of Object.keys(this.buckets)) {
      if (Number(key) < cutoff) {
        delete this.buckets[key];
      }
    }
  }

  recordTick({ deltaSec = 0, anyBrowserActive = false, distractingActive = false } = {}) {
    const clamped = Math.max(0, Math.min(30, Number(deltaSec) || 0));
    if (clamped <= 0) return;
    if (!anyBrowserActive && !distractingActive) return;

    const minKey = String(Math.floor(this.nowFn() / 60_000));
    const bucket = this.buckets[minKey] || { b: 0, d: 0 };
    if (anyBrowserActive || distractingActive) {
      bucket.b = Math.min(60, Number((bucket.b + clamped).toFixed(2)));
    }
    if (distractingActive) {
      bucket.d = Math.min(60, Number((bucket.d + clamped).toFixed(2)));
    }
    this.buckets[minKey] = bucket;
    this.dirty = true;
    this.prune();
    this.save(false);
  }

  getUsageSeconds(scope, windowMinutes, sinceMs = 0) {
    const now = this.nowFn();
    const winStartMs = now - Math.max(1, Number(windowMinutes) || 60) * 60_000;
    const effectiveStartMs = Math.max(winStartMs, Number(sinceMs) || 0);
    const minStartBucket = Math.floor(effectiveStartMs / 60_000);
    const field = scope === 'all_browsers' ? 'b' : 'd';

    let total = 0;
    for (const [key, val] of Object.entries(this.buckets)) {
      const m = Number(key);
      if (!Number.isFinite(m) || m < minStartBucket) continue;
      // Exclude the exact minute bucket that ended before sinceMs when resetAfterMs > 0.
      if (sinceMs > 0 && (m + 1) * 60_000 <= sinceMs) continue;
      total += Number(val && val[field]) || 0;
    }
    return Math.round(total);
  }

  getTodayUsageSeconds(scope) {
    const now = new Date(this.nowFn());
    const midnight = new Date(now.getFullYear(), now.getMonth(), now.getDate(), 0, 0, 0, 0).getTime();
    return this.getUsageSeconds(scope, 24 * 60, midnight);
  }

  evaluateRules(rules, currentlyLocked = false) {
    if (currentlyLocked || !Array.isArray(rules) || rules.length === 0) return null;
    const now = this.nowFn();
    const nowDate = new Date(now);
    for (const rule of rules) {
      if (!rule || !rule.enabled) continue;
      if (!matchesDateRule({
        activeMode: rule.activeMode || 'always',
        days: rule.days,
        startDate: rule.startDate,
        endDate: rule.endDate,
        repeatMonthly: Boolean(rule.repeatMonthly)
      }, nowDate)) {
        continue;
      }
      const resetAfter = Number(this.ruleResetAfter[rule.id] || 0);
      const usedSec = this.getUsageSeconds(rule.scope, rule.windowMinutes, resetAfter);
      const limitSec = Number(rule.limitMinutes) * 60;
      if (limitSec > 0 && usedSec >= limitSec) {
        const untilMs = now + Number(rule.lockoutMinutes) * 60_000;
        // Start fresh after this lockout finishes so it cannot loop forever.
        this.ruleResetAfter[rule.id] = untilMs;
        this.dirty = true;
        this.save(true);
        return { rule, untilMs, usedSeconds: usedSec };
      }
    }
    return null;
  }

  getSnapshot(rules = []) {
    const ruleProgress = {};
    for (const r of (Array.isArray(rules) ? rules : [])) {
      if (!r || !r.id) continue;
      const resetAfter = Number(this.ruleResetAfter[r.id] || 0);
      ruleProgress[r.id] = {
        usedSec: this.getUsageSeconds(r.scope, r.windowMinutes, resetAfter),
        limitSec: Number(r.limitMinutes) * 60
      };
    }
    return {
      todayDistractingSec: this.getTodayUsageSeconds('distracting_sites'),
      todayBrowserSec: this.getTodayUsageSeconds('all_browsers'),
      ruleProgress
    };
  }
}

module.exports = { domainMatchesList, UsageTracker };
