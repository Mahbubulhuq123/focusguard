'use strict';

const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const { normalizeDomain } = require('./hosts');
const { normalizeHandle, extractChannelId } = require('../extension/yt-rules');

const DEFAULT_DOMAINS = [
  'facebook.com',
  'instagram.com',
  'tiktok.com',
  'reddit.com',
  'x.com',
  'twitter.com',
  'twitch.tv',
  'netflix.com',
  'pinterest.com',
  '9gag.com'
];

// Excludes 0/O and 1/I so printed recovery codes are never misread.
const RECOVERY_ALPHABET = '23456789ABCDEFGHJKLMNPQRSTUVWXYZ';

function hashSecret(plain) {
  if (typeof plain !== 'string' || plain.length < 8) {
    throw new Error('Secret must be at least 8 characters');
  }
  const salt = crypto.randomBytes(32).toString('hex');
  const derived = crypto.scryptSync(plain, salt, 64).toString('hex');
  return `scrypt$${salt}$${derived}`;
}

function verifySecret(plain, stored) {
  if (typeof plain !== 'string' || typeof stored !== 'string') return false;
  const parts = stored.split('$');
  if (parts.length !== 3 || parts[0] !== 'scrypt') return false;
  const [, salt, hexHash] = parts;
  if (!salt || !hexHash) return false;
  try {
    const expected = Buffer.from(hexHash, 'hex');
    const actual = crypto.scryptSync(plain, salt, expected.length);
    return actual.length === expected.length && crypto.timingSafeEqual(actual, expected);
  } catch {
    return false;
  }
}

function generateRecoveryCode() {
  const bytes = crypto.randomBytes(24);
  let raw = '';
  for (let i = 0; i < 24; i++) {
    raw += RECOVERY_ALPHABET[bytes[i] % RECOVERY_ALPHABET.length];
  }
  return raw.match(/.{1,4}/g).join('-');
}

function normalizeRecoveryInput(code) {
  return String(code || '').trim().toUpperCase().replace(/\s+/g, '');
}

function defaultPartnerConfig() {
  return {
    enabled: false,
    managed: false,
    relayUrl: '',
    provider: 'password',
    emailService: 'resend',
    partnerName: '',
    chatId: '',
    senderEmail: '',
    alertsEnabled: true,
    emergencyUnlockAt: 0
  };
}

function createDefaultConfig({ passwordHash = '', recoveryHash, heartbeatToken, uninstallProtectionEnabled = false }) {
  return {
    version: 1,
    setupCompleted: !uninstallProtectionEnabled,
    uninstallProtectionEnabled: Boolean(uninstallProtectionEnabled),
    passwordHash: String(passwordHash || ''),
    recoveryHash,
    heartbeatToken: heartbeatToken || crypto.randomBytes(32).toString('hex'),
    shieldLocked: false,
    extensionsUnlockUntil: 0,
    quickFocusUntil: 0,
    quickFocusDomains: [],
    usageLockoutUntil: 0,
    usageLockoutName: '',
    usageLockoutDomains: [],
    partner: defaultPartnerConfig(),
    blockedDomains: [...DEFAULT_DOMAINS],
    schedules: [
      {
        id: 'weekday-study',
        name: 'Study & Work Hours',
        type: 'weekly',
        days: [0, 1, 2, 3, 4, 5, 6],
        startDate: '',
        endDate: '',
        start: '09:00',
        end: '17:00',
        blockedDomains: [],
        enabled: false
      }
    ],
    usageLockouts: [],
    youtube: {
      allowEducationCategory: true,
      allowSearch: true,
      hideNonWhitelistedInSearch: false,
      hideComments: true,
      whitelistedChannels: [],
      blockedChannels: []
    }
  };
}

function canonicalPayload(cfg) {
  const clone = { ...cfg };
  delete clone._hmac;
  return JSON.stringify(clone);
}

function signConfig(cfg, secretKey) {
  const payload = canonicalPayload(cfg);
  const hmac = crypto.createHmac('sha256', secretKey).update(payload).digest('hex');
  return { ...cfg, _hmac: hmac };
}

function verifyConfigSignature(rawObj, secretKey) {
  if (!rawObj || typeof rawObj._hmac !== 'string' || !secretKey) return false;
  const payload = canonicalPayload(rawObj);
  const expected = crypto.createHmac('sha256', secretKey).update(payload).digest('hex');
  const a = Buffer.from(rawObj._hmac, 'hex');
  const b = Buffer.from(expected, 'hex');
  return a.length === b.length && a.length === 32 && crypto.timingSafeEqual(a, b);
}

