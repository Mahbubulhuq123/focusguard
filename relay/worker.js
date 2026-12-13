// FocusGuard Zero-Setup OTP Relay (Cloudflare Worker — zero external dependencies)
// Holds the app owner's single Telegram Bot Token & Email API Key securely in Cloudflare Worker Secrets
// so FocusGuard desktop & Android users only enter a Partner Email or share a 1-click Telegram invite link.

const EMAIL_RE = /^[^\s@<>]+@[^\s@<>]+\.[^\s@<>]{2,}$/;
const CHAT_ID_RE = /^-?\d{5,20}$/;
const PAIR_CODE_RE = /^[A-Z0-9]{8,20}$/;
const OTP_CODE_RE = /^\d{6}$/;

const PAIR_ALPHABET = '23456789ABCDEFGHJKLMNPQRSTUVWXYZ';
const MAX_PER_TARGET_HOUR = 8;
const MAX_PER_IP_HOUR = 20;

const ALLOWED_ACTIONS = {
  setup: 'Verify Accountability Partner Setup',
  unlock: 'Unlock FocusGuard Settings',
  uninstall: 'UNINSTALL FocusGuard',
  update: 'Update FocusGuard',
  clock_tamper: 'System Clock Tampering Detected',
  config_tamper: 'Config File Integrity Mismatch',
  missing_heartbeat: 'Browser Extension Stopped Responding',
  emergency_start: '72-Hour Emergency Escape Started',
  emergency_cancel: '72-Hour Emergency Escape Cancelled',
  setup_complete: 'Accountability Partner Lock Activated',
  disabled: 'Protection Switched to Master Password'
};

function jsonResp(status, data) {
  return new Response(JSON.stringify(data), {
    status,
    headers: {
      'Content-Type': 'application/json; charset=utf-8',
      'Cache-Control': 'no-store'
    }
  });
}

function maskChatId(chatId) {
  const s = String(chatId || '');
  if (!s) return '';
  return s.length <= 4 ? '****' : '****' + s.slice(-4);
}

function sanitizePartnerName(raw) {
  const clean = String(raw || '').replace(/[^A-Za-z0-9 ._-]/g, '').trim().slice(0, 40);
  return clean || 'Partner';
}

function randomPairCode(len = 10) {
  const bytes = new Uint8Array(len);
  crypto.getRandomValues(bytes);
  let out = '';
  for (let i = 0; i < len; i++) {
    out += PAIR_ALPHABET[bytes[i] % PAIR_ALPHABET.length];
  }
  return out;
}

function base64UrlEncode(str) {
  const bytes = new TextEncoder().encode(str);
  let bin = '';
  for (const b of bytes) bin += String.fromCharCode(b);
  return btoa(bin).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '');
}

async function hmacHex(secret, message) {
  const enc = new TextEncoder();
  const key = await crypto.subtle.importKey(
    'raw',
    enc.encode(String(secret)),
    { name: 'HMAC', hash: 'SHA-256' },
    false,
    ['sign']
  );
  const sig = await crypto.subtle.sign('HMAC', key, enc.encode(String(message)));
  return Array.from(new Uint8Array(sig))
    .map((b) => b.toString(16).padStart(2, '0'))
    .join('');
}

function timingSafeEqualHex(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string' || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) {
    diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  }
  return diff === 0;
}

async function signPartnerToken(env, chatId) {
  const secret = env.RELAY_SIGNING_SECRET || env.TELEGRAM_BOT_TOKEN;
  if (!secret) throw new Error('Relay signing secret is not configured');
  const payload = base64UrlEncode(`tg:${chatId}`);
  const mac = await hmacHex(secret, payload);
  return `${payload}.${mac}`;
}

