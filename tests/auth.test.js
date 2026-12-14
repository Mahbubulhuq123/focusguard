'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const {
  hashSecret,
  verifySecret,
  createDefaultConfig,
  saveConfig,
  loadConfig
} = require('../daemon/config');

test('scrypt password hashing verifies correct password and rejects wrong password', () => {
  const hash = hashSecret('StudyHard2026!');
  assert.ok(hash.startsWith('scrypt$'));
  assert.equal(verifySecret('StudyHard2026!', hash), true);
  assert.equal(verifySecret('WrongPassword!', hash), false);
  assert.throws(() => hashSecret('short'));
});

test('config HMAC signature detects offline tampering and loads legacy recoveryHash configs cleanly', () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'fg-auth-test-'));
  try {
    const secretKey = crypto.randomBytes(32).toString('hex');
    fs.writeFileSync(path.join(tmpDir, 'secret.key'), secretKey, 'utf8');
    const cfg = createDefaultConfig({
      passwordHash: hashSecret('MasterPass123')
    });
    assert.equal(cfg.recoveryHash, undefined);
    saveConfig(tmpDir, cfg, secretKey);

    const ok = loadConfig(tmpDir);
    assert.equal(ok.configTampered, false);
    assert.ok(ok.config.blockedDomains.includes('reddit.com'));

    // Legacy signed config containing recoveryHash must still verify HMAC cleanly
    const legacyCfg = createDefaultConfig({
      passwordHash: hashSecret('MasterPass123'),
      recoveryHash: hashSecret('2H55-BXKX-9LKD-F66T-6C57-55MN')
    });
    saveConfig(tmpDir, legacyCfg, secretKey);
    const legacyLoaded = loadConfig(tmpDir);
    assert.equal(legacyLoaded.configTampered, false);

    // Simulate offline attacker editing config.json to clear blockedDomains
    const cfgPath = path.join(tmpDir, 'config.json');
    const raw = JSON.parse(fs.readFileSync(cfgPath, 'utf8'));
    raw.blockedDomains = [];
    fs.writeFileSync(cfgPath, JSON.stringify(raw, null, 2), 'utf8');

    const tampered = loadConfig(tmpDir);
    assert.equal(tampered.configTampered, true);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});
