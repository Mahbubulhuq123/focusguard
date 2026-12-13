'use strict';

const crypto = require('node:crypto');
const fs = require('node:fs');
const http = require('node:http');
const https = require('node:https');
const path = require('node:path');
const tls = require('node:tls');

// Paste your deployed Cloudflare Worker URL here (e.g. 'https://focusguard-otp-relay.<subdomain>.workers.dev')
// to enable zero-setup Telegram & Email OTP for all users out of the box.
const DEFAULT_RELAY_URL = String(process.env.FOCUSGUARD_RELAY_URL || 'https://focusguard-otp-relay.focusguard-app.workers.dev').trim();

const BOT_TOKEN_RE = /^\d{6,15}:[A-Za-z0-9_-]{20,80}$/;
const CHAT_ID_RE = /^-?\d{5,20}$/;
const EMAIL_RE = /^[^\s@<>]+@[^\s@<>]+\.[^\s@<>]{2,}$/;
const RESEND_KEY_RE = /^re_[A-Za-z0-9_-]{10,120}$/;
const BREVO_KEY_RE = /^[A-Za-z0-9._-]{16,200}$/;
const PARTNER_TOKEN_RE = /^[A-Za-z0-9._-]{16,300}$/;

function validateBotToken(token) {
  const clean = String(token || '').trim();
  if (!BOT_TOKEN_RE.test(clean)) {
    throw new Error('Invalid Telegram Bot Token format (expected 123456789:ABC...).');
  }
  return clean;
}

function validateChatId(chatId) {
  const clean = String(chatId || '').trim();
  if (!CHAT_ID_RE.test(clean)) {
    throw new Error('Invalid Telegram Chat ID (expected numeric ID).');
  }
  return clean;
}

function validateEmail(addr) {
  const clean = String(addr || '').trim().toLowerCase();
  if (!clean || clean.length > 254 || /[\r\n]/.test(clean) || !EMAIL_RE.test(clean)) {
    throw new Error('Invalid email address (example: partner@gmail.com).');
  }
  return clean;
}

function validateEmailAppPassword(pass) {
  const raw = String(pass || '');
  if (/[\r\n]/.test(raw)) {
    throw new Error('Invalid email App Password.');
  }
  const clean = raw.replace(/\s+/g, '');
  if (clean.length < 8 || clean.length > 128) {
    throw new Error('Invalid App Password (expected 16-character Gmail App Password).');
  }
  return clean;
}

function validateResendKey(key) {
  const clean = String(key || '').trim();
  if (!RESEND_KEY_RE.test(clean)) {
    throw new Error('Invalid Resend API Key (expected key starting with re_...).');
  }
  return clean;
}

function validateBrevoKey(key) {
  const clean = String(key || '').trim();
  if (!BREVO_KEY_RE.test(clean)) {
    throw new Error('Invalid Brevo API Key.');
  }
  return clean;
}

function validatePartnerToken(tok) {
  const clean = String(tok || '').trim();
  if (!PARTNER_TOKEN_RE.test(clean)) {
    throw new Error('Invalid Telegram partner pairing token.');
  }
  return clean;
}

function validateRelayUrl(urlStr) {
  const raw = String(urlStr || '').trim().replace(/\/+$/, '');
  let parsed;
  try {
    parsed = new URL(raw);
  } catch {
    throw new Error('Invalid FocusGuard Relay URL.');
  }
  const isLocal = parsed.hostname === '127.0.0.1' || parsed.hostname === 'localhost';
  if (parsed.protocol !== 'https:' && !(parsed.protocol === 'http:' && isLocal)) {
    throw new Error('Relay URL must use HTTPS.');
  }
  return raw;
}

function maskEmail(email) {
  const s = String(email || '').trim();
  const at = s.indexOf('@');
  if (at < 0) return s ? '****' : '';
  const local = s.slice(0, at);
  const domain = s.slice(at);
  if (local.length <= 2) return '***' + domain;
  return local.slice(0, 2) + '***' + domain;
}

