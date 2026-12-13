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
  generateRecoveryCode,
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

test('recovery code has 6 groups of 4 unambiguous chars and verifies via scrypt', () => {
  const code = generateRecoveryCode();
  assert.match(code, /^[2-9A-HJ-NP-Z]{4}(-[2-9A-HJ-NP-Z]{4}){5}$/);
  const h = hashSecret(code);
  assert.equal(verifySecret(code, h), true);
});

test('config HMAC signature detects offline tampering of config.json', () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'fg-auth-test-'));
  try {
    const secretKey = crypto.randomBytes(32).toString('hex');
    fs.writeFileSync(path.join(tmpDir, 'secret.key'), secretKey, 'utf8');
    const cfg = createDefaultConfig({
      passwordHash: hashSecret('MasterPass123'),
      recoveryHash: hashSecret(generateRecoveryCode())
    });
    saveConfig(tmpDir, cfg, secretKey);

    const ok = loadConfig(tmpDir);
    assert.equal(ok.configTampered, false);
    assert.ok(ok.config.blockedDomains.includes('reddit.com'));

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
