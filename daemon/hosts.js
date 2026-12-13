'use strict';

const START_MARKER = '# >>> FOCUSGUARD START >>>';
const END_MARKER = '# <<< FOCUSGUARD END <<<';

const YOUTUBE_DOMAINS = [
  'youtube.com',
  'www.youtube.com',
  'm.youtube.com',
  'youtu.be',
  'youtube-nocookie.com',
  'www.youtube-nocookie.com'
];

const DOMAIN_RE = /^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$/;

function normalizeDomain(input) {
  if (typeof input !== 'string') return '';
  let s = input.trim().toLowerCase();
  s = s.replace(/^https?:\/\//, '');
  s = s.split('/')[0].split('?')[0].split('#')[0].split(':')[0];
  s = s.replace(/^\.+|\.+$/g, '');
  if (!s || s === 'localhost' || !DOMAIN_RE.test(s)) return '';
  return s;
}

function expandDomains(domains) {
  const expanded = new Set();
  for (const raw of domains || []) {
    const d = normalizeDomain(raw);
    if (!d) continue;
    expanded.add(d);
    const parts = d.split('.');
    // Add www. and m. for apex domains (e.g. reddit.com -> www.reddit.com, m.reddit.com).
    if (parts.length === 2) {
      expanded.add(`www.${d}`);
      expanded.add(`m.${d}`);
    }
  }
  return [...expanded].sort();
}

function buildHostsBlock(domains) {
  const list = expandDomains(domains);
  if (list.length === 0) return '';
  const lines = [START_MARKER];
  for (const d of list) {
    lines.push(`0.0.0.0 ${d}`);
    lines.push(`:: ${d}`);
  }
  lines.push(END_MARKER);
  return lines.join('\r\n');
}

function stripFocusGuardBlock(content) {
  const text = String(content || '');
  const startIdx = text.indexOf(START_MARKER);
  if (startIdx === -1) return text;
  const endIdx = text.indexOf(END_MARKER, startIdx);
  if (endIdx === -1) return text.slice(0, startIdx).trimEnd();
  const before = text.slice(0, startIdx).replace(/[\r\n]+$/, '');
  const after = text.slice(endIdx + END_MARKER.length).replace(/^[\r\n]+/, '');
  if (before && after) return `${before}\r\n${after}`;
  return before || after;
}

function applyHostsContent(existingContent, domains) {
  const base = stripFocusGuardBlock(existingContent).replace(/[\r\n]+$/, '');
  const block = buildHostsBlock(domains);
  if (!block) return base ? `${base}\r\n` : '';
  return base ? `${base}\r\n\r\n${block}\r\n` : `${block}\r\n`;
}

module.exports = {
  START_MARKER,
  END_MARKER,
  YOUTUBE_DOMAINS,
  normalizeDomain,
  expandDomains,
  buildHostsBlock,
  stripFocusGuardBlock,
  applyHostsContent
};
