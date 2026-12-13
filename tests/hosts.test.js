'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const {
  START_MARKER,
  END_MARKER,
  YOUTUBE_DOMAINS,
  normalizeDomain,
  applyHostsContent
} = require('../daemon/hosts');

test('normalizeDomain strips schemes/paths and rejects invalid values', () => {
  assert.equal(normalizeDomain('https://Reddit.com/r/all'), 'reddit.com');
  assert.equal(normalizeDomain('  www.Facebook.com:443 '), 'www.facebook.com');
  assert.equal(normalizeDomain('localhost'), '');
  assert.equal(normalizeDomain('not a domain'), '');
});

test('applyHostsContent preserves existing user entries and emits IPv4 + IPv6 + www/m', () => {
  const existing = '# System hosts\r\n127.0.0.1 mylocal.dev\r\n';
  const next = applyHostsContent(existing, ['reddit.com']);

  assert.ok(next.includes('127.0.0.1 mylocal.dev'));
  assert.ok(next.includes(START_MARKER));
  assert.ok(next.includes(END_MARKER));
  assert.ok(next.includes('0.0.0.0 reddit.com'));
  assert.ok(next.includes(':: reddit.com'));
  assert.ok(next.includes('0.0.0.0 www.reddit.com'));
  assert.ok(next.includes('0.0.0.0 m.reddit.com'));

  // Idempotent on repeat application
  assert.equal(applyHostsContent(next, ['reddit.com']), next);
});

test('applyHostsContent cleanly strips FocusGuard block when domains empty and supports YouTube fail-closed', () => {
  const existing = '# Keep me\r\n127.0.0.1 custom.local\r\n';
  const withYt = applyHostsContent(existing, ['facebook.com', ...YOUTUBE_DOMAINS]);
  assert.ok(withYt.includes('0.0.0.0 youtube.com'));
  assert.ok(withYt.includes(':: youtu.be'));

  const cleaned = applyHostsContent(withYt, []);
  assert.ok(cleaned.includes('127.0.0.1 custom.local'));
  assert.equal(cleaned.includes(START_MARKER), false);
  assert.equal(cleaned.includes('youtube.com'), false);
});