async function verifyPartnerToken(env, chatId, token) {
  const secret = env.RELAY_SIGNING_SECRET || env.TELEGRAM_BOT_TOKEN;
  if (!secret || typeof token !== 'string') return false;
  const parts = token.split('.');
  if (parts.length !== 2) return false;
  const expectedPayload = base64UrlEncode(`tg:${chatId}`);
  if (parts[0] !== expectedPayload) return false;
  const expectedMac = await hmacHex(secret, parts[0]);
  return timingSafeEqualHex(parts[1], expectedMac);
}

async function checkRateLimit(env, key, limit) {
  if (!env.PAIRINGS) return true;
  const hourBucket = Math.floor(Date.now() / 3_600_000);
  const kvKey = `rl:${hourBucket}:${key}`;
  const cur = Number((await env.PAIRINGS.get(kvKey)) || '0');
  if (cur >= limit) return false;
  await env.PAIRINGS.put(kvKey, String(cur + 1), { expirationTtl: 3700 });
  return true;
}

async function resolveBotUsername(env) {
  if (env.TELEGRAM_BOT_USERNAME) {
    return String(env.TELEGRAM_BOT_USERNAME).replace(/^@/, '').trim();
  }
  if (!env.TELEGRAM_BOT_TOKEN) return '';
  try {
    const res = await fetch(`https://api.telegram.org/bot${env.TELEGRAM_BOT_TOKEN}/getMe`);
    const data = await res.json();
    if (data && data.ok && data.result && data.result.username) {
      return String(data.result.username);
    }
  } catch { /* ignore */ }
  return '';
}

async function sendTelegram(env, chatId, text) {
  if (!env.TELEGRAM_BOT_TOKEN) {
    throw new Error('Telegram relay is not configured on this server.');
  }
  const res = await fetch(`https://api.telegram.org/bot${env.TELEGRAM_BOT_TOKEN}/sendMessage`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ chat_id: String(chatId), text: String(text).slice(0, 3000) })
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok || !data.ok) {
    throw new Error(data.description || `Telegram API error (${res.status})`);
  }
}

