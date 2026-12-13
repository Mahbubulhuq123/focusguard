'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const { pathToFileURL } = require('node:url');

function createMockKv() {
  const store = new Map();
  return {
    async get(key) {
      return store.has(key) ? store.get(key) : null;
    },
    async put(key, val) {
      store.set(key, String(val));
    }
  };
}

test('Cloudflare Worker relay pairs Telegram via invite link, verifies HMAC partnerToken, sends Email/Telegram OTP, and rate-limits', async () => {
  const workerUrl = pathToFileURL(path.join(__dirname, '..', 'relay', 'worker.js')).href;
  const { default: worker } = await import(workerUrl);

  const outbound = [];
  const origFetch = globalThis.fetch;
  globalThis.fetch = async (url, opts = {}) => {
    const body = opts.body ? JSON.parse(opts.body) : null;
    outbound.push({ url: String(url), method: opts.method || 'GET', headers: opts.headers || {}, body });
    if (String(url).includes('api.telegram.org')) {
      return new Response(JSON.stringify({ ok: true, result: { message_id: outbound.length } }), { status: 200 });
    }
    return new Response(JSON.stringify({ messageId: 'msg-' + outbound.length }), { status: 201 });
  };

  const env = {
    PAIRINGS: createMockKv(),
    TELEGRAM_BOT_TOKEN: '123456789:AAH_relayTestBotToken_1234567890',
    TELEGRAM_BOT_USERNAME: 'FocusGuardOTPBot',
    TELEGRAM_WEBHOOK_SECRET: 'hook-secret-123',
    RELAY_SIGNING_SECRET: 'sign-secret-xyz',
    EMAIL_PROVIDER: 'brevo',
    EMAIL_API_KEY: 'xkeysib-test-relay-key-123456',
    EMAIL_FROM: 'noreply@focusguard.app',
    EMAIL_FROM_NAME: 'FocusGuard'
  };

  try {
    // 1. Health check
    const health = await worker.fetch(new Request('https://relay.example.com/health'), env);
    assert.equal(health.status, 200);
    const hData = await health.json();
    assert.equal(hData.ok, true);
    assert.equal(hData.botUsername, 'FocusGuardOTPBot');
    assert.equal(hData.telegramEnabled, true);
    assert.equal(hData.emailEnabled, true);

    // 2. Start 1-click Telegram pairing
    const pairStart = await worker.fetch(
      new Request('https://relay.example.com/v1/telegram/pair-start', {
        method: 'POST',
        headers: { 'CF-Connecting-IP': '1.2.3.4' }
      }),
      env
    );
    assert.equal(pairStart.status, 200);
    const { pairCode, inviteUrl } = await pairStart.json();
    assert.equal(inviteUrl, `https://t.me/FocusGuardOTPBot?start=${pairCode}`);

    // Status before partner taps Start -> paired: false
    const beforePoll = await worker.fetch(
      new Request(`https://relay.example.com/v1/telegram/pair-status?code=${pairCode}`),
      env
    );
    assert.equal((await beforePoll.json()).paired, false);

    // 3. Telegram webhook rejects bad secret, accepts valid secret + /start <pairCode>
    const badHook = await worker.fetch(
      new Request('https://relay.example.com/v1/telegram/webhook', {
        method: 'POST',
        headers: { 'X-Telegram-Bot-Api-Secret-Token': 'wrong' },
        body: JSON.stringify({})
      }),
      env
    );
    assert.equal(badHook.status, 403);

    const goodHook = await worker.fetch(
      new Request('https://relay.example.com/v1/telegram/webhook', {
        method: 'POST',
        headers: { 'X-Telegram-Bot-Api-Secret-Token': 'hook-secret-123' },
        body: JSON.stringify({
          message: {
            text: `/start ${pairCode}`,
            chat: { id: 99887766, first_name: 'Fahim', last_name: 'Bhaiya', username: 'fahim' }
          }
        })
      }),
      env
    );
    assert.equal(goodHook.status, 200);

    // 4. Poll status -> returns paired partner + signed partnerToken
    const afterPoll = await worker.fetch(
      new Request(`https://relay.example.com/v1/telegram/pair-status?code=${pairCode}`),
      env
    );
    const paired = await afterPoll.json();
    assert.equal(paired.paired, true);
    assert.equal(paired.chatId, '99887766');
    assert.equal(paired.name, 'Fahim Bhaiya');
    assert.ok(paired.partnerToken.includes('.'));

    // 5. Anti-spam: forged partnerToken is rejected (403)
    const forged = await worker.fetch(
      new Request('https://relay.example.com/v1/otp/send', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'CF-Connecting-IP': '1.2.3.4' },
        body: JSON.stringify({
          provider: 'telegram',
          target: '99887766',
          partnerToken: 'forged.token',
          kind: 'approval_otp',
          action: 'unlock',
          code: '123456'
        })
      }),
      env
    );
    assert.equal(forged.status, 403);

    // 6. Valid Telegram OTP succeeds with fixed template
    const okTg = await worker.fetch(
      new Request('https://relay.example.com/v1/otp/send', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'CF-Connecting-IP': '1.2.3.4' },
        body: JSON.stringify({
          provider: 'telegram',
          target: '99887766',
          partnerToken: paired.partnerToken,
          kind: 'approval_otp',
          action: 'uninstall',
          code: '654321',
          partnerName: 'Fahim Bhaiya'
        })
      }),
      env
    );
    assert.equal(okTg.status, 200);
    assert.ok(outbound[outbound.length - 1].body.text.includes('654321'));

    // 7. Zero-setup Email OTP succeeds via Brevo and enforces per-target rate limit (8/hr)
    for (let i = 0; i < 8; i++) {
      const em = await worker.fetch(
        new Request('https://relay.example.com/v1/otp/send', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json', 'CF-Connecting-IP': `10.0.0.${i + 1}` },
          body: JSON.stringify({
            provider: 'email',
            target: 'partner@gmail.com',
            kind: 'setup_otp',
            action: 'setup',
            code: '112233',
            partnerName: 'Partner'
          })
        }),
        env
      );
      assert.equal(em.status, 200);
    }
    const rateLimited = await worker.fetch(
      new Request('https://relay.example.com/v1/otp/send', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'CF-Connecting-IP': '10.0.0.99' },
        body: JSON.stringify({
          provider: 'email',
          target: 'partner@gmail.com',
          kind: 'setup_otp',
          action: 'setup',
          code: '112233',
          partnerName: 'Partner'
        })
      }),
      env
    );
    assert.equal(rateLimited.status, 429);
  } finally {
    globalThis.fetch = origFetch;
  }
});
