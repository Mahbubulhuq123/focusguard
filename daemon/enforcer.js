'use strict';

const fs = require('node:fs');
const path = require('node:path');
const { execFile, execFileSync, spawn } = require('node:child_process');
const { applyHostsContent, YOUTUBE_DOMAINS } = require('./hosts');
const { domainMatchesList } = require('./usage');

const DEFAULT_HOSTS_PATH = 'C:\\Windows\\System32\\drivers\\etc\\hosts';
const HEARTBEAT_TIMEOUT_MS = 45_000;

const BROWSER_PROCESSES = {
  chrome: 'chrome.exe',
  brave: 'brave.exe',
  edge: 'msedge.exe'
};

const BROWSER_POLICY_CONFIG = {
  chrome: {
    regPath: 'HKLM\\SOFTWARE\\Policies\\Google\\Chrome',
    urlBlocklist: [
      'chrome://extensions',
      'chrome://extensions/*',
      'chrome://settings/security'
    ]
  },
  brave: {
    regPath: 'HKLM\\SOFTWARE\\Policies\\BraveSoftware\\Brave',
    urlBlocklist: [
      'brave://extensions',
      'brave://extensions/*',
      'chrome://extensions',
      'chrome://extensions/*',
      'brave://settings/security',
      'chrome://settings/security'
    ]
  },
  edge: {
    regPath: 'HKLM\\SOFTWARE\\Policies\\Microsoft\\Edge',
    urlBlocklist: [
      'edge://extensions',
      'edge://extensions/*',
      'chrome://extensions',
      'chrome://extensions/*',
      'edge://settings/privacy'
    ]
  }
};

function runSilent(cmd, args) {
  try {
    execFileSync(cmd, args, { windowsHide: true, stdio: 'ignore', timeout: 8000 });
    return true;
  } catch {
    return false;
  }
}

function getRunningBrowsers() {
  return new Promise((resolve) => {
    execFile('tasklist.exe', ['/FO', 'CSV', '/NH'], { windowsHide: true, timeout: 4000 }, (err, stdout) => {
      if (err || !stdout) return resolve([]);
      const lower = stdout.toLowerCase();
      const running = [];
      for (const [key, exe] of Object.entries(BROWSER_PROCESSES)) {
        if (lower.includes(`"${exe}"`)) running.push(key);
      }
      resolve(running);
    });
  });
}

function syncHostsFile(domains, hostsPath = DEFAULT_HOSTS_PATH) {
  let existing = '';
  try {
    existing = fs.readFileSync(hostsPath, 'utf8');
  } catch {
    existing = '';
  }
  const next = applyHostsContent(existing, domains);
  if (next === existing) return false;

  // Clear read-only attribute before editing, restore if blocking is active.
  runSilent('attrib.exe', ['-R', hostsPath]);
  fs.writeFileSync(hostsPath, next, 'utf8');
  if (domains && domains.length > 0) {
    runSilent('attrib.exe', ['+R', hostsPath]);
  }
  runSilent('ipconfig.exe', ['/flushdns']);
  return true;
}

function applyBrowserPolicies({ shieldLocked, extensionsUnlocked }) {
  if (!shieldLocked) return;
  for (const { regPath, urlBlocklist } of Object.values(BROWSER_POLICY_CONFIG)) {
    runSilent('reg.exe', ['add', regPath, '/v', 'DnsOverHttpsMode', '/t', 'REG_SZ', '/d', 'off', '/f']);
    runSilent('reg.exe', ['add', regPath, '/v', 'IncognitoModeAvailability', '/t', 'REG_DWORD', '/d', '1', '/f']);
    runSilent('reg.exe', ['add', regPath, '/v', 'BrowserGuestModeEnabled', '/t', 'REG_DWORD', '/d', '0', '/f']);

    const listKey = `${regPath}\\URLBlocklist`;
    if (extensionsUnlocked) {
      runSilent('reg.exe', ['delete', listKey, '/f']);
    } else {
      urlBlocklist.forEach((pattern, idx) => {
        runSilent('reg.exe', ['add', listKey, '/v', String(idx + 1), '/t', 'REG_SZ', '/d', pattern, '/f']);
      });
    }
  }
}

