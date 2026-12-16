'use strict';

importScripts('yt-subs-parser.js');

const DAEMON_URL = 'http://127.0.0.1:48291';
const ALARM_NAME = 'fg-heartbeat';
const RULE_ID_BASE = 1000;

async function readHeartbeatToken() {
  try {
    const res = await fetch(chrome.runtime.getURL('token.json'));
    if (!res.ok) return '';
    const data = await res.json();
    return String(data.heartbeatToken || '');
  } catch {
    return '';
  }
}

async function detectBrowser() {
  const { detectedBrowser } = await chrome.storage.local.get('detectedBrowser');
  if (detectedBrowser) return detectedBrowser;

  const brands = globalThis.navigator?.userAgentData?.brands || [];
  if (brands.some((b) => /brave/i.test(b.brand))) return 'brave';
  if (brands.some((b) => /edge/i.test(b.brand)) || /Edg\//.test(navigator.userAgent)) return 'edge';
  return 'chrome';
}

function domainMatchesHost(host, domain) {
  const h = host.toLowerCase();
  const d = domain.toLowerCase();
  return h === d || h.endsWith(`.${d}`);
}

async function syncBlockingRules(status) {
  const existing = await chrome.declarativeNetRequest.getDynamicRules();
  const removeRuleIds = existing.map((r) => r.id);
  const addRules = [];
  const activeDomains = Array.isArray(status?.effectiveBlockedDomains)
    ? status.effectiveBlockedDomains
    : (Array.isArray(status?.blockedDomains) ? status.blockedDomains : []);

  if (status && status.active && activeDomains.length > 0) {
    activeDomains.forEach((domain, idx) => {
      addRules.push({
        id: RULE_ID_BASE + idx,
        priority: 1,
        action: {
          type: 'redirect',
          redirect: {
            extensionPath: `/blocked.html?site=${encodeURIComponent(domain)}`
          }
        },
        condition: {
          urlFilter: `||${domain}^`,
          resourceTypes: ['main_frame', 'sub_frame']
        }
      });
    });
  }

  await chrome.declarativeNetRequest.updateDynamicRules({ removeRuleIds, addRules });

  // Immediately redirect open tabs when a schedule starts (catches live QUIC connections).
  if (status && status.active && activeDomains.length > 0) {
    const tabs = await chrome.tabs.query({});
    for (const tab of tabs) {
      if (!tab.id || !tab.url) continue;
      let parsed;
      try {
        parsed = new URL(tab.url);
      } catch {
        continue;
      }
      if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') continue;
      const matched = activeDomains.find((d) => domainMatchesHost(parsed.hostname, d));
      if (matched) {
        const target = chrome.runtime.getURL(`blocked.html?site=${encodeURIComponent(matched)}`);
        try {
          await chrome.tabs.update(tab.id, { url: target });
        } catch {
          // Tab may have closed mid-iteration.
        }
      }
    }
  }
}

async function updateBadge(status, online) {
  if (!online) {
    await chrome.action.setBadgeText({ text: 'OFF' });
    await chrome.action.setBadgeBackgroundColor({ color: '#DC2626' });
    return;
  }
  if (status.active) {
    await chrome.action.setBadgeText({ text: 'ON' });
    await chrome.action.setBadgeBackgroundColor({ color: '#0D9488' });
  } else {
    await chrome.action.setBadgeText({ text: '' });
  }
}

async function readActiveTabSignal() {
  try {
    const tabs = await chrome.tabs.query({ active: true, lastFocusedWindow: true });
    const tab = tabs && tabs[0];
    if (!tab) return { activeDomain: '', browserFocused: false };
    let browserFocused = true;
    if (typeof tab.windowId === 'number' && chrome.windows && chrome.windows.get) {
      try {
        const win = await chrome.windows.get(tab.windowId);
        browserFocused = Boolean(win && win.focused);
      } catch {
        browserFocused = true;
      }
    }
    let activeDomain = '';
    if (tab.url) {
      try {
        const u = new URL(tab.url);
        if (u.protocol === 'http:' || u.protocol === 'https:') {
          activeDomain = u.hostname.toLowerCase();
        }
      } catch {
        activeDomain = '';
      }
    }
    return { activeDomain, browserFocused };
  } catch {
    return { activeDomain: '', browserFocused: true };
  }
}

async function sendHeartbeat() {
  const token = await readHeartbeatToken();
  const browser = await detectBrowser();
  const signal = await readActiveTabSignal();
  try {
    const res = await fetch(`${DAEMON_URL}/api/heartbeat`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'X-FocusGuard-Token': token
      },
      body: JSON.stringify({
        browser,
        activeDomain: signal.activeDomain,
        browserFocused: signal.browserFocused,
        extensionId: (chrome.runtime && chrome.runtime.id) ? chrome.runtime.id : ''
      })
    });
    if (!res.ok) throw new Error(`HTTP ${res.status}`);
    const status = await res.json();
    await chrome.storage.local.set({
      daemonOnline: true,
      lastSyncMs: Date.now(),
      status
    });
    await syncBlockingRules(status);
    await updateBadge(status, true);
    const extVersion = chrome.runtime.getManifest?.().version || '';
    if (status && status.version && extVersion && status.version !== extVersion) {
      const { lastAutoReloadForVersion = '' } = await chrome.storage.local.get('lastAutoReloadForVersion');
      if (lastAutoReloadForVersion !== status.version) {
        await chrome.storage.local.set({ lastAutoReloadForVersion: status.version });
        chrome.runtime.reload();
        return { daemonOnline: true, status };
      }
    }
    return { daemonOnline: true, status };
  } catch {
    const { status = null } = await chrome.storage.local.get('status');
    await chrome.storage.local.set({ daemonOnline: false });
    await updateBadge(status || { active: false }, false);
    return { daemonOnline: false, status };
  }
}

