'use strict';

const fs = require('node:fs');
const https = require('node:https');
const path = require('node:path');
const { execFile, execFileSync, spawn } = require('node:child_process');
const { applyHostsContent, YOUTUBE_DOMAINS } = require('./hosts');
const { domainMatchesList } = require('./usage');
const { isProtectedSystemExe, normalizeAppExe } = require('./config');

const DEFAULT_HOSTS_PATH = 'C:\\Windows\\System32\\drivers\\etc\\hosts';
const HEARTBEAT_TIMEOUT_MS = 45_000;
const EXTENSION_ID_RE = /^[a-p]{32}$/i;
const DEFAULT_GITHUB_REPO = String(process.env.FOCUSGUARD_GITHUB_REPO || 'Mahbubulhuq123/focusguard').trim();

const BROWSER_PROCESSES = {
  chrome: 'chrome.exe',
  brave: 'brave.exe',
  edge: 'msedge.exe'
};

const BROWSER_POLICY_CONFIG = {
  chrome: {
    regPath: 'HKLM\\SOFTWARE\\Policies\\Google\\Chrome',
    urlBlocklist: []
  },
  brave: {
    regPath: 'HKLM\\SOFTWARE\\Policies\\BraveSoftware\\Brave',
    urlBlocklist: []
  },
  edge: {
    regPath: 'HKLM\\SOFTWARE\\Policies\\Microsoft\\Edge',
    urlBlocklist: []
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

function getRunningProcesses() {
  return new Promise((resolve) => {
    execFile('tasklist.exe', ['/FO', 'CSV', '/NH'], { windowsHide: true, timeout: 4000 }, (err, stdout) => {
      const running = new Set();
      if (err || !stdout) return resolve(running);
      for (const line of String(stdout).split(/\r?\n/)) {
        const m = line.match(/^"([^"]+)"/);
        if (m && m[1]) {
          running.add(m[1].trim().toLowerCase());
        }
      }
      resolve(running);
    });
  });
}

async function getRunningBrowsers() {
  const procs = await getRunningProcesses();
  const running = [];
  for (const [key, exe] of Object.entries(BROWSER_PROCESSES)) {
    if (procs.has(exe)) running.push(key);
  }
  return running;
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

function applyBrowserPolicies({ shieldLocked }) {
  if (!shieldLocked) return;
  for (const { regPath } of Object.values(BROWSER_POLICY_CONFIG)) {
    runSilent('reg.exe', ['add', regPath, '/v', 'DnsOverHttpsMode', '/t', 'REG_SZ', '/d', 'off', '/f']);
    runSilent('reg.exe', ['add', regPath, '/v', 'IncognitoModeAvailability', '/t', 'REG_DWORD', '/d', '1', '/f']);
    runSilent('reg.exe', ['add', regPath, '/v', 'BrowserGuestModeEnabled', '/t', 'REG_DWORD', '/d', '0', '/f']);
    // Never block browser //extensions pages so users can freely manage their other extensions.
    runSilent('reg.exe', ['delete', `${regPath}\\URLBlocklist`, '/f']);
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

function getLocalSourceVersion(dataDir) {
  const dir = resolveTrustedSourceDir(dataDir);
  if (!dir) return '';
  try {
    const pkg = JSON.parse(fs.readFileSync(path.join(dir, 'package.json'), 'utf8'));
    return String((pkg && pkg.version) || '').trim();
  } catch {
    return '';
  }
}

function compareSemver(a, b) {
  const pa = String(a || '').trim().replace(/^v/i, '').split('.').map((n) => parseInt(n, 10) || 0);
  const pb = String(b || '').trim().replace(/^v/i, '').split('.').map((n) => parseInt(n, 10) || 0);
  for (let i = 0; i < 3; i++) {
    const da = pa[i] || 0;
    const db = pb[i] || 0;
    if (da > db) return 1;
    if (da < db) return -1;
  }
  return 0;
}

function isAllowedReleaseDownloadUrl(urlStr, repo = DEFAULT_GITHUB_REPO) {
  let u;
  try {
    u = new URL(String(urlStr || '').trim());
  } catch {
    return false;
  }
  if (u.protocol !== 'https:') return false;
  const host = u.hostname.toLowerCase();
  const cleanRepo = String(repo || DEFAULT_GITHUB_REPO).toLowerCase();
  if (host === 'github.com') {
    return u.pathname.toLowerCase().startsWith(`/${cleanRepo}/releases/`);
  }
  return host === 'objects.githubusercontent.com' || host === 'release-assets.githubusercontent.com';
}

function httpsRequestRaw(urlStr, method = 'GET', timeoutMs = 10_000) {
  return new Promise((resolve, reject) => {
    const u = new URL(urlStr);
    const req = https.request({
      protocol: u.protocol,
      hostname: u.hostname,
      port: u.port || 443,
      path: `${u.pathname}${u.search}`,
      method,
      headers: {
        'User-Agent': 'FocusGuard-Updater/1.1',
        Accept: 'application/vnd.github+json'
      },
      timeout: timeoutMs
    }, (res) => {
      let body = '';
      res.on('data', (c) => {
        if (body.length < 256_000) body += c.toString('utf8');
      });
      res.on('end', () => resolve({ status: res.statusCode || 0, headers: res.headers || {}, body }));
    });
    req.on('timeout', () => req.destroy(new Error('Update check timed out')));
    req.on('error', reject);
    req.end();
  });
}

function extractWindowsAssetVersion(assetName) {
  const m = String(assetName || '').match(/^FocusGuard-Windows-v?(\d+\.\d+\.\d+)\.zip$/i);
  return m ? `v${m[1]}` : '';
}

async function checkGithubUpdate(currentVersion, { repo = DEFAULT_GITHUB_REPO, requestFn = httpsRequestRaw } = {}) {
  const cleanRepo = String(repo || DEFAULT_GITHUB_REPO).trim();
  const releasePageUrl = `https://github.com/${cleanRepo}/releases/latest`;
  let releaseTag = '';
  let latestVersion = '';
  let downloadUrl = '';
  let checkedFrom = 'github_api';

  try {
    const res = await requestFn(`https://api.github.com/repos/${cleanRepo}/releases/latest`, 'GET', 10_000);
    if (res.status >= 200 && res.status < 300) {
      const parsed = JSON.parse(res.body || '{}');
      releaseTag = String(parsed.tag_name || '').trim();
      const assets = Array.isArray(parsed.assets) ? parsed.assets : [];
      const winAsset = assets.find((a) => /^FocusGuard-Windows-.*\.zip$/i.test(String(a && a.name ? a.name : '')));
      if (winAsset && winAsset.browser_download_url && isAllowedReleaseDownloadUrl(winAsset.browser_download_url, cleanRepo)) {
        downloadUrl = String(winAsset.browser_download_url);
        latestVersion = extractWindowsAssetVersion(winAsset.name) || releaseTag;
      } else {
        latestVersion = releaseTag;
      }
    }
  } catch {
    // Fall back to redirect-based release tag lookup below
  }

  if (!releaseTag) {
    checkedFrom = 'github_redirect';
    const headRes = await requestFn(releasePageUrl, 'HEAD', 10_000);
    const loc = String((headRes.headers && headRes.headers.location) || '');
    const m = loc.match(/\/releases\/tag\/([^/?#]+)/i);
    if (m && m[1]) {
      releaseTag = decodeURIComponent(m[1]).trim();
      latestVersion = releaseTag;
      const candidate = `https://github.com/${cleanRepo}/releases/download/${encodeURIComponent(releaseTag)}/FocusGuard-Windows-${encodeURIComponent(releaseTag)}.zip`;
      if (isAllowedReleaseDownloadUrl(candidate, cleanRepo)) {
        try {
          const assetHead = await requestFn(candidate, 'HEAD', 10_000);
          if (assetHead && assetHead.status >= 200 && assetHead.status < 400) {
            downloadUrl = candidate;
          }
        } catch {
          // Try expanded_assets HTML fallback below
        }
      }
      if (!downloadUrl) {
        try {
          const expUrl = `https://github.com/${cleanRepo}/releases/expanded_assets/${encodeURIComponent(releaseTag)}`;
          const expRes = await requestFn(expUrl, 'GET', 10_000);
          if (expRes && expRes.status >= 200 && expRes.status < 300 && expRes.body) {
            const matchZip = String(expRes.body).match(/FocusGuard-Windows-v?(\d+\.\d+\.\d+)\.zip/i);
            if (matchZip) {
              const cand = `https://github.com/${cleanRepo}/releases/download/${encodeURIComponent(releaseTag)}/${encodeURIComponent(matchZip[0])}`;
              if (isAllowedReleaseDownloadUrl(cand, cleanRepo)) {
                downloadUrl = cand;
                latestVersion = `v${matchZip[1]}`;
              }
            }
          }
        } catch {
          // Asset does not exist or could not be verified
        }
      }
    }
  }

  const assetReady = Boolean(downloadUrl);
  const updateAvailable = Boolean(latestVersion) && compareSemver(latestVersion, currentVersion) > 0 && assetReady;
  return {
    currentVersion: String(currentVersion || ''),
    latestVersion: latestVersion || String(currentVersion || ''),
    updateAvailable,
    assetReady,
    downloadUrl,
    releasePageUrl,
    checkedFrom
  };
}

const UPDATE_LOCK_MAX_AGE_MS = 10 * 60_000;

function isUpdateInProgress(dataDir, nowMs = Date.now()) {
  const lockPath = path.join(dataDir, 'updating.lock');
  try {
    if (!fs.existsSync(lockPath)) return false;
    const stat = fs.statSync(lockPath);
    return nowMs - stat.mtimeMs < UPDATE_LOCK_MAX_AGE_MS;
  } catch {
    return false;
  }
}

function performSelfUpdate(dataDir, { dryRun = false, mode = 'auto', downloadUrl = '', repo = DEFAULT_GITHUB_REPO, nowMs = Date.now() } = {}) {
  if (isUpdateInProgress(dataDir, nowMs)) {
    const err = new Error('An update is already running in the background. Please wait 1-2 minutes for it to finish.');
    err.statusCode = 409;
    throw err;
  }
  const localSource = resolveTrustedSourceDir(dataDir);
  const cleanUrl = String(downloadUrl || '').trim();
  if (cleanUrl && !isAllowedReleaseDownloadUrl(cleanUrl, repo)) {
    throw new Error('Untrusted update download URL rejected.');
  }

  const cleanMode = mode === 'github' || mode === 'local' ? mode : 'auto';
  const useGithub = cleanMode === 'github' || (cleanMode !== 'local' && (Boolean(cleanUrl) || !localSource));
  if (!useGithub && !localSource) {
    throw new Error('Local source folder not found; switch to GitHub update mode.');
  }

  if (dryRun) {
    return {
      started: true,
      dryRun: true,
      sourceType: useGithub ? 'github' : 'local',
      sourceDir: useGithub ? '' : localSource,
      downloadUrl: useGithub ? cleanUrl : ''
    };
  }

  const lockPath = path.join(dataDir, 'updating.lock');
  const logPath = path.join(dataDir, 'update.log');
  const errPath = path.join(dataDir, 'last-update-error.txt');
  const runnerPath = path.join(dataDir, 'run-self-update.cmd');
  const psExe = 'C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe';

  try { fs.unlinkSync(errPath); } catch { /* ignore */ }
  fs.writeFileSync(lockPath, String(Date.now()), 'utf8');

  let cmdLines;
  if (useGithub) {
    const ghScriptPath = path.join(dataDir, 'run-github-update.ps1');
    const safeUrl = cleanUrl.replace(/'/g, "''");
    const safeRepo = String(repo || DEFAULT_GITHUB_REPO).replace(/'/g, "''");
    const ghPs = [
      "$ErrorActionPreference = 'Stop'",
      "$ProgressPreference = 'SilentlyContinue'",
      '[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12',
      `$DownloadUrl = '${safeUrl}'`,
      `$Repo = '${safeRepo}'`,
      '$ErrFile = "C:\\ProgramData\\FocusGuard\\last-update-error.txt"',
      'try {',
      '  if (-not $DownloadUrl) {',
      '    try {',
      '      $api = Invoke-RestMethod -Uri ("https://api.github.com/repos/" + $Repo + "/releases/latest") -Headers @{ "User-Agent" = "FocusGuard-Updater" } -TimeoutSec 15',
      '      $asset = $api.assets | Where-Object { $_.name -like "FocusGuard-Windows-*.zip" } | Select-Object -First 1',
      '      if ($asset) { $DownloadUrl = [string]$asset.browser_download_url }',
      '    } catch {',
      '      $req = [Net.HttpWebRequest]::Create("https://github.com/" + $Repo + "/releases/latest")',
      '      $req.AllowAutoRedirect = $false',
      '      $req.Method = "HEAD"',
      '      $resp = $req.GetResponse()',
      '      $loc = $resp.Headers["Location"]',
      '      $resp.Close()',
      '      if ($loc -match "/releases/tag/([^/?#]+)") {',
      '        $tag = $Matches[1]',
      '        $DownloadUrl = "https://github.com/" + $Repo + "/releases/download/" + $tag + "/FocusGuard-Windows-" + $tag + ".zip"',
      '      }',
      '    }',
      '  }',
      '  if (-not $DownloadUrl) { throw "Could not resolve FocusGuard Windows Release ZIP URL from GitHub." }',
      '  $StageDir = Join-Path "C:\\ProgramData\\FocusGuard" "update-staging"',
      '  if (Test-Path $StageDir) { Remove-Item -Path $StageDir -Recurse -Force }',
      '  New-Item -ItemType Directory -Path $StageDir -Force | Out-Null',
      '  $ZipFile = Join-Path $StageDir "release.zip"',
      '  Write-Output ("Downloading " + $DownloadUrl)',
      '  Invoke-WebRequest -Uri $DownloadUrl -OutFile $ZipFile -UseBasicParsing -TimeoutSec 120',
      '  Expand-Archive -Path $ZipFile -DestinationPath $StageDir -Force',
      '  $UpdScript = Get-ChildItem -Path $StageDir -Recurse -Filter "update.ps1" | Select-Object -First 1 -ExpandProperty FullName',
      '  if (-not $UpdScript) { throw "update.ps1 not found inside downloaded release archive." }',
      '  & "C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe" -NoProfile -ExecutionPolicy Bypass -File $UpdScript -Silent -NoLaunchApp',
      '  $exitCode = $LASTEXITCODE',
      '  Remove-Item -Path $StageDir -Recurse -Force -ErrorAction SilentlyContinue',
      '  if ($exitCode -ne 0) { throw ("Updater script exited with code " + $exitCode) }',
      '  if (Test-Path $ErrFile) { Remove-Item -Path $ErrFile -Force -ErrorAction SilentlyContinue }',
      '  exit 0',
      '} catch {',
      '  try { Set-Content -Path $ErrFile -Value $_.Exception.Message -Encoding UTF8 } catch { }',
      '  throw',
      '}'
    ].join('\r\n') + '\r\n';
    fs.writeFileSync(ghScriptPath, ghPs, 'utf8');
    try {
      fs.writeFileSync(logPath, `[${new Date().toISOString()}] Self-update triggered from GitHub (${cleanUrl || repo})\r\n`, 'utf8');
    } catch { /* ignore transient EBUSY if another handle briefly inspects update.log */ }
    cmdLines = [
      '@echo off',
      `"${psExe}" -NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -File "${ghScriptPath}" >> "${logPath}" 2>&1`,
      `if exist "${ghScriptPath}" del /f /q "${ghScriptPath}"`,
      `if exist "${lockPath}" del /f /q "${lockPath}"`,
      'schtasks.exe /Delete /TN FocusGuardSelfUpdate /F >nul 2>&1'
    ].join('\r\n') + '\r\n';
  } else {
    const scriptPath = path.join(localSource, 'scripts', 'update.ps1');
    try {
      fs.writeFileSync(logPath, `[${new Date().toISOString()}] Self-update triggered from ${localSource}\r\n`, 'utf8');
    } catch { /* ignore transient EBUSY */ }
    cmdLines = [
      '@echo off',
      `"${psExe}" -NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -File "${scriptPath}" -Silent -NoLaunchApp >> "${logPath}" 2>&1`,
      `if exist "${lockPath}" del /f /q "${lockPath}"`,
      'schtasks.exe /Delete /TN FocusGuardSelfUpdate /F >nul 2>&1'
    ].join('\r\n') + '\r\n';
  }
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
  return {
    started: true,
    sourceType: useGithub ? 'github' : 'local',
    sourceDir: useGithub ? '' : localSource,
    downloadUrl: useGithub ? cleanUrl : ''
  };
}

function writeGracefulExitFlag(dataDir) {
  try {
    fs.writeFileSync(path.join(dataDir, 'graceful-exit.flag'), String(Date.now()), 'utf8');
  } catch { /* ignore */ }
}

function prepareUpdate(dataDir, { dryRun = false } = {}) {
  if (dryRun) return { prepared: true, dryRun: true };
  // Signal FocusGuardApp + watchdog to release deny DACLs and exit cleanly before service stops.
  writeGracefulExitFlag(dataDir);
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
  writeGracefulExitFlag(dataDir);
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
  constructor({ dataDir, hostsPath = DEFAULT_HOSTS_PATH, dryRun = false, nowFn = () => Date.now(), listProcessesFn = null, killAppFn = null } = {}) {
    this.dataDir = dataDir;
    this.hostsPath = hostsPath;
    this.dryRun = dryRun;
    this.nowFn = nowFn;
    this.listProcessesFn = typeof listProcessesFn === 'function' ? listProcessesFn : null;
    this.killAppFn = typeof killAppFn === 'function' ? killAppFn : null;
    this.heartbeats = { brave: 0, edge: 0, chrome: 0 };
    this.browserActivity = { brave: null, edge: null, chrome: null };
    this.extensionIds = this._loadExtensionIds();
    this.runningProcesses = new Set();
    this.runningBrowsers = [];
    this.missingHeartbeatBrowsers = [];
    this.lastPolicyKey = '';
  }

  _loadExtensionIds() {
    const out = { brave: '', edge: '', chrome: '' };
    if (!this.dataDir) return out;
    try {
      const p = path.join(this.dataDir, 'extension-ids.json');
      if (!fs.existsSync(p)) return out;
      const parsed = JSON.parse(fs.readFileSync(p, 'utf8'));
      if (parsed && typeof parsed === 'object') {
        for (const b of ['brave', 'edge', 'chrome']) {
          const id = String(parsed[b] || '').trim().toLowerCase();
          if (EXTENSION_ID_RE.test(id)) out[b] = id;
        }
      }
    } catch { /* ignore */ }
    return out;
  }

  _saveExtensionIds() {
    if (!this.dataDir) return;
    try {
      if (!fs.existsSync(this.dataDir)) return;
      const p = path.join(this.dataDir, 'extension-ids.json');
      const tmp = `${p}.tmp`;
      fs.writeFileSync(tmp, JSON.stringify(this.extensionIds, null, 2), 'utf8');
      fs.renameSync(tmp, p);
    } catch { /* ignore */ }
  }

  getExtensionIds() {
    const seen = new Set();
    for (const b of ['brave', 'edge', 'chrome']) {
      const id = String(this.extensionIds[b] || '').trim().toLowerCase();
      if (EXTENSION_ID_RE.test(id)) seen.add(id);
    }
    return [...seen].sort();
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
      const extId = String(meta.extensionId || '').trim().toLowerCase();
      if (EXTENSION_ID_RE.test(extId) && this.extensionIds[b] !== extId) {
        this.extensionIds[b] = extId;
        this._saveExtensionIds();
      }
    }
  }

  getActiveUsageSignals(blockedDomains = [], blockedApps = [], trackedApps = []) {
    const now = this.nowFn();
    let anyBrowserActive = false;
    let distractingDomainActive = false;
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
            distractingDomainActive = true;
          }
        }
      }
    }

    if (!hadFreshActivity && this.runningBrowsers.length > 0) {
      anyBrowserActive = true;
    }

    let distractingAppActive = false;
    for (const rawApp of (Array.isArray(blockedApps) ? blockedApps : [])) {
      const exe = normalizeAppExe(rawApp);
      if (exe && !isProtectedSystemExe(exe) && this.runningProcesses.has(exe)) {
        distractingAppActive = true;
        break;
      }
    }

    const activeApps = [];
    const seenApps = new Set();
    for (const rawApp of (Array.isArray(trackedApps) ? trackedApps : [])) {
      const exe = normalizeAppExe(rawApp);
      if (exe && !seenApps.has(exe) && !isProtectedSystemExe(exe) && this.runningProcesses.has(exe)) {
        seenApps.add(exe);
        activeApps.push(exe);
      }
    }

    return {
      anyBrowserActive,
      distractingActive: distractingDomainActive || distractingAppActive,
      distractingDomainActive,
      distractingAppActive,
      activeDomain,
      activeApps
    };
  }

  _killApp(exe) {
    if (this.killAppFn) {
      this.killAppFn(exe);
      return;
    }
    if (this.dryRun) return;
    try {
      execFile('taskkill.exe', ['/F', '/T', '/IM', exe], { windowsHide: true, timeout: 4000 }, () => {});
    } catch { /* ignore */ }
  }

  enforceBlockedApps(effectiveBlockedApps, runningSet) {
    const killedApps = [];
    if (!Array.isArray(effectiveBlockedApps) || effectiveBlockedApps.length === 0) return killedApps;
    if (!runningSet || runningSet.size === 0) return killedApps;
    for (const rawApp of effectiveBlockedApps) {
      const exe = normalizeAppExe(rawApp);
      if (!exe || isProtectedSystemExe(exe)) continue;
      if (runningSet.has(exe)) {
        this._killApp(exe);
        killedApps.push(exe);
      }
    }
    return killedApps;
  }

  async _fetchRunningProcesses() {
    if (this.listProcessesFn) {
      const res = await this.listProcessesFn();
      if (res instanceof Set) return res;
      const s = new Set();
      for (const item of (Array.isArray(res) ? res : [])) {
        const clean = String(item || '').trim().toLowerCase();
        if (clean) s.add(clean);
      }
      return s;
    }
    if (this.dryRun) return new Set();
    return getRunningProcesses();
  }

  async enforceAppsOnly(scheduleState) {
    if (!scheduleState || !scheduleState.active) return [];
    const apps = Array.isArray(scheduleState.effectiveBlockedApps) ? scheduleState.effectiveBlockedApps : [];
    if (apps.length === 0) return [];
    this.runningProcesses = await this._fetchRunningProcesses();
    return this.enforceBlockedApps(apps, this.runningProcesses);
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
    this.runningProcesses = await this._fetchRunningProcesses();
    this.runningBrowsers = [];
    for (const [key, exe] of Object.entries(BROWSER_PROCESSES)) {
      if (this.runningProcesses.has(exe)) this.runningBrowsers.push(key);
    }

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

    const activeDomains = Array.isArray(scheduleState.effectiveBlockedDomains)
      ? scheduleState.effectiveBlockedDomains
      : (config?.blockedDomains || []);
    const activeApps = Array.isArray(scheduleState.effectiveBlockedApps)
      ? scheduleState.effectiveBlockedApps
      : [];
    const effectiveDomains = scheduleState.active
      ? [...activeDomains, ...(missing.length > 0 ? YOUTUBE_DOMAINS : [])]
      : [];
    const effectiveApps = scheduleState.active ? activeApps : [];
    const killedApps = this.enforceBlockedApps(effectiveApps, this.runningProcesses);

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
      effectiveApps,
      killedApps,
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
  getRunningProcesses,
  getRunningBrowsers,
  syncHostsFile,
  applyBrowserPolicies,
  clearBrowserPolicies,
  resetChildrenAcls,
  lockPartnerKey,
  hardenAclsAndService,
  restoreAclsAndService,
  DEFAULT_GITHUB_REPO,
  compareSemver,
  isAllowedReleaseDownloadUrl,
  checkGithubUpdate,
  resolveTrustedSourceDir,
  getLocalSourceVersion,
  isUpdateInProgress,
  performSelfUpdate,
  prepareUpdate,
  performUninstall,
  Enforcer
};
