'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { execFileSync } = require('node:child_process');
const { resetChildrenAcls } = require('../daemon/enforcer');

test('icacls root (OI)(CI) + resetChildrenAcls keeps nested files readable', () => {
  if (process.platform !== 'win32') return;

  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'fg-acl-test-'));
  const user = process.env.USERNAME || os.userInfo().username;
  assert.ok(user, 'USERNAME env var should exist on Windows');

  try {
    fs.mkdirSync(path.join(tmpDir, 'daemon'), { recursive: true });
    fs.writeFileSync(path.join(tmpDir, 'daemon', 'server.js'), '// ok', 'utf8');
    fs.writeFileSync(path.join(tmpDir, 'config.json'), '{"ok":true}', 'utf8');
    fs.writeFileSync(path.join(tmpDir, 'secret.key'), 'secret', 'utf8');

    // Mirror hardenAclsAndService pattern: directory-only (OI)(CI) on root (NO /T), then reset children.
    execFileSync('icacls.exe', [tmpDir, '/inheritance:r', '/grant:r', `${user}:(OI)(CI)F`], {
      windowsHide: true,
      stdio: 'ignore'
    });
    resetChildrenAcls(tmpDir, ['secret.key']);

    assert.equal(fs.readFileSync(path.join(tmpDir, 'daemon', 'server.js'), 'utf8'), '// ok');
    assert.equal(fs.readFileSync(path.join(tmpDir, 'config.json'), 'utf8'), '{"ok":true}');
    assert.equal(fs.readFileSync(path.join(tmpDir, 'secret.key'), 'utf8'), 'secret');
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});
