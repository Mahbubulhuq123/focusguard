'use strict';

const crypto = require('node:crypto');
const fs = require('node:fs');
const http = require('node:http');
const https = require('node:https');
const path = require('node:path');
const {
  loadConfig,
  saveConfig,
  verifySecret,
  hashSecret,
  sanitizeDomainList,
  sanitizeAppList,
  sanitizeAppLabels,
  validateConfigUpdate
} = require('./config');
const { evaluateScheduleState, isScheduleExpired, pruneExpiredConfigRules, ClockGuard } = require('./scheduler');
const { Enforcer, applyBrowserPolicies, clearBrowserPolicies, hardenAclsAndService, restoreAclsAndService, lockPartnerKey, resolveTrustedSourceDir, getLocalSourceVersion, compareSemver, checkGithubUpdate, isUpdateInProgress, performSelfUpdate, prepareUpdate, performUninstall } = require('./enforcer');
const { domainMatchesList, UsageTracker } = require('./usage');
const { extractChannelId, normalizeHandle } = require('../extension/yt-rules');
const {
  DEFAULT_RELAY_URL,
  validateBotToken,
  validateChatId,
  validateEmail,
  validateEmailAppPassword,
  validateResendKey,
  validateBrevoKey,
  validatePartnerToken,
  maskChatId,
  maskEmail,
  sendTelegramMessage,
  sendEmail,
  startRelayTelegramPair,
  checkRelayTelegramPair,
  sendViaRelay,
  detectLatestChatId,
  loadPartnerSecret,
  savePartnerSecret,
  deletePartnerSecret,
  OtpManager,
  AlertThrottler
} = require('./telegram');

const DEFAULT_PORT = Number(process.env.FOCUSGUARD_PORT || 48291);
const SESSION_TTL_MS = 10 * 60_000;
const EXTENSIONS_UNLOCK_MS = 5 * 60_000;
const EMERGENCY_COOLDOWN_MS = 72 * 60 * 60_000;
const MAX_BODY_BYTES = 128 * 1024;
let APP_VERSION = '1.0.0';
try {
  APP_VERSION = JSON.parse(fs.readFileSync(path.join(__dirname, '..', 'package.json'), 'utf8')).version || '1.0.0';
} catch {
  // Fallback when package.json is absent.
}

const MIME_TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png'
};

function isAllowedOrigin(origin, port) {
  if (!origin) return true;
  if (origin === `http://127.0.0.1:${port}` || origin === `http://localhost:${port}`) return true;
  if (origin.startsWith('chrome-extension://')) return true;
  return false;
}

function setSecurityHeaders(res, origin, port) {
  res.setHeader('X-Content-Type-Options', 'nosniff');
  res.setHeader('X-Frame-Options', 'DENY');
  res.setHeader('Referrer-Policy', 'no-referrer');
  res.setHeader(
    'Content-Security-Policy',
    "default-src 'self'; style-src 'self'; script-src 'self'; img-src 'self' data:; object-src 'none'; base-uri 'none'"
  );
  if (origin && isAllowedOrigin(origin, port)) {
    res.setHeader('Access-Control-Allow-Origin', origin);
    res.setHeader('Access-Control-Allow-Headers', 'Content-Type, Authorization, X-FocusGuard-Token');
    res.setHeader('Access-Control-Allow-Methods', 'GET, POST, PUT, OPTIONS');
  }
}

function sendJson(res, status, data) {
  const body = JSON.stringify(data);
  res.statusCode = status;
  res.setHeader('Content-Type', 'application/json; charset=utf-8');
  res.setHeader('Cache-Control', 'no-store');
  res.end(body);
}