function resolveSmtpHost(senderEmail) {
  const lower = String(senderEmail || '').toLowerCase();
  if (/@yahoo\./i.test(lower)) return 'smtp.mail.yahoo.com';
  if (/@zoho\./i.test(lower)) return 'smtp.zoho.com';
  return 'smtp.gmail.com';
}

function formatEmailPayload({ senderEmail, toEmail, subject, text, dateStr }) {
  const cleanHeader = (v) => String(v || '').replace(/[\r\n]+/g, ' ').trim();
  const headers = [
    `From: FocusGuard <${cleanHeader(senderEmail)}>`,
    `To: <${cleanHeader(toEmail)}>`,
    `Subject: ${cleanHeader(subject || 'FocusGuard Security Notice')}`,
    `Date: ${dateStr || new Date().toUTCString()}`,
    'MIME-Version: 1.0',
    'Content-Type: text/plain; charset=utf-8'
  ].join('\r\n');

  // RFC 5321 dot-stuffing on body lines starting with '.'
  const normalizedBody = String(text || '')
    .replace(/\r\n/g, '\n')
    .replace(/\r/g, '\n')
    .split('\n')
    .map((line) => (line.startsWith('.') ? '.' + line : line))
    .join('\r\n');

  return `${headers}\r\n\r\n${normalizedBody}\r\n.\r\n`;
}

function maskChatId(chatId) {
  const s = String(chatId || '');
  if (!s) return '';
  if (s.length <= 4) return '****';
  return '****' + s.slice(-4);
}

function telegramApiRequest(botToken, method, payload) {
  const token = validateBotToken(botToken);
  return new Promise((resolve, reject) => {
    const body = payload ? JSON.stringify(payload) : '';
    const req = https.request(
      {
        hostname: 'api.telegram.org',
        port: 443,
        path: `/bot${token}/${method}`,
        method: payload ? 'POST' : 'GET',
        headers: payload
          ? { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(body) }
          : {},
        timeout: 6000
      },
      (res) => {
        const chunks = [];
        res.on('data', (c) => chunks.push(c));
        res.on('end', () => {
          let parsed;
          try {
            parsed = JSON.parse(Buffer.concat(chunks).toString('utf8'));
          } catch {
            return reject(new Error(`Telegram returned HTTP ${res.statusCode}`));
          }
          if (!parsed.ok) {
            return reject(new Error(parsed.description || `Telegram API error (${res.statusCode})`));
          }
          resolve(parsed.result);
        });
      }
    );
    req.on('timeout', () => {
      req.destroy();
      reject(new Error('Telegram API timed out. Check internet connection.'));
    });
    req.on('error', (err) => reject(new Error(`Telegram connection failed: ${err.message}`)));
    if (body) req.write(body);
    req.end();
  });
}

async function sendTelegramMessage(botToken, chatId, text) {
  const cleanChat = validateChatId(chatId);
  return telegramApiRequest(botToken, 'sendMessage', {
    chat_id: cleanChat,
    text: String(text || '').slice(0, 3500)
  });
}

