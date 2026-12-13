'use strict';

(() => {
  const rules = globalThis.FocusGuardYtRules;
  if (!rules) return;

  const OVERLAY_ID = 'fg-overlay-root';
  let currentStatus = null;
  let lastUrl = window.location.href;
  let lastMeta = null;
  let videoBlocked = false;
  let fallbackTimer = null;
  let searchObserver = null;

  // Report Brave accurately from page context because navigator.brave is missing in MV3 SW.
  function reportBrowser() {
    let browser = 'chrome';
    if (navigator.brave && typeof navigator.brave.isBrave === 'function') {
      browser = 'brave';
    } else if (/Edg\//.test(navigator.userAgent)) {
      browser = 'edge';
    }
    chrome.runtime.sendMessage({ type: 'FG_REPORT_BROWSER', browser }).catch(() => {});
  }

  function formatRemaining(ms) {
    if (!ms || ms <= 0) return 'Active Schedule';
    const totalSec = Math.ceil(ms / 1000);
    const hrs = Math.floor(totalSec / 3600);
    const mins = Math.floor((totalSec % 3600) / 60);
    if (hrs > 0) return `${hrs}h ${mins}m left`;
    return `${Math.max(1, mins)}m left`;
  }

  function getVideoIdFromUrl(urlStr) {
    try {
      const u = new URL(urlStr);
      if (u.hostname === 'youtu.be') return u.pathname.slice(1).split('/')[0] || '';
      if (u.pathname === '/watch') return u.searchParams.get('v') || '';
      const m = u.pathname.match(/^\/(?:live|embed|shorts)\/([A-Za-z0-9_-]{11})/);
      return m ? m[1] : '';
    } catch {
      return '';
    }
  }

  function pauseAllVideos() {
    const videos = document.querySelectorAll('video');
    for (const v of videos) {
      try {
        v.muted = true;
        if (!v.paused) v.pause();
      } catch {
        // Ignore media errors.
      }
    }
  }

  function unmuteIfAllowed() {
    const videos = document.querySelectorAll('video');
    for (const v of videos) {
      try {
        if (v.muted && v.dataset.fgMuted === '1') {
          v.muted = false;
          delete v.dataset.fgMuted;
        }
      } catch {
        // Ignore.
      }
    }
  }

  // Capture-phase guard prevents DevTools/click play while a video is gated or blocked.
  document.addEventListener(
    'play',
    (e) => {
      if (videoBlocked && e.target && e.target.tagName === 'VIDEO') {
        e.target.muted = true;
        e.target.pause();
      }
    },
    true
  );

  function createShieldSvg() {
    const svgNS = 'http://www.w3.org/2000/svg';
    const svg = document.createElementNS(svgNS, 'svg');
    svg.setAttribute('width', '20');
    svg.setAttribute('height', '20');
    svg.setAttribute('viewBox', '0 0 24 24');
    svg.setAttribute('fill', 'none');
    svg.setAttribute('stroke', 'currentColor');
    svg.setAttribute('stroke-width', '2');
    svg.setAttribute('aria-hidden', 'true');
    const p1 = document.createElementNS(svgNS, 'path');
    p1.setAttribute('d', 'M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z');
    const p2 = document.createElementNS(svgNS, 'path');
    p2.setAttribute('d', 'm9 12 2 2 4-4');
    svg.append(p1, p2);
    return svg;
  }

  function removeOverlay() {
    const el = document.getElementById(OVERLAY_ID);
    if (el) el.remove();
    document.documentElement.classList.remove('fg-hub-mode');
  }

  function renderOverlay({ title, subtitle, metaText, showHubSearch, showChannels }) {
    const root = document.getElementById(OVERLAY_ID) || document.createElement('div');
    root.id = OVERLAY_ID;
    root.textContent = '';

    const panel = document.createElement('div');
    panel.className = 'fg-panel';

    const header = document.createElement('div');
    header.className = 'fg-header';
    const brand = document.createElement('div');
    brand.className = 'fg-brand';
    brand.append(createShieldSvg(), document.createTextNode('FocusGuard Study Mode'));
    const pill = document.createElement('span');
    pill.className = 'fg-pill';
    pill.textContent = currentStatus?.activeScheduleName
      ? `${currentStatus.activeScheduleName} - ${formatRemaining(currentStatus.remainingMs)}`
      : 'Study Mode Active';
    header.append(brand, pill);

    const h1 = document.createElement('h1');
    h1.className = 'fg-title';
    h1.textContent = title;

    const p = document.createElement('p');
    p.className = 'fg-subtitle';
    p.textContent = subtitle;

    panel.append(header, h1, p);

    if (metaText) {
      const box = document.createElement('div');
      box.className = 'fg-meta-box';
      box.textContent = metaText;
      panel.append(box);
    }

    const yt = currentStatus?.youtube || {};
    if (showHubSearch && yt.allowSearch !== false) {
      const form = document.createElement('form');
      form.className = 'fg-search-form';
      form.addEventListener('submit', (e) => {
        e.preventDefault();
        const q = input.value.trim();
        if (q) window.location.href = `https://www.youtube.com/results?search_query=${encodeURIComponent(q)}`;
      });

      const input = document.createElement('input');
      input.type = 'search';
      input.className = 'fg-search-input';
      input.placeholder = 'Search educational lectures or topics...';
      input.setAttribute('aria-label', 'Search YouTube for educational content');

      const btn = document.createElement('button');
      btn.type = 'submit';
      btn.className = 'fg-btn';
      btn.textContent = 'Search';

      form.append(input, btn);
      panel.append(form);
    }

    if (showChannels) {
      const channels = Array.isArray(yt.whitelistedChannels) ? yt.whitelistedChannels : [];
      const label = document.createElement('div');
      label.className = 'fg-section-label';
      label.textContent = channels.length > 0 ? 'Approved Study Channels' : 'Approved Study Channels (None added yet)';
      panel.append(label);

      const grid = document.createElement('div');
      grid.className = 'fg-channel-grid';
      if (channels.length === 0) {
        const empty = document.createElement('span');
        empty.className = 'fg-subtitle';
        empty.textContent = 'Add educational channels in the FocusGuard dashboard (http://127.0.0.1:48291).';
        grid.append(empty);
      } else {
        for (const ch of channels) {
          const a = document.createElement('a');
          a.className = 'fg-channel-chip';
          a.textContent = ch.name || ch.handle || ch.id;
          a.href = ch.handle
            ? `https://www.youtube.com/${ch.handle}/videos`
            : `https://www.youtube.com/channel/${ch.id}/videos`;
          grid.append(a);
        }
      }
      panel.append(grid);
    }

    if (!showHubSearch) {
      const actions = document.createElement('div');
      actions.className = 'fg-actions';
      const backBtn = document.createElement('a');
      backBtn.className = 'fg-btn';
      backBtn.href = 'https://www.youtube.com/';
      backBtn.textContent = 'Back to Study Hub';
      const dashBtn = document.createElement('a');
      dashBtn.className = 'fg-btn fg-btn-secondary';
      dashBtn.href = 'http://127.0.0.1:48291/';
      dashBtn.target = '_blank';
      dashBtn.rel = 'noopener noreferrer';
      dashBtn.textContent = 'Open Dashboard';
      actions.append(backBtn, dashBtn);
      panel.append(actions);
    }

    root.append(panel);
    if (!root.isConnected) {
      (document.body || document.documentElement).append(root);
    }
  }

  function applyWatchDecision(meta) {
    if (!currentStatus?.active) return;
    if (fallbackTimer) {
      clearTimeout(fallbackTimer);
      fallbackTimer = null;
    }

    const decision = rules.evaluateVideoAccess(meta, currentStatus.youtube);
    if (decision.allowed) {
      videoBlocked = false;
      document.documentElement.classList.remove('fg-video-gate');
      removeOverlay();
      unmuteIfAllowed();
      return;
    }

    videoBlocked = true;
    document.documentElement.classList.add('fg-video-gate');
    pauseAllVideos();
    const who = meta?.channelName || meta?.channelHandle || meta?.channelId || 'Unknown channel';
    const cat = meta?.category ? `Category: ${meta.category}` : 'Category: Unverified';
    renderOverlay({
      title: 'Video Blocked in Study Mode',
      subtitle: decision.reason,
      metaText: `Channel: ${who}  |  ${cat}`,
      showHubSearch: true,
      showChannels: true
    });
  }

  function extractCardChannelMeta(card) {
    const link = card.querySelector(
      'ytd-channel-name a[href], #channel-info a[href], #avatar-link[href], a[href^="/@"], a[href^="/channel/"], a[href*="youtube.com/@"], a[href*="youtube.com/channel/"]'
    );
    const href = link?.getAttribute('href') || '';
    const nameEl = card.querySelector(
      'ytd-channel-name yt-formatted-string, ytd-channel-name a, #channel-title, .yt-content-metadata-view-model-wiz__metadata-row a, .yt-content-metadata-view-model-wiz__metadata-row span'
    );
    return {
      channelId: rules.extractChannelId(href),
      channelHandle: rules.normalizeHandle(href),
      channelName: (nameEl?.textContent || '').trim()
    };
  }

  function badgeCard(card) {
    const nameContainer = card.querySelector(
      'ytd-channel-name, #channel-title, .yt-content-metadata-view-model-wiz__metadata-row'
    );
    if (nameContainer && !nameContainer.querySelector('.fg-badge')) {
      const badge = document.createElement('span');
      badge.className = 'fg-badge';
      badge.textContent = 'Study Channel';
      nameContainer.append(badge);
    }
  }

  function evaluateFeedCards() {
    if (!currentStatus?.active) return;
    const yt = currentStatus.youtube || {};
    const items = Array.from(
      document.querySelectorAll('ytd-rich-item-renderer, ytd-grid-video-renderer, ytd-video-renderer')
    );
    const BATCH = 20;

    (async () => {
      for (let i = 0; i < items.length; i += BATCH) {
        const slice = items.slice(i, i + BATCH);
        await new Promise((r) =>
          requestAnimationFrame(() => {
            for (const card of slice) {
              // Never allow Shorts cards on Home or Subscriptions feeds.
              const isShort = Boolean(card.querySelector('a[href^="/shorts/"], a[href*="/shorts/"]'));
              if (isShort) {
                card.classList.remove('fg-allowed');
                card.classList.add('fg-search-hidden');
                continue;
              }
              const meta = extractCardChannelMeta(card);
              const approved = rules.isCardWhitelisted(meta, yt);
              if (approved) {
                card.classList.add('fg-allowed');
                card.classList.remove('fg-search-hidden');
                badgeCard(card);
              } else {
                card.classList.remove('fg-allowed');
              }
            }
            r();
          })
        );
      }
    })();
  }

  function evaluateSearchResults() {
    if (!currentStatus?.active) return;
    const yt = currentStatus.youtube || {};
    const items = Array.from(document.querySelectorAll('ytd-video-renderer, ytd-channel-renderer, ytd-playlist-renderer'));
    const BATCH = 20;

    (async () => {
      for (let i = 0; i < items.length; i += BATCH) {
        const slice = items.slice(i, i + BATCH);
        await new Promise((r) =>
          requestAnimationFrame(() => {
            for (const card of slice) {
              const isShort = Boolean(card.querySelector('a[href^="/shorts/"], a[href*="/shorts/"]'));
              if (isShort) {
                card.classList.add('fg-search-hidden');
                continue;
              }
              const meta = extractCardChannelMeta(card);
              const isApproved = rules.isCardWhitelisted(meta, yt);

              if (isApproved) {
                card.classList.remove('fg-search-hidden');
                badgeCard(card);
              } else if (yt.hideNonWhitelistedInSearch) {
                card.classList.add('fg-search-hidden');
              } else {
                card.classList.remove('fg-search-hidden');
              }
            }
            r();
          })
        );
      }
    })();
  }

  function startDomFilterObserver(fn) {
    stopSearchObserver();
    let scheduled = false;
    searchObserver = new MutationObserver(() => {
      if (scheduled) return;
      scheduled = true;
      setTimeout(() => {
        scheduled = false;
        fn();
      }, 200);
    });
    const target = document.body || document.documentElement;
    if (target) searchObserver.observe(target, { childList: true, subtree: true });
    fn();
  }

  function stopSearchObserver() {
    if (searchObserver) {
      searchObserver.disconnect();
      searchObserver = null;
    }
  }

  function enforceCurrentPage() {
    if (fallbackTimer) {
      clearTimeout(fallbackTimer);
      fallbackTimer = null;
    }
    stopSearchObserver();

    if (!currentStatus || !currentStatus.active) {
      videoBlocked = false;
      document.documentElement.classList.remove(
        'fg-active',
        'fg-hide-comments',
        'fg-video-gate',
        'fg-hub-mode',
        'fg-feed-filter'
      );
      removeOverlay();
      return;
    }

    const yt = currentStatus.youtube || {};
    document.documentElement.classList.add('fg-active');
    document.documentElement.classList.toggle('fg-hide-comments', Boolean(yt.hideComments));

    const kind = rules.classifyYoutubeUrl(window.location.href);

    if (kind === 'home' || kind === 'study-feed') {
      videoBlocked = false;
      document.documentElement.classList.remove('fg-video-gate', 'fg-hub-mode');
      document.documentElement.classList.add('fg-feed-filter');
      removeOverlay();
      startDomFilterObserver(evaluateFeedCards);
      return;
    }

    document.documentElement.classList.remove('fg-feed-filter');

    if (kind === 'feed' || kind === 'shorts') {
      videoBlocked = true;
      pauseAllVideos();
      document.documentElement.classList.add('fg-hub-mode');
      renderOverlay({
        title: kind === 'shorts' ? 'YouTube Shorts Blocked' : 'Distraction Feed Blocked',
        subtitle:
          kind === 'shorts'
            ? 'Short-form feeds are disabled during your focus schedule. Search a study topic or open an approved channel below.'
            : 'Explore, Gaming, and Trending feeds are hidden during study hours. Use Search or open an approved educational channel.',
        showHubSearch: true,
        showChannels: true
      });
      return;
    }

    if (kind === 'search') {
      videoBlocked = false;
      document.documentElement.classList.remove('fg-video-gate', 'fg-hub-mode');
      if (yt.allowSearch === false) {
        document.documentElement.classList.add('fg-hub-mode');
        renderOverlay({
          title: 'YouTube Search Disabled',
          subtitle: 'Choose one of your approved study channels below.',
          showHubSearch: false,
          showChannels: true
        });
        return;
      }
      removeOverlay();
      startDomFilterObserver(evaluateSearchResults);
      return;
    }

    if (kind === 'channel') {
      videoBlocked = false;
      document.documentElement.classList.remove('fg-video-gate', 'fg-hub-mode');
      const pathMeta = {
        channelId: rules.extractChannelId(window.location.pathname),
        channelHandle: rules.normalizeHandle(window.location.pathname)
      };
      const merged = {
        channelId: pathMeta.channelId || lastMeta?.channelId || '',
        channelHandle: pathMeta.channelHandle || lastMeta?.channelHandle || ''
      };
      if (rules.isChannelWhitelisted(merged, yt)) {
        removeOverlay();
      } else {
        document.documentElement.classList.add('fg-hub-mode');
        renderOverlay({
          title: 'Channel Not on Study Whitelist',
          subtitle: 'Only approved educational channels can be browsed directly during active focus schedules.',
          metaText: `Requested: ${merged.channelHandle || merged.channelId || window.location.pathname}`,
          showHubSearch: true,
          showChannels: true
        });
        window.dispatchEvent(new CustomEvent('FG_REQUEST_PROBE'));
      }
      return;
    }

    if (kind === 'watch') {
      // Fail-closed while checking video metadata.
      const vid = getVideoIdFromUrl(window.location.href);
      if (lastMeta && vid && lastMeta.videoId === vid) {
        applyWatchDecision(lastMeta);
        return;
      }

      videoBlocked = true;
      document.documentElement.classList.add('fg-video-gate');
      pauseAllVideos();
      renderOverlay({
        title: 'Checking Video...',
        subtitle: 'Verifying channel whitelist and YouTube Education category.',
        showHubSearch: false,
        showChannels: false
      });

      window.dispatchEvent(new CustomEvent('FG_REQUEST_PROBE'));

      // Fallback lookup via service worker if MAIN probe hasn't reported within 1.2s.
      fallbackTimer = setTimeout(async () => {
        if (!vid) {
          applyWatchDecision({ videoId: '', channelId: '', channelHandle: '', channelName: '', category: '' });
          return;
        }
        try {
          const resp = await chrome.runtime.sendMessage({ type: 'FG_RESOLVE_VIDEO', videoId: vid });
          if (getVideoIdFromUrl(window.location.href) !== vid) return;
          if (resp?.ok && resp.meta) {
            lastMeta = resp.meta;
            applyWatchDecision(resp.meta);
            return;
          }
        } catch {
          // Stay fail-closed.
        }
        applyWatchDecision({ videoId: vid, channelId: '', channelHandle: '', channelName: 'Unverified', category: '' });
      }, 1200);
      return;
    }

    videoBlocked = false;
    document.documentElement.classList.remove('fg-video-gate', 'fg-hub-mode');
    removeOverlay();
  }

  window.addEventListener('message', (event) => {
    if (event.origin !== window.location.origin) return;
    const data = event.data;
    if (!data || data.source !== 'focusguard-probe') return;

    const kind = rules.classifyYoutubeUrl(window.location.href);
    const currentVid = getVideoIdFromUrl(window.location.href);

    if (kind === 'watch') {
      if (data.videoId && currentVid && data.videoId !== currentVid) return;
      lastMeta = data;
      applyWatchDecision(data);
    } else if (kind === 'channel') {
      lastMeta = data;
      if (currentStatus?.active && rules.isChannelWhitelisted(data, currentStatus.youtube)) {
        document.documentElement.classList.remove('fg-hub-mode');
        removeOverlay();
      }
    }
  });

  async function syncStatus(force = false) {
    try {
      const resp = await chrome.runtime.sendMessage({ type: 'FG_PING', force });
      if (resp && resp.status) {
        currentStatus = resp.status;
        enforceCurrentPage();
      }
    } catch {
      // Extension reloading or disconnected.
    }
  }

  function handleNavigation() {
    if (window.location.href !== lastUrl) {
      lastUrl = window.location.href;
      lastMeta = null;
      enforceCurrentPage();
    }
  }

  chrome.runtime.onMessage.addListener((msg, _sender, sendResponse) => {
    if (msg?.type !== 'FG_INNERTUBE_POST') return;
    (async () => {
      try {
        if (typeof msg.url !== 'string' || !msg.url.startsWith('https://www.youtube.com/youtubei/v1/browse')) {
          sendResponse({ ok: false, status: 400, error: 'Disallowed URL' });
          return;
        }
        const res = await fetch(msg.url, {
          method: 'POST',
          credentials: 'include',
          headers: msg.headers || { 'Content-Type': 'application/json' },
          body: JSON.stringify(msg.body || {})
        });
        const json = res.ok ? await res.json().catch(() => null) : null;
        sendResponse({ ok: res.ok, status: res.status, json });
      } catch (err) {
        sendResponse({ ok: false, status: 0, error: err.message });
      }
    })();
    return true;
  });

  chrome.storage.onChanged.addListener((changes, area) => {
    if (area === 'local' && changes.status?.newValue) {
      currentStatus = changes.status.newValue;
      enforceCurrentPage();
    }
  });

  document.addEventListener('yt-navigate-finish', handleNavigation);
  window.addEventListener('popstate', handleNavigation);
  setInterval(handleNavigation, 700);
  // Keep daemon heartbeat fresh every 15s while a YouTube tab is open.
  setInterval(() => syncStatus(false), 15_000);

  reportBrowser();
  syncStatus(true);
})();