function readJsonBody(req, maxBytes = MAX_BODY_BYTES) {
  return new Promise((resolve, reject) => {
    let size = 0;
    const chunks = [];
    req.on('data', (chunk) => {
      size += chunk.length;
      if (size > maxBytes) {
        req.destroy();
        reject(new Error('Payload too large'));
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => {
      if (chunks.length === 0) return resolve({});
      try {
        resolve(JSON.parse(Buffer.concat(chunks).toString('utf8')));
      } catch {
        reject(new Error('Invalid JSON body'));
      }
    });
    req.on('error', reject);
  });
}

function fetchHttpsText(urlStr, redirects = 3) {
  return new Promise((resolve, reject) => {
    let parsed;
    try {
      parsed = new URL(urlStr);
    } catch {
      return reject(new Error('Invalid URL'));
    }
    const host = parsed.hostname.toLowerCase();
    // Strict SSRF allowlist: only resolve YouTube hostnames.
    if (
      parsed.protocol !== 'https:' ||
      !['youtube.com', 'www.youtube.com', 'm.youtube.com', 'youtu.be'].includes(host)
    ) {
      return reject(new Error('Only YouTube URLs are allowed'));
    }

    const req = https.get(
      parsed,
      {
        headers: {
          'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) FocusGuard/1.0',
          'Accept-Language': 'en-US,en;q=0.9'
        },
        timeout: 5000
      },
      (res) => {
        if (res.statusCode >= 300 && res.statusCode < 400 && res.headers.location && redirects > 0) {
          res.resume();
          const nextUrl = new URL(res.headers.location, parsed).toString();
          resolve(fetchHttpsText(nextUrl, redirects - 1));
          return;
        }
        if (res.statusCode >= 400) {
          res.resume();
          return reject(new Error(`YouTube returned HTTP ${res.statusCode}`));
        }
        let total = 0;
        const parts = [];
        res.on('data', (d) => {
          total += d.length;
          // Read first 512 KB — metadata tags and player config are near the top.
          if (total <= 512 * 1024) parts.push(d);
          else res.destroy();
        });
        res.on('end', () => resolve(Buffer.concat(parts).toString('utf8')));
        res.on('close', () => resolve(Buffer.concat(parts).toString('utf8')));
      }
    );
    req.on('timeout', () => {
      req.destroy();
      reject(new Error('YouTube lookup timed out'));
    });
    req.on('error', reject);
  });
}

async function resolveYoutubeChannel(rawInput) {
  const input = String(rawInput || '').trim();
  if (!input) throw new Error('Enter a YouTube channel URL, @handle, or UC... ID');

  let targetUrl = '';
  const directId = extractChannelId(input);
  if (/^UC[\w-]{22}$/.test(input)) {
    targetUrl = `https://www.youtube.com/channel/${input}`;
  } else if (input.startsWith('@')) {
    targetUrl = `https://www.youtube.com/${input.replace(/\s+/g, '')}`;
  } else if (/^https?:\/\//i.test(input)) {
    targetUrl = input.replace(/^http:\/\//i, 'https://');
  } else if (directId) {
    targetUrl = `https://www.youtube.com/channel/${directId}`;
  } else {
    targetUrl = `https://www.youtube.com/@${input.replace(/^@+/, '').replace(/\s+/g, '')}`;
  }

  const html = await fetchHttpsText(targetUrl);
  const idMatch =
    html.match(/"externalId":"(UC[\w-]{22})"/) ||
    html.match(/"channelId":"(UC[\w-]{22})"/) ||
    html.match(/<link[^>]+rel="canonical"[^>]+href="https:\/\/www\.youtube\.com\/channel\/(UC[\w-]{22})"/i) ||
    html.match(/itemprop="channelId"\s+content="(UC[\w-]{22})"/i);
  const handleMatch =
    html.match(/"vanityChannelUrl":"https?:\/\/www\.youtube\.com\/(@[A-Za-z0-9._-]+)"/) ||
    html.match(/https:\/\/www\.youtube\.com\/(@[A-Za-z0-9._-]+)/);
  const titleMatch =
    html.match(/"ownerChannelName":"([^"]+)"/) ||
    html.match(/"channelMetadataRenderer":\{"title":"([^"]+)"/) ||
    html.match(/<meta property="og:title" content="([^"]+)"/i);

  const id = (idMatch && idMatch[1]) || directId || '';
  const handle = normalizeHandle((handleMatch && handleMatch[1]) || (input.startsWith('@') ? input : ''));
  const rawName = (titleMatch && titleMatch[1]) || handle || id;
  const name = rawName
    .replace(/\\u0026/g, '&')
    .replace(/&amp;/g, '&')
    .replace(/&#39;/g, "'")
    .replace(/&quot;/g, '"')
    .trim();

  if (!id && !handle) throw new Error('Could not resolve a YouTube channel from that input');
  return { id, handle, name: name || handle || id };
}

const SCAN_STRONG_EDU_KEYWORDS = [
  'academy', 'school', 'college', 'university', 'institute', 'pathshala', 'shikho',
  'udvash', '10 minute school', '10ms', 'apars', 'physics wallah', 'apna college',
  'khan academy', '3blue1brown', 'veritasium', 'kurzgesagt', 'crashcourse', 'crash course',
  'freecodecamp', 'ted-ed', 'nptel', 'neso academy', 'mit opencourseware', 'stanford',
  'harvard', 'tutorial', 'tutorials', 'lecture', 'lectures', 'course', 'courses',
  'physics', 'chemistry', 'mathematics', 'maths', 'biology', 'calculus', 'algebra',
  'programming', 'coding', 'computer science', 'algorithm', 'data science', 'machine learning',
  'engineering', 'medical', 'anatomy', 'ielts', 'hsc', 'ssc', 'admission', 'buet',
  'quran', 'tafsir', 'hadith', 'sunnah', 'dawah', 'islamic', 'fiqh', 'shaykh', 'sheikh',
  'mufti', 'ustadh', 'zakir naik', 'nouman ali', 'ahmadullah', 'mizanur rahman', 'abu taw haa'
];

const SCAN_GENERAL_EDU_KEYWORDS = [
  'education', 'educational', 'learn', 'learning', 'study', 'lesson', 'lessons',
  'exam', 'exams', 'science', 'scientific', 'math', 'code', 'developer', 'software',
  'web dev', 'linux', 'cyber', 'medicine', 'economics', 'finance', 'geography',
  'philosophy', 'psychology', 'grammar', 'vocabulary', 'arabic', 'scholar', 'documentary',
  'knowledge', 'research', 'campus', 'gate', 'gre', 'sat'
];

const SCAN_DISTRACTION_KEYWORDS = [
  'gaming', 'gamer', 'esports', 'gameplay', 'playthrough', 'pubg', 'free fire', 'valorant',
  'vlog', 'vlogs', 'vlogger', 'prank', 'pranks', 'comedy', 'funny', 'meme', 'memes',
  'roast', 'reaction', 'reacts', 'natok', 'drama', 'cinema', 'movie', 'movies', 'film',
  'trailer', 'trailers', 'music video', 'official music', 'lyrics', 'songs', 'records',
  'entertainment', 'shorts', 'tiktok', 'celebrity', 'gossip', 'football', 'cricket',
  'highlights', 'wwe', 'anime', 'cartoon', 'asmr', 'mukbang', 'food review', 'troll'
];

function matchesScanKeyword(haystack, kw) {
  if (kw.length <= 4 && /^[a-z0-9]+$/.test(kw)) {
    return new RegExp(`(?<![a-z0-9])${kw}(?![a-z0-9])`, 'i').test(haystack);
  }
  return haystack.includes(kw);
}

function isEducationalScannedChannel(ch) {
  const titleAndHandle = `${String(ch.name || '').toLowerCase()} ${String(ch.handle || '').toLowerCase()}`;
  const fullText = `${titleAndHandle} ${String(ch.description || '').toLowerCase()}`;
  if (SCAN_STRONG_EDU_KEYWORDS.some((k) => matchesScanKeyword(titleAndHandle, k))) return true;
  if (SCAN_DISTRACTION_KEYWORDS.some((k) => matchesScanKeyword(fullText, k))) return false;
  if (SCAN_STRONG_EDU_KEYWORDS.some((k) => matchesScanKeyword(fullText, k))) return true;
  return SCAN_GENERAL_EDU_KEYWORDS.some((k) => matchesScanKeyword(fullText, k));
}

function createServer({
  dataDir = process.env.FOCUSGUARD_DATA_DIR || 'C:\\ProgramData\\FocusGuard',
  dashboardDir = path.join(__dirname, '..', 'dashboard'),
  port = DEFAULT_PORT,
  dryRun = false,
  telegramSender = sendTelegramMessage,
  emailSender = sendEmail,
  telegramDetector = detectLatestChatId,
  relayUrl = DEFAULT_RELAY_URL,
  relayClient = {
    startTelegramPair: startRelayTelegramPair,
    checkTelegramPair: checkRelayTelegramPair,
    send: sendViaRelay
  },
  checkUpdateFn = checkGithubUpdate,
  listProcessesFn = null,
  killAppFn = null,
  nowFn = () => Date.now()
} = {}) {
  const clockGuard = new ClockGuard({ nowFn });
  const enforcer = new Enforcer({ dataDir, dryRun, nowFn, listProcessesFn, killAppFn });
  const usageTracker = new UsageTracker({ dataDir, dryRun, nowFn });
  const otpManager = new OtpManager({ nowFn });
  const alertThrottler = new AlertThrottler({ nowFn });
  const sessions = new Map(); // token -> expiresAt
  const authRate = { failures: 0, lockedUntil: 0 };
  let lastUsageTickMs = nowFn();

  let stateCache = loadConfig(dataDir);
  if (!stateCache.config) {
    throw new Error(`FocusGuard config not initialized in ${dataDir}: ${stateCache.error}`);
  }

  function reloadFromDisk() {
    const loaded = loadConfig(dataDir);
    if (loaded.config) stateCache = loaded;
    else stateCache.configTampered = true;
    return stateCache;
  }

  function persistConfig(nextCfg) {
    saveConfig(dataDir, nextCfg, stateCache.secretKey);
    stateCache = { ...stateCache, config: nextCfg, configTampered: false };
  }

  function getScheduleState() {
    clockGuard.checkMonotonic();
    return evaluateScheduleState(stateCache.config, nowFn(), {
      clockTampered: clockGuard.tampered,
      configTampered: stateCache.configTampered
    });
  }

  function getEffectiveRelayUrl() {
    const p = stateCache.config.partner || {};
    return String(p.relayUrl || relayUrl || DEFAULT_RELAY_URL || '').trim();
  }

  function providerDisplayName(provider) {
    if (provider === 'email') return 'Email';
    if (provider === 'telegram') return 'Telegram';
    return 'Master Password';
  }

  function sendViaProvider(provider, secret, target, text, opts = {}) {
    if (opts.managed) {
      const rUrl = opts.relayUrl || getEffectiveRelayUrl();
      if (!rUrl) {
        return Promise.reject(new Error('Zero-setup FocusGuard Relay URL is not configured.'));
      }
      return relayClient.send({
        relayUrl: rUrl,
        provider,
        target,
        partnerToken: provider === 'telegram' ? secret : '',
        kind: opts.kind || 'alert',
        code: opts.code || '',
        action: opts.action || 'setup_complete',
        partnerName: opts.partnerName || 'Partner'
      });
    }
    if (provider === 'email') {
      const svc = ['resend', 'brevo', 'smtp'].includes(opts.emailService) ? opts.emailService : 'smtp';
      return emailSender({
        emailService: svc,
        senderEmail: opts.senderEmail || '',
        appPassword: secret,
        toEmail: target,
        subject: opts.subject || 'FocusGuard Security Notice',
        text
      });
    }
    return telegramSender(secret, target, text);
  }

  function getPartnerPublicSummary() {
    const p = stateCache.config.partner || {};
    const enabled = Boolean(p.enabled);
    const managed = Boolean(p.managed);
    const provider = enabled ? (p.provider === 'email' ? 'email' : 'telegram') : 'password';
    const emailService = provider === 'email'
      ? (managed ? 'managed' : (['resend', 'brevo', 'smtp'].includes(p.emailService) ? p.emailService : 'smtp'))
      : '';
    const emergencyUnlockAt = Number(p.emergencyUnlockAt || 0);
    const emergencyReady = enabled && emergencyUnlockAt > 0 && nowFn() >= emergencyUnlockAt && !clockGuard.tampered;
    return {
      enabled,
      managed,
      provider,
      emailService,
      providerLabel: providerDisplayName(provider),
      partnerName: String(p.partnerName || ''),
      chatIdMasked: provider === 'email' ? maskEmail(p.chatId || '') : maskChatId(p.chatId || ''),
      senderEmailMasked: provider === 'email' && !managed && p.senderEmail ? maskEmail(p.senderEmail) : '',
      alertsEnabled: p.alertsEnabled !== false,
      emergencyUnlockAt,
      emergencyReady
    };
  }

  function buildPublicStatus() {
    const cfg = stateCache.config;
    const sched = getScheduleState();
    return {
      version: APP_VERSION,
      active: sched.active,
      reason: sched.reason,
      activeScheduleName: sched.activeScheduleName,
      endsAt: sched.endsAt,
      remainingMs: sched.remainingMs,
      clockTampered: clockGuard.tampered,
      clockTamperReason: clockGuard.tamperReason,
      configTampered: stateCache.configTampered,
      shieldLocked: Boolean(cfg.shieldLocked),
      setupCompleted: Boolean(cfg.setupCompleted),
      uninstallProtectionEnabled: Boolean(cfg.uninstallProtectionEnabled),
      hasMasterPassword: Boolean(cfg.passwordHash),
      relayConfigured: Boolean(getEffectiveRelayUrl()),
      extensionsUnlockUntil: Number(cfg.extensionsUnlockUntil || 0),
      selfUpdateAvailable: true,
      localSourceAvailable: Boolean(resolveTrustedSourceDir(dataDir)),
      updateInProgress: isUpdateInProgress(dataDir, nowFn()),
      lastUpdateError: readRecentUpdateError(dataDir, nowFn()),
      quickFocusUntil: Number(cfg.quickFocusUntil || 0),
      quickFocusCustomTargets: Boolean(cfg.quickFocusCustomTargets),
      quickFocusDomains: Array.isArray(cfg.quickFocusDomains) ? cfg.quickFocusDomains : [],
      quickFocusApps: Array.isArray(cfg.quickFocusApps) ? cfg.quickFocusApps : [],
      usageLockoutUntil: Number(cfg.usageLockoutUntil || 0),
      usageLockoutName: String(cfg.usageLockoutName || ''),
      usageLockoutCustomTargets: Boolean(cfg.usageLockoutCustomTargets),
      usageLockoutDomains: Array.isArray(cfg.usageLockoutDomains) ? cfg.usageLockoutDomains : [],
      usageLockoutApps: Array.isArray(cfg.usageLockoutApps) ? cfg.usageLockoutApps : [],
      usageLockouts: Array.isArray(cfg.usageLockouts) ? cfg.usageLockouts : [],
      usage: usageTracker.getSnapshot(cfg.usageLockouts || []),
      partner: getPartnerPublicSummary(),
      heartbeats: enforcer.getHeartbeatSnapshot(),
      extensionIds: enforcer.getExtensionIds(),
      missingHeartbeatBrowsers: enforcer.missingHeartbeatBrowsers,
      blockedDomains: cfg.blockedDomains,
      blockedApps: Array.isArray(cfg.blockedApps) ? cfg.blockedApps : [],
      appLabels: cfg.appLabels && typeof cfg.appLabels === 'object' ? cfg.appLabels : {},
      effectiveBlockedDomains: Array.isArray(sched.effectiveBlockedDomains) ? sched.effectiveBlockedDomains : [],
      effectiveBlockedApps: Array.isArray(sched.effectiveBlockedApps) ? sched.effectiveBlockedApps : [],
      schedules: cfg.schedules,
      youtube: cfg.youtube,
      serverTime: nowFn()
    };
  }

  function readRecentUpdateError(dir, nowMs) {
    try {
      const errFile = path.join(dir, 'last-update-error.txt');
      if (!fs.existsSync(errFile)) return '';
      const stat = fs.statSync(errFile);
      if (nowMs - stat.mtimeMs > 10 * 60_000) return '';
      const raw = fs.readFileSync(errFile, 'utf8').trim();
      if (!raw) return '';
      return raw.split(/\r?\n/)[0].trim().slice(0, 240);
    } catch {
      return '';
    }
  }

  function verifyAuth(req) {
    const auth = String(req.headers.authorization || '');
    if (!auth.startsWith('Bearer ')) return null;
    const token = auth.slice(7).trim();
    const exp = sessions.get(token);
    const now = nowFn();
    if (!exp || exp < now) {
      sessions.delete(token);
      return null;
    }
    sessions.set(token, now + SESSION_TTL_MS);
    return token;
  }

  function verifyMasterPassword(secret) {
    return verifySecret(secret, stateCache.config.passwordHash) ? 'password' : null;
  }

  function verifyHeartbeatToken(req) {
    const expected = String(stateCache.config.heartbeatToken || '');
    const actual = String(req.headers['x-focusguard-token'] || '');
    if (!expected || !actual) return false;
    const a = Buffer.from(actual, 'utf8');
    const b = Buffer.from(expected, 'utf8');
    return a.length === b.length && crypto.timingSafeEqual(a, b);
  }

  function firePartnerAlert(kind, message, force = false) {
    const p = stateCache.config.partner || {};
    if (!p.enabled || !p.chatId || (!force && p.alertsEnabled === false)) return;
    const provider = p.provider === 'email' ? 'email' : 'telegram';
    const managed = Boolean(p.managed);
    const secret = loadPartnerSecret(dataDir);
    if ((!managed || provider === 'telegram') && !secret) return;
    if (!force && !alertThrottler.shouldSend(kind)) return;
    Promise.resolve(
      sendViaProvider(provider, secret, p.chatId, message, {
        managed,
        kind: 'alert',
        action: kind,
        partnerName: p.partnerName || 'Partner',
        emailService: p.emailService || 'smtp',
        senderEmail: p.senderEmail || '',
        subject: 'FocusGuard Security Alert'
      })
    ).catch(() => {});
  }

  function verifyProtectedAction(purpose, secret) {
    const cfg = stateCache.config;
    const p = cfg.partner || {};
    if (!p.enabled) {
      return verifyMasterPassword(secret);
    }
    // Accountability Partner Lock active: accept Partner 6-digit OTP or elapsed 72h Emergency Escape + Password.
    const otpCheck = otpManager.verify(purpose, secret);
    if (otpCheck.ok) return 'partner_otp';
    const emergencyUnlockAt = Number(p.emergencyUnlockAt || 0);
    if (emergencyUnlockAt > 0 && nowFn() >= emergencyUnlockAt && !clockGuard.tampered) {
      if (verifySecret(secret, cfg.passwordHash)) return 'emergency_password';
    }
    return null;
  }

  function mergeLockoutTargets(wasActive, prevCustom, prevDomains, prevApps, nextCustom, nextDomains, nextApps) {
    const pDom = Array.isArray(prevDomains) ? prevDomains : [];
    const pApp = Array.isArray(prevApps) ? prevApps : [];
    const nDom = Array.isArray(nextDomains) ? nextDomains : [];
    const nApp = Array.isArray(nextApps) ? nextApps : [];
    const prevIsCustom = typeof prevCustom === 'boolean' ? prevCustom : (pDom.length > 0 || pApp.length > 0);
    const nextIsCustom = typeof nextCustom === 'boolean' ? nextCustom : (nDom.length > 0 || nApp.length > 0);
    if (!wasActive) {
      return nextIsCustom
        ? { customTargets: true, domains: [...nDom], apps: [...nApp] }
        : { customTargets: false, domains: [], apps: [] };
    }
    // Anti-weakening merge: never weaken an active All-Targets lockout or drop already-locked targets.
    if (!prevIsCustom || !nextIsCustom) {
      return { customTargets: false, domains: [], apps: [] };
    }
    return {
      customTargets: true,
      domains: [...new Set([...pDom, ...nDom])],
      apps: [...new Set([...pApp, ...nApp])]
    };
  }

  function pruneExpiredIfSafe() {
    clockGuard.checkMonotonic();
    // Never auto-delete schedules while clock or config tampering is detected.
    if (clockGuard.tampered || stateCache.configTampered) return false;
    const pruned = pruneExpiredConfigRules(stateCache.config, nowFn());
    if (pruned.changed) {
      persistConfig(pruned.config);
      return true;
    }
    return false;
  }

  async function runTick() {
    if (!dryRun) {
      clockGuard.pollNetworkTime().catch(() => {});
    }
    pruneExpiredIfSafe();
    let sched = getScheduleState();
    let res = await enforcer.tick(stateCache.config, sched);

    const now = nowFn();
    const deltaSec = Math.max(0, Math.min(30, (now - lastUsageTickMs) / 1000));
    lastUsageTickMs = now;

    if (!sched.allTargetsActive && deltaSec > 0) {
      const globalBlocked = stateCache.config.blockedDomains || [];
      const globalApps = stateCache.config.blockedApps || [];
      const usageRules = stateCache.config.usageLockouts || [];
      const allTrackedDomains = [
        ...new Set([
          ...globalBlocked,
          ...usageRules.flatMap((r) => (Array.isArray(r && r.blockedDomains) ? r.blockedDomains : []))
        ])
      ];
      const allTrackedApps = [
        ...new Set([
          ...globalApps,
          ...usageRules.flatMap((r) => (Array.isArray(r && r.blockedApps) ? r.blockedApps : []))
        ])
      ];
      const signals = enforcer.getActiveUsageSignals(globalBlocked, globalApps, allTrackedApps);
      const activeLockedDomains = Array.isArray(sched.effectiveBlockedDomains) ? sched.effectiveBlockedDomains : [];
      const activeLockedApps = Array.isArray(sched.effectiveBlockedApps) ? sched.effectiveBlockedApps : [];
      const lockedAppSet = new Set(activeLockedApps.map((a) => String(a || '').toLowerCase()));
      const alreadyBlockedDomain = Boolean(signals.activeDomain) && domainMatchesList(signals.activeDomain, activeLockedDomains);
      const unblockedActiveApps = (signals.activeApps || []).filter((a) => !lockedAppSet.has(a));
      const distractingAppUnblocked = unblockedActiveApps.some((a) => globalApps.includes(a));
      usageTracker.recordTick({
        deltaSec,
        anyBrowserActive: signals.anyBrowserActive,
        distractingActive: (signals.distractingDomainActive && !alreadyBlockedDomain) || distractingAppUnblocked,
        activeDomain: alreadyBlockedDomain ? '' : signals.activeDomain,
        trackedDomains: allTrackedDomains,
        activeApps: unblockedActiveApps
      });
      const triggered = usageTracker.evaluateRules(usageRules, {
        allTargetsActive: Boolean(sched.allTargetsActive),
        allDomainsActive: Boolean(sched.allDomainsActive),
        effectiveBlockedDomains: activeLockedDomains,
        effectiveBlockedApps: activeLockedApps
      });
      if (triggered) {
        const wasUsageActive = Number(stateCache.config.usageLockoutUntil || 0) > now;
        const mergedUsage = mergeLockoutTargets(
          wasUsageActive,
          stateCache.config.usageLockoutCustomTargets,
          stateCache.config.usageLockoutDomains || [],
          stateCache.config.usageLockoutApps || [],
          triggered.rule.customTargets,
          triggered.rule.blockedDomains || [],
          triggered.rule.blockedApps || []
        );
        const nextCfg = {
          ...stateCache.config,
          usageLockoutUntil: Math.max(Number(stateCache.config.usageLockoutUntil || 0), triggered.untilMs),
          usageLockoutName: `Usage Lockout: ${triggered.rule.name}`,
          usageLockoutCustomTargets: mergedUsage.customTargets,
          usageLockoutDomains: mergedUsage.domains,
          usageLockoutApps: mergedUsage.apps
        };
        persistConfig(nextCfg);
        sched = getScheduleState();
        res = await enforcer.tick(stateCache.config, sched);
      }
    }

    if (clockGuard.tampered) {
      firePartnerAlert('clock_tamper', `[FocusGuard Alert]\nSystem clock tampering detected: ${clockGuard.tamperReason}\nFail-closed lock is active.`);
    }
    if (stateCache.configTampered) {
      firePartnerAlert('config_tamper', '[FocusGuard Alert]\nConfig file integrity mismatch detected. Fail-closed lock is active.');
    }
    if (res && res.missingHeartbeatBrowsers && res.missingHeartbeatBrowsers.length > 0) {
      firePartnerAlert(
        'missing_heartbeat',
        `[FocusGuard Alert]\nFocusGuard extension stopped responding in: ${res.missingHeartbeatBrowsers.join(', ')} during an active study schedule. YouTube has been blocked system-wide.`
      );
    }
  }

  const server = http.createServer(async (req, res) => {
    const actualPort = server.address()?.port || port;
    const origin = req.headers.origin || '';
    if (origin && !isAllowedOrigin(origin, actualPort)) {
      return sendJson(res, 403, { error: 'Origin not allowed' });
    }
    setSecurityHeaders(res, origin, actualPort);

    if (req.method === 'OPTIONS') {
      res.statusCode = 204;
      return res.end();
    }

    const url = new URL(req.url || '/', `http://127.0.0.1:${actualPort}`);
    const pathname = url.pathname;

    try {
      // Serve static dashboard UI.
      if (req.method === 'GET' && !pathname.startsWith('/api/')) {
        const rel = pathname === '/' ? 'index.html' : pathname.replace(/^\/+/, '');
        const safePath = path.resolve(dashboardDir, rel);
        if (!safePath.startsWith(path.resolve(dashboardDir)) || !fs.existsSync(safePath)) {
          return sendJson(res, 404, { error: 'Not found' });
        }
        const ext = path.extname(safePath).toLowerCase();
        res.statusCode = 200;
        res.setHeader('Content-Type', MIME_TYPES[ext] || 'application/octet-stream');
        return fs.createReadStream(safePath).pipe(res);
      }

      if (req.method === 'GET' && pathname === '/api/status') {
        pruneExpiredIfSafe();
        return sendJson(res, 200, buildPublicStatus());
      }

      if (req.method === 'POST' && pathname === '/api/heartbeat') {
        if (!verifyHeartbeatToken(req)) {
          return sendJson(res, 401, { error: 'Invalid heartbeat token' });
        }
        const body = await readJsonBody(req);
        enforcer.recordHeartbeat(body.browser, {
          activeDomain: body.activeDomain,
          browserFocused: body.browserFocused,
          extensionId: body.extensionId
        });
        await runTick();
        return sendJson(res, 200, buildPublicStatus());
      }

      if (req.method === 'GET' && pathname === '/api/youtube/subscriptions') {
        const scanPath = path.join(dataDir, 'subscriptions-scan.json');
        if (!fs.existsSync(scanPath)) {
          return sendJson(res, 200, { scannedAt: 0, count: 0, browser: '', channels: [] });
        }
        const raw = JSON.parse(fs.readFileSync(scanPath, 'utf8'));
        return sendJson(res, 200, raw);
      }

      if (req.method === 'POST' && pathname === '/api/youtube/subscriptions') {
        if (!verifyHeartbeatToken(req)) {
          return sendJson(res, 401, { error: 'Invalid heartbeat token' });
        }
        const body = await readJsonBody(req, 1024 * 1024);
        if (!Array.isArray(body.channels)) {
          return sendJson(res, 400, { error: 'channels array required' });
        }
        const cleaned = [];
        const seen = new Set();
        for (const raw of body.channels.slice(0, 5000)) {
          if (!raw || typeof raw !== 'object') continue;
          const id = extractChannelId(raw.id || '') || '';
          const handle = normalizeHandle(raw.handle || '');
          const name = String(raw.name || handle || id || '').trim().slice(0, 120);
          const description = String(raw.description || '').trim().slice(0, 200);
          const key = id || handle;
          if (!key || seen.has(key)) continue;
          seen.add(key);
          cleaned.push({ id, handle, name, description });
        }
        const payload = {
          browser: String(body.browser || '').slice(0, 20),
          scannedAt: Number(body.scannedAt) || Date.now(),
          meta: body.meta && typeof body.meta === 'object' ? body.meta : null,
          count: cleaned.length,
          channels: cleaned
        };
        const scanPath = path.join(dataDir, 'subscriptions-scan.json');
        const tmpPath = `${scanPath}.tmp`;
        fs.writeFileSync(tmpPath, JSON.stringify(payload, null, 2), 'utf8');
        fs.renameSync(tmpPath, scanPath);
        return sendJson(res, 200, { ok: true, count: cleaned.length });
      }

      if (req.method === 'POST' && pathname === '/api/focus/start') {
        const body = await readJsonBody(req);
        const now = nowFn();
        let proposed = 0;
        if (body.untilMs !== undefined && body.untilMs !== null) {
          const target = Number(body.untilMs);
          if (!Number.isFinite(target) || target < now + 30_000 || target > now + 31 * 24 * 60 * 60_000) {
            return sendJson(res, 400, { error: 'Lockout end time must be between 1 minute and 31 days from now' });
          }
          proposed = Math.round(target);
        } else {
          const minutes = Number(body.minutes);
          if (!Number.isFinite(minutes) || minutes < 1 || minutes > 4320) {
            return sendJson(res, 400, { error: 'Regular Lockout duration must be between 1 minute and 72 hours (4320 min)' });
          }
          proposed = now + Math.round(minutes * 60_000);
        }
        const incomingDomains = Array.isArray(body.blockedDomains)
          ? sanitizeDomainList(body.blockedDomains)
          : [];
        const incomingApps = Array.isArray(body.blockedApps)
          ? sanitizeAppList(body.blockedApps)
          : [];
        const incomingCustom = typeof body.customTargets === 'boolean'
          ? body.customTargets
          : (incomingDomains.length > 0 || incomingApps.length > 0);
        if (incomingCustom && incomingDomains.length === 0 && incomingApps.length === 0) {
          return sendJson(res, 400, { error: 'Select at least one website or software/app, or choose All Blocked Sites & Software.' });
        }
        const wasQuickActive = Number(stateCache.config.quickFocusUntil || 0) > now;
        const mergedQuick = mergeLockoutTargets(
          wasQuickActive,
          stateCache.config.quickFocusCustomTargets,
          stateCache.config.quickFocusDomains || [],
          stateCache.config.quickFocusApps || [],
          incomingCustom,
          incomingDomains,
          incomingApps
        );
        const nextLabels = sanitizeAppLabels(body.appLabels, stateCache.config.appLabels);
        // Tightening lockout never needs unlock/OTP, and never shortens an existing timer.
        const nextCfg = {
          ...stateCache.config,
          appLabels: nextLabels,
          quickFocusUntil: Math.max(Number(stateCache.config.quickFocusUntil || 0), proposed),
          quickFocusCustomTargets: mergedQuick.customTargets,
          quickFocusDomains: mergedQuick.domains,
          quickFocusApps: mergedQuick.apps
        };
        persistConfig(nextCfg);
        await runTick();
        return sendJson(res, 200, buildPublicStatus());
      }

      // Additive controls (adding schedules, usage lockouts, blocked domains, blocked apps, and YouTube channels) never require unlock / Partner OTP.
      if (req.method === 'POST' && pathname === '/api/schedules/add') {
        const body = await readJsonBody(req);
        const entry = {
          name: body.name,
          type: body.type === 'date_range' ? 'date_range' : 'weekly',
          startDate: body.startDate || '',
          endDate: body.endDate || '',
          repeatMonthly: Boolean(body.repeatMonthly),
          start: body.start,
          end: body.end,
          days: body.days,
          customTargets: typeof body.customTargets === 'boolean' ? body.customTargets : undefined,
          blockedDomains: Array.isArray(body.blockedDomains) ? body.blockedDomains : [],
          blockedApps: Array.isArray(body.blockedApps) ? body.blockedApps : [],
          enabled: true
        };
        if (isScheduleExpired(entry, nowFn())) {
          return sendJson(res, 400, { error: 'That one-time schedule date and end time have already passed.' });
        }
        const nextCfg = validateConfigUpdate(
          {
            schedules: [...(stateCache.config.schedules || []), entry],
            appLabels: body.appLabels
          },
          stateCache.config
        );
        persistConfig(nextCfg);
        await runTick();
        return sendJson(res, 200, buildPublicStatus());
      }

      if (req.method === 'POST' && pathname === '/api/usage-lockouts/add') {
        const body = await readJsonBody(req);
        const entry = {
          name: body.name,
          scope: body.scope === 'all_browsers' ? 'all_browsers' : 'distracting_sites',
          limitMinutes: body.limitMinutes,
          windowMinutes: body.windowMinutes,
          lockoutMinutes: body.lockoutMinutes,
          activeMode: ['always', 'weekly', 'date_range'].includes(body.activeMode) ? body.activeMode : 'always',
          days: Array.isArray(body.days) ? body.days : [],
          startDate: body.startDate || '',
          endDate: body.endDate || '',
          repeatMonthly: Boolean(body.repeatMonthly),
          customTargets: typeof body.customTargets === 'boolean' ? body.customTargets : undefined,
          blockedDomains: Array.isArray(body.blockedDomains) ? body.blockedDomains : [],
          blockedApps: Array.isArray(body.blockedApps) ? body.blockedApps : [],
          enabled: true
        };
        const nextCfg = validateConfigUpdate(
          {
            usageLockouts: [...(stateCache.config.usageLockouts || []), entry],
            appLabels: body.appLabels
          },
          stateCache.config
        );
        persistConfig(nextCfg);
        await runTick();
        return sendJson(res, 200, buildPublicStatus());
      }

      if (req.method === 'POST' && pathname === '/api/domains/add') {
        const body = await readJsonBody(req);
        const domain = String(body.domain || '').trim();
        if (!domain) return sendJson(res, 400, { error: 'Domain is required' });
        const nextCfg = validateConfigUpdate(
          { blockedDomains: [...(stateCache.config.blockedDomains || []), domain] },
          stateCache.config
        );
        persistConfig(nextCfg);
        await runTick();
        return sendJson(res, 200, buildPublicStatus());
      }

      if (req.method === 'POST' && pathname === '/api/apps/add') {
        const body = await readJsonBody(req);
        const rawExe = String(body.exe || body.app || '').trim();
        if (!rawExe) return sendJson(res, 400, { error: 'Software executable name is required' });
        const validated = sanitizeAppList([rawExe]);
        const cleanExe = validated[0];
        const cleanName = String(body.name || '').trim().slice(0, 120);
        const nextLabels = cleanName ? { [cleanExe]: cleanName } : undefined;
        const nextCfg = validateConfigUpdate(
          {
            blockedApps: [...(stateCache.config.blockedApps || []), cleanExe],
            appLabels: nextLabels
          },
          stateCache.config
        );
        persistConfig(nextCfg);
        await runTick();
        return sendJson(res, 200, buildPublicStatus());
      }

      if (req.method === 'POST' && pathname === '/api/youtube/resolve') {
        const body = await readJsonBody(req);
        const resolved = await resolveYoutubeChannel(body.input);
        return sendJson(res, 200, resolved);
      }

      if (req.method === 'POST' && pathname === '/api/youtube/subscriptions/import-educational') {
        const scanPath = path.join(dataDir, 'subscriptions-scan.json');
        if (!fs.existsSync(scanPath)) {
          return sendJson(res, 400, {
            error: 'No YouTube subscription scan found yet. Click "Scan My YT Subscriptions" in the FocusGuard browser extension first.'
          });
        }
        const scanData = JSON.parse(fs.readFileSync(scanPath, 'utf8'));
        const scanned = Array.isArray(scanData && scanData.channels) ? scanData.channels : [];
        if (scanned.length === 0) {
          return sendJson(res, 400, {
            error: 'Your last YouTube subscription scan was empty. Open YouTube while signed in and click "Scan My YT Subscriptions" in the extension.'
          });
        }
        const matched = scanned.filter((ch) => ch && isEducationalScannedChannel(ch));
        const existing = (stateCache.config.youtube && stateCache.config.youtube.whitelistedChannels) || [];
        const existingKeys = new Set();
        for (const ch of existing) {
          if (ch.id) existingKeys.add(`id:${String(ch.id).toLowerCase()}`);
          if (ch.handle) existingKeys.add(`h:${String(ch.handle).toLowerCase()}`);
        }
        const toAdd = [];
        for (const ch of matched) {
          const id = extractChannelId(ch.id || '') || '';
          const handle = normalizeHandle(ch.handle || '');
          if (!id && !handle) continue;
          if ((id && existingKeys.has(`id:${id.toLowerCase()}`)) || (handle && existingKeys.has(`h:${handle.toLowerCase()}`))) {
            continue;
          }
          if (id) existingKeys.add(`id:${id.toLowerCase()}`);
          if (handle) existingKeys.add(`h:${handle.toLowerCase()}`);
          toAdd.push({ id, handle, name: String(ch.name || handle || id).trim().slice(0, 120) });
        }
        if (toAdd.length > 0) {
          const nextCfg = validateConfigUpdate(
            { youtube: { whitelistedChannels: [...existing, ...toAdd] } },
            stateCache.config
          );
          persistConfig(nextCfg);
          await runTick();
        }
        return sendJson(res, 200, {
          ...buildPublicStatus(),
          totalScanned: scanned.length,
          matchedEducational: matched.length,
          addedCount: toAdd.length
        });
      }

      if (req.method === 'POST' && (pathname === '/api/youtube/whitelist/add' || pathname === '/api/youtube/blocklist/add')) {
        const body = await readJsonBody(req);
        const resolved = body.input
          ? await resolveYoutubeChannel(body.input)
          : { id: body.id || '', handle: body.handle || '', name: body.name || '' };
        if (!resolved.id && !resolved.handle) {
          return sendJson(res, 400, { error: 'Channel URL, @handle, or UC... ID is required' });
        }
        const fieldKey = pathname === '/api/youtube/whitelist/add' ? 'whitelistedChannels' : 'blockedChannels';
        const existing = (stateCache.config.youtube && stateCache.config.youtube[fieldKey]) || [];
        const nextCfg = validateConfigUpdate(
          { youtube: { [fieldKey]: [...existing, resolved] } },
          stateCache.config
        );
        persistConfig(nextCfg);
        await runTick();
        return sendJson(res, 200, { ...buildPublicStatus(), addedChannel: resolved });
      }

      // Removing a channel from the YouTube whitelist only tightens blocking, so it never requires Settings Unlock / Partner OTP.
      if (req.method === 'POST' && pathname === '/api/youtube/whitelist/remove') {
        const body = await readJsonBody(req);
        const targetId = String(body.id || '').trim();
        const targetHandle = normalizeHandle(body.handle || '');
        if (!targetId && !targetHandle) {
          return sendJson(res, 400, { error: 'Channel id or handle is required' });
        }
        const existing = (stateCache.config.youtube && stateCache.config.youtube.whitelistedChannels) || [];
        const kept = existing.filter((ch) => {
          const cid = String((ch && ch.id) || '').trim();
          const chHandle = normalizeHandle((ch && ch.handle) || '');
          if (targetId && cid === targetId) return false;
          if (!targetId && targetHandle && chHandle === targetHandle) return false;
          if (targetHandle && !cid && chHandle === targetHandle) return false;
          return true;
        });
        const nextCfg = validateConfigUpdate(
          { youtube: { whitelistedChannels: kept } },
          stateCache.config
        );
        persistConfig(nextCfg);
        await runTick();
        return sendJson(res, 200, buildPublicStatus());
      }

      if (req.method === 'POST' && pathname === '/api/partner/request-otp') {
        const body = await readJsonBody(req);
        const purpose = String(body.purpose || '').trim();
        const PURPOSE_LABELS = {
          unlock: 'Unlock FocusGuard Settings',
          uninstall: 'UNINSTALL FocusGuard',
          update: 'Update FocusGuard'
        };
        if (!PURPOSE_LABELS[purpose]) {
          return sendJson(res, 400, { error: 'Invalid approval purpose' });
        }
        const p = stateCache.config.partner || {};
        if (!p.enabled || !p.chatId) {
          return sendJson(res, 400, { error: 'Accountability Partner is not enabled' });
        }
        const provider = p.provider === 'email' ? 'email' : 'telegram';
        const providerLabel = providerDisplayName(provider);
        const managed = Boolean(p.managed);
        const secret = loadPartnerSecret(dataDir);
        if ((!managed || provider === 'telegram') && !secret) {
          return sendJson(res, 400, { error: `Partner ${providerLabel} key is missing on disk` });
        }
        const code = otpManager.issue(purpose);
        const ts = new Date(nowFn()).toLocaleString('en-US', {
          year: 'numeric',
          month: 'short',
          day: 'numeric',
          hour: 'numeric',
          minute: '2-digit',
          hour12: true
        });
        const msg =
          `[FocusGuard Approval Code]\n` +
          `Action: ${PURPOSE_LABELS[purpose]}\n` +
          `Code: ${code}\n` +
          `Valid for: 5 minutes\n` +
          `Time: ${ts}\n\n` +
          `Share this 6-digit code only if you approve this request.`;
        try {
          await sendViaProvider(provider, secret, p.chatId, msg, {
            managed,
            kind: 'approval_otp',
            code,
            action: purpose,
            partnerName: p.partnerName || 'Partner',
            emailService: p.emailService || 'smtp',
            senderEmail: p.senderEmail || '',
            subject: `FocusGuard 6-Digit Approval Code (${PURPOSE_LABELS[purpose]})`
          });
        } catch (err) {
          otpManager.records.delete(purpose);
          throw err;
        }
        return sendJson(res, 200, {
          ok: true,
          provider,
          providerLabel,
          sentTo: p.partnerName || 'Partner',
          expiresInSec: 300
        });
      }

      if (req.method === 'POST' && pathname === '/api/partner/emergency-start') {
        const p = stateCache.config.partner || {};
        if (!p.enabled) {
          return sendJson(res, 400, { error: 'Accountability Partner is not enabled' });
        }
        const now = nowFn();
        if (Number(p.emergencyUnlockAt || 0) <= now) {
          const nextCfg = {
            ...stateCache.config,
            partner: { ...p, emergencyUnlockAt: now + EMERGENCY_COOLDOWN_MS }
          };
          persistConfig(nextCfg);
          firePartnerAlert(
            'emergency_start',
            '[FocusGuard URGENT Alert]\n72-hour Emergency Escape was started on this PC.\nIf not cancelled, Master Password unlock will be permitted after 72 hours.',
            true
          );
        }
        return sendJson(res, 200, buildPublicStatus());
      }

      if (req.method === 'POST' && pathname === '/api/partner/emergency-cancel') {
        const p = stateCache.config.partner || {};
        if (!p.enabled) {
          return sendJson(res, 400, { error: 'Accountability Partner is not enabled' });
        }
        if (Number(p.emergencyUnlockAt || 0) > 0) {
          const nextCfg = {
            ...stateCache.config,
            partner: { ...p, emergencyUnlockAt: 0 }
          };
          persistConfig(nextCfg);
          firePartnerAlert(
            'emergency_cancel',
            '[FocusGuard Notice]\nThe 72-hour Emergency Escape countdown was cancelled.',
            true
          );
        }
        return sendJson(res, 200, buildPublicStatus());
      }

      if (req.method === 'POST' && pathname === '/api/auth/login') {
        const now = nowFn();
        if (authRate.lockedUntil > now) {
          const waitSec = Math.ceil((authRate.lockedUntil - now) / 1000);
          return sendJson(res, 429, { error: `Too many attempts. Try again in ${waitSec}s.` });
        }
        const body = await readJsonBody(req);
        const method = verifyProtectedAction('unlock', String(body.password || ''));
        if (!method) {
          authRate.failures += 1;
          if (authRate.failures >= 5) {
            const backoff = Math.min(300_000, 30_000 * Math.pow(2, authRate.failures - 5));
            authRate.lockedUntil = now + backoff;
          }
          const p = stateCache.config.partner || {};
          const pLabel = providerDisplayName(p.provider === 'email' ? 'email' : 'telegram');
          const msg = p.enabled
            ? `Accountability Partner lock is active. Request a 6-digit ${pLabel} code from your partner.`
            : 'Incorrect Master Password';
          return sendJson(res, 401, { error: msg });
        }
        authRate.failures = 0;
        authRate.lockedUntil = 0;
        const token = crypto.randomBytes(32).toString('hex');
        sessions.set(token, now + SESSION_TTL_MS);
        return sendJson(res, 200, { token, method, expiresInMs: SESSION_TTL_MS });
      }

      if (req.method === 'POST' && pathname === '/api/auth/logout') {
        const tok = verifyAuth(req);
        if (tok) sessions.delete(tok);
        return sendJson(res, 200, { ok: true });
      }

      if (req.method === 'GET' && pathname === '/api/maintenance/check-update') {
        let gh = {
          currentVersion: APP_VERSION,
          latestVersion: '',
          updateAvailable: false,
          downloadUrl: '',
          releasePageUrl: 'https://github.com/Mahbubulhuq123/focusguard/releases/latest',
          checkedFrom: 'github'
        };
        let ghErr = '';
        try {
          gh = await checkUpdateFn(APP_VERSION);
        } catch (err) {
          ghErr = err && err.message ? err.message : 'GitHub check failed';
        }
        const localSourceVersion = getLocalSourceVersion(dataDir);
        const localUpdateAvailable = Boolean(localSourceVersion) && compareSemver(localSourceVersion, APP_VERSION) > 0;
        const ghUpdateAvailable = Boolean(gh && gh.updateAvailable && gh.downloadUrl);
        const pendingAsset = !ghUpdateAvailable && Boolean(gh && gh.latestVersion) && compareSemver(gh.latestVersion, APP_VERSION) > 0 && !gh.downloadUrl;
        if (!ghUpdateAvailable && !localUpdateAvailable && !pendingAsset && ghErr) {
          return sendJson(res, 502, { error: `Could not check GitHub Releases: ${ghErr}` });
        }
        const updateAvailable = ghUpdateAvailable || localUpdateAvailable;
        const preferLocal = localUpdateAvailable && (!ghUpdateAvailable || compareSemver(localSourceVersion, gh.latestVersion) > 0);
        const recommendedMode = preferLocal ? 'local' : (ghUpdateAvailable ? 'github' : 'none');
        const latestVersion = preferLocal
          ? `v${localSourceVersion}`
          : (ghUpdateAvailable ? String(gh.latestVersion || '') : String((gh && gh.latestVersion) || `v${APP_VERSION}`));
        return sendJson(res, 200, {
          ok: true,
          currentVersion: APP_VERSION,
          latestVersion,
          updateAvailable,
          pendingAsset,
          recommendedMode,
          downloadUrl: recommendedMode === 'github' ? String(gh.downloadUrl || '') : '',
          releasePageUrl: String((gh && gh.releasePageUrl) || 'https://github.com/Mahbubulhuq123/focusguard/releases/latest'),
          localSourceAvailable: Boolean(localSourceVersion),
          localSourceVersion
        });
      }

      if (req.method === 'POST' && pathname === '/api/maintenance/self-update') {
        if (!verifyHeartbeatToken(req)) {
          return sendJson(res, 401, { error: 'Valid local FocusGuard token required for self-update' });
        }
        const body = await readJsonBody(req);
        const mode = String(body.mode || 'auto').trim();
        const downloadUrl = String(body.downloadUrl || '').trim();
        try {
          const result = performSelfUpdate(dataDir, { dryRun, mode, downloadUrl, nowMs: nowFn() });
          return sendJson(res, 200, { ok: true, ...result });
        } catch (err) {
          if (err && err.statusCode === 409) {
            return sendJson(res, 409, { error: err.message });
          }
          throw err;
        }
      }

      if (req.method === 'POST' && pathname === '/api/maintenance/prepare-update') {
        const body = await readJsonBody(req);
        // Software updates never require Accountability Partner OTP: authorize via local token.json OR Master Password.
        let method = null;
        if (verifyHeartbeatToken(req)) {
          method = 'local_token';
        } else {
          method = verifyMasterPassword(String(body.password || '')) ||
            verifyProtectedAction('update', String(body.password || ''));
        }
        if (!method) {
          return sendJson(res, 401, { error: 'Valid local FocusGuard token or Master Password required to update' });
        }
        const result = prepareUpdate(dataDir, { dryRun });
        return sendJson(res, 200, {
          ok: true,
          method,
          shieldLocked: Boolean(stateCache.config.shieldLocked),
          ...result
        });
      }

      // Uninstall authenticates directly with Partner OTP (when enabled) or Master Password.
      // When Uninstall Protection is OFF (default on fresh installs), uninstalling is allowed immediately.
      if (req.method === 'POST' && pathname === '/api/uninstall') {
        const body = await readJsonBody(req);
        let method = 'unprotected';
        if (stateCache.config.uninstallProtectionEnabled) {
          method = verifyProtectedAction('uninstall', String(body.password || ''));
          if (!method) {
            const p = stateCache.config.partner || {};
            const pLabel = providerDisplayName(p.provider === 'email' ? 'email' : 'telegram');
            const msg = p.enabled
              ? `Partner 6-digit ${pLabel} approval code required to uninstall`
              : 'Valid Master Password required to uninstall';
            return sendJson(res, 401, { error: msg });
          }
          firePartnerAlert(
            'uninstall',
            '[FocusGuard Alert]\nFocusGuard uninstall was authorized and started on this PC.',
            true
          );
        }
        const result = performUninstall(dataDir, { dryRun });
        return sendJson(res, 200, { ok: true, method, ...result });
      }

      // All remaining /api/* routes require an active unlocked session whenever Uninstall Protection is ON.
      const sessionToken = stateCache.config.uninstallProtectionEnabled ? verifyAuth(req) : 'unprotected';
      if (!sessionToken) {
        return sendJson(res, 401, { error: 'Settings unlock required' });
      }

      if (req.method === 'POST' && pathname === '/api/protection/enable') {
        const body = await readJsonBody(req);
        const rawPass = String(body.password || '');
        let nextPassHash = String(stateCache.config.passwordHash || '');
        if (rawPass.length > 0) {
          if (rawPass.length < 8) {
            return sendJson(res, 400, { error: 'Master Password must be at least 8 characters.' });
          }
          nextPassHash = hashSecret(rawPass);
        } else if (!nextPassHash) {
          return sendJson(res, 400, { error: 'Set a Master Password (min 8 characters) to enable Master Password protection.' });
        }
        const oldPartner = stateCache.config.partner || {};
        const nextCfg = {
          ...stateCache.config,
          setupCompleted: true,
          uninstallProtectionEnabled: true,
          passwordHash: nextPassHash,
          partner: {
            enabled: false,
            managed: false,
            relayUrl: String(oldPartner.relayUrl || ''),
            provider: 'password',
            emailService: 'resend',
            partnerName: '',
            chatId: '',
            senderEmail: '',
            alertsEnabled: true,
            emergencyUnlockAt: 0
          }
        };
        persistConfig(nextCfg);
        deletePartnerSecret(dataDir);
        sessions.clear();
        return sendJson(res, 200, buildPublicStatus());
      }

      if (req.method === 'POST' && pathname === '/api/protection/disable') {
        const oldPartner = stateCache.config.partner || {};
        const oldProvider = oldPartner.provider === 'email' ? 'email' : 'telegram';
        const oldManaged = Boolean(oldPartner.managed);
        const oldEmailService = oldPartner.emailService || 'smtp';
        const oldSecret = loadPartnerSecret(dataDir);
        const oldChatId = oldPartner.chatId || '';
        const oldSender = oldPartner.senderEmail || '';
        const nextCfg = {
          ...stateCache.config,
          setupCompleted: true,
          uninstallProtectionEnabled: false,
          shieldLocked: false,
          partner: {
            enabled: false,
            managed: false,
            relayUrl: String(oldPartner.relayUrl || ''),
            provider: 'password',
            emailService: 'resend',
            partnerName: '',
            chatId: '',
            senderEmail: '',
            alertsEnabled: true,
            emergencyUnlockAt: 0
          }
        };
        persistConfig(nextCfg);
        deletePartnerSecret(dataDir);
        if (!dryRun) {
          clearBrowserPolicies();
          restoreAclsAndService(dataDir);
        }
        if (oldPartner.enabled && oldChatId && (oldSecret || (oldManaged && oldProvider === 'email'))) {
          Promise.resolve(
            sendViaProvider(
              oldProvider,
              oldSecret,
              oldChatId,
              '[FocusGuard Notice]\nUninstall Protection was turned OFF on this PC.',
              {
                managed: oldManaged,
                kind: 'alert',
                action: 'disabled',
                partnerName: oldPartner.partnerName || 'Partner',
                emailService: oldEmailService,
                senderEmail: oldSender,
                subject: 'FocusGuard Uninstall Protection Turned OFF'
              }
            )
          ).catch(() => {});
        }
        return sendJson(res, 200, buildPublicStatus());
      }

      if (req.method === 'POST' && pathname === '/api/setup/complete') {
        const nextCfg = { ...stateCache.config, setupCompleted: true };
        persistConfig(nextCfg);
        return sendJson(res, 200, buildPublicStatus());
      }

      if (req.method === 'POST' && pathname === '/api/partner/relay/telegram-start') {
        const rUrl = getEffectiveRelayUrl();
        if (!rUrl) {
          return sendJson(res, 400, { error: 'Zero-setup FocusGuard Relay URL is not configured yet.' });
        }
        const started = await relayClient.startTelegramPair(rUrl);
        return sendJson(res, 200, started);
      }

      if (req.method === 'POST' && pathname === '/api/partner/relay/telegram-status') {
        const rUrl = getEffectiveRelayUrl();
        if (!rUrl) {
          return sendJson(res, 400, { error: 'Zero-setup FocusGuard Relay URL is not configured yet.' });
        }
        const body = await readJsonBody(req);
        const result = await relayClient.checkTelegramPair(rUrl, body.code);
        return sendJson(res, 200, result);
      }

      if (req.method === 'POST' && pathname === '/api/partner/detect-chat') {
        const body = await readJsonBody(req);
        const botToken = validateBotToken(body.botToken);
        const detected = await telegramDetector(botToken);
        return sendJson(res, 200, detected);
      }

      if (req.method === 'POST' && pathname === '/api/partner/setup-start') {
        const body = await readJsonBody(req);
        const provider = body.provider === 'email' ? 'email' : 'telegram';
        const managed = Boolean(body.managed);
        const providerLabel = providerDisplayName(provider);
        const partnerName = String(body.partnerName || '').trim().slice(0, 60) || 'Partner';

        let secret = '';
        let chatId = '';
        let senderEmail = '';
        let emailService = managed ? 'managed' : 'resend';

        if (managed) {
          const rUrl = getEffectiveRelayUrl();
          if (!rUrl) {
            return sendJson(res, 400, { error: 'Zero-setup FocusGuard Relay is not configured yet. Deploy relay/ to Cloudflare or use Advanced custom mode.' });
          }
          if (provider === 'email') {
            chatId = validateEmail(body.email || body.chatId);
          } else {
            chatId = validateChatId(body.chatId);
            secret = validatePartnerToken(body.partnerToken);
          }
        } else if (provider === 'email') {
          emailService = ['resend', 'brevo', 'smtp'].includes(body.emailService) ? body.emailService : 'resend';
          chatId = validateEmail(body.email || body.chatId);
          const rawSender = String(body.senderEmail || '').trim();
          const rawKey = body.appPassword || body.apiKey || body.botToken;
          if (emailService === 'resend') {
            secret = validateResendKey(rawKey);
            senderEmail = rawSender ? validateEmail(rawSender) : '';
          } else if (emailService === 'brevo') {
            secret = validateBrevoKey(rawKey);
            senderEmail = rawSender ? validateEmail(rawSender) : chatId;
          } else {
            secret = validateEmailAppPassword(rawKey);
            senderEmail = rawSender ? validateEmail(rawSender) : chatId;
          }
        } else {
          secret = validateBotToken(body.botToken);
          chatId = validateChatId(body.chatId);
        }

        const code = otpManager.issue('setup', { provider, managed, emailService, secret, chatId, senderEmail, partnerName });
        const msg =
          `[FocusGuard Partner Setup]\n` +
          `Verification Code: ${code}\n` +
          `Valid for: 5 minutes\n\n` +
          `Share this 6-digit code to activate ${providerLabel} Accountability Partner Lock for ${partnerName}.`;
        try {
          await sendViaProvider(provider, secret, chatId, msg, {
            managed,
            kind: 'setup_otp',
            code,
            action: 'setup',
            partnerName,
            emailService,
            senderEmail,
            subject: 'FocusGuard Partner Setup Verification Code'
          });
        } catch (err) {
          otpManager.records.delete('setup');
          throw err;
        }
        return sendJson(res, 200, { ok: true, provider, managed, emailService, providerLabel, sentTo: partnerName, expiresInSec: 300 });
      }

      if (req.method === 'POST' && pathname === '/api/partner/setup-confirm') {
        const body = await readJsonBody(req);
        const check = otpManager.verify('setup', body.code);
        if (!check.ok || !check.extraData) {
          return sendJson(res, 400, { error: check.error || 'Verification failed' });
        }
        const { provider, managed, emailService, secret, chatId, senderEmail, partnerName } = check.extraData;
        const cleanProvider = provider === 'email' ? 'email' : 'telegram';
        const isManaged = Boolean(managed);
        const cleanEmailService = isManaged
          ? 'managed'
          : (['resend', 'brevo', 'smtp'].includes(emailService) ? emailService : 'resend');
        const providerLabel = providerDisplayName(cleanProvider);
        const savedPath = savePartnerSecret(dataDir, secret, cleanProvider, cleanEmailService, isManaged);
        if (!dryRun && savedPath) {
          lockPartnerKey(dataDir);
        }
        const nextCfg = {
          ...stateCache.config,
          setupCompleted: true,
          uninstallProtectionEnabled: true,
          partner: {
            enabled: true,
            managed: isManaged,
            relayUrl: stateCache.config.partner ? String(stateCache.config.partner.relayUrl || '') : '',
            provider: cleanProvider,
            emailService: cleanEmailService,
            partnerName,
            chatId,
            senderEmail: cleanProvider === 'email' && !isManaged ? (senderEmail || '') : '',
            alertsEnabled: true,
            emergencyUnlockAt: 0
          }
        };
        persistConfig(nextCfg);
        firePartnerAlert(
          'setup_complete',
          `[FocusGuard Activated]\n${providerLabel} Accountability Partner Lock is now active (${partnerName}).\nRemoving schedules/sites/channels, unlocking settings, or uninstalling FocusGuard now requires a 6-digit code sent here.`,
          true
        );
        return sendJson(res, 200, buildPublicStatus());
      }

      if (req.method === 'POST' && pathname === '/api/partner/disable') {
        if (!stateCache.config.passwordHash) {
          return sendJson(res, 400, { error: 'No Master Password set yet. Open the Master Password tab to set one first.' });
        }
        const oldPartner = stateCache.config.partner || {};
        const oldProvider = oldPartner.provider === 'email' ? 'email' : 'telegram';
        const oldManaged = Boolean(oldPartner.managed);
        const oldEmailService = oldPartner.emailService || 'smtp';
        const oldSecret = loadPartnerSecret(dataDir);
        const oldChatId = oldPartner.chatId || '';
        const oldSender = oldPartner.senderEmail || '';
        const nextCfg = {
          ...stateCache.config,
          setupCompleted: true,
          uninstallProtectionEnabled: true,
          partner: {
            enabled: false,
            managed: false,
            relayUrl: String(oldPartner.relayUrl || ''),
            provider: 'password',
            emailService: 'resend',
            partnerName: '',
            chatId: '',
            senderEmail: '',
            alertsEnabled: true,
            emergencyUnlockAt: 0
          }
        };
        persistConfig(nextCfg);
        deletePartnerSecret(dataDir);
        if (oldChatId && (oldSecret || (oldManaged && oldProvider === 'email'))) {
          Promise.resolve(
            sendViaProvider(
              oldProvider,
              oldSecret,
              oldChatId,
              '[FocusGuard Notice]\nAccountability Partner Lock was switched back to Master Password mode.',
              {
                managed: oldManaged,
                kind: 'alert',
                action: 'disabled',
                partnerName: oldPartner.partnerName || 'Partner',
                emailService: oldEmailService,
                senderEmail: oldSender,
                subject: 'FocusGuard Protection Mode Changed'
              }
            )
          ).catch(() => {});
        }
        return sendJson(res, 200, buildPublicStatus());
      }

      if (req.method === 'PUT' && pathname === '/api/config') {
        const body = await readJsonBody(req);
        const nextCfg = validateConfigUpdate(body, stateCache.config);
        persistConfig(nextCfg);
        await runTick();
        return sendJson(res, 200, buildPublicStatus());
      }

      if (req.method === 'POST' && pathname === '/api/shield/lock') {
        const nextCfg = { ...stateCache.config, shieldLocked: true, extensionsUnlockUntil: 0 };
        persistConfig(nextCfg);
        if (!dryRun) {
          applyBrowserPolicies({ shieldLocked: true, extensionsUnlocked: false });
          hardenAclsAndService(dataDir);
        }
        await runTick();
        return sendJson(res, 200, buildPublicStatus());
      }

      if (req.method === 'POST' && pathname === '/api/shield/unlock-extensions') {
        const nextCfg = {
          ...stateCache.config,
          extensionsUnlockUntil: nowFn() + EXTENSIONS_UNLOCK_MS
        };
        persistConfig(nextCfg);
        if (!dryRun && nextCfg.shieldLocked) {
          applyBrowserPolicies({ shieldLocked: true, extensionsUnlocked: true });
        }
        await runTick();
        return sendJson(res, 200, buildPublicStatus());
      }

      if (req.method === 'POST' && pathname === '/api/focus/stop') {
        const nextCfg = {
          ...stateCache.config,
          quickFocusUntil: 0,
          quickFocusCustomTargets: false,
          quickFocusDomains: [],
          quickFocusApps: [],
          usageLockoutUntil: 0,
          usageLockoutName: '',
          usageLockoutCustomTargets: false,
          usageLockoutDomains: [],
          usageLockoutApps: []
        };
        persistConfig(nextCfg);
        await runTick();
        return sendJson(res, 200, buildPublicStatus());
      }

      if (req.method === 'POST' && pathname === '/api/clock/clear') {
        clockGuard.clearTamper();
        await runTick();
        return sendJson(res, 200, buildPublicStatus());
      }

      if (req.method === 'POST' && pathname === '/api/auth/change-password') {
        const body = await readJsonBody(req);
        const curOk = verifyMasterPassword(String(body.currentPassword || ''));
        if (!curOk) {
          return sendJson(res, 401, { error: 'Current Master Password is incorrect' });
        }
        const nextPass = String(body.newPassword || '');
        if (nextPass.length < 8) {
          return sendJson(res, 400, { error: 'New password must be at least 8 characters' });
        }
        const nextCfg = { ...stateCache.config, passwordHash: hashSecret(nextPass) };
        persistConfig(nextCfg);
        return sendJson(res, 200, { ok: true });
      }

      return sendJson(res, 404, { error: 'Endpoint not found' });
    } catch (err) {
      return sendJson(res, 400, { error: err.message || 'Bad request' });
    }
  });

  let timer = null;
  let appTimer = null;
  async function start() {
    await new Promise((resolve, reject) => {
      server.once('error', reject);
      server.listen(port, '127.0.0.1', () => {
        server.removeListener('error', reject);
        resolve();
      });
    });
    // Clear any stale graceful-exit flag from a completed update or restart.
    if (!dryRun) {
      try { fs.unlinkSync(path.join(dataDir, 'graceful-exit.flag')); } catch { /* ignore */ }
    }
    // Self-heal browser policies and NTFS/SCM ACLs after updates or reboots.
    if (!dryRun && stateCache.config.shieldLocked) {
      applyBrowserPolicies({
        shieldLocked: true,
        extensionsUnlocked: Number(stateCache.config.extensionsUnlockUntil || 0) > nowFn()
      });
      hardenAclsAndService(dataDir);
    }
    await runTick();
    if (!dryRun) {
      timer = setInterval(() => {
        reloadFromDisk();
        runTick().catch(() => {});
      }, 5000);
      timer.unref();
      appTimer = setInterval(() => {
        enforcer.enforceAppsOnly(getScheduleState()).catch(() => {});
      }, 2000);
      appTimer.unref();
    }
    return server;
  }

  function stop() {
    if (timer) clearInterval(timer);
    if (appTimer) clearInterval(appTimer);
    return new Promise((resolve) => server.close(() => resolve()));
  }

  return { server, start, stop, enforcer, clockGuard, usageTracker };
}

if (require.main === module) {
  const app = createServer();
  app.start().then(() => {
    const addr = app.server.address();
    console.log(`FocusGuard daemon listening on http://127.0.0.1:${addr.port}`);
  }).catch((err) => {
    console.error('FocusGuard daemon failed to start:', err.message);
    process.exit(1);
  });
}

module.exports = { createServer, resolveYoutubeChannel };