function getPaths(dataDir) {
  const dir = dataDir || process.env.FOCUSGUARD_DATA_DIR || 'C:\\ProgramData\\FocusGuard';
  return {
    dataDir: dir,
    configPath: path.join(dir, 'config.json'),
    secretKeyPath: path.join(dir, 'secret.key'),
    tokenPath: path.join(dir, 'extension', 'token.json')
  };
}

function loadSecretKey(dataDir) {
  const { secretKeyPath } = getPaths(dataDir);
  if (!fs.existsSync(secretKeyPath)) return null;
  return fs.readFileSync(secretKeyPath, 'utf8').trim();
}

function loadConfig(dataDir) {
  const { configPath } = getPaths(dataDir);
  const secretKey = loadSecretKey(dataDir);
  if (!fs.existsSync(configPath)) {
    return { config: null, secretKey, configTampered: true, error: 'Missing config.json' };
  }
  try {
    const raw = JSON.parse(fs.readFileSync(configPath, 'utf8'));
    const valid = verifyConfigSignature(raw, secretKey);
    const config = { ...raw };
    delete config._hmac;
    if (raw.setupCompleted === undefined) {
      config.setupCompleted = true;
    } else {
      config.setupCompleted = Boolean(raw.setupCompleted);
    }
    if (raw.uninstallProtectionEnabled === undefined) {
      // Preserve active protection on upgraded PCs whose older config.json predates this flag.
      config.uninstallProtectionEnabled = Boolean((raw.partner && raw.partner.enabled) || raw.shieldLocked || config.setupCompleted);
    } else {
      config.uninstallProtectionEnabled = Boolean(raw.uninstallProtectionEnabled);
    }
    if (!config.partner || typeof config.partner !== 'object') {
      config.partner = defaultPartnerConfig();
    } else {
      config.partner = { ...defaultPartnerConfig(), ...config.partner };
      config.partner.managed = Boolean(config.partner.managed);
      config.partner.relayUrl = typeof config.partner.relayUrl === 'string' ? config.partner.relayUrl.trim() : '';
      if (config.partner.enabled) {
        if (config.partner.provider !== 'telegram' && config.partner.provider !== 'email') {
          config.partner.provider = 'telegram';
        }
        if (config.partner.provider === 'email') {
          if (!['resend', 'brevo', 'smtp'].includes(config.partner.emailService)) {
            config.partner.emailService = 'smtp';
          }
        }
      } else {
        config.partner.provider = 'password';
      }
    }
    if (!Array.isArray(config.quickFocusDomains)) config.quickFocusDomains = [];
    if (!Array.isArray(config.usageLockoutDomains)) config.usageLockoutDomains = [];
    if (!Array.isArray(config.usageLockouts)) config.usageLockouts = [];
    config.usageLockouts = config.usageLockouts.map((r) => ({
      ...r,
      activeMode: ['always', 'weekly', 'date_range'].includes(r && r.activeMode) ? r.activeMode : 'always',
      days: Array.isArray(r && r.days) ? r.days : [],
      startDate: r && typeof r.startDate === 'string' ? r.startDate : '',
      endDate: r && typeof r.endDate === 'string' ? r.endDate : '',
      repeatMonthly: Boolean(r && r.repeatMonthly),
      blockedDomains: Array.isArray(r && r.blockedDomains) ? r.blockedDomains : []
    }));
    if (!Number.isFinite(Number(config.usageLockoutUntil))) config.usageLockoutUntil = 0;
    if (typeof config.usageLockoutName !== 'string') config.usageLockoutName = '';
    if (Array.isArray(config.schedules)) {
      config.schedules = config.schedules.map((s) => ({
        ...s,
        type: s && s.type === 'date_range' ? 'date_range' : 'weekly',
        startDate: s && typeof s.startDate === 'string' ? s.startDate : '',
        endDate: s && typeof s.endDate === 'string' ? s.endDate : '',
        repeatMonthly: Boolean(s && s.repeatMonthly),
        blockedDomains: Array.isArray(s && s.blockedDomains) ? s.blockedDomains : []
      }));
    }
    return { config, secretKey, configTampered: !valid, error: valid ? null : 'Config HMAC mismatch' };
  } catch (err) {
    return { config: null, secretKey, configTampered: true, error: err.message };
  }
}

function saveConfig(dataDir, cfg, secretKey) {
  const { configPath } = getPaths(dataDir);
  const signed = signConfig(cfg, secretKey);
  const tmpPath = `${configPath}.tmp`;
  fs.mkdirSync(path.dirname(configPath), { recursive: true });
  fs.writeFileSync(tmpPath, JSON.stringify(signed, null, 2), 'utf8');
  fs.renameSync(tmpPath, configPath);
  return signed;
}

