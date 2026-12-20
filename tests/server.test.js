'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { createDefaultConfig, hashSecret, saveConfig } = require('../daemon/config');
const { createServer } = require('../daemon/server');
const { compareSemver, isAllowedReleaseDownloadUrl, checkGithubUpdate, BROWSER_POLICY_CONFIG } = require('../daemon/enforcer');

test('daemon API enforces Master Password auth, heartbeat token, and safe public status', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'fg-srv-test-'));
  const secretKey = crypto.randomBytes(32).toString('hex');
  const heartbeatToken = crypto.randomBytes(16).toString('hex');
  const legacyRecoveryCode = '2H55-BXKX-9LKD-F66T-6C57-55MN';

  fs.writeFileSync(path.join(tmpDir, 'secret.key'), secretKey, 'utf8');
  const cfg = createDefaultConfig({
    passwordHash: hashSecret('MasterPass!2026'),
    recoveryHash: hashSecret(legacyRecoveryCode),
    heartbeatToken,
    uninstallProtectionEnabled: true
  });
  saveConfig(tmpDir, cfg, secretKey);

  const app = createServer({ dataDir: tmpDir, port: 0, dryRun: true });
  await app.start();
  const base = `http://127.0.0.1:${app.server.address().port}`;

  try {
    // 1. /api/status is readable and NEVER leaks secrets or hashes
    const stRes = await fetch(`${base}/api/status`);
    assert.equal(stRes.status, 200);
    const st = await stRes.json();
    assert.equal(st.passwordHash, undefined);
    assert.equal(st.recoveryHash, undefined);
    assert.equal(st.heartbeatToken, undefined);
    assert.equal(typeof st.version, 'string');
    assert.equal(st.active, false);

    // 2. /api/heartbeat requires valid X-FocusGuard-Token
    const badHb = await fetch(`${base}/api/heartbeat`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-FocusGuard-Token': 'wrong' },
      body: JSON.stringify({ browser: 'brave' })
    });
    assert.equal(badHb.status, 401);

    const goodHb = await fetch(`${base}/api/heartbeat`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-FocusGuard-Token': heartbeatToken },
      body: JSON.stringify({ browser: 'brave', extensionId: 'abcdefghijklmnopabcdefghijklmnop' })
    });
    assert.equal(goodHb.status, 200);
    const hbData = await goodHb.json();
    assert.equal(hbData.heartbeats.brave.online, true);
    assert.deepEqual(hbData.extensionIds, ['abcdefghijklmnopabcdefghijklmnop']);

    // Invalid extensionId is ignored without polluting persisted extensionIds
    const badExtHb = await fetch(`${base}/api/heartbeat`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-FocusGuard-Token': heartbeatToken },
      body: JSON.stringify({ browser: 'chrome', extensionId: 'not-a-valid-extension-id' })
    });
    assert.equal(badExtHb.status, 200);
    assert.deepEqual((await badExtHb.json()).extensionIds, ['abcdefghijklmnopabcdefghijklmnop']);

    // 2b. /api/youtube/subscriptions enforces heartbeat token & persists scan
    const badSubs = await fetch(`${base}/api/youtube/subscriptions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-FocusGuard-Token': 'wrong' },
      body: JSON.stringify({ channels: [] })
    });
    assert.equal(badSubs.status, 401);

    const okSubs = await fetch(`${base}/api/youtube/subscriptions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-FocusGuard-Token': heartbeatToken },
      body: JSON.stringify({
        browser: 'brave',
        channels: [
          { id: 'UCYO_jab_esuFRV4b17AJtAw', handle: '@3blue1brown', name: '3Blue1Brown', description: 'Math' }
        ]
      })
    });
    assert.equal(okSubs.status, 200);
    assert.equal((await okSubs.json()).count, 1);

    const readSubs = await (await fetch(`${base}/api/youtube/subscriptions`)).json();
    assert.equal(readSubs.count, 1);
    assert.equal(readSubs.channels[0].handle, '@3blue1brown');

    // 3. /api/focus/start works without password (tightening focus is always allowed)
    const startRes = await fetch(`${base}/api/focus/start`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ minutes: 25 })
    });
    assert.equal(startRes.status, 200);
    assert.equal((await startRes.json()).active, true);

    // 4. PUT /api/config rejects unauthenticated callers
    const unauthPut = await fetch(`${base}/api/config`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ blockedDomains: ['reddit.com'] })
    });
    assert.equal(unauthPut.status, 401);

    // 5. Legacy Recovery Code is REJECTED; login with Master Password unlocks config editing & stopping focus
    const legacyLoginRes = await fetch(`${base}/api/auth/login`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ password: legacyRecoveryCode })
    });
    assert.equal(legacyLoginRes.status, 401);

    const loginRes = await fetch(`${base}/api/auth/login`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ password: 'MasterPass!2026' })
    });
    assert.equal(loginRes.status, 200);
    const { token } = await loginRes.json();
    assert.ok(token.length >= 32);

    const authPut = await fetch(`${base}/api/config`, {
      method: 'PUT',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${token}`
      },
      body: JSON.stringify({
        blockedDomains: ['reddit.com', 'instagram.com'],
        youtube: { allowEducationCategory: true, hideNonWhitelistedInSearch: true }
      })
    });
    assert.equal(authPut.status, 200);
    const updated = await authPut.json();
    assert.deepEqual(updated.blockedDomains, ['reddit.com', 'instagram.com']);
    assert.equal(updated.youtube.hideNonWhitelistedInSearch, true);

    // 6. Prepare-update enforces Master Password
    const badUpd = await fetch(`${base}/api/maintenance/prepare-update`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ password: 'wrong' })
    });
    assert.equal(badUpd.status, 401);

    const okUpd = await fetch(`${base}/api/maintenance/prepare-update`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ password: 'MasterPass!2026' })
    });
    assert.equal(okUpd.status, 200);
    assert.equal((await okUpd.json()).prepared, true);

    // 7. Uninstall rejects wrong password and legacy Recovery Code, succeeds in dryRun with Master Password
    const badUninst = await fetch(`${base}/api/uninstall`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ password: 'nope' })
    });
    assert.equal(badUninst.status, 401);

    const legacyUninst = await fetch(`${base}/api/uninstall`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ password: legacyRecoveryCode })
    });
    assert.equal(legacyUninst.status, 401);

    const okUninst = await fetch(`${base}/api/uninstall`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ password: 'MasterPass!2026' })
    });
    assert.equal(okUninst.status, 200);
    assert.equal((await okUninst.json()).method, 'password');
  } finally {
    await app.stop();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('daemon Accountability Partner enforces Telegram OTP, protects bot token, alerts, and supports 72h emergency escape', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'fg-partner-test-'));
  const secretKey = crypto.randomBytes(32).toString('hex');
  const heartbeatToken = crypto.randomBytes(16).toString('hex');
  const legacyRecoveryCode = '2H55-BXKX-9LKD-F66T-6C57-55MN';
  const fakeBotToken = '123456789:AAH_testPartnerBotToken_987654321';
  // Local 2026-11-10 10:00 AM — outside 21:00-23:30 Night Study and day 13-19 ranges in every timezone
  let now = new Date(2026, 10, 10, 10, 0, 0).getTime();
  const sentMessages = [];

  fs.writeFileSync(path.join(tmpDir, 'secret.key'), secretKey, 'utf8');
  const cfg = createDefaultConfig({
    passwordHash: hashSecret('MasterPass!2026'),
    recoveryHash: hashSecret(legacyRecoveryCode),
    heartbeatToken,
    uninstallProtectionEnabled: true
  });
  saveConfig(tmpDir, cfg, secretKey);

  const app = createServer({
    dataDir: tmpDir,
    port: 0,
    dryRun: true,
    nowFn: () => now,
    telegramSender: async (botToken, chatId, text) => {
      sentMessages.push({ botToken, chatId, text });
      return { message_id: sentMessages.length };
    },
    telegramDetector: async () => ({ chatId: '123456789', name: 'Best Friend', username: '@bestfriend' })
  });
  await app.start();
  const base = `http://127.0.0.1:${app.server.address().port}`;

  try {
    // 1. Login with Master Password while partner is not configured yet
    const initLogin = await fetch(`${base}/api/auth/login`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ password: 'MasterPass!2026' })
    });
    assert.equal(initLogin.status, 200);
    const { token: sessionToken } = await initLogin.json();

    // 2. Auto-detect partner chat
    const detRes = await fetch(`${base}/api/partner/detect-chat`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${sessionToken}` },
      body: JSON.stringify({ botToken: fakeBotToken })
    });
    assert.equal(detRes.status, 200);
    const detected = await detRes.json();
    assert.equal(detected.chatId, '123456789');

    // 3. Start setup -> sends 6-digit verification code via Telegram
    const startRes = await fetch(`${base}/api/partner/setup-start`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${sessionToken}` },
      body: JSON.stringify({ botToken: fakeBotToken, chatId: detected.chatId, partnerName: 'Best Friend' })
    });
    assert.equal(startRes.status, 200);
    assert.equal(sentMessages.length, 1);
    const setupCode = sentMessages[0].text.match(/\b(\d{6})\b/)[1];

    // 4. Confirm setup -> stores bot token ONLY in partner.key, never in config.json or /api/status
    const confRes = await fetch(`${base}/api/partner/setup-confirm`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${sessionToken}` },
      body: JSON.stringify({ code: setupCode })
    });
    assert.equal(confRes.status, 200);
    const stAfter = await confRes.json();
    assert.equal(stAfter.partner.enabled, true);
    assert.equal(stAfter.partner.partnerName, 'Best Friend');
    assert.equal(stAfter.partner.chatIdMasked, '****6789');
    assert.equal(stAfter.partner.botToken, undefined);
    assert.equal(fs.readFileSync(path.join(tmpDir, 'partner.key'), 'utf8'), fakeBotToken);
    assert.equal(fs.readFileSync(path.join(tmpDir, 'config.json'), 'utf8').includes(fakeBotToken), false);

    // 5. Master Password and legacy Recovery Code are now REJECTED for login and uninstall
    for (const endpoint of ['/api/auth/login', '/api/uninstall']) {
      for (const secret of ['MasterPass!2026', legacyRecoveryCode]) {
        const r = await fetch(`${base}${endpoint}`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ password: secret })
        });
        assert.equal(r.status, 401, `${endpoint} must reject non-OTP secret when Partner Lock is active`);
      }
    }

    // 5b. Adding schedules (weekly + date_range), usage lockouts, blocked sites, YouTube channels, and running software updates work WITHOUT Partner OTP
    const addSched = await fetch(`${base}/api/schedules/add`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ name: 'Night Study', start: '21:00', end: '23:30', days: [1, 2, 3, 4, 5] })
    });
    assert.equal(addSched.status, 200);
    assert.ok((await addSched.json()).schedules.some((s) => s.name === 'Night Study'));

    const addDateSched = await fetch(`${base}/api/schedules/add`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        name: 'Dec Exams',
        type: 'date_range',
        startDate: '2026-12-13',
        endDate: '2026-12-19',
        start: '10:00',
        end: '13:00',
        days: []
      })
    });
    assert.equal(addDateSched.status, 200);
    const dateSchedData = await addDateSched.json();
    assert.ok(dateSchedData.schedules.some((s) => s.name === 'Dec Exams' && s.type === 'date_range' && s.startDate === '2026-12-13' && s.endDate === '2026-12-19'));

    const addUsageRule = await fetch(`${base}/api/usage-lockouts/add`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        name: 'Social Cap',
        scope: 'distracting_sites',
        limitMinutes: 1,
        windowMinutes: 60,
        lockoutMinutes: 30,
        activeMode: 'always'
      })
    });
    assert.equal(addUsageRule.status, 200);
    assert.ok((await addUsageRule.json()).usageLockouts.some((r) => r.name === 'Social Cap'));

    const addMonthlyUsageRule = await fetch(`${base}/api/usage-lockouts/add`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        name: 'Exam Monthdays Cap',
        scope: 'all_browsers',
        limitMinutes: 45,
        windowMinutes: 120,
        lockoutMinutes: 60,
        activeMode: 'date_range',
        startDate: '2026-12-13',
        endDate: '2026-12-19',
        repeatMonthly: true
      })
    });
    assert.equal(addMonthlyUsageRule.status, 200);
    assert.ok((await addMonthlyUsageRule.json()).usageLockouts.some((r) => r.name === 'Exam Monthdays Cap' && r.activeMode === 'date_range' && r.repeatMonthly === true));

    // Simulate distracting-site heartbeats accumulating 60s -> triggers Usage-Based Lockout automatically
    for (let step = 0; step < 3; step++) {
      now += 25_000;
      const hb = await fetch(`${base}/api/heartbeat`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-FocusGuard-Token': heartbeatToken },
        body: JSON.stringify({ browser: 'brave', activeDomain: 'www.facebook.com', browserFocused: true })
      });
      assert.equal(hb.status, 200);
    }
    const afterUsageSt = await (await fetch(`${base}/api/status`)).json();
    assert.equal(afterUsageSt.active, true);
    assert.match(afterUsageSt.activeScheduleName, /Usage Lockout: Social Cap/);

    // Regular Lockout supports custom duration (>8h) and untilMs without OTP
    const regUntilRes = await fetch(`${base}/api/focus/start`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ untilMs: now + 10 * 60 * 60_000 })
    });
    assert.equal(regUntilRes.status, 200);
    assert.ok((await regUntilRes.json()).quickFocusUntil >= now + 10 * 60 * 60_000 - 1000);

    const addDom = await fetch(`${base}/api/domains/add`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ domain: 'twitch.tv' })
    });
    assert.equal(addDom.status, 200);
    assert.ok((await addDom.json()).blockedDomains.includes('twitch.tv'));

    const addWhite = await fetch(`${base}/api/youtube/whitelist/add`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ id: 'UCYO_jab_esuFRV4b17AJtAw', handle: '@3blue1brown', name: '3Blue1Brown' })
    });
    assert.equal(addWhite.status, 200);
    const whiteData = await addWhite.json();
    assert.ok(whiteData.youtube.whitelistedChannels.some((c) => c.handle === '@3blue1brown'));

    const addBlock = await fetch(`${base}/api/youtube/blocklist/add`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ handle: '@distractingchannel', name: 'Distracting' })
    });
    assert.equal(addBlock.status, 200);
    assert.ok((await addBlock.json()).youtube.blockedChannels.some((c) => c.handle === '@distractingchannel'));

    // Software update works via local heartbeat token without Partner OTP, but still rejects unauthenticated callers
    const unauthUpd = await fetch(`${base}/api/maintenance/prepare-update`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({})
    });
    assert.equal(unauthUpd.status, 401);

    const tokUpd = await fetch(`${base}/api/maintenance/prepare-update`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-FocusGuard-Token': heartbeatToken },
      body: JSON.stringify({})
    });
    assert.equal(tokUpd.status, 200);
    assert.equal((await tokUpd.json()).method, 'local_token');

    // In-app self-update requires local token, never Partner OTP, and ALWAYS works (GitHub Release fallback even without source-path.txt)
    const unauthSelfUpd = await fetch(`${base}/api/maintenance/self-update`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({})
    });
    assert.equal(unauthSelfUpd.status, 401);

    const ghFallbackUpd = await fetch(`${base}/api/maintenance/self-update`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-FocusGuard-Token': heartbeatToken },
      body: JSON.stringify({})
    });
    assert.equal(ghFallbackUpd.status, 200);
    const ghFallbackBody = await ghFallbackUpd.json();
    assert.equal(ghFallbackBody.ok, true);
    assert.equal(ghFallbackBody.sourceType, 'github');

    // Untrusted non-GitHub download URLs must be rejected
    const evilUrlUpd = await fetch(`${base}/api/maintenance/self-update`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-FocusGuard-Token': heartbeatToken },
      body: JSON.stringify({ mode: 'github', downloadUrl: 'https://evil.example.com/fake.zip' })
    });
    assert.equal(evilUrlUpd.status, 400);

    const repoRoot = path.resolve(__dirname, '..');
    fs.writeFileSync(path.join(tmpDir, 'source-path.txt'), repoRoot, 'utf8');
    const stWithSrc = await (await fetch(`${base}/api/status`)).json();
    assert.equal(stWithSrc.selfUpdateAvailable, true);
    assert.equal(stWithSrc.localSourceAvailable, true);

    const okSelfUpd = await fetch(`${base}/api/maintenance/self-update`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-FocusGuard-Token': heartbeatToken },
      body: JSON.stringify({})
    });
    assert.equal(okSelfUpd.status, 200);
    const selfUpdBody = await okSelfUpd.json();
    assert.equal(selfUpdBody.ok, true);
    assert.equal(selfUpdBody.started, true);
    assert.equal(selfUpdBody.sourceType, 'local');

    // Deleting items via PUT /api/config still requires unlock (Partner OTP)
    const unauthDel = await fetch(`${base}/api/config`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ blockedDomains: [] })
    });
    assert.equal(unauthDel.status, 401);

    // 6. Request Partner OTP for unlock -> works once, cannot be replayed
    const otpReq = await fetch(`${base}/api/partner/request-otp`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ purpose: 'unlock' })
    });
    assert.equal(otpReq.status, 200);
    const unlockCode = sentMessages[sentMessages.length - 1].text.match(/Code:\s*(\d{6})/)[1];

    const otpLogin = await fetch(`${base}/api/auth/login`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ password: unlockCode })
    });
    assert.equal(otpLogin.status, 200);
    const otpLoginBody = await otpLogin.json();
    assert.equal(otpLoginBody.method, 'partner_otp');

    // Replay of consumed OTP must fail
    const replay = await fetch(`${base}/api/auth/login`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ password: unlockCode })
    });
    assert.equal(replay.status, 401);

    // 7. Request Partner OTP for uninstall -> succeeds and sends uninstall alert
    const unOtpReq = await fetch(`${base}/api/partner/request-otp`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ purpose: 'uninstall' })
    });
    assert.equal(unOtpReq.status, 200);
    const unCode = sentMessages[sentMessages.length - 1].text.match(/Code:\s*(\d{6})/)[1];

    const unRes = await fetch(`${base}/api/uninstall`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ password: unCode })
    });
    assert.equal(unRes.status, 200);
    assert.equal((await unRes.json()).method, 'partner_otp');
    assert.ok(sentMessages.some((m) => m.text.includes('uninstall was authorized')));

    // 8. 72-hour Emergency Escape alerts partner immediately and allows Master Password after 72h
    const emStart = await fetch(`${base}/api/partner/emergency-start`, { method: 'POST' });
    assert.equal(emStart.status, 200);
    const emSt = await emStart.json();
    assert.equal(emSt.partner.emergencyReady, false);
    assert.ok(sentMessages.some((m) => m.text.includes('72-hour Emergency Escape')));

    // Advance 72 hours + 1 second
    now += 72 * 60 * 60_000 + 1000;
    const emLogin = await fetch(`${base}/api/auth/login`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ password: 'MasterPass!2026' })
    });
    assert.equal(emLogin.status, 200);
    const emBody = await emLogin.json();
    assert.equal(emBody.method, 'emergency_password');

    // 9. Disable Partner Lock removes partner.key and restores Master Password mode
    const disRes = await fetch(`${base}/api/partner/disable`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${emBody.token}` }
    });
    assert.equal(disRes.status, 200);
    const disSt = await disRes.json();
    assert.equal(disSt.partner.enabled, false);
    assert.equal(disSt.partner.provider, 'password');
    assert.equal(fs.existsSync(path.join(tmpDir, 'partner.key')), false);
  } finally {
    await app.stop();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('daemon supports Email OTP (Resend, Brevo, SMTP), protects API key, and switches cleanly between all 3 modes', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'fg-email-test-'));
  const secretKey = crypto.randomBytes(32).toString('hex');
  const heartbeatToken = crypto.randomBytes(16).toString('hex');
  const fakeResendKey = 're_testFocusGuardKey_1234567890';
  const fakeBrevoKey = 'xkeysib-1234567890abcdef1234567890';
  const fakeTgToken = '987654321:AAH_testSwitchTelegramToken_12345';
  let now = 1_700_000_000_000;
  const emailSent = [];
  const tgSent = [];

  fs.writeFileSync(path.join(tmpDir, 'secret.key'), secretKey, 'utf8');
  const cfg = createDefaultConfig({
    passwordHash: hashSecret('MasterPass!2026'),
    heartbeatToken,
    uninstallProtectionEnabled: true
  });
  saveConfig(tmpDir, cfg, secretKey);

  const app = createServer({
    dataDir: tmpDir,
    port: 0,
    dryRun: true,
    nowFn: () => now,
    emailSender: async (mail) => {
      emailSent.push(mail);
      return { ok: true };
    },
    telegramSender: async (botToken, chatId, text) => {
      tgSent.push({ botToken, chatId, text });
      return { ok: true };
    }
  });
  await app.start();
  const base = `http://127.0.0.1:${app.server.address().port}`;

  try {
    // Default mode is Master Password
    const initSt = await (await fetch(`${base}/api/status`)).json();
    assert.equal(initSt.partner.enabled, false);
    assert.equal(initSt.partner.provider, 'password');

    const login1 = await (await fetch(`${base}/api/auth/login`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ password: 'MasterPass!2026' })
    })).json();

    // Activate Email OTP via Resend API (blank senderEmail -> onboarding@resend.dev, no App Password)
    const emStart = await fetch(`${base}/api/partner/setup-start`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${login1.token}` },
      body: JSON.stringify({
        provider: 'email',
        emailService: 'resend',
        email: 'Partner@Gmail.com',
        senderEmail: '',
        apiKey: fakeResendKey,
        partnerName: 'Brother'
      })
    });
    assert.equal(emStart.status, 200);
    assert.equal(emailSent.length, 1);
    assert.equal(emailSent[0].emailService, 'resend');
    assert.equal(emailSent[0].toEmail, 'partner@gmail.com');
    assert.equal(emailSent[0].senderEmail, '');
    assert.equal(emailSent[0].appPassword, fakeResendKey);
    const emailSetupCode = emailSent[0].text.match(/\b(\d{6})\b/)[1];

    const emConf = await fetch(`${base}/api/partner/setup-confirm`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${login1.token}` },
      body: JSON.stringify({ code: emailSetupCode })
    });
    assert.equal(emConf.status, 200);
    const emSt = await emConf.json();
    assert.equal(emSt.partner.enabled, true);
    assert.equal(emSt.partner.provider, 'email');
    assert.equal(emSt.partner.emailService, 'resend');
    assert.equal(emSt.partner.providerLabel, 'Email');
    assert.equal(emSt.partner.chatIdMasked, 'pa***@gmail.com');
    assert.equal(fs.readFileSync(path.join(tmpDir, 'partner.key'), 'utf8'), fakeResendKey);
    assert.equal(fs.readFileSync(path.join(tmpDir, 'config.json'), 'utf8').includes(fakeResendKey), false);

    // Master Password rejected while Email OTP mode active
    const pwUninst = await fetch(`${base}/api/uninstall`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ password: 'MasterPass!2026' })
    });
    assert.equal(pwUninst.status, 401);
    assert.match((await pwUninst.json()).error, /Email/i);

    // Request OTP over Resend Email -> unlocks settings & verifies uninstall
    const otpReq = await fetch(`${base}/api/partner/request-otp`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ purpose: 'unlock' })
    });
    assert.equal(otpReq.status, 200);
    const otpReqData = await otpReq.json();
    assert.equal(otpReqData.provider, 'email');
    assert.equal(emailSent[emailSent.length - 1].emailService, 'resend');
    const emailUnlockCode = emailSent[emailSent.length - 1].text.match(/Code:\s*(\d{6})/)[1];

    const emailLogin = await fetch(`${base}/api/auth/login`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ password: emailUnlockCode })
    });
    assert.equal(emailLogin.status, 200);
    const { token: emailSession } = await emailLogin.json();

    const unOtpReq = await fetch(`${base}/api/partner/request-otp`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ purpose: 'uninstall' })
    });
    assert.equal(unOtpReq.status, 200);
    const emailUnCode = emailSent[emailSent.length - 1].text.match(/Code:\s*(\d{6})/)[1];
    const emailUninst = await fetch(`${base}/api/uninstall`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ password: emailUnCode })
    });
    assert.equal(emailUninst.status, 200);
    assert.equal((await emailUninst.json()).method, 'partner_otp');

    // Switch Email service to Brevo API
    now += 31_000;
    const brevoStart = await fetch(`${base}/api/partner/setup-start`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${emailSession}` },
      body: JSON.stringify({
        provider: 'email',
        emailService: 'brevo',
        email: 'friend@example.com',
        senderEmail: 'alerts@mydomain.com',
        apiKey: fakeBrevoKey,
        partnerName: 'Friend'
      })
    });
    assert.equal(brevoStart.status, 200);
    assert.equal(emailSent[emailSent.length - 1].emailService, 'brevo');
    const brevoCode = emailSent[emailSent.length - 1].text.match(/\b(\d{6})\b/)[1];
    const brevoConf = await fetch(`${base}/api/partner/setup-confirm`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${emailSession}` },
      body: JSON.stringify({ code: brevoCode })
    });
    assert.equal(brevoConf.status, 200);
    const brevoSt = await brevoConf.json();
    assert.equal(brevoSt.partner.emailService, 'brevo');
    assert.equal(fs.readFileSync(path.join(tmpDir, 'partner.key'), 'utf8'), fakeBrevoKey);

    // Switch directly from Email -> Telegram without disabling first
    now += 31_000;
    const tgStart = await fetch(`${base}/api/partner/setup-start`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${emailSession}` },
      body: JSON.stringify({ provider: 'telegram', botToken: fakeTgToken, chatId: '555666777', partnerName: 'Friend' })
    });
    assert.equal(tgStart.status, 200);
    const tgCode = tgSent[0].text.match(/\b(\d{6})\b/)[1];
    const tgConf = await fetch(`${base}/api/partner/setup-confirm`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${emailSession}` },
      body: JSON.stringify({ code: tgCode })
    });
    assert.equal(tgConf.status, 200);
    const tgSt = await tgConf.json();
    assert.equal(tgSt.partner.provider, 'telegram');
    assert.equal(tgSt.partner.providerLabel, 'Telegram');
    assert.equal(fs.readFileSync(path.join(tmpDir, 'partner.key'), 'utf8'), fakeTgToken);

    // Switch back to Master Password
    const disRes = await fetch(`${base}/api/partner/disable`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${emailSession}` }
    });
    assert.equal(disRes.status, 200);
    const disSt = await disRes.json();
    assert.equal(disSt.partner.enabled, false);
    assert.equal(disSt.partner.provider, 'password');
  } finally {
    await app.stop();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('daemon zero-setup managed Email & Telegram relay requires unlocking with active mode to change protection', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'fg-managed-test-'));
  const secretKey = crypto.randomBytes(32).toString('hex');
  const heartbeatToken = crypto.randomBytes(16).toString('hex');
  let now = 1_700_000_000_000;
  const relaySent = [];

  fs.writeFileSync(path.join(tmpDir, 'secret.key'), secretKey, 'utf8');
  const cfg = createDefaultConfig({
    passwordHash: hashSecret('MasterPass!2026'),
    heartbeatToken,
    uninstallProtectionEnabled: true
  });
  saveConfig(tmpDir, cfg, secretKey);

  const app = createServer({
    dataDir: tmpDir,
    port: 0,
    dryRun: true,
    nowFn: () => now,
    relayUrl: 'https://relay.focusguard.test',
    relayClient: {
      startTelegramPair: async () => ({
        ok: true,
        pairCode: 'FGPAIR1234',
        botUsername: 'FocusGuardOTPBot',
        inviteUrl: 'https://t.me/FocusGuardOTPBot?start=FGPAIR1234'
      }),
      checkTelegramPair: async () => ({
        ok: true,
        paired: true,
        chatId: '44556677',
        name: 'Telegram Partner',
        chatIdMasked: '****6677',
        partnerToken: 'dGc6NDQ1NTY2Nzc.abcdef1234567890abcdef'
      }),
      send: async (payload) => {
        relaySent.push(payload);
        return { ok: true };
      }
    }
  });
  await app.start();
  const base = `http://127.0.0.1:${app.server.address().port}`;

  try {
    const st0 = await (await fetch(`${base}/api/status`)).json();
    assert.equal(st0.relayConfigured, true);
    assert.equal(st0.setupCompleted, false);

    // 1. Unlock with initial Master Password and activate Zero-Setup Email (ONLY email address, no API key!)
    const loginPw = await (await fetch(`${base}/api/auth/login`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ password: 'MasterPass!2026' })
    })).json();

    const emStart = await fetch(`${base}/api/partner/setup-start`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${loginPw.token}` },
      body: JSON.stringify({ managed: true, provider: 'email', email: 'partner@gmail.com', partnerName: 'Fahim' })
    });
    assert.equal(emStart.status, 200);
    assert.equal(relaySent.length, 1);
    assert.equal(relaySent[0].provider, 'email');
    const emSetupCode = relaySent[0].code;

    const emConf = await fetch(`${base}/api/partner/setup-confirm`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${loginPw.token}` },
      body: JSON.stringify({ code: emSetupCode })
    });
    assert.equal(emConf.status, 200);
    const emSt = await emConf.json();
    assert.equal(emSt.setupCompleted, true);
    assert.equal(emSt.partner.managed, true);
    assert.equal(emSt.partner.provider, 'email');
    assert.equal(emSt.partner.chatIdMasked, 'pa***@gmail.com');

    // Logout so we must unlock with active Email OTP to switch protection mode!
    await fetch(`${base}/api/auth/logout`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${loginPw.token}` }
    });

    // Attempting to change protection without unlocking -> 401; attempting login with Master Password -> 401
    const blockedSwitch = await fetch(`${base}/api/partner/disable`, { method: 'POST' });
    assert.equal(blockedSwitch.status, 401);
    const blockedPwLogin = await fetch(`${base}/api/auth/login`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ password: 'MasterPass!2026' })
    });
    assert.equal(blockedPwLogin.status, 401);

    // 2. Unlock via active Email OTP, then switch to Zero-Setup Telegram via 1-click pairing
    const otpReq = await fetch(`${base}/api/partner/request-otp`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ purpose: 'unlock' })
    });
    assert.equal(otpReq.status, 200);
    const emailOtpCode = relaySent[relaySent.length - 1].code;

    const loginEm = await (await fetch(`${base}/api/auth/login`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ password: emailOtpCode })
    })).json();
    assert.equal(loginEm.method, 'partner_otp');

    const pairStart = await (await fetch(`${base}/api/partner/relay/telegram-start`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${loginEm.token}` }
    })).json();
    assert.equal(pairStart.pairCode, 'FGPAIR1234');

    const pairStatus = await (await fetch(`${base}/api/partner/relay/telegram-status`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${loginEm.token}` },
      body: JSON.stringify({ code: pairStart.pairCode })
    })).json();
    assert.equal(pairStatus.paired, true);

    now += 31_000;
    const tgStart = await fetch(`${base}/api/partner/setup-start`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${loginEm.token}` },
      body: JSON.stringify({
        managed: true,
        provider: 'telegram',
        chatId: pairStatus.chatId,
        partnerToken: pairStatus.partnerToken,
        partnerName: pairStatus.name
      })
    });
    assert.equal(tgStart.status, 200);
    const tgSetupCode = relaySent[relaySent.length - 1].code;

    const tgConf = await fetch(`${base}/api/partner/setup-confirm`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${loginEm.token}` },
      body: JSON.stringify({ code: tgSetupCode })
    });
    assert.equal(tgConf.status, 200);
    const tgSt = await tgConf.json();
    assert.equal(tgSt.partner.managed, true);
    assert.equal(tgSt.partner.provider, 'telegram');
    assert.equal(fs.readFileSync(path.join(tmpDir, 'partner.key'), 'utf8'), pairStatus.partnerToken);
  } finally {
    await app.stop();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('GitHub update helpers validate release URLs, compare semver, and fall back cleanly on API 403', async () => {
  assert.equal(compareSemver('v1.2.0', '1.1.0'), 1);
  assert.equal(compareSemver('1.1.0', 'v1.1.0'), 0);
  assert.equal(compareSemver('1.0.9', '1.1.0'), -1);

  assert.equal(
    isAllowedReleaseDownloadUrl('https://github.com/Mahbubulhuq123/focusguard/releases/download/v1.1.0/FocusGuard-Windows-v1.1.0.zip'),
    true
  );
  assert.equal(
    isAllowedReleaseDownloadUrl('https://objects.githubusercontent.com/github-production-release-asset-2e65be/abc'),
    true
  );
  assert.equal(isAllowedReleaseDownloadUrl('http://github.com/Mahbubulhuq123/focusguard/releases/download/v1.1.0/a.zip'), false);
  assert.equal(isAllowedReleaseDownloadUrl('https://evil.example.com/FocusGuard.zip'), false);

  // Rate-limited API (403) falls back cleanly to HEAD /releases/latest Location redirect + HEAD asset verification
  const res = await checkGithubUpdate('1.0.0', {
    requestFn: async (url, method) => {
      if (method === 'GET') return { status: 403, headers: {}, body: '{"message":"rate limit"}' };
      if (url.endsWith('/releases/latest')) {
        return {
          status: 302,
          headers: { location: 'https://github.com/Mahbubulhuq123/focusguard/releases/tag/v1.2.0' },
          body: ''
        };
      }
      return { status: 302, headers: { location: 'https://objects.githubusercontent.com/asset' }, body: '' };
    }
  });
  assert.equal(res.updateAvailable, true);
  assert.equal(res.assetReady, true);
  assert.equal(res.latestVersion, 'v1.2.0');
  assert.equal(res.checkedFrom, 'github_redirect');
  assert.match(res.downloadUrl, /FocusGuard-Windows-v1\.2\.0\.zip$/);

  // If the redirect tag exists on GitHub but the Windows ZIP asset returns 404, do not advertise a broken download
  const missingAssetRes = await checkGithubUpdate('1.0.0', {
    requestFn: async (url, method) => {
      if (method === 'GET') return { status: 403, headers: {}, body: '{"message":"rate limit"}' };
      if (url.endsWith('/releases/latest')) {
        return {
          status: 302,
          headers: { location: 'https://github.com/Mahbubulhuq123/focusguard/releases/tag/v1.2.0' },
          body: ''
        };
      }
      return { status: 404, headers: {}, body: '' };
    }
  });
  assert.equal(missingAssetRes.updateAvailable, false);
  assert.equal(missingAssetRes.assetReady, false);
  assert.equal(missingAssetRes.downloadUrl, '');
  assert.equal(missingAssetRes.latestVersion, 'v1.2.0');

  // Android-only release tag (v1.4.3) carrying an older Windows ZIP (FocusGuard-Windows-v1.4.2.zip):
  // Windows v1.4.2 must stay up-to-date (no infinite reinstall loop), while Windows v1.4.0 upgrades to v1.4.2.
  const androidOnlyApiMock = async (url, method) => {
    if (method === 'GET' && url.includes('api.github.com')) {
      return {
        status: 200,
        headers: {},
        body: JSON.stringify({
          tag_name: 'v1.4.3',
          assets: [
            {
              name: 'FocusGuard-Android-v1.4.3-universal.apk',
              browser_download_url: 'https://github.com/Mahbubulhuq123/focusguard/releases/download/v1.4.3/FocusGuard-Android-v1.4.3-universal.apk'
            },
            {
              name: 'FocusGuard-Windows-v1.4.2.zip',
              browser_download_url: 'https://github.com/Mahbubulhuq123/focusguard/releases/download/v1.4.3/FocusGuard-Windows-v1.4.2.zip'
            }
          ]
        })
      };
    }
    return { status: 404, headers: {}, body: '' };
  };
  const sameWinRes = await checkGithubUpdate('1.4.2', { requestFn: androidOnlyApiMock });
  assert.equal(sameWinRes.updateAvailable, false);
  assert.equal(sameWinRes.assetReady, true);
  assert.equal(sameWinRes.latestVersion, 'v1.4.2');

  const olderWinRes = await checkGithubUpdate('1.4.0', { requestFn: androidOnlyApiMock });
  assert.equal(olderWinRes.updateAvailable, true);
  assert.equal(olderWinRes.assetReady, true);
  assert.equal(olderWinRes.latestVersion, 'v1.4.2');
  assert.match(olderWinRes.downloadUrl, /FocusGuard-Windows-v1\.4\.2\.zip$/);

  // Rate-limited API (403) on Android-only tag v1.4.3 falls back to expanded_assets HTML to discover FocusGuard-Windows-v1.4.2.zip
  const androidOnlyRedirectMock = async (url, method) => {
    if (url.includes('api.github.com')) return { status: 403, headers: {}, body: '{"message":"rate limit"}' };
    if (method === 'HEAD' && url.endsWith('/releases/latest')) {
      return {
        status: 302,
        headers: { location: 'https://github.com/Mahbubulhuq123/focusguard/releases/tag/v1.4.3' },
        body: ''
      };
    }
    if (method === 'HEAD' && url.includes('FocusGuard-Windows-v1.4.3.zip')) {
      return { status: 404, headers: {}, body: '' };
    }
    if (method === 'GET' && url.includes('/releases/expanded_assets/v1.4.3')) {
      return {
        status: 200,
        headers: {},
        body: '<a href="/Mahbubulhuq123/focusguard/releases/download/v1.4.3/FocusGuard-Windows-v1.4.2.zip">FocusGuard-Windows-v1.4.2.zip</a>'
      };
    }
    return { status: 404, headers: {}, body: '' };
  };
  const sameRedirectRes = await checkGithubUpdate('1.4.2', { requestFn: androidOnlyRedirectMock });
  assert.equal(sameRedirectRes.updateAvailable, false);
  assert.equal(sameRedirectRes.assetReady, true);
  assert.equal(sameRedirectRes.latestVersion, 'v1.4.2');

  const olderRedirectRes = await checkGithubUpdate('1.4.0', { requestFn: androidOnlyRedirectMock });
  assert.equal(olderRedirectRes.updateAvailable, true);
  assert.equal(olderRedirectRes.assetReady, true);
  assert.equal(olderRedirectRes.latestVersion, 'v1.4.2');
  assert.match(olderRedirectRes.downloadUrl, /FocusGuard-Windows-v1\.4\.2\.zip$/);
});

test('GET /api/maintenance/check-update reports up-to-date vs newer GitHub release cleanly', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'fg-chkupd-test-'));
  const secretKey = crypto.randomBytes(32).toString('hex');
  const heartbeatToken = crypto.randomBytes(16).toString('hex');
  fs.writeFileSync(path.join(tmpDir, 'secret.key'), secretKey, 'utf8');
  saveConfig(tmpDir, createDefaultConfig({
    passwordHash: hashSecret('MasterPass!2026'),
    heartbeatToken
  }), secretKey);

  let fakeLatest = 'v1.3.2';
  let fakeHasAsset = true;
  const app = createServer({
    dataDir: tmpDir,
    port: 0,
    dryRun: true,
    checkUpdateFn: async (cur) => ({
      currentVersion: cur,
      latestVersion: fakeLatest,
      updateAvailable: fakeHasAsset && compareSemver(fakeLatest, cur) > 0,
      assetReady: fakeHasAsset,
      downloadUrl: fakeHasAsset
        ? `https://github.com/Mahbubulhuq123/focusguard/releases/download/${fakeLatest}/FocusGuard-Windows-${fakeLatest}.zip`
        : '',
      releasePageUrl: 'https://github.com/Mahbubulhuq123/focusguard/releases/latest'
    })
  });
  await app.start();
  const base = `http://127.0.0.1:${app.server.address().port}`;
  try {
    const upToDate = await (await fetch(`${base}/api/maintenance/check-update`)).json();
    assert.equal(upToDate.ok, true);
    assert.equal(upToDate.updateAvailable, false);
    assert.equal(upToDate.pendingAsset, false);
    assert.equal(upToDate.recommendedMode, 'none');

    fakeLatest = 'v9.9.0';
    fakeHasAsset = true;
    const hasNew = await (await fetch(`${base}/api/maintenance/check-update`)).json();
    assert.equal(hasNew.ok, true);
    assert.equal(hasNew.updateAvailable, true);
    assert.equal(hasNew.pendingAsset, false);
    assert.equal(hasNew.recommendedMode, 'github');
    assert.equal(hasNew.latestVersion, 'v9.9.0');

    // Newer tag published on GitHub without Windows ZIP attached yet -> pendingAsset = true, no broken download
    fakeLatest = 'v9.9.1';
    fakeHasAsset = false;
    const pending = await (await fetch(`${base}/api/maintenance/check-update`)).json();
    assert.equal(pending.ok, true);
    assert.equal(pending.updateAvailable, false);
    assert.equal(pending.pendingAsset, true);
    assert.equal(pending.recommendedMode, 'none');
    assert.equal(pending.latestVersion, 'v9.9.1');
  } finally {
    await app.stop();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('uninstall protection starts OFF by default, locks when enabled, and unlocks cleanly when disabled', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'fg-defaultoff-test-'));
  const secretKey = crypto.randomBytes(32).toString('hex');
  const heartbeatToken = crypto.randomBytes(16).toString('hex');
  fs.writeFileSync(path.join(tmpDir, 'secret.key'), secretKey, 'utf8');

  const cfg = createDefaultConfig({
    passwordHash: '',
    heartbeatToken
  });
  assert.equal(cfg.uninstallProtectionEnabled, false);
  saveConfig(tmpDir, cfg, secretKey);

  const app = createServer({ dataDir: tmpDir, port: 0, dryRun: true });
  await app.start();
  const base = `http://127.0.0.1:${app.server.address().port}`;

  try {
    const st0 = await (await fetch(`${base}/api/status`)).json();
    assert.equal(st0.uninstallProtectionEnabled, false);
    assert.equal(st0.hasMasterPassword, false);

    // While OFF, editing config and uninstalling require no password/token
    const openPut = await fetch(`${base}/api/config`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ blockedDomains: ['reddit.com'] })
    });
    assert.equal(openPut.status, 200);
    assert.deepEqual((await openPut.json()).blockedDomains, ['reddit.com']);

    const openUninst = await fetch(`${base}/api/uninstall`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({})
    });
    assert.equal(openUninst.status, 200);
    assert.equal((await openUninst.json()).method, 'unprotected');

    // Enabling Master Password protection rejects short passwords, then locks everything when valid
    const shortPw = await fetch(`${base}/api/protection/enable`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ password: 'short' })
    });
    assert.equal(shortPw.status, 400);

    const enRes = await fetch(`${base}/api/protection/enable`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ password: 'FocusLock!2026' })
    });
    assert.equal(enRes.status, 200);
    const stOn = await enRes.json();
    assert.equal(stOn.uninstallProtectionEnabled, true);
    assert.equal(stOn.hasMasterPassword, true);

    // Now PUT /api/config and /api/uninstall reject unauthenticated callers
    const lockedPut = await fetch(`${base}/api/config`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ blockedDomains: [] })
    });
    assert.equal(lockedPut.status, 401);

    const lockedUninst = await fetch(`${base}/api/uninstall`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({})
    });
    assert.equal(lockedUninst.status, 401);

    // Unlock with Master Password -> disable protection -> open again
    const loginRes = await fetch(`${base}/api/auth/login`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ password: 'FocusLock!2026' })
    });
    assert.equal(loginRes.status, 200);
    const { token } = await loginRes.json();

    const disRes = await fetch(`${base}/api/protection/disable`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${token}` }
    });
    assert.equal(disRes.status, 200);
    const stOff = await disRes.json();
    assert.equal(stOff.uninstallProtectionEnabled, false);

    const openAgainPut = await fetch(`${base}/api/config`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ blockedDomains: ['x.com'] })
    });
    assert.equal(openAgainPut.status, 200);
  } finally {
    await app.stop();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('POST /api/maintenance/self-update returns 409 while updating.lock is active and ignores stale locks', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'fg-updlock-test-'));
  const secretKey = crypto.randomBytes(32).toString('hex');
  const heartbeatToken = crypto.randomBytes(16).toString('hex');
  fs.writeFileSync(path.join(tmpDir, 'secret.key'), secretKey, 'utf8');
  saveConfig(tmpDir, createDefaultConfig({
    passwordHash: hashSecret('MasterPass!2026'),
    heartbeatToken
  }), secretKey);

  const lockFile = path.join(tmpDir, 'updating.lock');
  fs.writeFileSync(lockFile, String(Date.now()), 'utf8');

  let fakeNow = Date.now();
  const app = createServer({ dataDir: tmpDir, port: 0, dryRun: true, nowFn: () => fakeNow });
  await app.start();
  const base = `http://127.0.0.1:${app.server.address().port}`;
  try {
    const stBusy = await (await fetch(`${base}/api/status`)).json();
    assert.equal(stBusy.updateInProgress, true);

    const dupRes = await fetch(`${base}/api/maintenance/self-update`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-FocusGuard-Token': heartbeatToken },
      body: JSON.stringify({})
    });
    assert.equal(dupRes.status, 409);
    assert.match((await dupRes.json()).error, /already running/i);

    // Advance clock past 10-minute lock expiry -> stale lock no longer blocks update
    fakeNow += 11 * 60_000;
    const stFree = await (await fetch(`${base}/api/status`)).json();
    assert.equal(stFree.updateInProgress, false);

    const okRes = await fetch(`${base}/api/maintenance/self-update`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-FocusGuard-Token': heartbeatToken },
      body: JSON.stringify({})
    });
    assert.equal(okRes.status, 200);
  } finally {
    await app.stop();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('per-schedule and per-lockout website selection enforces effectiveBlockedDomains and prevents weakening active locks', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'fg-targets-test-'));
  const secretKey = crypto.randomBytes(32).toString('hex');
  const heartbeatToken = crypto.randomBytes(16).toString('hex');
  fs.writeFileSync(path.join(tmpDir, 'secret.key'), secretKey, 'utf8');
  saveConfig(tmpDir, createDefaultConfig({
    passwordHash: hashSecret('MasterPass!2026'),
    heartbeatToken
  }), secretKey);

  // Local Monday 2026-12-07 10:30 AM (works in every timezone including UTC)
  let fakeNow = new Date(2026, 11, 7, 10, 30, 0).getTime();
  const app = createServer({ dataDir: tmpDir, port: 0, dryRun: true, nowFn: () => fakeNow });
  await app.start();
  const base = `http://127.0.0.1:${app.server.address().port}`;
  try {
    // 1. Add a schedule targeting ONLY reddit.com
    const sRes = await fetch(`${base}/api/schedules/add`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        name: 'Reddit Study Window',
        type: 'weekly',
        days: [1],
        start: '10:00',
        end: '12:00',
        blockedDomains: ['https://reddit.com/r/all']
      })
    });
    assert.equal(sRes.status, 200);
    const st1 = await sRes.json();
    assert.equal(st1.active, true);
    assert.deepEqual(st1.effectiveBlockedDomains, ['reddit.com']);

    // 2. Start a targeted Regular Lockout for facebook.com -> union becomes ['facebook.com', 'reddit.com']
    const fRes = await fetch(`${base}/api/focus/start`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ minutes: 30, blockedDomains: ['facebook.com'] })
    });
    assert.equal(fRes.status, 200);
    const st2 = await fRes.json();
    assert.deepEqual(st2.effectiveBlockedDomains.sort(), ['facebook.com', 'reddit.com']);

    // 3. Starting an All-Sites lockout merges to all global sites, and a subsequent narrower lockout CANNOT weaken it
    const allRes = await fetch(`${base}/api/focus/start`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ minutes: 45 })
    });
    assert.equal(allRes.status, 200);
    const stAll = await allRes.json();
    assert.ok(stAll.effectiveBlockedDomains.includes('instagram.com'));

    const narrowRes = await fetch(`${base}/api/focus/start`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ minutes: 50, blockedDomains: ['x.com'] })
    });
    assert.equal(narrowRes.status, 200);
    const stStillAll = await narrowRes.json();
    assert.deepEqual(stStillAll.quickFocusDomains, []);
    assert.ok(stStillAll.effectiveBlockedDomains.includes('instagram.com'));

    // 4. Add a usage-based lockout targeting ONLY twitch.tv
    const uRes = await fetch(`${base}/api/usage-lockouts/add`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        name: 'Twitch Cap',
        scope: 'distracting_sites',
        limitMinutes: 15,
        windowMinutes: 60,
        lockoutMinutes: 30,
        blockedDomains: ['twitch.tv']
      })
    });
    assert.equal(uRes.status, 200);
    const stU = await uRes.json();
    assert.deepEqual(stU.usageLockouts.find((r) => r.name === 'Twitch Cap').blockedDomains, ['twitch.tv']);
  } finally {
    await app.stop();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('daemon auto-deletes expired one-time schedules on /api/status, rejects past schedules, and skips pruning on clock tamper', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'fg-prune-test-'));
  const secretKey = crypto.randomBytes(32).toString('hex');
  const heartbeatToken = crypto.randomBytes(16).toString('hex');
  fs.writeFileSync(path.join(tmpDir, 'secret.key'), secretKey, 'utf8');
  saveConfig(tmpDir, createDefaultConfig({
    passwordHash: hashSecret('MasterPass!2026'),
    heartbeatToken
  }), secretKey);

  // Start at Dec 14, 2026 10:00 AM local time
  let fakeNow = new Date(2026, 11, 14, 10, 0, 0).getTime();
  const app = createServer({ dataDir: tmpDir, port: 0, dryRun: true, nowFn: () => fakeNow });
  await app.start();
  const base = `http://127.0.0.1:${app.server.address().port}`;
  try {
    // 1. Adding an already-expired one-time schedule is rejected with HTTP 400
    const pastRes = await fetch(`${base}/api/schedules/add`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        name: 'Already Passed',
        type: 'date_range',
        startDate: '2026-12-14',
        endDate: '2026-12-14',
        start: '08:00',
        end: '09:30',
        days: []
      })
    });
    assert.equal(pastRes.status, 400);

    // 2. Add an active one-time schedule (10:00 -> 11:00) and a monthly repeating schedule
    const addOne = await fetch(`${base}/api/schedules/add`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        name: 'One-Time Quiz Prep',
        type: 'date_range',
        startDate: '2026-12-14',
        endDate: '2026-12-14',
        repeatMonthly: false,
        start: '10:00',
        end: '11:00',
        days: []
      })
    });
    assert.equal(addOne.status, 200);
    assert.ok((await addOne.json()).schedules.some((s) => s.name === 'One-Time Quiz Prep'));

    const addMonthly = await fetch(`${base}/api/schedules/add`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        name: 'Monthly Review',
        type: 'date_range',
        startDate: '2026-12-14',
        endDate: '2026-12-14',
        repeatMonthly: true,
        start: '10:00',
        end: '11:00',
        days: []
      })
    });
    assert.equal(addMonthly.status, 200);

    // 3. If clock tamper is active, advancing fakeNow past 11:00 MUST NOT auto-delete the one-time schedule
    app.clockGuard.tampered = true;
    fakeNow = new Date(2026, 11, 14, 11, 5, 0).getTime();
    const stTampered = await (await fetch(`${base}/api/status`)).json();
    assert.ok(stTampered.schedules.some((s) => s.name === 'One-Time Quiz Prep'));

    // 4. Clear tamper -> /api/status immediately auto-deletes expired one-time schedule while keeping weekly & monthly
    app.clockGuard.clearTamper();
    const stPruned = await (await fetch(`${base}/api/status`)).json();
    assert.equal(stPruned.schedules.some((s) => s.name === 'One-Time Quiz Prep'), false);
    assert.equal(stPruned.schedules.some((s) => s.name === 'Monthly Review'), true);
    assert.equal(stPruned.schedules.some((s) => s.id === 'weekday-study'), true);
  } finally {
    await app.stop();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('browser policies keep //extensions unlocked and POST /api/youtube/subscriptions/import-educational filters and whitelists without unlock', async () => {
  for (const browserCfg of Object.values(BROWSER_POLICY_CONFIG)) {
    assert.deepEqual(browserCfg.urlBlocklist, []);
  }

  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'fg-ytimport-test-'));
  const secretKey = crypto.randomBytes(32).toString('hex');
  const heartbeatToken = crypto.randomBytes(16).toString('hex');
  fs.writeFileSync(path.join(tmpDir, 'secret.key'), secretKey, 'utf8');
  saveConfig(tmpDir, createDefaultConfig({
    passwordHash: hashSecret('MasterPass!2026'),
    heartbeatToken,
    uninstallProtectionEnabled: true
  }), secretKey);

  const app = createServer({ dataDir: tmpDir, port: 0, dryRun: true });
  await app.start();
  const base = `http://127.0.0.1:${app.server.address().port}`;
  try {
    // Before any scan exists -> HTTP 400 with helpful guidance
    const emptyRes = await fetch(`${base}/api/youtube/subscriptions/import-educational`, { method: 'POST' });
    assert.equal(emptyRes.status, 400);

    // Save a mixed subscription scan (educational + distracting)
    const saveRes = await fetch(`${base}/api/youtube/subscriptions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-FocusGuard-Token': heartbeatToken },
      body: JSON.stringify({
        browser: 'brave',
        channels: [
          { id: 'UCYO_jab_esuFRV4b17AJtAw', handle: '@3blue1brown', name: '3Blue1Brown', description: 'Math lessons' },
          { id: 'UCBwmMxybNva6P_5VmxjzwqA', handle: '@apnacollegeofficial', name: 'Apna College', description: 'Coding tutorials' },
          { id: 'UC1111111111111111111111', handle: '@funnygamer', name: 'Funny Gaming Vlogs', description: 'PUBG pranks' }
        ]
      })
    });
    assert.equal(saveRes.status, 200);

    // Import educational channels without requiring Settings unlock / OTP
    const imp1 = await fetch(`${base}/api/youtube/subscriptions/import-educational`, { method: 'POST' });
    assert.equal(imp1.status, 200);
    const body1 = await imp1.json();
    assert.equal(body1.totalScanned, 3);
    assert.equal(body1.matchedEducational, 2);
    assert.equal(body1.addedCount, 2);
    assert.ok(body1.youtube.whitelistedChannels.some((c) => c.handle === '@3blue1brown'));
    assert.ok(body1.youtube.whitelistedChannels.some((c) => c.handle === '@apnacollegeofficial'));
    assert.equal(body1.youtube.whitelistedChannels.some((c) => c.handle === '@funnygamer'), false);

    // Re-running import adds 0 duplicates
    const imp2 = await (await fetch(`${base}/api/youtube/subscriptions/import-educational`, { method: 'POST' })).json();
    assert.equal(imp2.addedCount, 0);

    // Removing a channel from the YouTube whitelist tightens blocking -> works without Settings unlock / OTP
    const rmRes = await fetch(`${base}/api/youtube/whitelist/remove`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ id: 'UCYO_jab_esuFRV4b17AJtAw', handle: '@3blue1brown' })
    });
    assert.equal(rmRes.status, 200);
    const rmBody = await rmRes.json();
    assert.equal(rmBody.youtube.whitelistedChannels.some((c) => c.handle === '@3blue1brown'), false);
    assert.equal(rmBody.youtube.whitelistedChannels.some((c) => c.handle === '@apnacollegeofficial'), true);

    // Weakening edits via PUT /api/config (e.g., clearing blockedChannels) still require Settings unlock
    const lockedPut = await fetch(`${base}/api/config`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ youtube: { blockedChannels: [] } })
    });
    assert.equal(lockedPut.status, 401);
  } finally {
    await app.stop();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('PC software blocking API: unlock-free add, OS exe safety guard, locked removal, targeted lockout merge, and Enforcer killAppFn', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'fg-apps-test-'));
  const secretKey = crypto.randomBytes(32).toString('hex');
  const heartbeatToken = crypto.randomBytes(16).toString('hex');
  fs.writeFileSync(path.join(tmpDir, 'secret.key'), secretKey, 'utf8');
  saveConfig(tmpDir, createDefaultConfig({
    passwordHash: hashSecret('MasterPass!2026'),
    heartbeatToken,
    uninstallProtectionEnabled: true
  }), secretKey);

  const running = new Set(['vlc.exe', 'discord.exe', 'avro keyboard.exe']);
  const killed = [];
  const app = createServer({
    dataDir: tmpDir,
    port: 0,
    dryRun: true,
    listProcessesFn: () => new Set(running),
    killAppFn: (exe) => {
      killed.push(exe);
      running.delete(exe);
      return true;
    }
  });
  await app.start();
  const base = `http://127.0.0.1:${app.server.address().port}`;
  try {
    // 1. Critical OS & FocusGuard processes are rejected with HTTP 400
    for (const forbidden of ['explorer.exe', 'node.exe', 'FocusGuardApp.exe', 'cmd.exe']) {
      const bad = await fetch(`${base}/api/apps/add`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ exe: forbidden, name: 'Forbidden' })
      });
      assert.equal(bad.status, 400, `${forbidden} must be rejected`);
    }

    // 2. Adding normal software (including exe with spaces) works WITHOUT Settings unlock
    const addVlc = await fetch(`${base}/api/apps/add`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ exe: 'K:\\VLC\\vlc.exe', name: 'VLC Media Player' })
    });
    assert.equal(addVlc.status, 200);
    const stVlc = await addVlc.json();
    assert.deepEqual(stVlc.blockedApps, ['vlc.exe']);
    assert.equal(stVlc.appLabels['vlc.exe'], 'VLC Media Player');

    const addAvro = await fetch(`${base}/api/apps/add`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ exe: 'Avro Keyboard.exe', name: 'Avro Keyboard' })
    });
    assert.equal(addAvro.status, 200);
    const stAvro = await addAvro.json();
    assert.ok(stAvro.blockedApps.includes('avro keyboard.exe'));

    // 3. Starting a software-only Regular Lockout enforces ONLY that software via Enforcer.killAppFn (does not block websites!)
    const startAppOnly = await fetch(`${base}/api/focus/start`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        minutes: 15,
        customTargets: true,
        blockedDomains: [],
        blockedApps: ['vlc.exe'],
        appLabels: { 'vlc.exe': 'VLC Media Player' }
      })
    });
    assert.equal(startAppOnly.status, 200);
    const stFocus1 = await startAppOnly.json();
    assert.equal(stFocus1.active, true);
    assert.deepEqual(stFocus1.effectiveBlockedDomains, []);
    assert.deepEqual(stFocus1.effectiveBlockedApps, ['vlc.exe']);
    assert.ok(killed.includes('vlc.exe'));
    assert.equal(killed.includes('discord.exe'), false);

    // 4. Anti-weakening merge: starting a second targeted lockout for discord.exe unions vlc.exe + discord.exe
    const startSecond = await fetch(`${base}/api/focus/start`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        minutes: 20,
        customTargets: true,
        blockedDomains: [],
        blockedApps: ['discord.exe'],
        appLabels: { 'discord.exe': 'Discord' }
      })
    });
    assert.equal(startSecond.status, 200);
    const stFocus2 = await startSecond.json();
    assert.deepEqual(stFocus2.effectiveBlockedApps.sort(), ['discord.exe', 'vlc.exe']);
    assert.ok(killed.includes('discord.exe'));

    // 5. Adding a software-targeted Schedule works unlock-free and persists customTargets + blockedApps
    const schedRes = await fetch(`${base}/api/schedules/add`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        name: 'No Games Study',
        type: 'weekly',
        days: [1, 2, 3, 4, 5],
        start: '10:00',
        end: '12:00',
        customTargets: true,
        blockedDomains: [],
        blockedApps: ['discord.exe'],
        appLabels: { 'discord.exe': 'Discord' }
      })
    });
    assert.equal(schedRes.status, 200);
    const stSched = await schedRes.json();
    const savedSched = stSched.schedules.find((s) => s.name === 'No Games Study');
    assert.ok(savedSched);
    assert.equal(savedSched.customTargets, true);
    assert.deepEqual(savedSched.blockedApps, ['discord.exe']);

    // 6. Removing software via PUT /api/config requires unlock (401 locked -> 200 unlocked)
    const rmLocked = await fetch(`${base}/api/config`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ blockedApps: [] })
    });
    assert.equal(rmLocked.status, 401);

    const loginRes = await (await fetch(`${base}/api/auth/login`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ password: 'MasterPass!2026' })
    })).json();
    const rmUnlocked = await fetch(`${base}/api/config`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${loginRes.token}` },
      body: JSON.stringify({ blockedApps: ['vlc.exe'] })
    });
    assert.equal(rmUnlocked.status, 200);
    assert.deepEqual((await rmUnlocked.json()).blockedApps, ['vlc.exe']);
  } finally {
    await app.stop();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});