async function ensureAlarm() {
  const existing = await chrome.alarms.get(ALARM_NAME);
  if (!existing) {
    await chrome.alarms.create(ALARM_NAME, { periodInMinutes: 0.5 });
  }
}

async function sha1Hex(text) {
  const input = new TextEncoder().encode(text);
  const digest = await crypto.subtle.digest('SHA-1', input);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, '0'))
    .join('');
}

async function buildSapisidHash(origin = 'https://www.youtube.com') {
  try {
    const ts = Math.floor(Date.now() / 1000);
    const pairs = [
      ['SAPISID', 'SAPISIDHASH'],
      ['__Secure-1PAPISID', 'SAPISID1PHASH'],
      ['__Secure-3PAPISID', 'SAPISID3PHASH']
    ];
    const parts = [];
    for (const [cookieName, scheme] of pairs) {
      const c = await chrome.cookies.get({ url: origin, name: cookieName });
      if (c?.value) {
        const hash = await sha1Hex(`${ts} ${c.value} ${origin}`);
        parts.push(`${scheme} ${ts}_${hash}`);
      }
    }
    return parts.join(' ');
  } catch {
    return '';
  }
}

async function getOrCreateYoutubeTab() {
  const tabs = await chrome.tabs.query({ url: 'https://www.youtube.com/*' });
  const ready = tabs.find((t) => t.id && t.status === 'complete');
  if (ready) return { tabId: ready.id, temp: false };

  // Open a temporary background YouTube page so Chrome sends native Origin: https://www.youtube.com.
  const created = await chrome.tabs.create({ url: 'https://www.youtube.com/robots.txt', active: false });
  await new Promise((resolve) => {
    const timer = setTimeout(() => {
      chrome.tabs.onUpdated.removeListener(onUpdated);
      resolve();
    }, 6000);
    function onUpdated(tabId, info) {
      if (tabId === created.id && info.status === 'complete') {
        clearTimeout(timer);
        chrome.tabs.onUpdated.removeListener(onUpdated);
        resolve();
      }
    }
    chrome.tabs.onUpdated.addListener(onUpdated);
  });
  return { tabId: created.id, temp: true };
}

