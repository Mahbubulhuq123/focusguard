'use strict';

const DAY_NAMES = ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'];
const BROWSER_LABELS = { brave: 'Brave', edge: 'Edge', chrome: 'Chrome' };

let status = null;
let authToken = '';
let activeTab = 'schedules';

const $ = (id) => document.getElementById(id);

function showAlert(msg, isError = false) {
  const el = $('global-alert');
  if (!msg) {
    el.classList.add('hidden');
    el.textContent = '';
    return;
  }
  el.textContent = msg;
  el.classList.toggle('is-error', isError);
  el.classList.remove('hidden');
}

async function api(path, { method = 'GET', body, auth = false } = {}) {
  const headers = { 'Content-Type': 'application/json' };
  if (auth && authToken) headers.Authorization = `Bearer ${authToken}`;
  const res = await fetch(path, {
    method,
    headers,
    body: body !== undefined ? JSON.stringify(body) : undefined
  });
  const data = await res.json().catch(() => ({}));
  if (res.status === 401 && auth) {
    authToken = '';
    updateAuthUi();
  }
  if (!res.ok) throw new Error(data.error || `Request failed (${res.status})`);
  return data;
}

function formatRemaining(ms) {
  if (!ms || ms <= 0) return '';
  const mins = Math.ceil(ms / 60_000);
  const h = Math.floor(mins / 60);
  const m = mins % 60;
  return h > 0 ? `${h}h ${m}m left` : `${m}m left`;
}

function updateAuthUi() {
  const unlocked = Boolean(authToken);
  $('lock-badge').textContent = unlocked ? 'Settings Unlocked' : 'Settings Locked';
  $('lock-badge').className = unlocked ? 'badge badge-ok' : 'badge badge-muted';
  $('unlock-btn').classList.toggle('hidden', unlocked);
  $('lock-btn').classList.toggle('hidden', !unlocked);

  for (const el of document.querySelectorAll('.auth-only')) {
    el.classList.toggle('hidden', !unlocked);
  }
  for (const el of document.querySelectorAll('.auth-control')) {
    el.disabled = !unlocked;
  }
  renderAllLists();
}

function renderStatus() {
  if (!status) return;

  if (status.version) {
    $('brand-sub').textContent = `v${status.version} — Windows 10 Pro Study & Work Shield`;
  }

  // Setup banner when shield is not locked yet.
  $('setup-banner').classList.toggle('hidden', Boolean(status.shieldLocked));

  if (status.clockTampered || status.configTampered) {
    $('status-title').textContent = status.activeScheduleName || 'Tamper Lock Active';
    $('status-sub').textContent = status.clockTamperReason || 'Config integrity mismatch detected.';
  } else if (status.active) {
    $('status-title').textContent = status.activeScheduleName || 'Focus Active';
    $('status-sub').textContent = formatRemaining(status.remainingMs) || 'Active schedule in progress';
  } else {
    $('status-title').textContent = 'Free Time';
    $('status-sub').textContent = 'No schedule active right now.';
  }

  $('stop-quick-btn').classList.toggle('hidden', !(status.quickFocusUntil > Date.now() && authToken));

  // Browser heartbeat pills.
  const pillsRoot = $('browser-pills');
  pillsRoot.textContent = '';
  for (const key of ['brave', 'edge', 'chrome']) {
    const info = status.heartbeats?.[key] || { online: false, running: false };
    const span = document.createElement('span');
    if (info.online) {
      span.className = 'badge badge-ok';
      span.textContent = `${BROWSER_LABELS[key]}: Online`;
    } else if (info.running) {
      span.className = 'badge badge-danger';
      span.textContent = `${BROWSER_LABELS[key]}: Missing Heartbeat`;
    } else {
      span.className = 'badge badge-muted';
      span.textContent = `${BROWSER_LABELS[key]}: Closed`;
    }
    pillsRoot.append(span);
  }

  if (status.missingHeartbeatBrowsers?.length > 0) {
    $('heartbeat-note').textContent =
      `YouTube fail-closed block active (missing extension heartbeat in: ${status.missingHeartbeatBrowsers.join(', ')}).`;
  } else {
    $('heartbeat-note').textContent = 'All running browsers are verified or closed.';
  }

  // Tamper card.
  if (status.clockTampered || status.configTampered) {
    $('tamper-state').textContent = 'Alert Active';
    $('tamper-sub').textContent = status.clockTamperReason || 'Config file was modified outside FocusGuard.';
    $('clear-clock-btn').classList.toggle('hidden', !(status.clockTampered && authToken));
  } else {
    $('tamper-state').textContent = status.shieldLocked ? 'Shield Locked' : 'Setup Pending';
    $('tamper-sub').textContent = status.shieldLocked
      ? 'HKLM policies, ACLs, clock guard & HMAC verified.'
      : 'Load extension in your browsers, then activate Shield Lock.';
    $('clear-clock-btn').classList.add('hidden');
  }

  // Shield tab info.
  const extUnlockRem = status.extensionsUnlockUntil > Date.now()
    ? ` Extensions page unlocked for ${formatRemaining(status.extensionsUnlockUntil)}.`
    : '';
  $('shield-status-text').textContent = status.shieldLocked
    ? `Shield policies and ACLs are active.${extUnlockRem}`
    : 'Shield Lock is not activated yet. Load the extension in Brave, Edge, and Chrome, then activate.';

  // Sync YouTube toggles.
  const yt = status.youtube || {};
  $('yt-edu-cat').checked = Boolean(yt.allowEducationCategory);
  $('yt-allow-search').checked = yt.allowSearch !== false;
  $('yt-hide-nonwhite').checked = Boolean(yt.hideNonWhitelistedInSearch);
  $('yt-hide-comments').checked = Boolean(yt.hideComments);

  renderAllLists();
}