function sendEmailMessage({ senderEmail, appPassword, toEmail, subject, text, host, port = 465 }) {
  const cleanFrom = validateEmail(senderEmail);
  const cleanTo = validateEmail(toEmail);
  const cleanPass = validateEmailAppPassword(appPassword);
  const smtpHost = host || resolveSmtpHost(cleanFrom);
  const payload = formatEmailPayload({ senderEmail: cleanFrom, toEmail: cleanTo, subject, text });

  return new Promise((resolve, reject) => {
    let settled = false;
    let buf = '';
    let pendingLines = [];
    let waiter = null;

    const fail = (err) => {
      if (settled) return;
      settled = true;
      try { socket.destroy(); } catch { /* ignore */ }
      reject(err instanceof Error ? err : new Error(String(err)));
    };

    const socket = tls.connect({
      host: smtpHost,
      port,
      servername: smtpHost,
      rejectUnauthorized: true
    });
    socket.setTimeout(12000);
    socket.setEncoding('utf8');

    const flushWaiter = () => {
      if (!waiter) return;
      let idx;
      while ((idx = buf.indexOf('\r\n')) !== -1) {
        const line = buf.slice(0, idx);
        buf = buf.slice(idx + 2);
        pendingLines.push(line);
        const m = line.match(/^(\d{3}) (.*)$/);
        if (m) {
          const w = waiter;
          const lines = pendingLines;
          waiter = null;
          pendingLines = [];
          w.resolve({ code: Number(m[1]), text: m[2], lines });
          return;
        }
      }
    };

    socket.on('data', (chunk) => {
      buf += chunk;
      flushWaiter();
    });
    socket.on('timeout', () => fail(new Error(`Email SMTP timed out connecting to ${smtpHost}:${port}.`)));
    socket.on('error', (err) => fail(new Error(`Email connection failed (${smtpHost}): ${err.message}`)));
    socket.on('close', () => {
      if (!settled) fail(new Error('Email SMTP connection closed unexpectedly.'));
    });

    const readReply = () => new Promise((res, rej) => {
      waiter = { resolve: res, reject: rej };
      flushWaiter();
    });

    const cmd = async (line, expectedCodes) => {
      if (line !== null) socket.write(line + '\r\n');
      const reply = await readReply();
      if (!expectedCodes.includes(reply.code)) {
        if (reply.code === 535) {
          throw new Error('Email login failed (535). Use a 16-character Gmail App Password (not your regular Gmail password).');
        }
        throw new Error(`SMTP error (${reply.code}): ${reply.text || 'Rejected by mail server'}`);
      }
      return reply;
    };

    socket.once('secureConnect', async () => {
      try {
        await cmd(null, [220]);
        await cmd('EHLO focusguard.local', [250]);
        const authBlob = Buffer.from(`\u0000${cleanFrom}\u0000${cleanPass}`, 'utf8').toString('base64');
        await cmd(`AUTH PLAIN ${authBlob}`, [235]);
        await cmd(`MAIL FROM:<${cleanFrom}>`, [250]);
        await cmd(`RCPT TO:<${cleanTo}>`, [250, 251]);
        await cmd('DATA', [354]);
        socket.write(payload);
        await cmd(null, [250]);
        try { socket.write('QUIT\r\n'); } catch { /* ignore */ }
        if (!settled) {
          settled = true;
          socket.end();
          resolve({ ok: true });
        }
      } catch (err) {
        fail(err);
      }
    });
  });
}

async function detectLatestChatId(botToken) {
  const updates = await telegramApiRequest(botToken, 'getUpdates?limit=15');
  if (!Array.isArray(updates) || updates.length === 0) {
    let botHint = 'your bot';
    try {
      const me = await telegramApiRequest(botToken, 'getMe');
      if (me && me.username) {
        botHint = `@${me.username} (https://t.me/${me.username})`;
      }
    } catch { /* ignore */ }
    throw new Error(`No messages found on ${botHint} yet. Open ${botHint} in Telegram, tap Start (/start) or send "hi", then click Auto-Detect again.`);
  }
  for (let i = updates.length - 1; i >= 0; i--) {
    const u = updates[i];
    const chat = u?.message?.chat || u?.edited_message?.chat || u?.my_chat_member?.chat;
    if (chat && chat.id) {
      const name = [chat.first_name, chat.last_name].filter(Boolean).join(' ').trim() || chat.title || chat.username || 'Partner';
      return {
        chatId: String(chat.id),
        name: name.slice(0, 80),
        username: chat.username ? `@${chat.username}` : ''
      };
    }
  }
  throw new Error('Could not find a chat ID. Ask your partner to send /start to your bot in Telegram.');
}

function getPartnerKeyPath(dataDir) {
  return path.join(dataDir, 'partner.key');
}

