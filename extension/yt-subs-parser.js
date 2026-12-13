'use strict';

// Shared parser for YouTube /feed/channels HTML & /youtubei/v1/browse JSON (UMD: MV3 SW + Node tests).
(() => {
  function extractAssignedJson(html, marker) {
    if (typeof html !== 'string' || !marker) return null;
    const idx = html.indexOf(marker);
    if (idx === -1) return null;
    const start = html.indexOf('{', idx + marker.length);
    if (start === -1) return null;

    let depth = 0;
    let inString = false;
    let escaped = false;
    for (let i = start; i < html.length; i++) {
      const ch = html[i];
      if (inString) {
        if (escaped) {
          escaped = false;
        } else if (ch === '\\') {
          escaped = true;
        } else if (ch === '"') {
          inString = false;
        }
        continue;
      }
      if (ch === '"') {
        inString = true;
      } else if (ch === '{') {
        depth += 1;
      } else if (ch === '}') {
        depth -= 1;
        if (depth === 0) {
          try {
            return JSON.parse(html.slice(start, i + 1));
          } catch {
            return null;
          }
        }
      }
    }
    return null;
  }

  function extractInnertubeConfig(html) {
    const text = String(html || '');
    const keyMatch = text.match(/"INNERTUBE_API_KEY":"([^"]+)"/);
    const verMatch = text.match(/"INNERTUBE_CLIENT_VERSION":"([^"]+)"/);
    const loginMatch = text.match(/"LOGGED_IN":(true|false)/);
    const sessionMatch = text.match(/"SESSION_INDEX":"([^"]+)"/);
    const visitorMatch = text.match(/"VISITOR_DATA":"([^"]+)"/);
    const delegatedMatch = text.match(/"DELEGATED_SESSION_ID":"([^"]+)"/);
    return {
      apiKey: keyMatch ? keyMatch[1] : '',
      clientVersion: verMatch ? verMatch[1] : '2.20260101.00.00',
      loggedIn: loginMatch ? loginMatch[1] === 'true' : null,
      sessionIndex: sessionMatch ? sessionMatch[1] : '0',
      visitorData: visitorMatch ? visitorMatch[1] : '',
      delegatedSessionId: delegatedMatch ? delegatedMatch[1] : ''
    };
  }

  function readTextField(field) {
    if (!field) return '';
    if (typeof field === 'string') return field.trim();
    if (typeof field.simpleText === 'string') return field.simpleText.trim();
    if (Array.isArray(field.runs)) {
      return field.runs.map((r) => (r && typeof r.text === 'string' ? r.text : '')).join('').trim();
    }
    return '';
  }

  const CHANNEL_LIST_KEYS = new Set([
    'expandedShelfContentsRenderer',
    'gridRenderer',
    'itemSectionRenderer',
    'appendContinuationItemsAction'
  ]);

  function extractTokenFromNode(node) {
    const t1 = node.continuationItemRenderer?.continuationEndpoint?.continuationCommand?.token;
    if (typeof t1 === 'string' && t1) return t1;
    const t2 = node.nextContinuationData?.continuation;
    if (typeof t2 === 'string' && t2) return t2;
    const t3 = node.reloadContinuationData?.continuation;
    if (typeof t3 === 'string' && t3) return t3;
    return '';
  }

  function collectChannelsAndContinuation(root) {
    const channels = [];
    const seen = new Set();
    let preferredContinuation = '';
    let fallbackContinuation = '';

    function walk(node, inChannelList) {
      if (!node || typeof node !== 'object') return;
      if (Array.isArray(node)) {
        const listHasChannel = inChannelList || node.some((x) => x && typeof x === 'object' && x.channelRenderer);
        for (const item of node) walk(item, listHasChannel);
        return;
      }

      if (node.channelRenderer && typeof node.channelRenderer === 'object') {
        const cr = node.channelRenderer;
        const id = typeof cr.channelId === 'string' ? cr.channelId.trim() : '';
        const name = readTextField(cr.title);
        const canonical = String(cr.navigationEndpoint?.browseEndpoint?.canonicalBaseUrl || '');
        const handleMatch = canonical.match(/@[A-Za-z0-9._-]+/);
        const handle = handleMatch ? handleMatch[0].toLowerCase() : '';
        const description = readTextField(cr.descriptionSnippet).slice(0, 200);
        const key = id || handle;
        if (key && !seen.has(key)) {
          seen.add(key);
          channels.push({ id, handle, name: name || handle || id, description });
        }
      }

      const tok = extractTokenFromNode(node);
      if (tok) {
        if (inChannelList && !preferredContinuation) preferredContinuation = tok;
        else if (!fallbackContinuation) fallbackContinuation = tok;
      }

      for (const [k, val] of Object.entries(node)) {
        if (val && typeof val === 'object') {
          walk(val, inChannelList || CHANNEL_LIST_KEYS.has(k));
        }
      }
    }

    walk(root, false);
    return { channels, continuation: preferredContinuation || fallbackContinuation };
  }

  const api = {
    extractAssignedJson,
    extractInnertubeConfig,
    collectChannelsAndContinuation
  };

  if (typeof module !== 'undefined' && module.exports) {
    module.exports = api;
  } else {
    globalThis.FocusGuardSubsParser = api;
  }
})();