const TIME_RE = /^([01]\d|2[0-3]):[0-5]\d$/;
const DATE_RE = /^(\d{4})-(\d{2})-(\d{2})$/;

function isValidDateKey(str) {
  const m = String(str || '').trim().match(DATE_RE);
  if (!m) return false;
  const y = Number(m[1]);
  const mo = Number(m[2]);
  const d = Number(m[3]);
  const dt = new Date(y, mo - 1, d);
  return dt.getFullYear() === y && dt.getMonth() === mo - 1 && dt.getDate() === d;
}

function sanitizeChannelEntry(entry) {
  if (!entry || typeof entry !== 'object') return null;
  const id = extractChannelId(entry.id || '') || '';
  const handle = normalizeHandle(entry.handle || '');
  const name = String(entry.name || handle || id || '').trim().slice(0, 120);
  if (!id && !handle) return null;
  return { id, handle, name };
}

function dedupeChannels(list) {
  const out = [];
  const seen = new Set();
  for (const raw of list) {
    const c = sanitizeChannelEntry(raw);
    if (!c) continue;
    const key = c.id || c.handle;
    if (seen.has(key)) continue;
    seen.add(key);
    out.push(c);
  }
  return out;
}

function sanitizeDomainList(rawList) {
  if (!Array.isArray(rawList) || rawList.length === 0) return [];
  const cleaned = [];
  const seen = new Set();
  for (const raw of rawList) {
    const d = normalizeDomain(raw);
    if (!d) throw new Error(`Invalid domain: ${raw}`);
    if (!seen.has(d)) {
      seen.add(d);
      cleaned.push(d);
    }
  }
  return cleaned;
}

