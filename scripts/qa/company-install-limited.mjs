// Runs company-install.sh as a new local user that is NOT an administrator (a scheduled task with that user's own,
// unelevated token). Hosted runners are always elevated, so this is the only way to see a normal user's install.
// The password is generated here, masked, and never printed; the account lives only as long as the runner.
// Usage: node company-install-limited.mjs [--require-tag]   (RELEASE_TAG, DEFENDER_STATE from the environment)
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';

const tag = process.env.RELEASE_TAG ?? '';
if (process.argv.includes('--require-tag') && !/^v\d+\.\d+\.\d+-sdk$/.test(tag)) {
  console.log('release_tag must look like v1.2.3-sdk');
  process.exit(1);
}
// Script self-test (no release given): check the script this one runs; no account or task is created.
if (!tag) {
  const r = spawnSync('bash', ['-n', 'scripts/qa/company-install.sh'], { stdio: 'inherit' });
  if (r.status !== 0) process.exit(r.status ?? 1);
  console.log('self-test OK: syntax only (no release given, no account created)');
  process.exit(0);
}
const dir = 'C:\\wkqa';
const at = f => `${dir}\\${f}`;
fs.mkdirSync(dir, { recursive: true });
const pw = `Q7!${crypto.randomBytes(18).toString('base64').replace(/[+/=]/g, 'x').slice(0, 11)}`;
console.log(`::add-mask::${pw}`);
const user = 'wkqa';
// Arguments are never echoed: some carry the password, so errors name only the program and its exit code.
const run = (exe, args) => spawnSync(exe, args, { encoding: 'utf8' });
function must(exe, args, what) {
  const r = run(exe, args);
  if (r.status !== 0) { console.log(`${what} (rc ${r.status})`); process.exit(1); }
}
must('net', ['user', user, pw, '/add'], 'local user not created');
run('net', ['localgroup', 'Users', user, '/add']); // already a member is fine
// a new user has no "log on as a batch job" right, which a scheduled task needs
run('secedit', ['/export', '/cfg', at('rights.inf'), '/areas', 'USER_RIGHTS']);
let inf = fs.readFileSync(at('rights.inf'), 'utf16le').replace(/^\uFEFF/, '');
if (/^SeBatchLogonRight/im.test(inf)) inf = inf.replace(/^(SeBatchLogonRight\s*=[^\r\n]*)/im, `$1,${user}`);
else inf = inf.replace(/^\[Privilege Rights\]/im, `[Privilege Rights]\r\nSeBatchLogonRight = ${user}`);
fs.writeFileSync(at('rights.inf'), `\uFEFF${inf}`, 'utf16le');
const sec = run('secedit', ['/configure', '/db', at('rights.sdb'), '/cfg', at('rights.inf'), '/areas', 'USER_RIGHTS']);
console.log(`batch logon right: secedit rc ${sec.status}`);
fs.copyFileSync('scripts/qa/company-install.sh', at('company-install.sh'));
const node = path.dirname(process.execPath);
fs.writeFileSync(at('run.cmd'), [
  '@echo off',
  'set LEG=limited-user',
  `set RELEASE_TAG=${tag}`,
  'set QA_DIR=C:/wkqa',
  `set "DEFENDER_STATE=${process.env.DEFENDER_STATE ?? ''}"`,
  'set npm_config_prefix=%USERPROFILE%\\npm',
  `set PATH=${node};%USERPROFILE%\\npm;C:\\Program Files\\Git\\bin;C:\\Program Files\\Git\\cmd;%PATH%`,
  'set HOME=%USERPROFILE%',
  '"C:\\Program Files\\Git\\bin\\bash.exe" --noprofile --norc C:/wkqa/company-install.sh > C:\\wkqa\\log.txt 2>&1',
  'echo %errorlevel% > C:\\wkqa\\done.txt',
  '',
].join('\r\n'));
run('icacls', [dir, '/grant', `${user}:(OI)(CI)F`, '/T', '/Q']);
must('schtasks', ['/create', '/tn', 'wkqa', '/tr', at('run.cmd'), '/sc', 'once', '/st', '23:59', '/ru', user, '/rp', pw,
  '/rl', 'limited', '/f'], 'scheduled task not created');
run('schtasks', ['/run', '/tn', 'wkqa']);
const deadline = Date.now() + 30 * 60e3;
while (!fs.existsSync(at('done.txt')) && Date.now() < deadline) {
  await new Promise(r => setTimeout(r, 15e3));
  if (!fs.existsSync(at('log.txt')) && Date.now() > deadline - 27 * 60e3) break; // the task never started
}
if (fs.existsSync(at('log.txt'))) process.stdout.write(fs.readFileSync(at('log.txt'), 'utf8'));
if (!fs.existsSync(at('done.txt'))) {
  const q = run('schtasks', ['/query', '/tn', 'wkqa', '/v', '/fo', 'list']);
  for (const l of (q.stdout || '').split(/\r?\n/)) if (/Last Result|Status/i.test(l)) console.log(l);
  fs.appendFileSync(at('table.txt'), 'limited user run|1|0|RED|the task did not finish\r\n');
  process.exit(1);
}
const rc = fs.readFileSync(at('done.txt'), 'utf8').trim();
process.exit(/^-?\d+$/.test(rc) ? Number(rc) : 1);