function loadPartnerBotToken(dataDir) {
  const p = getPartnerKeyPath(dataDir);
  if (!fs.existsSync(p)) return '';
  try {
    return fs.readFileSync(p, 'utf8').trim();
  } catch {
    return '';
  }
}

function httpsJsonPost(hostname, reqPath, headers, payload, timeoutMs = 12000) {
  return new Promise((resolve, reject) => {
    const body = JSON.stringify(payload);
    const req = https.request(
      {
        hostname,
        port: 443,
        path: reqPath,
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Accept: 'application/json',
          'User-Agent': 'FocusGuard/1.0',
          'Content-Length': Buffer.byteLength(body),
          ...headers
        },
        timeout: timeoutMs
      },
      (res) => {
        const chunks = [];
        res.on('data', (c) => chunks.push(c));
        res.on('end', () => {
          const raw = Buffer.concat(chunks).toString('utf8');
          let parsed = null;
          try { parsed = JSON.parse(raw); } catch { /* ignore */ }
          if (res.statusCode >= 400) {
            const detail =
              (parsed && (parsed.message || parsed.error || parsed.detail)) ||
              raw.slice(0, 180) ||
              `HTTP ${res.statusCode}`;
            return reject(new Error(`${hostname} error (${res.statusCode}): ${detail}`));
          }
          resolve(parsed || { ok: true });
        });
      }
    );
    req.on('timeout', () => {
      req.destroy();
      reject(new Error(`Request to ${hostname} timed out. Check internet connection.`));
    });
    req.on('error', (err) => reject(new Error(`Connection to ${hostname} failed: ${err.message}`)));
    req.write(body);
    req.end();
  });
}

async function sendResendEmail({ apiKey, senderEmail, toEmail, subject, text }) {
  const cleanKey = validateResendKey(apiKey);
  const cleanTo = validateEmail(toEmail);
  const fromAddr = senderEmail && String(senderEmail).trim()
    ? validateEmail(senderEmail)
    : 'onboarding@resend.dev';
  return httpsJsonPost(
    'api.resend.com',
    '/emails',
    { Authorization: `Bearer ${cleanKey}` },
    {
      from: `FocusGuard <${fromAddr}>`,
      to: [cleanTo],
      subject: String(subject || 'FocusGuard Security Notice').replace(/[\r\n]+/g, ' ').trim(),
      text: String(text || '')
    }
  );
}

async function sendBrevoEmail({ apiKey, senderEmail, toEmail, subject, text }) {
  const cleanKey = validateBrevoKey(apiKey);
  const cleanTo = validateEmail(toEmail);
  const fromAddr = senderEmail && String(senderEmail).trim()
    ? validateEmail(senderEmail)
    : cleanTo;
  return httpsJsonPost(
    'api.brevo.com',
    '/v3/smtp/email',
    { 'api-key': cleanKey },
    {
      sender: { name: 'FocusGuard', email: fromAddr },
      to: [{ email: cleanTo }],
      subject: String(subject || 'FocusGuard Security Notice').replace(/[\r\n]+/g, ' ').trim(),
      textContent: String(text || '')
    }
  );
}

function sendEmail({ emailService = 'smtp', senderEmail, appPassword, toEmail, subject, text, host, port }) {
  if (emailService === 'resend') {
    return sendResendEmail({ apiKey: appPassword, senderEmail, toEmail, subject, text });
  }
  if (emailService === 'brevo') {
    return sendBrevoEmail({ apiKey: appPassword, senderEmail, toEmail, subject, text });
  }
  return sendEmailMessage({ senderEmail: senderEmail || toEmail, appPassword, toEmail, subject, text, host, port });
}