function validateConfigUpdate(patch, current) {
  if (!patch || typeof patch !== 'object') throw new Error('Invalid config payload');
  const next = {
    ...current,
    youtube: { ...current.youtube },
    partner: { ...defaultPartnerConfig(), ...(current.partner || {}) },
    usageLockouts: Array.isArray(current.usageLockouts) ? [...current.usageLockouts] : []
  };

  if (patch.partner && typeof patch.partner === 'object') {
    // Only alertsEnabled is editable via generic PUT /api/config; enabling/disabling uses dedicated partner endpoints.
    if (typeof patch.partner.alertsEnabled === 'boolean') {
      next.partner.alertsEnabled = patch.partner.alertsEnabled;
    }
  }

  if (Array.isArray(patch.blockedDomains)) {
    next.blockedDomains = sanitizeDomainList(patch.blockedDomains);
  }

  if (Array.isArray(patch.schedules)) {
    const schedules = [];
    for (const s of patch.schedules) {
      if (!s || typeof s !== 'object') throw new Error('Invalid schedule entry');
      const name = String(s.name || '').trim().slice(0, 80);
      if (!name) throw new Error('Schedule name is required');
      if (!TIME_RE.test(s.start) || !TIME_RE.test(s.end)) {
        throw new Error(`Invalid schedule time range for "${name}"`);
      }
      if (s.start === s.end) {
        throw new Error(`Start and end time cannot be identical for "${name}"`);
      }
      const ruleDomains = sanitizeDomainList(s.blockedDomains);
      const type = s.type === 'date_range' ? 'date_range' : 'weekly';
      if (type === 'date_range') {
        const startDate = String(s.startDate || '').trim();
        const endDate = String(s.endDate || startDate).trim();
        const repeatMonthly = Boolean(s.repeatMonthly);
        if (!isValidDateKey(startDate) || !isValidDateKey(endDate)) {
          throw new Error(`Invalid start/end date for "${name}" (use YYYY-MM-DD)`);
        }
        if (!repeatMonthly && startDate > endDate) {
          throw new Error(`End date cannot be earlier than start date for "${name}"`);
        }
        schedules.push({
          id: String(s.id || crypto.randomBytes(6).toString('hex')).slice(0, 40),
          name,
          type: 'date_range',
          days: [],
          startDate,
          endDate,
          repeatMonthly,
          start: s.start,
          end: s.end,
          blockedDomains: ruleDomains,
          enabled: Boolean(s.enabled)
        });
      } else {
        const days = Array.isArray(s.days)
          ? [...new Set(s.days.map(Number).filter((d) => Number.isInteger(d) && d >= 0 && d <= 6))].sort()
          : [];
        if (days.length === 0) throw new Error(`Select at least one day for "${name}"`);
        schedules.push({
          id: String(s.id || crypto.randomBytes(6).toString('hex')).slice(0, 40),
          name,
          type: 'weekly',
          days,
          startDate: '',
          endDate: '',
          repeatMonthly: false,
          start: s.start,
          end: s.end,
          blockedDomains: ruleDomains,
          enabled: Boolean(s.enabled)
        });
      }
    }
    next.schedules = schedules;
  }

  if (Array.isArray(patch.usageLockouts)) {
    const rules = [];
    for (const r of patch.usageLockouts) {
      if (!r || typeof r !== 'object') throw new Error('Invalid usage lockout rule');
      const name = String(r.name || '').trim().slice(0, 80);
      if (!name) throw new Error('Usage lockout name is required');
      const scope = r.scope === 'all_browsers' ? 'all_browsers' : 'distracting_sites';
      const limitMinutes = Math.round(Number(r.limitMinutes));
      const windowMinutes = Math.round(Number(r.windowMinutes));
      const lockoutMinutes = Math.round(Number(r.lockoutMinutes));
      if (!Number.isFinite(limitMinutes) || limitMinutes < 1 || limitMinutes > 1440) {
        throw new Error(`Usage limit for "${name}" must be between 1 and 1440 minutes`);
      }
      if (!Number.isFinite(windowMinutes) || windowMinutes < 5 || windowMinutes > 1440) {
        throw new Error(`Tracking window for "${name}" must be between 5 and 1440 minutes`);
      }
      if (limitMinutes > windowMinutes) {
        throw new Error(`Usage limit cannot exceed tracking window for "${name}"`);
      }
      if (!Number.isFinite(lockoutMinutes) || lockoutMinutes < 1 || lockoutMinutes > 1440) {
        throw new Error(`Lockout duration for "${name}" must be between 1 and 1440 minutes`);
      }
      const activeMode = ['always', 'weekly', 'date_range'].includes(r.activeMode) ? r.activeMode : 'always';
      let days = [];
      let startDate = '';
      let endDate = '';
      let repeatMonthly = false;
      if (activeMode === 'weekly') {
        days = Array.isArray(r.days)
          ? [...new Set(r.days.map(Number).filter((d) => Number.isInteger(d) && d >= 0 && d <= 6))].sort()
          : [];
        if (days.length === 0) throw new Error(`Select at least one weekday for "${name}"`);
      } else if (activeMode === 'date_range') {
        startDate = String(r.startDate || '').trim();
        endDate = String(r.endDate || startDate).trim();
        repeatMonthly = Boolean(r.repeatMonthly);
        if (!isValidDateKey(startDate) || !isValidDateKey(endDate)) {
          throw new Error(`Invalid start/end date for "${name}" (use YYYY-MM-DD)`);
        }
        if (!repeatMonthly && startDate > endDate) {
          throw new Error(`End date cannot be earlier than start date for "${name}"`);
        }
      }
      const ruleDomains = sanitizeDomainList(r.blockedDomains);
      rules.push({
        id: String(r.id || crypto.randomBytes(6).toString('hex')).slice(0, 40),
        name,
        scope,
        limitMinutes,
        windowMinutes,
        lockoutMinutes,
        activeMode,
        days,
        startDate,
        endDate,
        repeatMonthly,
        blockedDomains: ruleDomains,
        enabled: Boolean(r.enabled)
      });
    }
    next.usageLockouts = rules;
  }

  if (patch.youtube && typeof patch.youtube === 'object') {
    const y = patch.youtube;
    if (typeof y.allowEducationCategory === 'boolean') next.youtube.allowEducationCategory = y.allowEducationCategory;
    if (typeof y.allowSearch === 'boolean') next.youtube.allowSearch = y.allowSearch;
    if (typeof y.hideNonWhitelistedInSearch === 'boolean') {
      next.youtube.hideNonWhitelistedInSearch = y.hideNonWhitelistedInSearch;
    }
    if (typeof y.hideComments === 'boolean') next.youtube.hideComments = y.hideComments;
    if (Array.isArray(y.whitelistedChannels)) next.youtube.whitelistedChannels = dedupeChannels(y.whitelistedChannels);
    if (Array.isArray(y.blockedChannels)) next.youtube.blockedChannels = dedupeChannels(y.blockedChannels);
  }

  return next;
}

module.exports = {
  DEFAULT_DOMAINS,
  hashSecret,
  verifySecret,
  generateRecoveryCode,
  normalizeRecoveryInput,
  createDefaultConfig,
  signConfig,
  verifyConfigSignature,
  getPaths,
  loadSecretKey,
  loadConfig,
  saveConfig,
  sanitizeDomainList,
  validateConfigUpdate
};
