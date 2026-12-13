'use strict';

const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const {
  hashSecret,
  generateRecoveryCode,
  createDefaultConfig,
  saveConfig,
  getPaths
} = require('../daemon/config');

function main() {
  const dataDir = process.argv[2] || process.env.FOCUSGUARD_DATA_DIR || 'C:\\ProgramData\\FocusGuard';
  const password = process.env.FOCUSGUARD_INIT_PASSWORD || '';
  if (password.length > 0 && password.length < 8) {
    console.error('Master password must be at least 8 characters.');
    process.exit(1);
  }

  const paths = getPaths(dataDir);
  fs.mkdirSync(dataDir, { recursive: true });
  fs.mkdirSync(path.dirname(paths.tokenPath), { recursive: true });

  const secretKey = crypto.randomBytes(32).toString('hex');
  const heartbeatToken = crypto.randomBytes(32).toString('hex');
  const recoveryCode = generateRecoveryCode();

  const cfg = createDefaultConfig({
    passwordHash: password.length >= 8 ? hashSecret(password) : '',
    recoveryHash: hashSecret(recoveryCode),
    heartbeatToken,
    uninstallProtectionEnabled: false
  });

  fs.writeFileSync(paths.secretKeyPath, secretKey, 'utf8');
  fs.writeFileSync(paths.tokenPath, JSON.stringify({ heartbeatToken }, null, 2), 'utf8');
  saveConfig(dataDir, cfg, secretKey);

  // Print only the recovery code to stdout so install.ps1 can display it prominently once.
  console.log(recoveryCode);
}

main();
