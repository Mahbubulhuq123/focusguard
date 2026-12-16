'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { execFileSync } = require('node:child_process');

const APP_EXE = path.resolve(__dirname, '..', 'app', 'FocusGuardApp.exe');

test('FocusGuardApp.exe --self-test verifies ProcessGuard DACL, watchdog exit rules, and FocusGuard-only ExtensionGuard', () => {
  assert.ok(fs.existsSync(APP_EXE), 'FocusGuardApp.exe must be compiled before running tests');
  const out = execFileSync(APP_EXE, ['--self-test'], {
    encoding: 'utf8',
    timeout: 15_000,
    windowsHide: true
  });
  assert.match(out, /\bOK\b/);
});

test('FocusGuardApp.exe --watchdog exits cleanly when Uninstall Protection is OFF or update/uninstall signal exists', () => {
  assert.ok(fs.existsSync(APP_EXE), 'FocusGuardApp.exe must be compiled before running tests');
  const cases = [
    { name: 'protection OFF', prot: false, flagFile: '' },
    { name: 'updating.lock present', prot: true, flagFile: 'updating.lock' },
    { name: 'graceful-exit.flag present', prot: true, flagFile: 'graceful-exit.flag' }
  ];

  for (const c of cases) {
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'fg-watchdog-test-'));
    try {
      fs.writeFileSync(
        path.join(tmpDir, 'config.json'),
        JSON.stringify({ uninstallProtectionEnabled: c.prot }),
        'utf8'
      );
      if (c.flagFile) {
        fs.writeFileSync(path.join(tmpDir, c.flagFile), '1', 'utf8');
      }
      const env = { ...process.env, FOCUSGUARD_DATA_DIR: tmpDir };
      execFileSync(APP_EXE, ['--watchdog'], {
        env,
        timeout: 8000,
        windowsHide: true,
        stdio: 'ignore'
      });
    } finally {
      fs.rmSync(tmpDir, { recursive: true, force: true });
    }
  }
});