function clearBrowserPolicies() {
  for (const { regPath } of Object.values(BROWSER_POLICY_CONFIG)) {
    runSilent('reg.exe', ['delete', regPath, '/v', 'DnsOverHttpsMode', '/f']);
    runSilent('reg.exe', ['delete', regPath, '/v', 'IncognitoModeAvailability', '/f']);
    runSilent('reg.exe', ['delete', regPath, '/v', 'BrowserGuestModeEnabled', '/f']);
    runSilent('reg.exe', ['delete', `${regPath}\\URLBlocklist`, '/f']);
  }
}

function resetChildrenAcls(dataDir, skipNames = []) {
  const skip = new Set(skipNames.map((n) => n.toLowerCase()));
  let entries = [];
  try {
    entries = fs.readdirSync(dataDir);
  } catch {
    return;
  }
  for (const entry of entries) {
    if (skip.has(entry.toLowerCase())) continue;
    runSilent('icacls.exe', [path.join(dataDir, entry), '/reset', '/T', '/C']);
  }
}

function lockSystemOnlyFile(filePath) {
  if (fs.existsSync(filePath)) {
    runSilent('icacls.exe', [
      filePath,
      '/inheritance:r',
      '/grant:r', 'NT AUTHORITY\\SYSTEM:F'
    ]);
  }
}

function lockPartnerKey(dataDir) {
  lockSystemOnlyFile(path.join(dataDir, 'partner.key'));
}

function hardenAclsAndService(dataDir) {
  // Apply directory-only (OI)(CI) ACEs to dataDir WITHOUT /T, then inherit onto children via /reset.
  runSilent('icacls.exe', [
    dataDir,
    '/inheritance:r',
    '/grant:r', 'NT AUTHORITY\\SYSTEM:(OI)(CI)F',
    '/grant:r', 'BUILTIN\\Administrators:(OI)(CI)RX',
    '/grant:r', 'BUILTIN\\Users:(OI)(CI)RX'
  ]);
  resetChildrenAcls(dataDir, ['secret.key', 'partner.key']);
  // Restrict secret.key and partner.key exclusively to SYSTEM (file-only ACE, no (OI)(CI)).
  lockSystemOnlyFile(path.join(dataDir, 'secret.key'));
  lockPartnerKey(dataDir);
  // Harden FocusGuardService SCM DACL: only SYSTEM can stop, delete, or reconfigure it.
  runSilent('sc.exe', [
    'sdset',
    'FocusGuardService',
    'D:(A;;CCDCLCSWRPWPDTLOCRSDRCWDWO;;;SY)(A;;CCLCSWLOCRRC;;;BA)(A;;CCLCSWLOCRRC;;;AU)'
  ]);
}

function restoreAclsAndService(dataDir) {
  runSilent('sc.exe', [
    'sdset',
    'FocusGuardService',
    'D:(A;;CCLCSWRPWPDTLOCRRC;;;SY)(A;;CCDCLCSWRPWPDTLOCRSDRCWDWO;;;BA)(A;;CCLCSWLOCRRC;;;AU)'
  ]);
  runSilent('icacls.exe', [
    dataDir,
    '/inheritance:e',
    '/grant:r', 'NT AUTHORITY\\SYSTEM:(OI)(CI)F',
    '/grant:r', 'BUILTIN\\Administrators:(OI)(CI)F'
  ]);
  resetChildrenAcls(dataDir);
}

function resolveTrustedSourceDir(dataDir) {
  const ptrPath = path.join(dataDir, 'source-path.txt');
  if (!fs.existsSync(ptrPath)) return '';
  try {
    const raw = fs.readFileSync(ptrPath, 'utf8').trim();
    if (!raw || !path.isAbsolute(raw)) return '';
    const pkgPath = path.join(raw, 'package.json');
    const updPath = path.join(raw, 'scripts', 'update.ps1');
    if (!fs.existsSync(pkgPath) || !fs.existsSync(updPath)) return '';
    return raw;
  } catch {
    return '';
  }
}

