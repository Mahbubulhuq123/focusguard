'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const {
  validateBotToken,
  validateChatId,
  validateEmail,
  validateEmailAppPassword,
  validateResendKey,
  validateBrevoKey,
  maskChatId,
  maskEmail,
  resolveSmtpHost,
  formatEmailPayload,
  OtpManager,
  AlertThrottler
} = require('../daemon/telegram');

test('Telegram & Email validators, masking, SMTP host, and payload framing work safely', () => {
  assert.equal(validateBotToken('123456789:AAH_validTokenString_1234567890'), '123456789:AAH_validTokenString_1234567890');
  assert.throws(() => validateBotToken('not-a-token'));
  assert.equal(validateChatId('987654321'), '987654321');
  assert.equal(validateChatId('-1001234567890'), '-1001234567890');
  assert.throws(() => validateChatId('abc123'));

  assert.equal(validateEmail('  Partner@Gmail.COM '), 'partner@gmail.com');
  assert.throws(() => validateEmail('not-an-email'));
  assert.throws(() => validateEmail('bad\r\n@gmail.com'));

  // Spaces in Google 16-char App Passwords are stripped cleanly
  assert.equal(validateEmailAppPassword('abcd efgh ijkl mnop'), 'abcdefghijklmnop');
  assert.throws(() => validateEmailAppPassword('short'));
  assert.throws(() => validateEmailAppPassword('bad\npassword'));

  assert.equal(validateResendKey('re_1234567890abcdef'), 're_1234567890abcdef');
  assert.throws(() => validateResendKey('not_resend_key'));
  assert.equal(validateBrevoKey('xkeysib-1234567890abcdef123456'), 'xkeysib-1234567890abcdef123456');
  assert.throws(() => validateBrevoKey('short'));

  assert.equal(maskChatId('987654321'), '****4321');
  assert.equal(maskChatId('123'), '****');
  assert.equal(maskChatId(''), '');
  assert.equal(maskEmail('partner@gmail.com'), 'pa***@gmail.com');
  assert.equal(maskEmail('ab@gmail.com'), '***@gmail.com');
  assert.equal(maskEmail(''), '');

  assert.equal(resolveSmtpHost('user@gmail.com'), 'smtp.gmail.com');
  assert.equal(resolveSmtpHost('user@yahoo.com'), 'smtp.mail.yahoo.com');
  assert.equal(resolveSmtpHost('user@zoho.com'), 'smtp.zoho.com');

  // RFC 5322 header CR/LF sanitization + RFC 5321 dot-stuffing
  const raw = formatEmailPayload({
    senderEmail: 'from@gmail.com',
    toEmail: 'to@gmail.com',
    subject: 'Code\r\nBcc: evil@example.com',
    text: 'Line 1\n.Leading dot\nLine 3',
    dateStr: 'Thu, 10 Dec 2026 15:00:00 GMT'
  });
  assert.ok(raw.includes('Subject: Code Bcc: evil@example.com\r\n'));
  assert.ok(raw.includes('Line 1\r\n..Leading dot\r\nLine 3\r\n.\r\n'));
});

test('OtpManager enforces 6-digit single-use codes, purpose binding, expiry, lockout, and resend cooldown', () => {
  let now = 1_700_000_000_000;
  const mgr = new OtpManager({ nowFn: () => now, ttlMs: 5 * 60_000, resendCooldownMs: 30_000, maxAttempts: 5 });

  const code = mgr.issue('unlock', { who: 'test' });
  assert.match(code, /^\d{6}$/);

  // Resend cooldown prevents rapid spam
  assert.throws(() => mgr.issue('unlock'), /wait/i);

  // Wrong purpose rejected
  assert.equal(mgr.verify('uninstall', code).ok, false);

  // Wrong code increments attempts
  assert.equal(mgr.verify('unlock', '000000').ok, false);

  // Correct code succeeds once and is consumed
  const okRes = mgr.verify('unlock', code);
  assert.equal(okRes.ok, true);
  assert.deepEqual(okRes.extraData, { who: 'test' });
  assert.equal(mgr.verify('unlock', code).ok, false);

  // Expiry check
  now += 31_000;
  const code2 = mgr.issue('update');
  now += 5 * 60_000 + 1;
  assert.equal(mgr.verify('update', code2).ok, false);

  // Lockout after 5 wrong attempts
  now += 31_000;
  const code3 = mgr.issue('uninstall');
  for (let i = 0; i < 5; i++) {
    const wrong = code3 === '111111' ? '222222' : '111111';
    assert.equal(mgr.verify('uninstall', wrong).ok, false);
  }
  // Even the real code is invalidated after 5 failed attempts
  assert.equal(mgr.verify('uninstall', code3).ok, false);
});

test('AlertThrottler rate-limits repeated alerts per kind', () => {
  let now = 1_700_000_000_000;
  const throttler = new AlertThrottler({ cooldownMs: 15 * 60_000, nowFn: () => now });

  assert.equal(throttler.shouldSend('clock_tamper'), true);
  assert.equal(throttler.shouldSend('clock_tamper'), false);
  assert.equal(throttler.shouldSend('missing_heartbeat'), true);

  now += 15 * 60_000 + 1;
  assert.equal(throttler.shouldSend('clock_tamper'), true);
});
