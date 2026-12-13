'use strict';

// Runs in MAIN world to inspect live player responses on SPA navigations without stale SSR globals.
(() => {
  if (window.__focusGuardProbeInstalled) return;
  window.__focusGuardProbeInstalled = true;

  function extractFromPlayerResponse(pr) {
    if (!pr || typeof pr !== 'object') return null;
    const vd = pr.videoDetails || {};
    const mf = pr.microformat?.playerMicroformatRenderer || {};
    const videoId = vd.videoId || '';
    const channelId = vd.channelId || mf.externalChannelId || '';
    const channelName = vd.author || mf.ownerChannelName || '';
    const category = mf.category || '';
    const profileUrl = mf.ownerProfileUrl || '';
    const handleMatch = profileUrl.match(/@[A-Za-z0-9._-]+/);
    const channelHandle = handleMatch ? handleMatch[0].toLowerCase() : '';
    if (!videoId && !channelId && !category) return null;
    return { videoId, channelId, channelHandle, channelName, category };
  }

  function emit(meta) {
    if (!meta) return;
    window.postMessage(
      { source: 'focusguard-probe', ...meta },
      window.location.origin
    );
  }

  function probeLiveState() {
    // 1. Live movie_player.getPlayerResponse() is authoritative across SPA transitions.
    try {
      const player = document.getElementById('movie_player');
      if (player && typeof player.getPlayerResponse === 'function') {
        const meta = extractFromPlayerResponse(player.getPlayerResponse());
        if (meta) {
          emit(meta);
          return;
        }
      }
    } catch {
      // Player may not be mounted yet.
    }

    // 2. Watch page element playerData fallback.
    try {
      const flexy = document.querySelector('ytd-watch-flexy');
      const meta = extractFromPlayerResponse(flexy?.playerData || flexy?.__data?.playerResponse);
      if (meta) {
        emit(meta);
        return;
      }
    } catch {
      // Ignore Polymer internals differences.
    }

    // 3. Initial load SSR player response (only if URL videoId matches to avoid stale SPA data).
    try {
      const urlVid = new URLSearchParams(window.location.search).get('v') || '';
      const initMeta = extractFromPlayerResponse(window.ytInitialPlayerResponse);
      if (initMeta && (!urlVid || initMeta.videoId === urlVid)) {
        emit(initMeta);
        return;
      }
    } catch {
      // Ignore.
    }

    // 4. Channel page metadata (canonical link / meta tags).
    const canonical = document.querySelector('link[rel="canonical"]')?.href || '';
    const ogUrl = document.querySelector('meta[property="og:url"]')?.content || '';
    const metaId = document.querySelector('meta[itemprop="channelId"]')?.content || '';
    const cidMatch = (metaId || canonical || ogUrl).match(/UC[\w-]{22}/);
    const handleMatch = (window.location.pathname + ' ' + canonical).match(/@[A-Za-z0-9._-]+/);
    if (cidMatch || handleMatch) {
      emit({
        videoId: '',
        channelId: cidMatch ? cidMatch[0] : '',
        channelHandle: handleMatch ? handleMatch[0].toLowerCase() : '',
        channelName: document.querySelector('meta[property="og:title"]')?.content || '',
        category: ''
      });
    }
  }

  // Intercept /youtubei/v1/player responses so metadata arrives before frame 1 plays.
  const origFetch = window.fetch;
  if (typeof origFetch === 'function') {
    window.fetch = async function (...args) {
      const res = await origFetch.apply(this, args);
      try {
        const reqUrl = typeof args[0] === 'string' ? args[0] : args[0]?.url || '';
        if (reqUrl.includes('/youtubei/v1/player')) {
          res.clone().json().then((json) => emit(extractFromPlayerResponse(json))).catch(() => {});
        }
      } catch {
        // Never interfere with YouTube's own requests.
      }
      return res;
    };
  }

  document.addEventListener('yt-navigate-finish', () => setTimeout(probeLiveState, 50));
  document.addEventListener('yt-page-data-updated', () => setTimeout(probeLiveState, 50));
  window.addEventListener('FG_REQUEST_PROBE', probeLiveState);

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', probeLiveState, { once: true });
  } else {
    probeLiveState();
  }
})();