function performSelfUpdate(dataDir, { dryRun = false } = {}) {
  const sourceDir = resolveTrustedSourceDir(dataDir);
  if (!sourceDir) {
    throw new Error('Source folder not configured yet. Run Update-FocusGuard.cmd once to enable one-click in-app updates.');
  }
  if (dryRun) return { started: true, dryRun: true, sourceDir };

  const lockPath = path.join(dataDir, 'updating.lock');
  const logPath = path.join(dataDir, 'update.log');
  const runnerPath = path.join(dataDir, 'run-self-update.cmd');
  const scriptPath = path.join(sourceDir, 'scripts', 'update.ps1');
  const psExe = 'C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe';

  fs.writeFileSync(lockPath, String(Date.now()), 'utf8');
  fs.writeFileSync(logPath, `[${new Date().toISOString()}] Self-update triggered from ${sourceDir}\r\n`, 'utf8');

  const cmdLines = [
    '@echo off',
    `"${psExe}" -NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -File "${scriptPath}" -Silent -NoLaunchApp >> "${logPath}" 2>&1`,
    `if exist "${lockPath}" del /f /q "${lockPath}"`,
    'schtasks.exe /Delete /TN FocusGuardSelfUpdate /F >nul 2>&1'
  ].join('\r\n') + '\r\n';
  fs.writeFileSync(runnerPath, cmdLines, 'ascii');

  // Run via Task Scheduler (SYSTEM, independent of FocusGuardService's process tree & PowerShell ConsoleHost detached-stdio bug).
  const created = runSilent('schtasks.exe', [
    '/Create', '/TN', 'FocusGuardSelfUpdate',
    '/SC', 'ONCE', '/ST', '00:00',
    '/RU', 'SYSTEM', '/RL', 'HIGHEST',
    '/TR', runnerPath, '/F'
  ]);
  const started = created && runSilent('schtasks.exe', ['/Run', '/TN', 'FocusGuardSelfUpdate']);
  if (!started) {
    try { fs.unlinkSync(lockPath); } catch { /* ignore */ }
    throw new Error('Could not launch FocusGuardSelfUpdate background task.');
  }
  return { started: true, sourceDir };
}

function prepareUpdate(dataDir, { dryRun = false } = {}) {
  if (dryRun) return { prepared: true, dryRun: true };
  // Pause watchdog so it does not restart the service mid-update, then unlock ACLs & stop service.
  runSilent('schtasks.exe', ['/Change', '/TN', 'FocusGuardWatchdog', '/DISABLE']);
  restoreAclsAndService(dataDir);

  const stopCmd = 'timeout /t 1 /nobreak >nul & sc stop FocusGuardService >nul 2>&1';
  const child = spawn('cmd.exe', ['/c', stopCmd], {
    detached: true,
    stdio: 'ignore',
    windowsHide: true
  });
  child.unref();
  return { prepared: true };
}