function relayRequest(relayUrl, method, reqPath, payload = null, timeoutMs = 12000) {
  const base = validateRelayUrl(relayUrl);
  const full = new URL(reqPath, base + '/');
  const mod = full.protocol === 'http:' ? http : https;
  return new Promise((resolve, reject) => {
    const body = payload !== null ? JSON.stringify(payload) : '';
    const headers = {
      Accept: 'application/json',
      'User-Agent': 'FocusGuard/1.0'
    };
    if (body) {
      headers['Content-Type'] = 'application/json';
      headers['Content-Length'] = Buffer.byteLength(body);
    }
    const req = mod.request(
      {
        hostname: full.hostname,
        port: full.port || (full.protocol === 'http:' ? 80 : 443),
        path: full.pathname + full.search,
        method,
        headers,
        timeout: timeoutMs
      },
      (res) => {
        const chunks = [];
        res.on('data', (c) => chunks.push(c));
        res.on('end', () => {
          const raw = Buffer.concat(chunks).toString('utf8');
          let parsed = null;
          try { parsed = JSON.parse(raw); } catch { /* ignore */ }
          if (res.statusCode >= 400) {
            const detail = (parsed && (parsed.error || parsed.message)) || raw.slice(0, 180) || `HTTP ${res.statusCode}`;
            return reject(new Error(detail));
          }
          resolve(parsed || { ok: true });
        });
      }
    );
    req.on('timeout', () => {
      req.destroy();
      reject(new Error('FocusGuard OTP Relay timed out. Check internet connection.'));
    });
    req.on('error', (err) => reject(new Error(`FocusGuard OTP Relay connection failed: ${err.message}`)));
    if (body) req.write(body);
    req.end();
  });
}

function startRelayTelegramPair(relayUrl) {
  return relayRequest(relayUrl, 'POST', '/v1/telegram/pair-start', {});
}

function checkRelayTelegramPair(relayUrl, pairCode) {
  const clean = String(pairCode || '').trim().toUpperCase();
  if (!/^[A-Z0-9]{8,20}$/.test(clean)) {
    throw new Error('Invalid Telegram pairing code.');
  }
  return relayRequest(relayUrl, 'GET', `/v1/telegram/pair-status?code=${encodeURIComponent(clean)}`);
}

function sendViaRelay({ relayUrl, provider, target, partnerToken = '', kind, code = '', action, partnerName = 'Partner' }) {
  return relayRequest(relayUrl, 'POST', '/v1/otp/send', {
    provider,
    target,
    partnerToken,
    kind,
    code,
    action,
    partnerName
  });
}

function savePartnerSecret(dataDir, secret, provider = 'telegram', emailService = 'smtp', managed = false) {
  if (managed) {
    if (provider === 'email') {
      deletePartnerBotToken(dataDir);
      return '';
    }
    const cleanTok = validatePartnerToken(secret);
    const p = getPartnerKeyPath(dataDir);
    const tmp = `${p}.tmp`;
    fs.mkdirSync(path.dirname(p), { recursive: true });
    fs.writeFileSync(tmp, cleanTok, 'utf8');
    fs.renameSync(tmp, p);
    return p;
  }
  let clean;
  if (provider === 'email') {
    if (emailService === 'resend') clean = validateResendKey(secret);
    else if (emailService === 'brevo') clean = validateBrevoKey(secret);
    else clean = validateEmailAppPassword(secret);
  } else {
    clean = validateBotToken(secret);
  }
  const p = getPartnerKeyPath(dataDir);
  const tmp = `${p}.tmp`;
  fs.mkdirSync(path.dirname(p), { recursive: true });
  fs.writeFileSync(tmp, clean, 'utf8');
  fs.renameSync(tmp, p);
  return p;
}

function savePartnerBotToken(dataDir, botToken) {
  return savePartnerSecret(dataDir, botToken, 'telegram');
}

function deletePartnerBotToken(dataDir) {
  const p = getPartnerKeyPath(dataDir);
  if (fs.existsSync(p)) {
    try { fs.unlinkSync(p); } catch { /* ignore */ }
  }
}

const loadPartnerSecret = loadPartnerBotToken;
const deletePartnerSecret = deletePartnerBotToken;