async function scanYoutubeSubscriptions() {
  const parser = globalThis.FocusGuardSubsParser;
  const origin = 'https://www.youtube.com';
  const res = await fetch(`${origin}/feed/channels`, { credentials: 'include' });
  if (!res.ok) throw new Error(`YouTube returned HTTP ${res.status}`);
  const html = await res.text();

  const cfg = parser.extractInnertubeConfig(html);
  if (cfg.loggedIn === false) {
    throw new Error('Not signed into YouTube in this browser. Sign into YouTube first.');
  }

  const initialData =
    parser.extractAssignedJson(html, 'var ytInitialData = ') ||
    parser.extractAssignedJson(html, 'window["ytInitialData"] = ');
  if (!initialData) {
    throw new Error('Could not read YouTube subscriptions page. Make sure you are signed in.');
  }

  const all = new Map();
  let { channels, continuation } = parser.collectChannelsAndContinuation(initialData);
  for (const ch of channels) all.set(ch.id || ch.handle, ch);

  const authHeader = await buildSapisidHash(origin);
  const meta = {
    pagesFetched: 1,
    hadContinuation: Boolean(continuation),
    hadAuthHeader: Boolean(authHeader),
    lastContinuationStatus: 0
  };

  if (continuation && cfg.apiKey && authHeader) {
    const ytTab = await getOrCreateYoutubeTab();
    try {
      const headers = {
        'Content-Type': 'application/json',
        Authorization: authHeader,
        'X-Goog-AuthUser': cfg.sessionIndex || '0'
      };
      if (cfg.visitorData) headers['X-Goog-Visitor-Id'] = cfg.visitorData;
      if (cfg.delegatedSessionId) headers['X-Goog-PageId'] = cfg.delegatedSessionId;

      let page = 0;
      while (continuation && page < 25) {
        page += 1;
        const client = { clientName: 'WEB', clientVersion: cfg.clientVersion };
        if (cfg.visitorData) client.visitorData = cfg.visitorData;

        const resp = await chrome.tabs.sendMessage(ytTab.tabId, {
          type: 'FG_INNERTUBE_POST',
          url: `${origin}/youtubei/v1/browse?key=${encodeURIComponent(cfg.apiKey)}`,
          headers,
          body: { context: { client }, continuation }
        });
        meta.lastContinuationStatus = resp?.status || 0;
        if (!resp?.ok || !resp.json) break;

        meta.pagesFetched += 1;
        const batch = parser.collectChannelsAndContinuation(resp.json);
        for (const ch of batch.channels) all.set(ch.id || ch.handle, ch);
        if (!batch.continuation || batch.continuation === continuation) break;
        continuation = batch.continuation;
      }
    } finally {
      if (ytTab.temp && ytTab.tabId) {
        await chrome.tabs.remove(ytTab.tabId).catch(() => {});
      }
    }
  }

  const list = Array.from(all.values());
  if (list.length === 0) {
    throw new Error('No subscribed channels found. Confirm you are logged into YouTube in this browser.');
  }

  const token = await readHeartbeatToken();
  const browser = await detectBrowser();
  const saveRes = await fetch(`${DAEMON_URL}/api/youtube/subscriptions`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'X-FocusGuard-Token': token
    },
    body: JSON.stringify({ browser, scannedAt: Date.now(), meta, channels: list })
  });
  if (!saveRes.ok) {
    const err = await saveRes.json().catch(() => ({ error: `HTTP ${saveRes.status}` }));
    throw new Error(`Could not save scan to FocusGuard: ${err.error || saveRes.status}`);
  }

  await chrome.storage.local.set({
    lastSubsScan: { scannedAt: Date.now(), count: list.length, pagesFetched: meta.pagesFetched }
  });
  return { ok: true, count: list.length, pagesFetched: meta.pagesFetched };
}

async function resolveVideoMetadataFallback(videoId) {
  if (!/^[A-Za-z0-9_-]{11}$/.test(String(videoId || ''))) return null;
  const watchUrl = `https://www.youtube.com/watch?v=${videoId}`;
  const out = { videoId, channelId: '', channelHandle: '', channelName: '', category: '' };

  try {
    const oembedRes = await fetch(`https://www.youtube.com/oembed?url=${encodeURIComponent(watchUrl)}&format=json`);
    if (oembedRes.ok) {
      const data = await oembedRes.json();
      out.channelName = String(data.author_name || '');
      const authorUrl = String(data.author_url || '');
      const h = authorUrl.match(/@[A-Za-z0-9._-]+/);
      if (h) out.channelHandle = h[0].toLowerCase();
      const c = authorUrl.match(/UC[\w-]{22}/);
      if (c) out.channelId = c[0];
    }
  } catch {
    // Fallback to watch HTML below.
  }

  try {
    const pageRes = await fetch(watchUrl);
    if (pageRes.ok) {
      const html = await pageRes.text();
      const cid = html.match(/"channelId":"(UC[\w-]{22})"/);
      const cat = html.match(/"category":"([^"]+)"/);
      const author = html.match(/"ownerChannelName":"([^"]+)"/) || html.match(/"author":"([^"]+)"/);
      const handle = html.match(/"vanityChannelUrl":"https?:\/\/www\.youtube\.com\/(@[A-Za-z0-9._-]+)"/);
      if (cid) out.channelId = cid[1];
      if (cat) out.category = cat[1].replace(/\\u0026/g, '&');
      if (!out.channelName && author) out.channelName = author[1];
      if (!out.channelHandle && handle) out.channelHandle = handle[1].toLowerCase();
    }
  } catch {
    // Ignore network failures; content script stays fail-closed.
  }
  return out;
}