function renderAllLists() {
  if (!status) return;
  renderSchedules();
  renderDomains();
  renderChannelList('yt-whitelist-list', status.youtube?.whitelistedChannels || [], 'whitelistedChannels');
  renderChannelList('yt-blocklist-list', status.youtube?.blockedChannels || [], 'blockedChannels');
}

function renderSchedules() {
  const root = $('schedules-list');
  root.textContent = '';
  const list = status.schedules || [];
  if (list.length === 0) {
    const p = document.createElement('p');
    p.className = 'muted';
    p.textContent = 'No schedules configured yet.';
    root.append(p);
    return;
  }

  for (const s of list) {
    const row = document.createElement('div');
    row.className = 'row-item';

    const meta = document.createElement('div');
    meta.className = 'row-meta';
    const title = document.createElement('div');
    title.className = 'row-title';
    title.textContent = s.name;
    const sub = document.createElement('div');
    sub.className = 'row-sub';
    const daysText = (s.days || []).map((d) => DAY_NAMES[d]).join(', ');
    const targetSites = Array.isArray(s.blockedDomains) && s.blockedDomains.length > 0
      ? `Sites: ${s.blockedDomains.join(', ')}`
      : 'All Blocked Sites';
    sub.textContent = `${s.start} - ${s.end}  |  ${daysText}  |  ${targetSites}`;
    meta.append(title, sub);

    const ctrls = document.createElement('div');
    ctrls.className = 'row-controls';

    const badge = document.createElement('span');
    badge.className = s.enabled ? 'badge badge-ok' : 'badge badge-muted';
    badge.textContent = s.enabled ? 'Enabled' : 'Paused';
    ctrls.append(badge);

    if (authToken) {
      const toggleBtn = document.createElement('button');
      toggleBtn.type = 'button';
      toggleBtn.className = 'btn btn-secondary btn-sm';
      toggleBtn.textContent = s.enabled ? 'Pause' : 'Enable';
      toggleBtn.addEventListener('click', () => {
        const next = status.schedules.map((item) =>
          item.id === s.id ? { ...item, enabled: !item.enabled } : item
        );
        savePatch({ schedules: next });
      });

      const delBtn = document.createElement('button');
      delBtn.type = 'button';
      delBtn.className = 'btn btn-secondary btn-sm';
      delBtn.textContent = 'Remove';
      delBtn.addEventListener('click', () => {
        const next = status.schedules.filter((item) => item.id !== s.id);
        savePatch({ schedules: next });
      });
      ctrls.append(toggleBtn, delBtn);
    }

    row.append(meta, ctrls);
    root.append(row);
  }
}

function renderDomains() {
  const root = $('domains-list');
  root.textContent = '';
  for (const domain of (status.blockedDomains || [])) {
    const chip = document.createElement('div');
    chip.className = 'domain-chip';
    const span = document.createElement('span');
    span.textContent = domain;
    chip.append(span);

    if (authToken) {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'chip-remove';
      btn.setAttribute('aria-label', `Remove ${domain}`);
      btn.textContent = '×';
      btn.addEventListener('click', () => {
        const next = status.blockedDomains.filter((d) => d !== domain);
        savePatch({ blockedDomains: next });
      });
      chip.append(btn);
    }
    root.append(chip);
  }
}

