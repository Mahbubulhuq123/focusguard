# FocusGuard

Free, open-source, zero-dependency Windows 10/11 study & work blocker inspired by **Lock Me Out** and **Regain** — featuring **YouTube Educational-Only Mode**, **Regular & Usage-Based Lockouts**, and **Zero-Setup Accountability Partner** uninstall protection.

## Quick Download & Install (Windows)

1. Make sure **Node.js 18+ LTS** is installed ([nodejs.org](https://nodejs.org/)).
2. Download `FocusGuard-Windows-v1.3.1.zip` from the GitHub **Releases** page and extract it.
3. Double-click **`Install-FocusGuard.cmd`** (approves UAC Administrator elevation) — installs in 1 click with **Uninstall Protection OFF by default**.
4. In **Brave** (`brave://extensions`), **Edge** (`edge://extensions`), and **Chrome** (`chrome://extensions`), turn on **Developer mode** → click **Load unpacked** → select `C:\ProgramData\FocusGuard\extension`.
5. Open the **FocusGuard** desktop app (from Desktop, Start Menu, or System Tray), confirm green **Online** heartbeat badges, and optionally turn ON **Uninstall Protection** in **Shield & System**.

## Uninstall Protection (OFF by Default — 3 Modes)

Uninstall Protection starts **OFF by default** on both Windows and Android so fresh installs work immediately without forced passwords. When you are ready to lock down FocusGuard:

1. Open **Shield & System → Uninstall & Settings Protection** and click **Enable Uninstall Protection**.
2. Confirm the **10-second "Are You Sure?"** prompt.
3. Pick your protection type:
   - **Master Password (Local Offline):** Unlock settings and uninstall using your Master Password.
   - **Telegram Accountability Partner (Zero-Setup 1-Click Invite Link):** Click **Generate Partner Invite Link**, share with your partner to tap **Start**, then verify the 6-digit code — no `@BotFather` or API keys needed.
   - **Email Accountability Partner (Zero-Setup):** Enter your partner's email address once and confirm with the 6-digit code — no SMTP passwords or API keys needed.

### Lock-In & Daily Usability Rules
- **Switching protection modes requires active unlock:** Once Telegram, Email, or Master Password protection is active, changing to a different protection mode (or disabling partner lock) requires unlocking with the **currently active** mode first.
- **Unlock-free daily usage:** Adding new schedules, blocked sites, YouTube channels, lockouts, and updating FocusGuard work without bothering your partner.
- **Protected actions:** Deleting or pausing schedules/lockouts, removing blocked sites or blocked YouTube channels, loosening rules, changing protection mode, ending FocusGuard from Task Manager, removing the FocusGuard browser extension, and uninstalling strictly require unlock (plus automatic tamper/uninstall partner alerts).
- **Safety net:** A **72-hour Emergency Escape** countdown (which immediately alerts your partner) prevents permanent lockout.
- **Advanced / Self-Hosted:** You can also expand **Advanced** in FocusGuard to use your own Telegram Bot Token, Resend API, Brevo API, Gmail/Yahoo SMTP, or self-host the free Cloudflare Worker Relay ([relay/README.md](relay/README.md)).

## Core Features

- **Native Offline Desktop App & System Tray:** Manage everything from `FocusGuardApp.exe` (Desktop, Start Menu, and System Tray) with **12-hour AM/PM time display** throughout.
- **Regular & Usage-Based Lockouts (Lock Me Out style):**
  - **Regular Lockout:** Quick presets (`25m`, `50m`, `2h`, `4h`), custom hours/minutes (up to 72h), **Lock Until Date & 12h Time** (up to 31 days), or scheduled on **Weekdays** / **Specific Dates & Monthday Ranges** (with optional **Repeat every month**).
  - **Usage-Based Lockouts:** Track active time on **Distracting Sites** or **All Browsers** and trigger automatic lockouts when limits are exceeded within a rolling window — active **Every Day**, on **Weekly Days**, or on **Monthday / Date Ranges** (with optional **Repeat every month**).
- **Weekly, Specific Date & Monthly Schedules:** Recurring weekly windows (including overnight ranges like `10:00 PM`–`2:00 AM`) or specific calendar / monthly day intervals (e.g., `Day 13 - 19 of every month`, `10:00 AM - 1:00 PM`).
- **OS + Browser Website Blocking:** Blocks distracting sites system-wide via Windows `hosts` (IPv4 + IPv6) and instantly inside **Brave**, **Edge**, and **Chrome** via MV3 `declarativeNetRequest`.
- **YouTube Educational-Only Mode:** During focus hours, hides Homepage feeds, Shorts, sidebar recommendations, endscreens, and (optionally) comments. Allows filtered search and plays videos only from your **Approved Educational Channel Whitelist** or YouTube's **`Education`** category (with explicit channel blocklist overrides).
- **Balanced Anti-Tamper Protection:** `NT AUTHORITY\SYSTEM` Windows Service + 1-minute watchdog task, Task Manager `PROCESS_TERMINATE` deny DACL + companion relaunch watchdog when Uninstall Protection is ON, FocusGuard-only browser extension removal & details shield (keeping `//extensions` open for managing all other extensions), HKLM browser policies (DoH off, Incognito/Guest disabled), 45s fail-closed extension heartbeat YouTube guard, clock-tamper detection, and HMAC config integrity checks — while keeping Terminal, PowerShell, Task Manager (for other apps), and DevTools usable for work.
- **1-Click In-App Self-Update & Tools:** Update silently from **Shield & System → Update FocusGuard Now** (or `Update-FocusGuard.cmd`), export/import offline JSON backups, and run **`Check-FocusGuard.cmd`** (`FocusGuard Doctor`) for health diagnostics.

## Android App (`android/`)

FocusGuard also includes a native **Kotlin + Jetpack Compose** Android app (Android 8.0+ / `minSdk 26`) sharing the exact same **Zero-Setup Cloudflare OTP Relay**:

- **Install Universal APK (All Architectures):** Download `FocusGuard-Android-v1.3.1-universal.apk` from the GitHub **Releases** page and sideload it on your Android phone (enable *Install unknown apps* if prompted). One single universal APK supports **all 4 Android CPU architectures** (`arm64-v8a`, `armeabi-v7a`, `x86_64`, `x86`) on Android 8.0+.
- **Android 13 / 14 / 15 ("Restricted setting" fix):** When enabling Accessibility for a sideloaded APK, Android may show *"Restricted setting"*. Open **Settings → Apps → FocusGuard → `⋮` (top-right menu) → Allow restricted settings**, then return and turn on **FocusGuard Blocker Shield** in Accessibility.
- **Battery Optimization Tip:** On Xiaomi, Samsung, Realme, or Oppo phones, set FocusGuard's battery setting to **Unrestricted** so background schedules and usage lockouts stay active.
- **Features:**
  - **Zero-Setup Protection Modes:** Master Password, 1-Click Telegram Invite Link (with Android Share Sheet), or 1-Field Email Partner OTP — switching protection modes requires unlocking with your active mode.
  - **App, Browser & YouTube Blocking (`AccessibilityService`):** Search & block distracting apps by **display name** (with live partial/similar suggestions — no package names needed), block domains in Chrome/Brave/Edge/Firefox/Samsung Internet, block YouTube Shorts, and auto-scan your subscribed YouTube channels (or import a PC FocusGuard backup / Takeout CSV) to whitelist educational channels in 1 click.
  - **Regular & Usage-Based Lockouts (`UsageStatsManager`):** Quick presets, custom duration, Lock Until Date & 12h Time, and automatic Usage-Based Lockouts with `Every Day`, `Weekdays`, or `Date / Monthday Range` (+ `Repeat every month`).
  - **Uninstall Protection (`DeviceAdminReceiver` + Settings Tamper Guard):** Prevents uninstalling FocusGuard or disabling Accessibility without unlocking first, and alerts your Accountability Partner.
- **Build from Source (JDK 21 + Android SDK):**
  ```powershell
  cd android
  .\gradlew.bat testDebugUnitTest assembleRelease
  ```
- **Permanent Release Signing (Optional CI Setup for Seamless Future Upgrades):** Add 4 GitHub Actions repository secrets (`ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`) so every new GitHub Release APK is signed with your permanent key and upgrades in-place without uninstalling.

## Privacy & Architecture

All schedules, blocked sites, YouTube channels, usage logs, and local keys stay 100% on your PC in `C:\ProgramData\FocusGuard`. The optional Cloudflare OTP Relay only delivers fixed, non-injectable 6-digit approval codes and security notices — it never receives or stores your browsing history, schedules, or settings (temporary Telegram pairing codes expire after 10 minutes).

## Quick Launchers & Development

| Action | Double-Click File | CLI Command |
|--------|-------------------|-------------|
| **Install** | `Install-FocusGuard.cmd` | `npm run install:win` |
| **Update (keeps settings)** | `Update-FocusGuard.cmd` | `npm run update:win` |
| **Health Check (Doctor)** | `Check-FocusGuard.cmd` | `npm run doctor` |
| **Uninstall** | `Uninstall-FocusGuard.cmd` | `npm run uninstall:win` |
| **Verify & Test (31 checks)** | — | `npm run check` |
| **Build Windows Release ZIP** | — | `npm run package:win` |

## Emergency Recovery

If you lose access to your active unlock method, boot Windows into **Safe Mode**, stop/delete `FocusGuardService`, remove `C:\ProgramData\FocusGuard` and `C:\ProgramData\Microsoft\Windows\Start Menu\Programs\FocusGuard`, clear the FocusGuard block from `C:\Windows\System32\drivers\etc\hosts`, and delete `HKLM\SOFTWARE\Policies\{Google\Chrome,BraveSoftware\Brave,Microsoft\Edge}` plus `HKLM\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\FocusGuard`.

## License

[MIT](LICENSE)
