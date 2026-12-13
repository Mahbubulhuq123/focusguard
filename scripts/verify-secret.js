'use strict';

const fs = require('node:fs');
const { verifySecret, normalizeRecoveryInput } = require('../daemon/config');

const cfgPath = process.env.FOCUSGUARD_VERIFY_CFG || '';
const secret = process.env.FOCUSGUARD_VERIFY_SECRET || '';

try {
  const cfg = JSON.parse(fs.readFileSync(cfgPath, 'utf8'));
  const recoveryOk = verifySecret(normalizeRecoveryInput(secret), cfg.recoveryHash);
  const partnerOn = Boolean(cfg.partner && cfg.partner.enabled);
  let ok = false;
  if (partnerOn) {
    const emAt = Number(cfg.partner.emergencyUnlockAt || 0);
    const emReady = emAt > 0 && Date.now() >= emAt;
    ok = recoveryOk || (emReady && verifySecret(secret, cfg.passwordHash));
  } else {
    ok = recoveryOk || verifySecret(secret, cfg.passwordHash);
  }
  process.exit(ok ? 0 : 1);
} catch (err) {
  console.error(err.message || 'Verification error');
  process.exit(2);
}
