'use strict';

const params = new URLSearchParams(window.location.search);
const site = params.get('site');
if (site) {
  document.getElementById('site-text').textContent = `${site} is blocked while FocusGuard is active.`;
}

(async () => {
  try {
    const resp = await chrome.runtime.sendMessage({ type: 'FG_GET_STATUS', force: false });
    const box = document.getElementById('schedule-box');
    const s = resp?.status;
    if (s?.active) {
      const mins = s.remainingMs > 0 ? `${Math.ceil(s.remainingMs / 60_000)} min remaining` : 'Active lock';
      box.textContent = `${s.activeScheduleName || 'Focus Schedule'} - ${mins}`;
    } else {
      box.textContent = 'Focus schedule has ended. You can close this tab or retry the site.';
    }
  } catch {
    document.getElementById('schedule-box').textContent = 'FocusGuard active.';
  }
})();