function renderChannelList(containerId, list, fieldKey) {
  const root = $(containerId);
  root.textContent = '';
  if (!list || list.length === 0) {
    const p = document.createElement('p');
    p.className = 'muted';
    p.textContent = fieldKey === 'whitelistedChannels'
      ? 'No educational channels whitelisted yet.'
      : 'No channels explicitly blocked.';
    root.append(p);
    return;
  }

  for (const ch of list) {
    const row = document.createElement('div');
    row.className = 'row-item';

    const meta = document.createElement('div');
    meta.className = 'row-meta';
    const title = document.createElement('div');
    title.className = 'row-title';
    title.textContent = ch.name || ch.handle || ch.id;
    const sub = document.createElement('div');
    sub.className = 'row-sub';
    sub.textContent = [ch.handle, ch.id].filter(Boolean).join('  |  ');
    meta.append(title, sub);
    row.append(meta);

    if (authToken) {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'btn btn-secondary btn-sm';
      btn.textContent = 'Remove';
      btn.addEventListener('click', () => {
        const nextList = list.filter((x) => (x.id || x.handle) !== (ch.id || ch.handle));
        savePatch({ youtube: { [fieldKey]: nextList } });
      });
      row.append(btn);
    }
    root.append(row);
  }
}

async function savePatch(patch) {
  showAlert('');
  try {
    status = await api('/api/config', { method: 'PUT', body: patch, auth: true });
    renderStatus();
    showAlert('Settings saved and enforced.');
  } catch (err) {
    showAlert(err.message, true);
  }
}

async function refreshStatus() {
  try {
    status = await api('/api/status');
    renderStatus();
  } catch (err) {
    showAlert(`Cannot reach FocusGuard daemon: ${err.message}`, true);
  }
}

// Build schedule day checkboxes.
(() => {
  const root = $('sched-days');
  DAY_NAMES.forEach((label, idx) => {
    const lbl = document.createElement('label');
    lbl.className = 'check-label';
    const cb = document.createElement('input');
    cb.type = 'checkbox';
    cb.value = String(idx);
    cb.checked = true;
    const sp = document.createElement('span');
    sp.textContent = label;
    lbl.append(cb, sp);
    root.append(lbl);
  });
})();

// Tab switching.
for (const tabBtn of document.querySelectorAll('.tab')) {
  tabBtn.addEventListener('click', () => {
    activeTab = tabBtn.dataset.tab;
    for (const b of document.querySelectorAll('.tab')) {
      const active = b.dataset.tab === activeTab;
      b.classList.toggle('is-active', active);
      b.setAttribute('aria-selected', String(active));
    }
    for (const p of document.querySelectorAll('.tab-panel')) {
      p.classList.toggle('hidden', p.id !== `panel-${activeTab}`);
    }
  });
}

// Quick Focus buttons (no password needed).
for (const btn of document.querySelectorAll('[data-quick]')) {
  btn.addEventListener('click', async () => {
    showAlert('');
    try {
      status = await api('/api/focus/start', {
        method: 'POST',
        body: { minutes: Number(btn.dataset.quick) }
      });
      renderStatus();
      showAlert(`Quick Focus started for ${btn.dataset.quick} minutes.`);
    } catch (err) {
      showAlert(err.message, true);
    }
  });
}

$('stop-quick-btn').addEventListener('click', async () => {
  try {
    status = await api('/api/focus/stop', { method: 'POST', auth: true });
    renderStatus();
    showAlert('Quick Focus stopped.');
  } catch (err) {
    showAlert(err.message, true);
  }
});

$('clear-clock-btn').addEventListener('click', async () => {
  try {
    status = await api('/api/clock/clear', { method: 'POST', auth: true });
    renderStatus();
    showAlert('Clock tamper lock cleared.');
  } catch (err) {
    showAlert(err.message, true);
  }
});

$('copy-ext-path').addEventListener('click', async () => {
  try {
    await navigator.clipboard.writeText($('ext-path').textContent);
    showAlert('Extension folder path copied to clipboard.');
  } catch {
    showAlert('Copy the path manually: C:\\ProgramData\\FocusGuard\\extension');
  }
});