chrome.runtime.onInstalled.addListener(async () => {
  await ensureAlarm();
  await sendHeartbeat();
});

chrome.runtime.onStartup.addListener(async () => {
  await ensureAlarm();
  await sendHeartbeat();
});

chrome.alarms.onAlarm.addListener(async (alarm) => {
  if (alarm.name === ALARM_NAME) {
    await sendHeartbeat();
  }
});

chrome.tabs.onActivated.addListener(async () => {
  await ensureAlarm();
  const { lastSyncMs = 0 } = await chrome.storage.local.get('lastSyncMs');
  if (Date.now() - lastSyncMs > 12_000) {
    await sendHeartbeat();
  }
});

chrome.tabs.onUpdated.addListener(async (_tabId, changeInfo) => {
  if (changeInfo.status !== 'loading') return;
  const { lastSyncMs = 0 } = await chrome.storage.local.get('lastSyncMs');
  if (Date.now() - lastSyncMs > 12_000) {
    await sendHeartbeat();
  }
});

let lastTabHeartbeatMs = 0;
chrome.tabs.onActivated.addListener(() => {
  const now = Date.now();
  if (now - lastTabHeartbeatMs < 5000) return;
  lastTabHeartbeatMs = now;
  sendHeartbeat().catch(() => {});
});

chrome.runtime.onMessage.addListener((message, _sender, sendResponse) => {
  (async () => {
    try {
      if (message?.type === 'FG_REPORT_BROWSER' && message.browser) {
        const { detectedBrowser } = await chrome.storage.local.get('detectedBrowser');
        if (detectedBrowser !== message.browser) {
          await chrome.storage.local.set({ detectedBrowser: message.browser });
        }
        sendResponse({ ok: true });
        return;
      }

      if (message?.type === 'FG_PING' || message?.type === 'FG_GET_STATUS') {
        await ensureAlarm();
        const { lastSyncMs = 0, daemonOnline = false, status = null } = await chrome.storage.local.get([
          'lastSyncMs',
          'daemonOnline',
          'status'
        ]);
        if (message.force || !status || Date.now() - lastSyncMs > 10_000) {
          const fresh = await sendHeartbeat();
          sendResponse(fresh);
          return;
        }
        sendResponse({ daemonOnline, status });
        return;
      }

      if (message?.type === 'FG_START_FOCUS') {
        const res = await fetch(`${DAEMON_URL}/api/focus/start`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ minutes: Number(message.minutes) })
        });
        if (!res.ok) {
          const err = await res.json().catch(() => ({ error: 'Failed to start focus' }));
          sendResponse({ ok: false, error: err.error || 'Failed to start focus' });
          return;
        }
        const status = await res.json();
        await chrome.storage.local.set({ daemonOnline: true, lastSyncMs: Date.now(), status });
        await syncBlockingRules(status);
        await updateBadge(status, true);
        sendResponse({ ok: true, status });
        return;
      }

      if (message?.type === 'FG_RESOLVE_VIDEO') {
        const meta = await resolveVideoMetadataFallback(message.videoId);
        sendResponse({ ok: Boolean(meta), meta });
        return;
      }

      if (message?.type === 'FG_SCAN_SUBSCRIPTIONS') {
        const result = await scanYoutubeSubscriptions();
        sendResponse(result);
        return;
      }

      sendResponse({ ok: false, error: 'Unknown message' });
    } catch (err) {
      sendResponse({ ok: false, error: err.message });
    }
  })();
  return true;
});
