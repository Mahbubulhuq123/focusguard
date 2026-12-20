'use strict';

const fs = require('node:fs');
const path = require('node:path');
const { execFileSync } = require('node:child_process');
const { generateIcons } = require('./generate-icons');

const ROOT = path.resolve(__dirname, '..');
const CSC_EXE = 'C:\\Windows\\Microsoft.NET\\Framework64\\v4.0.30319\\csc.exe';
const buildOnly = process.argv.includes('--build-only');

function walkFiles(dir, ext) {
  const out = [];
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    if (entry.name.startsWith('.') || entry.name === 'node_modules' || entry.name === 'dist' || entry.name === 'android') continue;
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) out.push(...walkFiles(full, ext));
    else if (entry.name.endsWith(ext)) out.push(full);
  }
  return out;
}

function run(cmd, args, label) {
  try {
    execFileSync(cmd, args, { cwd: ROOT, stdio: 'inherit', windowsHide: true });
  } catch {
    console.error(`[FAIL] ${label}`);
    process.exit(1);
  }
}

console.log('1) Generating extension PNG icons...');
generateIcons(path.join(ROOT, 'extension', 'icons'));

console.log('2) Syntax-checking JS files...');
const jsFiles = walkFiles(ROOT, '.js');
for (const file of jsFiles) {
  const rel = path.relative(ROOT, file);
  const isEsm = rel.startsWith(`relay${path.sep}`) || rel.startsWith('relay/');
  if (isEsm) {
    try {
      execFileSync(process.execPath, ['--input-type=module', '--check'], {
        cwd: ROOT,
        input: fs.readFileSync(file, 'utf8'),
        stdio: ['pipe', 'inherit', 'inherit'],
        windowsHide: true
      });
    } catch {
      console.error(`[FAIL] node --input-type=module --check ${rel}`);
      process.exit(1);
    }
  } else {
    run(process.execPath, ['--check', file], `node --check ${rel}`);
  }
}
console.log(`   OK (${jsFiles.length} JS files)`);

console.log('3) Parsing PowerShell 5.1 scripts...');
const psFiles = walkFiles(path.join(ROOT, 'scripts'), '.ps1');
const psCheck = psFiles
  .map((f) => {
    const safe = f.replace(/'/g, "''");
    return `$t=$null;$e=$null;[System.Management.Automation.Language.Parser]::ParseFile('${safe}',[ref]$t,[ref]$e)|Out-Null;if($e.Count -gt 0){Write-Error ('PS syntax error in ${safe}: '+($e|Out-String));exit 1}`;
  })
  .join('; ');
run('powershell.exe', ['-NoProfile', '-Command', psCheck], 'PowerShell 5.1 AST parse');
console.log(`   OK (${psFiles.length} PS1 files)`);

console.log('4) Validating MV3 manifest and icon dimensions...');
const extDir = path.join(ROOT, 'extension');
const manifest = JSON.parse(fs.readFileSync(path.join(extDir, 'manifest.json'), 'utf8'));
if (manifest.manifest_version !== 3) throw new Error('manifest_version must be 3');
for (const [sz, rel] of Object.entries(manifest.icons || {})) {
  const buf = fs.readFileSync(path.join(extDir, rel));
  if (buf.subarray(0, 8).toString('hex') !== '89504e470d0a1a0a') throw new Error(`Invalid PNG: ${rel}`);
  const w = buf.readUInt32BE(16);
  const h = buf.readUInt32BE(20);
  if (String(w) !== sz || String(h) !== sz) throw new Error(`Icon dimension mismatch for ${rel}: ${w}x${h}`);
}
for (const cs of manifest.content_scripts || []) {
  for (const rel of [...(cs.js || []), ...(cs.css || [])]) {
    if (!fs.existsSync(path.join(extDir, rel))) throw new Error(`Missing content script asset: ${rel}`);
  }
}
for (const rel of [manifest.background?.service_worker, manifest.action?.default_popup]) {
  if (!rel || !fs.existsSync(path.join(extDir, rel))) throw new Error(`Missing extension file: ${rel}`);
}
console.log('   OK (MV3 manifest, scripts, and 16/48/128 icons)');

console.log('5) Compiling FocusGuardService.cs & FocusGuardApp.exe...');
if (!fs.existsSync(CSC_EXE)) {
  console.error(`[FAIL] C# compiler not found at ${CSC_EXE}`);
  process.exit(1);
}
const icoPath = path.join(ROOT, 'app', 'focusguard.ico');
const icoBuf = fs.readFileSync(icoPath);
if (icoBuf.subarray(0, 6).toString('hex') !== '000001000300') {
  throw new Error('Invalid ICO header in app/focusguard.ico');
}
run(
  CSC_EXE,
  [
    '/nologo',
    '/target:exe',
    '/r:System.ServiceProcess.dll',
    `/out:${path.join(ROOT, 'service', 'FocusGuardService.exe')}`,
    path.join(ROOT, 'service', 'FocusGuardService.cs')
  ],
  'csc.exe FocusGuardService.cs'
);
const WPF_DIR = 'C:\\Windows\\Microsoft.NET\\Framework64\\v4.0.30319\\WPF';
run(
  CSC_EXE,
  [
    '/nologo',
    '/target:winexe',
    `/win32icon:${icoPath}`,
    '/r:System.Windows.Forms.dll',
    '/r:System.Drawing.dll',
    '/r:System.Web.Extensions.dll',
    '/r:System.Xml.dll',
    `/r:${path.join(WPF_DIR, 'UIAutomationClient.dll')}`,
    `/r:${path.join(WPF_DIR, 'UIAutomationTypes.dll')}`,
    `/r:${path.join(WPF_DIR, 'WindowsBase.dll')}`,
    `/out:${path.join(ROOT, 'app', 'FocusGuardApp.exe')}`,
    path.join(ROOT, 'app', 'Program.cs'),
    path.join(ROOT, 'app', 'ApiClient.cs'),
    path.join(ROOT, 'app', 'MainForm.cs'),
    path.join(ROOT, 'app', 'ProcessGuard.cs'),
    path.join(ROOT, 'app', 'ExtensionGuard.cs'),
    path.join(ROOT, 'app', 'AppCatalog.cs')
  ],
  'csc.exe FocusGuardApp.exe'
);
console.log('   OK (FocusGuardService.exe & FocusGuardApp.exe built)');

if (!buildOnly) {
  console.log('6) Running automated test suite...');
  const tests = walkFiles(path.join(ROOT, 'tests'), '.test.js');
  run(process.execPath, ['--test', ...tests], 'node --test');
}

console.log('\nAll checks passed.');