async function sendEmail(env, toEmail, subject, text) {
  if (!env.EMAIL_API_KEY) {
    throw new Error('Email relay is not configured on this server.');
  }
  const provider = String(env.EMAIL_PROVIDER || 'brevo').toLowerCase();
  const fromName = String(env.EMAIL_FROM_NAME || 'FocusGuard');
  const fromEmail = String(env.EMAIL_FROM || (provider === 'resend' ? 'onboarding@resend.dev' : '')).trim();

  if (provider === 'resend') {
    const res = await fetch('https://api.resend.com/emails', {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${env.EMAIL_API_KEY}`,
        'Content-Type': 'application/json'
      },
      body: JSON.stringify({
        from: `${fromName} <${fromEmail}>`,
        to: [toEmail],
        subject,
        text
      })
    });
    const data = await res.json().catch(() => ({}));
    if (!res.ok) throw new Error(data.message || data.error || `Resend error (${res.status})`);
    return;
  }

  if (!fromEmail) {
    throw new Error('EMAIL_FROM is required for Brevo relay.');
  }
  const res = await fetch('https://api.brevo.com/v3/smtp/email', {
    method: 'POST',
    headers: {
      'api-key': env.EMAIL_API_KEY,
      'Content-Type': 'application/json',
      Accept: 'application/json'
    },
    body: JSON.stringify({
      sender: { name: fromName, email: fromEmail },
      to: [{ email: toEmail }],
      subject,
      textContent: text
    })
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.message || data.code || `Brevo error (${res.status})`);
}

function buildFixedMessage({ kind, action, code, partnerName }) {
  const actionLabel = ALLOWED_ACTIONS[action];
  if (kind === 'setup_otp') {
    return {
      subject: 'FocusGuard Accountability Partner Setup Code',
      text:
        `[FocusGuard Partner Setup]\n` +
        `Verification Code: ${code}\n` +
        `Valid for: 5 minutes\n\n` +
        `Share this 6-digit code only if you agree to be the Accountability Partner (${partnerName}) for FocusGuard.`
    };
  }
  if (kind === 'approval_otp') {
    return {
      subject: `FocusGuard 6-Digit Approval Code (${actionLabel})`,
      text:
        `[FocusGuard Approval Code]\n` +
        `Action: ${actionLabel}\n` +
        `Code: ${code}\n` +
        `Valid for: 5 minutes\n\n` +
        `Share this 6-digit code only if you approve this request.`
    };
  }
  // Security/status alerts use fixed non-injectable templates only.
  return {
    subject: `FocusGuard Alert: ${actionLabel}`,
    text:
      `[FocusGuard Security Notice]\n` +
      `Event: ${actionLabel}\n` +
      `Partner: ${partnerName}\n\n` +
      `This is an automated notice from FocusGuard.`
  };
}

export default {
  async fetch(request, env = {}) {
    const url = new URL(request.url);
    const pathname = url.pathname;

    try {
      if (request.method === 'GET' && pathname === '/health') {
        const botUsername = await resolveBotUsername(env);
        return jsonResp(200, {
          ok: true,
          botUsername,
          telegramEnabled: Boolean(env.TELEGRAM_BOT_TOKEN),
          emailEnabled: Boolean(env.EMAIL_API_KEY)
        });
      }

      if (request.method === 'POST' && pathname === '/v1/telegram/webhook') {
        if (env.TELEGRAM_WEBHOOK_SECRET) {
          const hdr = request.headers.get('X-Telegram-Bot-Api-Secret-Token') || '';
          if (hdr !== env.TELEGRAM_WEBHOOK_SECRET) {
            return jsonResp(403, { error: 'Invalid webhook secret' });
          }
        }
        const update = await request.json().catch(() => ({}));
        const msg = update && (update.message || update.edited_message);
        const text = String(msg && msg.text ? msg.text : '').trim();
        const chat = msg && msg.chat;
        const match = text.match(/^\/start(?:@\w+)?\s+([A-Za-z0-9]{8,20})$/);
        if (match && chat && chat.id && env.PAIRINGS) {
          const code = match[1].toUpperCase();
          const existing = await env.PAIRINGS.get(`pair:${code}`);
          if (existing) {
            const name = [chat.first_name, chat.last_name].filter(Boolean).join(' ').trim() || chat.username || 'Partner';
            const rec = {
              status: 'paired',
              chatId: String(chat.id),
              name: name.slice(0, 60),
              username: chat.username ? `@${chat.username}` : '',
              pairedAt: Date.now()
            };
            await env.PAIRINGS.put(`pair:${code}`, JSON.stringify(rec), { expirationTtl: 600 });
            await sendTelegram(
              env,
              chat.id,
              `Connected to FocusGuard!\nGo back to FocusGuard and click "Check Partner Connected" to receive your 6-digit verification code.`
            ).catch(() => {});
          }
        }
        return jsonResp(200, { ok: true });
      }

      if (request.method === 'POST' && pathname === '/v1/telegram/pair-start') {
        if (!env.TELEGRAM_BOT_TOKEN) {
          return jsonResp(503, { error: 'Telegram relay is not configured on this server.' });
        }
        const ip = request.headers.get('CF-Connecting-IP') || 'unknown';
        if (!(await checkRateLimit(env, `ip:${ip}`, MAX_PER_IP_HOUR))) {
          return jsonResp(429, { error: 'Too many requests. Please try again later.' });
        }
        const botUsername = await resolveBotUsername(env);
        if (!botUsername) {
          return jsonResp(503, { error: 'Could not resolve Telegram bot username.' });
        }
        const pairCode = randomPairCode(10);
        if (env.PAIRINGS) {
          await env.PAIRINGS.put(
            `pair:${pairCode}`,
            JSON.stringify({ status: 'pending', createdAt: Date.now() }),
            { expirationTtl: 600 }
          );
        }
        return jsonResp(200, {
          ok: true,
          pairCode,
          botUsername,
          inviteUrl: `https://t.me/${botUsername}?start=${pairCode}`
        });
      }

      if (request.method === 'GET' && pathname === '/v1/telegram/pair-status') {
        const code = String(url.searchParams.get('code') || '').trim().toUpperCase();
        if (!PAIR_CODE_RE.test(code)) {
          return jsonResp(400, { error: 'Invalid pair code.' });
        }
        if (!env.PAIRINGS) {
          return jsonResp(503, { error: 'KV namespace PAIRINGS is not bound on this relay.' });
        }
        const raw = await env.PAIRINGS.get(`pair:${code}`);
        if (!raw) return jsonResp(404, { error: 'Invite link expired. Generate a new invite link.' });
        const rec = JSON.parse(raw);
        if (rec.status !== 'paired' || !rec.chatId) {
          return jsonResp(200, { ok: true, paired: false });
        }
        const partnerToken = await signPartnerToken(env, rec.chatId);
        return jsonResp(200, {
          ok: true,
          paired: true,
          chatId: rec.chatId,
          name: rec.name || 'Partner',
          username: rec.username || '',
          chatIdMasked: maskChatId(rec.chatId),
          partnerToken
        });
      }

      if (request.method === 'POST' && pathname === '/v1/otp/send') {
        const body = await request.json().catch(() => null);
        if (!body || typeof body !== 'object') {
          return jsonResp(400, { error: 'Invalid JSON payload.' });
        }
        const provider = body.provider === 'email' ? 'email' : (body.provider === 'telegram' ? 'telegram' : '');
        const kind = ['setup_otp', 'approval_otp', 'alert'].includes(body.kind) ? body.kind : '';
        const action = Object.prototype.hasOwnProperty.call(ALLOWED_ACTIONS, body.action) ? body.action : '';
        const partnerName = sanitizePartnerName(body.partnerName);
        const code = String(body.code || '').trim();

        if (!provider || !kind || !action) {
          return jsonResp(400, { error: 'Invalid provider, kind, or action.' });
        }
        if ((kind === 'setup_otp' || kind === 'approval_otp') && !OTP_CODE_RE.test(code)) {
          return jsonResp(400, { error: 'Valid 6-digit OTP code is required.' });
        }

        const ip = request.headers.get('CF-Connecting-IP') || 'unknown';
        if (!(await checkRateLimit(env, `ip:${ip}`, MAX_PER_IP_HOUR))) {
          return jsonResp(429, { error: 'Rate limit reached for this IP. Try again later.' });
        }

        const target = String(body.target || '').trim();
        const { subject, text } = buildFixedMessage({ kind, action, code, partnerName });

        if (provider === 'telegram') {
          if (!CHAT_ID_RE.test(target)) {
            return jsonResp(400, { error: 'Invalid Telegram chat ID.' });
          }
          const okToken = await verifyPartnerToken(env, target, String(body.partnerToken || ''));
          if (!okToken) {
            return jsonResp(403, { error: 'Invalid or missing Telegram partner token. Re-pair partner via invite link.' });
          }
          if (!(await checkRateLimit(env, `tg:${target}`, MAX_PER_TARGET_HOUR))) {
            return jsonResp(429, { error: 'Too many Telegram codes sent to this partner. Try again in an hour.' });
          }
          await sendTelegram(env, target, text);
          return jsonResp(200, { ok: true, provider: 'telegram' });
        }

        const cleanEmail = target.toLowerCase();
        if (!EMAIL_RE.test(cleanEmail) || cleanEmail.length > 254) {
          return jsonResp(400, { error: 'Invalid partner email address.' });
        }
        if (!(await checkRateLimit(env, `em:${cleanEmail}`, MAX_PER_TARGET_HOUR))) {
          return jsonResp(429, { error: 'Too many emails sent to this address. Try again in an hour.' });
        }
        await sendEmail(env, cleanEmail, subject, text);
        return jsonResp(200, { ok: true, provider: 'email' });
      }

      return jsonResp(404, { error: 'Not found' });
    } catch (err) {
      return jsonResp(502, { error: err && err.message ? err.message : 'Relay error' });
    }
  }
};