function performUninstall(dataDir, { dryRun = false, hostsPath = DEFAULT_HOSTS_PATH } = {}) {
  if (dryRun) return { scheduled: true, dryRun: true };
  syncHostsFile([], hostsPath);
  clearBrowserPolicies();
  runSilent('schtasks.exe', ['/Delete', '/TN', 'FocusGuardWatchdog', '/F']);
  runSilent('reg.exe', ['delete', 'HKLM\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\FocusGuard', '/f']);
  runSilent('reg.exe', ['delete', 'HKLM\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\Run', '/v', 'FocusGuardApp', '/f']);
  restoreAclsAndService(dataDir);

  // Detached cleanup runs after HTTP response flushes so service stops & removes cleanly.
  const safeDir = dataDir.replace(/"/g, '');
  const startMenuDir = 'C:\\ProgramData\\Microsoft\\Windows\\Start Menu\\Programs\\FocusGuard';
  const desktopLnk = 'C:\\Users\\Public\\Desktop\\FocusGuard.lnk';
  const cleanupCmd = [
    'timeout /t 2 /nobreak >nul',
    'taskkill /F /IM FocusGuardApp.exe >nul 2>&1',
    'sc stop FocusGuardService >nul 2>&1',
    'timeout /t 2 /nobreak >nul',
    'sc delete FocusGuardService >nul 2>&1',
    `del /f /q "${desktopLnk}" >nul 2>&1`,
    `rmdir /s /q "${startMenuDir}" >nul 2>&1`,
    `rmdir /s /q "${safeDir}" >nul 2>&1`
  ].join(' & ');

  const child = spawn('cmd.exe', ['/c', cleanupCmd], {
    detached: true,
    stdio: 'ignore',
    windowsHide: true
  });
  child.unref();
  return { scheduled: true };
}

class Enforcer {
  constructor({ dataDir, hostsPath = DEFAULT_HOSTS_PATH, dryRun = false, nowFn = () => Date.now() } = {}) {
    this.dataDir = dataDir;
    this.hostsPath = hostsPath;
    this.dryRun = dryRun;
    this.nowFn = nowFn;
    this.heartbeats = { brave: 0, edge: 0, chrome: 0 };
    this.browserActivity = { brave: null, edge: null, chrome: null };
    this.runningBrowsers = [];
    this.missingHeartbeatBrowsers = [];
    this.lastPolicyKey = '';
  }

  recordHeartbeat(browser, meta = {}) {
    const b = String(browser || '').toLowerCase();
    if (Object.prototype.hasOwnProperty.call(this.heartbeats, b)) {
      const now = this.nowFn();
      this.heartbeats[b] = now;
      this.browserActivity[b] = {
        at: now,
        activeDomain: String(meta.activeDomain || '').trim().toLowerCase().slice(0, 253),
        focused: meta.browserFocused !== false
      };
    }
  }

  getActiveUsageSignals(blockedDomains = []) {
    const now = this.nowFn();
    let anyBrowserActive = false;
    let distractingActive = false;
    let activeDomain = '';
    let hadFreshActivity = false;

    for (const b of Object.keys(this.browserActivity)) {
      const act = this.browserActivity[b];
      if (!act || (now - act.at) > HEARTBEAT_TIMEOUT_MS) continue;
      hadFreshActivity = true;
      if (act.focused) {
        anyBrowserActive = true;
        if (act.activeDomain) {
          activeDomain = act.activeDomain;
          if (domainMatchesList(act.activeDomain, blockedDomains)) {
            distractingActive = true;
          }
        }
      }
    }

    if (!hadFreshActivity && this.runningBrowsers.length > 0) {
      anyBrowserActive = true;
    }

    return { anyBrowserActive, distractingActive, activeDomain };
  }

  getHeartbeatSnapshot() {
    const now = this.nowFn();
    const out = {};
    for (const [b, ts] of Object.entries(this.heartbeats)) {
      out[b] = {
        lastSeenMs: ts,
        online: ts > 0 && (now - ts) <= HEARTBEAT_TIMEOUT_MS,
        running: this.runningBrowsers.includes(b)
      };
    }
    return out;
  }

  async tick(config, scheduleState) {
    const now = this.nowFn();
    this.runningBrowsers = this.dryRun ? [] : await getRunningBrowsers();

    const missing = [];
    if (scheduleState.active) {
      for (const b of this.runningBrowsers) {
        const last = this.heartbeats[b] || 0;
        if (last === 0 || (now - last) > HEARTBEAT_TIMEOUT_MS) {
          missing.push(b);
        }
      }
    }
    this.missingHeartbeatBrowsers = missing;

    const effectiveDomains = scheduleState.active
      ? [...(config?.blockedDomains || []), ...(missing.length > 0 ? YOUTUBE_DOMAINS : [])]
      : [];

    if (!this.dryRun) {
      syncHostsFile(effectiveDomains, this.hostsPath);

      const shieldLocked = Boolean(config?.shieldLocked);
      const extensionsUnlocked = Number(config?.extensionsUnlockUntil || 0) > now;
      const policyKey = `${shieldLocked}:${extensionsUnlocked}`;
      // Re-apply periodically or on state transitions so manual reg edits cannot persist.
      if (shieldLocked && policyKey !== this.lastPolicyKey) {
        applyBrowserPolicies({ shieldLocked, extensionsUnlocked });
        this.lastPolicyKey = policyKey;
      } else if (shieldLocked) {
        applyBrowserPolicies({ shieldLocked, extensionsUnlocked });
      }
    }

    return {
      effectiveDomains,
      missingHeartbeatBrowsers: missing,
      youtubeFailClosed: missing.length > 0
    };
  }
}

module.exports = {
  DEFAULT_HOSTS_PATH,
  HEARTBEAT_TIMEOUT_MS,
  BROWSER_PROCESSES,
  BROWSER_POLICY_CONFIG,
  getRunningBrowsers,
  syncHostsFile,
  applyBrowserPolicies,
  clearBrowserPolicies,
  resetChildrenAcls,
  lockPartnerKey,
  hardenAclsAndService,
  restoreAclsAndService,
  resolveTrustedSourceDir,
  performSelfUpdate,
  prepareUpdate,
  performUninstall,
  Enforcer
};