function sha256Buf(str) {
  return crypto.createHash('sha256').update(String(str)).digest();
}

class OtpManager {
  constructor({ nowFn = () => Date.now(), ttlMs = 5 * 60_000, resendCooldownMs = 30_000, maxAttempts = 5 } = {}) {
    this.nowFn = nowFn;
    this.ttlMs = ttlMs;
    this.resendCooldownMs = resendCooldownMs;
    this.maxAttempts = maxAttempts;
    this.records = new Map(); // purpose -> { hash, issuedAt, expiresAt, attempts, extraData }
  }

  issue(purpose, extraData = null) {
    const now = this.nowFn();
    const existing = this.records.get(purpose);
    if (existing && (now - existing.issuedAt) < this.resendCooldownMs) {
      const waitSec = Math.ceil((this.resendCooldownMs - (now - existing.issuedAt)) / 1000);
      throw new Error(`Please wait ${waitSec}s before requesting another code.`);
    }
    const code = String(crypto.randomInt(100000, 1000000));
    this.records.set(purpose, {
      hash: sha256Buf(code),
      issuedAt: now,
      expiresAt: now + this.ttlMs,
      attempts: 0,
      extraData
    });
    return code;
  }

  verify(purpose, rawCode) {
    const rec = this.records.get(purpose);
    if (!rec) return { ok: false, error: 'No active approval code. Request a new code first.' };
    const now = this.nowFn();
    if (now > rec.expiresAt) {
      this.records.delete(purpose);
      return { ok: false, error: 'Approval code expired. Request a new 6-digit code.' };
    }
    if (rec.attempts >= this.maxAttempts) {
      this.records.delete(purpose);
      return { ok: false, error: 'Too many wrong attempts. Request a new 6-digit code.' };
    }

    const clean = String(rawCode || '').trim().replace(/\s+/g, '');
    if (!/^\d{6}$/.test(clean)) {
      rec.attempts += 1;
      return { ok: false, error: 'Invalid 6-digit code.' };
    }

    const actual = sha256Buf(clean);
    if (actual.length === rec.hash.length && crypto.timingSafeEqual(actual, rec.hash)) {
      const extraData = rec.extraData;
      this.records.delete(purpose); // Single-use: consume immediately on match.
      return { ok: true, extraData };
    }

    rec.attempts += 1;
    if (rec.attempts >= this.maxAttempts) this.records.delete(purpose);
    return { ok: false, error: 'Incorrect 6-digit approval code.' };
  }
}

class AlertThrottler {
  constructor({ cooldownMs = 15 * 60_000, nowFn = () => Date.now() } = {}) {
    this.cooldownMs = cooldownMs;
    this.nowFn = nowFn;
    this.lastSent = new Map();
  }

  shouldSend(kind) {
    const now = this.nowFn();
    const prev = this.lastSent.get(kind) || 0;
    if (prev > 0 && (now - prev) < this.cooldownMs) return false;
    this.lastSent.set(kind, now);
    return true;
  }
}

module.exports = {
  DEFAULT_RELAY_URL,
  validateBotToken,
  validateChatId,
  validateEmail,
  validateEmailAppPassword,
  validateResendKey,
  validateBrevoKey,
  validatePartnerToken,
  validateRelayUrl,
  maskChatId,
  maskEmail,
  resolveSmtpHost,
  formatEmailPayload,
  sendTelegramMessage,
  sendEmailMessage,
  sendResendEmail,
  sendBrevoEmail,
  sendEmail,
  startRelayTelegramPair,
  checkRelayTelegramPair,
  sendViaRelay,
  detectLatestChatId,
  getPartnerKeyPath,
  loadPartnerBotToken,
  savePartnerBotToken,
  deletePartnerBotToken,
  loadPartnerSecret,
  savePartnerSecret,
  deletePartnerSecret,
  OtpManager,
  AlertThrottler
};