// Native <dialog> fallback for browsers without closedBy support (Modern Web Guidance).
if (!('closedBy' in HTMLDialogElement.prototype)) {
  const outside = (e, dialog) => {
    const r = dialog.getBoundingClientRect();
    return e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom;
  };
  for (const dialog of document.querySelectorAll('dialog[closedby="any"]')) {
    let pressedOutside = false;
    dialog.addEventListener('pointerdown', (e) => { pressedOutside = outside(e, dialog); });
    dialog.addEventListener('pointerup', (e) => {
      if (pressedOutside && outside(e, dialog)) dialog.close();
    });
  }
}

const authDialog = $('auth-dialog');
const uninstallDialog = $('uninstall-dialog');

authDialog.addEventListener('close', () => {
  authDialog.returnValue = '';
  $('auth-password').value = '';
  $('auth-error').textContent = '';
});

uninstallDialog.addEventListener('close', () => {
  uninstallDialog.returnValue = '';
  $('uninstall-password').value = '';
  $('uninstall-error').textContent = '';
});

$('unlock-btn').addEventListener('click', () => authDialog.showModal());
$('auth-cancel').addEventListener('click', () => authDialog.close('cancel'));

$('lock-btn').addEventListener('click', async () => {
  try {
    await api('/api/auth/logout', { method: 'POST', auth: true });
  } catch {
    // Clear local session regardless.
  }
  authToken = '';
  updateAuthUi();
  renderStatus();
});

$('auth-form').addEventListener('submit', async (e) => {
  e.preventDefault();
  $('auth-error').textContent = '';
  try {
    const resp = await api('/api/auth/login', {
      method: 'POST',
      body: { password: $('auth-password').value }
    });
    authToken = resp.token;
    authDialog.close('unlocked');
    updateAuthUi();
    renderStatus();
    showAlert('Settings unlocked for 10 minutes.');
  } catch (err) {
    $('auth-error').textContent = err.message;
  }
});

$('schedule-form').addEventListener('submit', async (e) => {
  e.preventDefault();
  $('sched-error').textContent = '';
  const name = $('sched-name').value.trim();
  const start = $('sched-start').value;
  const end = $('sched-end').value;
  const days = Array.from(document.querySelectorAll('#sched-days input:checked')).map((c) => Number(c.value));
  if (!name) {
    $('sched-error').textContent = 'Enter a schedule name.';
    return;
  }
  if (days.length === 0) {
    $('sched-error').textContent = 'Select at least one day.';
    return;
  }
  const rawDomains = ($('sched-domains')?.value || '').trim();
  const blockedDomains = rawDomains
    ? rawDomains.split(',').map((x) => x.trim()).filter(Boolean)
    : [];
  const next = [...(status.schedules || []), { name, start, end, days, blockedDomains, enabled: true }];
  try {
    status = await api('/api/config', { method: 'PUT', body: { schedules: next }, auth: true });
    $('sched-name').value = '';
    if ($('sched-domains')) $('sched-domains').value = '';
    renderStatus();
    showAlert(`Added schedule "${name}".`);
  } catch (err) {
    $('sched-error').textContent = err.message;
  }
});

$('domain-form').addEventListener('submit', async (e) => {
  e.preventDefault();
  $('domain-error').textContent = '';
  const raw = $('domain-input').value.trim();
  if (!raw) {
    $('domain-error').textContent = 'Enter a domain name.';
    return;
  }
  const next = [...(status.blockedDomains || []), raw];
  try {
    status = await api('/api/config', { method: 'PUT', body: { blockedDomains: next }, auth: true });
    $('domain-input').value = '';
    renderStatus();
  } catch (err) {
    $('domain-error').textContent = err.message;
  }
});

for (const [elId, key] of [
  ['yt-edu-cat', 'allowEducationCategory'],
  ['yt-allow-search', 'allowSearch'],
  ['yt-hide-nonwhite', 'hideNonWhitelistedInSearch'],
  ['yt-hide-comments', 'hideComments']
]) {
  $(elId).addEventListener('change', (e) => {
    savePatch({ youtube: { [key]: e.target.checked } });
  });
}

async function handleChannelAdd(inputId, errorId, submitId, fieldKey) {
  $(errorId).textContent = '';
  const val = $(inputId).value.trim();
  if (!val) {
    $(errorId).textContent = 'Paste a YouTube channel URL, @handle, or UC... ID.';
    return;
  }
  const btn = $(submitId);
  btn.disabled = true;
  try {
    const resolved = await api('/api/youtube/resolve', {
      method: 'POST',
      body: { input: val },
      auth: true
    });
    const currentList = status.youtube?.[fieldKey] || [];
    status = await api('/api/config', {
      method: 'PUT',
      body: { youtube: { [fieldKey]: [...currentList, resolved] } },
      auth: true
    });
    $(inputId).value = '';
    renderStatus();
    showAlert(`Added ${resolved.name || resolved.handle || resolved.id}.`);
  } catch (err) {
    $(errorId).textContent = err.message;
  } finally {
    btn.disabled = false;
  }
}

