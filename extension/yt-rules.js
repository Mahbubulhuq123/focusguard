'use strict';

// Browser-side mirror of daemon/youtube-rules.js so content scripts need no bundler.
(() => {
  const CHANNEL_ID_RE = /UC[\w-]{22}/;

  function normalizeHandle(input) {
    if (typeof input !== 'string') return '';
    const m = input.trim().match(/@[A-Za-z0-9._-]+/);
    return m ? m[0].toLowerCase() : '';
  }

  function extractChannelId(input) {
    if (typeof input !== 'string') return '';
    const m = input.match(CHANNEL_ID_RE);
    return m ? m[0] : '';
  }

  function classifyYoutubeUrl(urlStr) {
    let u;
    try {
      u = new URL(urlStr);
    } catch {
      return 'other';
    }
    const host = u.hostname.toLowerCase();
    if (host === 'youtu.be') return u.pathname.length > 1 ? 'watch' : 'home';
    const p = u.pathname.replace(/\/+$/, '') || '/';
    if (p === '/') return 'home';
    if (p === '/shorts' || p.startsWith('/shorts/')) return 'shorts';
    if (p === '/results') return 'search';
    if (p === '/watch' || p.startsWith('/live/') || p.startsWith('/embed/')) return 'watch';
    if (
      p === '/feed/subscriptions' ||
      p === '/feed/playlists' ||
      p === '/feed/library' ||
      p === '/feed/you' ||
      p === '/feed/history' ||
      p === '/playlist'
    ) {
      return 'study-feed';
    }
    if (
      p.startsWith('/feed') ||
      p === '/gaming' ||
      p.startsWith('/gaming/') ||
      p === '/trending' ||
      p === '/podcasts' ||
      p.startsWith('/podcasts/') ||
      p === '/playables' ||
      p.startsWith('/playables/')
    ) {
      return 'feed';
    }
    if (p.startsWith('/@') || p.startsWith('/channel/') || p.startsWith('/c/') || p.startsWith('/user/')) {
      return 'channel';
    }
    return 'other';
  }

  function channelMatches(meta, entry) {
    if (!entry) return false;
    const metaId = extractChannelId(meta.channelId || '');
    const entryId = extractChannelId(entry.id || '');
    if (metaId && entryId && metaId === entryId) return true;

    const metaHandle = normalizeHandle(meta.channelHandle || '');
    const entryHandle = normalizeHandle(entry.handle || '');
    if (metaHandle && entryHandle && metaHandle === entryHandle) return true;

    return false;
  }

  function evaluateVideoAccess(meta, ytPolicy) {
    const m = meta || {};
    const policy = ytPolicy || {};
    const blocked = Array.isArray(policy.blockedChannels) ? policy.blockedChannels : [];
    const whitelisted = Array.isArray(policy.whitelistedChannels) ? policy.whitelistedChannels : [];

    for (const b of blocked) {
      if (channelMatches(m, b)) {
        return { allowed: false, reason: 'Channel is explicitly blocked' };
      }
    }
    for (const w of whitelisted) {
      if (channelMatches(m, w)) {
        return { allowed: true, reason: 'Whitelisted study channel' };
      }
    }
    if (policy.allowEducationCategory === true && String(m.category || '').trim().toLowerCase() === 'education') {
      return { allowed: true, reason: 'YouTube Education category' };
    }
    return { allowed: false, reason: 'Not a whitelisted channel or Education video' };
  }

  function isChannelWhitelisted(meta, ytPolicy) {
    const whitelisted = Array.isArray(ytPolicy?.whitelistedChannels) ? ytPolicy.whitelistedChannels : [];
    return whitelisted.some((w) => channelMatches(meta || {}, w));
  }

  function isCardWhitelisted(meta, ytPolicy) {
    if (isChannelWhitelisted(meta, ytPolicy)) return true;
    const cardName = String(meta?.channelName || '').trim().toLowerCase();
    if (!cardName) return false;
    const whitelisted = Array.isArray(ytPolicy?.whitelistedChannels) ? ytPolicy.whitelistedChannels : [];
    return whitelisted.some((w) => String(w?.name || '').trim().toLowerCase() === cardName);
  }

  const api = {
    normalizeHandle,
    extractChannelId,
    classifyYoutubeUrl,
    channelMatches,
    evaluateVideoAccess,
    isChannelWhitelisted,
    isCardWhitelisted
  };

  if (typeof module !== 'undefined' && module.exports) {
    module.exports = api;
  } else {
    globalThis.FocusGuardYtRules = api;
  }
})();
