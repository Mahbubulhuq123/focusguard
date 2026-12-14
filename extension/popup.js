'use strict';

const daemonPill = document.getElementById('daemon-pill');
const stateLabel = document.getElementById('state-label');
const stateDetail = document.getElementById('state-detail');

function reportBrowser() {
  let browser = 'chrome';
  if (navigator.brave && typeof navigator.brave.isBrave === 'function') browser = 'brave';
  else if (/Edg\//.test(navigator.userAgent)) browser = 'edge';
  chrome.runtime.sendMessage({ type: 'FG_REPORT_BROWSER', browser }).catch(() => {});
}

function formatRemaining(ms) {
  if (!ms || ms <= 0) return '';
  const mins = Math.ceil(ms / 60_000);
  const h = Math.floor(mins / 60);
  const m = mins % 60;
  return h > 0 ? `${h}h ${m}m remaining` : `${m}m remaining`;
}

function formatEnd12h(endsAt) {
  if (!endsAt || endsAt <= 0) return '';
  try {
    return new Date(endsAt).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit', hour12: true });
  } catch {
    return '';
  }
}

function render(resp) {
  if (!resp || !resp.daemonOnline) {
    daemonPill.textContent = 'Service Offline';
    daemonPill.className = 'pill pill-err';
    stateLabel.textContent = 'FocusGuard Service Unavailable';
    stateDetail.textContent = 'Run scripts/install.ps1 as Administrator to start FocusGuardService.';
    return;
  }

  daemonPill.textContent = 'Connected';
  daemonPill.className = 'pill pill-ok';
  const s = resp.status;
  if (s.clockTampered || s.configTampered) {
    stateLabel.textContent = s.activeScheduleName || 'Tamper Lock Active';
    stateDetail.textContent = s.clockTamperReason || 'Config integrity mismatch detected.';
    return;
  }
  if (s.active) {
    stateLabel.textContent = s.activeScheduleName || 'Focus Active';
    const rem = formatRemaining(s.remainingMs);
    const end12 = formatEnd12h(s.endsAt);
    stateDetail.textContent = end12 && rem
      ? `Until ${end12} (${rem})`
      : (rem || 'Blocking distracting sites & non-study YouTube');
  } else {
    stateLabel.textContent = 'Free Time';
    stateDetail.textContent = s.shieldLocked ? 'Shield locked and standing by.' : 'Setup pending: activate shield in FocusGuard Desktop App.';
  }
}

async function refresh() {
  const resp = await chrome.runtime.sendMessage({ type: 'FG_GET_STATUS', force: true });
  render(resp);
}

const scanBtn = document.getElementById('scan-subs-btn');
const scanMsg = document.getElementById('scan-msg');

scanBtn.addEventListener('click', async () => {
  scanBtn.disabled = true;
  scanBtn.textContent = 'Scanning YouTube...';
  scanMsg.className = 'msg msg-info';
  scanMsg.textContent = '';
  try {
    const resp = await chrome.runtime.sendMessage({ type: 'FG_SCAN_SUBSCRIPTIONS' });
    if (!resp?.ok) {
      scanMsg.className = 'msg';
      scanMsg.textContent = resp?.error || 'Could not scan subscriptions.';
    } else {
      scanMsg.className = 'msg msg-info';
      scanMsg.textContent = `Saved ${resp.count} channels! Click "Import YT Scan" in the FocusGuard Desktop App to whitelist educational channels.`;
    }
  } catch (err) {
    scanMsg.className = 'msg';
    scanMsg.textContent = err.message || 'Scan failed.';
  } finally {
    scanBtn.disabled = false;
    scanBtn.textContent = 'Scan My YT Subscriptions';
  }
});

reportBrowser();
refresh();