$('yt-whitelist-form').addEventListener('submit', (e) => {
  e.preventDefault();
  handleChannelAdd('yt-whitelist-input', 'yt-white-error', 'yt-white-submit', 'whitelistedChannels');
});

$('yt-blocklist-form').addEventListener('submit', (e) => {
  e.preventDefault();
  handleChannelAdd('yt-blocklist-input', 'yt-block-error', 'yt-block-submit', 'blockedChannels');
});

async function lockShield() {
  if (!authToken) {
    authDialog.showModal();
    return;
  }
  try {
    status = await api('/api/shield/lock', { method: 'POST', auth: true });
    renderStatus();
    showAlert('Shield Lock activated: HKLM browser policies and ACLs applied. Restart browsers to enforce policies immediately.');
  } catch (err) {
    showAlert(err.message, true);
  }
}

$('activate-shield-btn').addEventListener('click', lockShield);
$('shield-lock-btn').addEventListener('click', lockShield);

$('unlock-ext-btn').addEventListener('click', async () => {
  try {
    status = await api('/api/shield/unlock-extensions', { method: 'POST', auth: true });
    renderStatus();
    showAlert('Extensions pages unlocked for 5 minutes. Reload browser policies or reopen browser if needed.');
  } catch (err) {
    showAlert(err.message, true);
  }
});

$('password-form').addEventListener('submit', async (e) => {
  e.preventDefault();
  $('pass-error').textContent = '';
  try {
    await api('/api/auth/change-password', {
      method: 'POST',
      body: {
        currentPassword: $('cur-pass').value,
        newPassword: $('new-pass').value
      },
      auth: true
    });
    $('cur-pass').value = '';
    $('new-pass').value = '';
    showAlert('Master Password updated.');
  } catch (err) {
    $('pass-error').textContent = err.message;
  }
});

$('export-config-btn').addEventListener('click', () => {
  if (!status) return;
  const payload = {
    format: 'focusguard-backup',
    version: 1,
    exportedAt: new Date().toISOString(),
    blockedDomains: status.blockedDomains || [],
    schedules: status.schedules || [],
    youtube: status.youtube || {}
  };
  const blob = new Blob([JSON.stringify(payload, null, 2)], { type: 'application/json' });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = `focusguard-backup-${new Date().toISOString().slice(0, 10)}.json`;
  a.click();
  URL.revokeObjectURL(url);
  showAlert('Settings backup downloaded (passwords excluded).');
});

$('import-config-file').addEventListener('change', async (e) => {
  const input = e.target;
  const file = input.files?.[0];
  $('backup-error').textContent = '';
  if (!file) return;
  try {
    const parsed = JSON.parse(await file.text());
    if (!parsed || typeof parsed !== 'object') throw new Error('Invalid backup JSON file.');
    const patch = {};
    if (Array.isArray(parsed.blockedDomains)) patch.blockedDomains = parsed.blockedDomains;
    if (Array.isArray(parsed.schedules)) patch.schedules = parsed.schedules;
    if (parsed.youtube && typeof parsed.youtube === 'object') patch.youtube = parsed.youtube;
    if (Object.keys(patch).length === 0) throw new Error('Backup file contains no FocusGuard settings.');
    status = await api('/api/config', { method: 'PUT', body: patch, auth: true });
    renderStatus();
    showAlert('Backup imported and enforced.');
  } catch (err) {
    $('backup-error').textContent = err.message || 'Could not import backup file.';
  } finally {
    input.value = '';
  }
});

$('open-uninstall-btn').addEventListener('click', () => uninstallDialog.showModal());
$('uninstall-cancel').addEventListener('click', () => uninstallDialog.close('cancel'));

$('uninstall-form').addEventListener('submit', async (e) => {
  e.preventDefault();
  $('uninstall-error').textContent = '';
  try {
    await api('/api/uninstall', {
      method: 'POST',
      body: { password: $('uninstall-password').value }
    });
    uninstallDialog.close('uninstalled');
    showAlert('FocusGuard uninstall initiated. Policies, hosts entries, and service will finish cleaning up in ~5 seconds.');
  } catch (err) {
    $('uninstall-error').textContent = err.message;
  }
});

updateAuthUi();
refreshStatus();
setInterval(refreshStatus, 5000);
