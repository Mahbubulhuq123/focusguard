# FocusGuard Free Zero-Setup OTP Relay (Cloudflare Workers)

Deploy this single-file Cloudflare Worker (100% free tier: **100,000 requests/day**) so **every FocusGuard Windows & Android user** can activate **Telegram** or **Email** Uninstall Protection with zero BotFather tokens, zero API keys, and zero App Passwords.

## 3-Minute Setup

1. **Create a free Cloudflare account** at [dash.cloudflare.com](https://dash.cloudflare.com/) and login with Wrangler:
   ```powershell
   cd relay
   npx wrangler login
   ```
2. **Create the free KV namespace** (stores 10-min Telegram invite pairings & anti-spam rate limits):
   ```powershell
   npx wrangler kv namespace create PAIRINGS
   ```
   Copy the printed `id` into `relay/wrangler.toml` under `[[kv_namespaces]]`.
3. **Set your secrets privately in Cloudflare** (NEVER commit secrets to GitHub):
   ```powershell
   npx wrangler secret put TELEGRAM_BOT_TOKEN
   npx wrangler secret put TELEGRAM_WEBHOOK_SECRET
   npx wrangler secret put RELAY_SIGNING_SECRET
   npx wrangler secret put EMAIL_API_KEY
   ```
   And set `EMAIL_FROM` + `TELEGRAM_BOT_USERNAME` in `relay/wrangler.toml` `[vars]`.
4. **Deploy the Worker:**
   ```powershell
   npx wrangler deploy
   ```
   Copy your live Worker URL (e.g. `https://focusguard-otp-relay.<your-subdomain>.workers.dev`).
5. **Register the Telegram Webhook once** (so 1-click `t.me/<bot>?start=CODE` links pair automatically):
   ```powershell
   curl -X POST "https://api.telegram.org/bot<YOUR_BOT_TOKEN>/setWebhook" `
     -H "Content-Type: application/json" `
     -d '{"url":"https://focusguard-otp-relay.<your-subdomain>.workers.dev/v1/telegram/webhook","secret_token":"<YOUR_WEBHOOK_SECRET>"}'
   ```
6. **Point FocusGuard at your Worker URL:**
   Set `DEFAULT_RELAY_URL` in `daemon/telegram.js` (or `FOCUSGUARD_RELAY_URL` env var) to your Worker URL, and rebuild/release FocusGuard!

## Security & Anti-Abuse Protections Built In
- **Fixed message templates only:** Callers cannot inject custom spam text — only allowlisted FocusGuard OTP & security alert templates are ever sent.
- **HMAC-signed Telegram `partnerToken`:** Prevents sending unsolicited messages to arbitrary Telegram chat IDs; only partners who tapped **Start** on your invite link receive a valid token.
- **Rate limits:** Max 8 messages/hour per recipient and 20 requests/hour per IP.
