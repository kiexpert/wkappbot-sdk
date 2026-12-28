// Checks bin/codex.cmd with and without the harness checkout beside this repo (Windows).
// Usage: node scripts/qa/codex-cmd-check.mjs <harness-checkout> [--selftest-fail]
// --selftest-fail expects a wrong version, so that run must fail; if it passes, this check is blind.
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

const harness = path.resolve(process.argv[2] || 'kih');
const expected = process.argv.includes('--selftest-fail') ? 'v0.0.0' : process.version;
const box = fs.mkdtempSync(path.join(process.env.RUNNER_TEMP || os.tmpdir(), 'codexbox-'));
const bin = path.join(box, 'sdk', 'bin');
const sandbox = path.join(box, 'home', '.codex', '.sandbox-bin');
fs.mkdirSync(bin, { recursive: true });
fs.mkdirSync(sandbox, { recursive: true });
fs.copyFileSync('bin/codex.cmd', path.join(bin, 'codex.cmd'));
// a stand-in codex: node under the name the resolver looks for, in a scratch profile
fs.copyFileSync(process.execPath, path.join(sandbox, 'codex.exe'));
fs.writeFileSync(path.join(sandbox, 'codex-windows-sandbox-setup.exe'), 'x');
const env = { ...process.env, USERPROFILE: path.join(box, 'home'), HOME: path.join(box, 'home') };
const run = () => spawnSync('cmd.exe', ['/d', '/c', path.join(bin, 'codex.cmd'), '--version'], { env, encoding: 'utf8' });

let fails = 0;
const check = (name, ok) => { console.log(`CASE ${name} ${ok ? 'PASS' : 'FAIL'}`); if (!ok) fails++; };

let r = run();
check('without-checkout-127-and-says-why', r.status === 127 && /resolver not found/.test(r.stdout + r.stderr));
fs.cpSync(path.join(harness, 'tools', 'wkjs'), path.join(box, 'wkappbot-kih', 'tools', 'wkjs'), { recursive: true });
r = run();
check('with-checkout-runs-codex-and-passes-args', r.status === 0 && (r.stdout + r.stderr).trim() === expected);
console.log(`RESULT codex-cmd: ${fails} failed`);
process.exit(fails ? 1 : 0);
