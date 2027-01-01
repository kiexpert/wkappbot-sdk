// onload-measure.mjs -- a one-off measurement, not a judge: the full install cell of npm-install-cell.mjs, and between
// `wkappbot-code install` and the doctor it prints log file names with their times, then reads the on-load skill before
// and after `eye hotswap`. Names, times, exit codes and the first 5 lines of the two reads only.
import { spawn, execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { pathToFileURL } from 'node:url';

const { MODE, NPM_MAJOR, VERSION, PACKAGE = '', RUNNER_TEMP } = process.env;
const WIN = process.platform === 'win32';
const SILENCE_MS = 180_000;
const root = fs.mkdtempSync(path.join(RUNNER_TEMP, 'cell-'));
const dir = (...p) => { const d = path.join(root, ...p); fs.mkdirSync(d, { recursive: true }); return d; };
const home = dir('home'), prefix = dir('prefix'), tool = dir('npmtool'), cache = dir('cache');
const binOf = (p) => (WIN ? p : path.join(p, 'bin'));
const modules = WIN ? path.join(prefix, 'node_modules') : path.join(prefix, 'lib', 'node_modules');

// the new user's environment: nothing of the runner's CI variables, tokens or npm settings
const env = {};
for (const [k, v] of Object.entries(process.env)) {
  if (/^(CI$|GITHUB_|RUNNER_|ACTIONS_|npm_config_|GH_|NODE_AUTH)|TOKEN/i.test(k)) continue;
  env[WIN && k.toUpperCase() === 'PATH' ? 'PATH' : k] = v;
}
Object.assign(env, {
  HOME: home, USERPROFILE: home, APPDATA: dir('home', 'AppData', 'Roaming'), LOCALAPPDATA: dir('home', 'AppData', 'Local'),
  XDG_CONFIG_HOME: dir('home', '.config'), XDG_DATA_HOME: dir('home', '.local', 'share'), XDG_CACHE_HOME: dir('home', '.cache'),
  npm_config_prefix: prefix, npm_config_cache: cache,
});
env.PATH = [binOf(tool), binOf(prefix), path.join(home, '.local', 'bin'), env.PATH].join(path.delimiter);

function received() { // bytes the machine has received so far
  try {
    // the largest adapter, not the sum: on some runners a virtual and a physical adapter both count the same bytes
    if (WIN) return Number(execFileSync('powershell', ['-NoProfile', '-Command', '(Get-NetAdapterStatistics | Measure-Object ReceivedBytes -Maximum).Maximum']).toString().trim());
    if (process.platform === 'darwin') {
      return execFileSync('netstat', ['-ibn']).toString().split('\n').filter((l) => l.includes('<Link#') && !l.startsWith('lo'))
        .reduce((n, l) => { const c = l.trim().split(/\s+/); return n + Number(c[c.length - 5] || 0); }, 0);
    }
    return fs.readdirSync('/sys/class/net').filter((i) => i !== 'lo')
      .reduce((n, i) => n + Number(fs.readFileSync(`/sys/class/net/${i}/statistics/rx_bytes`, 'utf8')), 0);
  } catch { return NaN; }
}

const steps = [];
function step(name, command, args, extra = {}) {
  console.log(`\n=== ${name}: ${command} ${args.join(' ')}`);
  const started = Date.now(), before = received();
  return new Promise((resolve) => {
    const quoted = WIN ? args.map((a) => (/[\s&^()]/.test(a) ? `"${a}"` : a)) : args;
    let child;
    try {
      child = spawn(command, quoted, { env: { ...env, ...extra }, shell: WIN, detached: !WIN, stdio: ['ignore', 'pipe', 'pipe'], cwd: home });
    } catch (e) { // a stub in place of a program makes spawn itself throw (ENOEXEC on macOS)
      steps.push({ name, rc: e.code || 'could not start', seconds: 0, mb: 0 });
      console.log(`--- ${name}: could not start: ${e.code || e.message}`);
      return resolve({ ...steps[steps.length - 1], out: e.message });
    }
    let out = '', silent = false, timer;
    const stop = () => {
      silent = true;
      try { if (WIN) execFileSync('taskkill', ['/T', '/F', '/PID', String(child.pid)]); else process.kill(-child.pid, 'SIGKILL'); } catch {}
    };
    const arm = () => { clearTimeout(timer); timer = setTimeout(stop, SILENCE_MS); };
    arm();
    for (const s of [child.stdout, child.stderr]) s.on('data', (d) => { arm(); out += d; if (!extra.QUIET) process.stdout.write(d); });
    let done = false;
    const end = (rc) => {
      if (done) return;
      done = true;
      clearTimeout(timer);
      const row = { name, rc: silent ? 'silent 180 s' : rc, seconds: Math.round((Date.now() - started) / 100) / 10, mb: Math.round((received() - before) / 1e5) / 10 };
      steps.push(row);
      console.log(`--- ${name}: rc=${row.rc} ${row.seconds} s ${row.mb} MB`);
      resolve({ ...row, out });
    };
    // 'exit', not 'close': a background worker the command leaves behind keeps the pipes open
    child.on('exit', (code) => setTimeout(() => end(code), 2000));
    child.on('error', (e) => { out += e.message; end('could not start'); });
  });
}

const held = () => (fs.existsSync(modules) ? fs.readdirSync(modules) : []).filter((n) => !n.startsWith('.'))
  .flatMap((n) => (n.startsWith('@') ? fs.readdirSync(path.join(modules, n)).map((m) => `${n}/${m}`) : [n])).sort();
const claudeExe = () => path.join(modules, '@anthropic-ai', 'claude-code', 'bin', 'claude.exe');
const size = (f) => { try { return fs.statSync(f).size; } catch { return 'missing'; } };
const newer = (a, b) => a.localeCompare(b, undefined, { numeric: true }) > 0;
const repair = !!PACKAGE || newer(VERSION, '1.2.17');
const AI_TOOLS = ['@anthropic-ai/claude-code', '@google/gemini-cli', '@openai/codex', '@qwen-code/qwen-code']; // what --with-ai-clis promises
const bytesUnder = (d) => { try { return fs.readdirSync(d, { recursive: true, withFileTypes: true }).filter((e) => e.isFile())
  .reduce((n, e) => n + fs.statSync(path.join(e.parentPath || e.path, e.name)).size, 0); } catch { return 0; } };
const alone = (when) => { const h = held(); console.log(`node_modules of the prefix ${when}: ${h.join(' ')}`); need(h.join() === 'wkappbot-code', `${when} the prefix holds ${h.join(' ') || 'nothing'}`); };
const why = [];
const need = (ok, reason) => { if (!ok) why.push(reason); };

async function claudeAnswers(name = 'claude --version') {
  const r = await step(name, 'claude', ['--version']);
  console.log(`claude.exe is ${size(claudeExe())} bytes`);
  need(r.rc === 0 && /\d+\.\d+\.\d+/.test(r.out), `claude does not answer (claude.exe ${size(claudeExe())} bytes)`);
}
// (b) and (c): the laid shim brings Claude Code alone on the first call, and nothing on the second
async function firstAndSecondCall() {
  await claudeAnswers('first claude --version');
  const h = held();
  need(h.join() === '@anthropic-ai/claude-code,wkappbot-code', `after the first call the prefix holds ${h.join(' ') || 'nothing'}`);
  const before = bytesUnder(cache) + bytesUnder(prefix);
  await claudeAnswers('second claude --version');
  need(held().join() === h.join() && bytesUnder(cache) + bytesUnder(prefix) === before, 'the second call fetched something');
}
const installed = () => { try { return JSON.parse(fs.readFileSync(path.join(modules, 'wkappbot-code', 'package.json'), 'utf8')).version; } catch { return 'missing'; } };
const versionIn = async (tgz) => { const d = dir('peek'); execFileSync('tar', ['-xzf', path.basename(tgz), '-C', path.relative(path.dirname(tgz), d)], { cwd: path.dirname(tgz) });
  return JSON.parse(fs.readFileSync(path.join(d, 'package', 'package.json'), 'utf8')).version; };
// the update page: version.json beside the tgz, as the published one is laid out
function serve(tgz, version) {
  const d = dir('page');
  fs.copyFileSync(tgz, path.join(d, 'wkappbot-code.tgz'));
  fs.writeFileSync(path.join(d, 'version.json'), JSON.stringify({ name: 'wkappbot-code', version, tgz: 'wkappbot-code.tgz',
    sha256: crypto.createHash('sha256').update(fs.readFileSync(tgz)).digest('hex') }));
  env.WKAPPBOT_CODE_UPDATE_URL = pathToFileURL(path.join(d, 'version.json')).href;
}
async function tally() {
  const doc = await step('wkappbot-code doctor', 'wkappbot-code', ['doctor']);
  const fails = /doctor: .*?(\d+) FAIL/.exec(doc.out);
  need(!!fails && fails[1] === '0', fails ? `doctor ${fails[1]} FAIL` : 'doctor printed no tally');
}
async function updatePacked() {
  need((await step('npm install', npm, ['install', '-g', 'wkappbot-code@1.2.17'])).rc === 0, 'npm install failed');
  need((await step('wkappbot-code install', 'wkappbot-code', ['install', '--no-npm'])).rc === 0, 'installer failed');
  const target = await versionIn(PACKAGE);
  need(newer(target, '1.2.17'), `the packed package is ${target}, not above 1.2.17: nothing to update to`);
  serve(PACKAGE, target);
  need((await step('wkappbot-code update', 'wkappbot-code', ['update', '--no-npm'])).rc === 0, 'update failed');
  await oldSetupEnded(); // before anything is judged
  need(installed() === target, `update left ${installed()}, the target is ${target}`);
  await tally();
  await nothingMoreFetched();
}
// A doctor output that shows its count line and no wait that is still open. "background setup finished" is printed only by
// the call that itself waited on a living worker; once the worker is gone the command says nothing about it.
function setupOver(out) {
  if (!/doctor: \d+ PASS/.test(out)) return false;
  const open = Math.max(out.lastIndexOf('still running'), out.lastIndexOf('waiting for the background setup to finish'));
  return open < 0 || out.indexOf('background setup finished', open) >= 0;
}
async function oldSetupEnded() {
  const started = Date.now();
  let ended = false;
  while (!ended && Date.now() - started < 600_000) {
    ended = setupOver((await step('doctor, is the old setup over', 'wkappbot-code', ['doctor'])).out);
    if (!ended) await new Promise((r) => setTimeout(r, 30_000));
  }
  need(ended, 'the background setup of the old version did not end');
}
// The published 1.2.17 starts a worker on its first command that fetches the five programs; an update cannot take that
// back. So, once that worker has ended: note what the prefix holds, and the new version must not add to it.
async function nothingMoreFetched() {
  const before = held();
  console.log(`node_modules of the prefix when that setup ended: ${before.join(' ')}`);
  need((await step('new version: install --no-npm', 'wkappbot-code', ['install', '--no-npm'])).rc === 0, 'installer of the new version failed');
  await tally();
  await new Promise((r) => setTimeout(r, 60_000));
  const after = held(), grew = after.filter((p) => !before.includes(p));
  console.log(`node_modules of the prefix 60 s later: ${after.join(' ')}`);
  need(!grew.length, `the new version added ${grew.join(' ')}`);
}
async function autoUpdate(off) {
  need((await step('npm install', npm, ['install', '-g', PACKAGE])).rc === 0, 'npm install failed');
  need((await step('wkappbot-code install', 'wkappbot-code', ['install', '--no-harness'])).rc === 0, 'installer failed');
  const start = installed();
  const next = start.replace(/(\d+)(?=\D*$)/, (n) => String(Number(n) + 1));
  const copy = dir('bumped');
  execFileSync('tar', ['-xzf', path.basename(PACKAGE), '-C', path.relative(path.dirname(PACKAGE), copy)], { cwd: path.dirname(PACKAGE) });
  const manifest = path.join(copy, 'package', 'package.json');
  fs.writeFileSync(manifest, JSON.stringify({ ...JSON.parse(fs.readFileSync(manifest, 'utf8')), version: next }));
  execFileSync(WIN ? 'npm.cmd' : 'npm', ['pack', '--ignore-scripts', '--silent'], { cwd: path.join(copy, 'package'), env, shell: WIN });
  serve(path.join(copy, 'package', `wkappbot-code-${next}.tgz`), next);
  fs.rmSync(path.join(home, '.wkappbot-code', 'last-update-check'), { force: true }); // the daily stamp of the install
  if (off) env.WKAPPBOT_CODE_AUTO_UPDATE = '0';
  await step('one plain command', 'wkappbot-code', ['config']);
  const started = Date.now(), limit = off ? 180_000 : 600_000;
  while (Date.now() - started < limit && (off || installed() !== next)) await new Promise((r) => setTimeout(r, 10_000));
  steps.push({ name: 'wait for the background update', rc: 0, seconds: Math.round((Date.now() - started) / 1000), mb: 0 });
  console.log(`installed: ${installed()} (was ${start}, offered ${next})`);
  if (off) need(installed() === start, `switched off, yet ${start} became ${installed()}`);
  else {
    await new Promise((r) => setTimeout(r, 60_000)); // the rest of the background work
    need(installed() === next, `still ${installed()}, ${next} was offered`);
    need(!fs.existsSync(path.join(home, '.wk-harness')), 'the option of the install (--no-harness) was not kept');
  }
}
async function onlyOurPackage() {
  const now = held();
  await new Promise((r) => setTimeout(r, 60_000));
  const later = held();
  console.log(`node_modules of the prefix: ${now.join(' ')}\n60 s later: ${later.join(' ')}`);
  need(later.join() === 'wkappbot-code', `the prefix holds ${later.join(' ') || 'nothing'}`);
}

async function measure() {
  const share = path.join(home, '.local', 'share', 'wkappbot'), hq = path.join(share, 'wkappbot.hq');
  const exe = path.join(share, WIN ? 'wkappbot.exe' : 'wkappbot');
  console.log(`\nMEASURE start ${new Date().toISOString()}`);
  const files = [];
  const add = (f, shown) => { try { const s = fs.statSync(f); if (s.isFile()) files.push([s.mtime.toISOString(), shown]); } catch {} };
  for (const d of ['logs', 'logs/old']) {
    let names = [];
    try { names = fs.readdirSync(path.join(hq, d)); } catch {}
    for (const n of names) add(path.join(hq, d, n), `${d}/${n}`);
  }
  add(path.join(hq, 'runtime', 'pipe-miss.log'), 'runtime/pipe-miss.log');
  for (const [time, name] of files.sort()) console.log(`MEASURE 1 file ${time} ${name}`);
  console.log(`MEASURE 1 files ${files.length}`);
  const show = async (tag, args) => {
    const r = await step(`measure ${tag}: wkappbot ${args.join(' ')}`, exe, args, { QUIET: '1' });
    console.log(`MEASURE ${tag} rc=${r.rc} at ${new Date().toISOString()}`);
    if (args.includes('skill')) r.out.split(/\r?\n/).slice(0, 5).forEach((l) => console.log(`MEASURE ${tag} | ${l.slice(0, 200)}`));
  };
  await show('2 read', ['skill', 'read', 'on-load']);
  await show('2b only-core read', ['--only-core', 'skill', 'read', 'on-load']);
  await show('3a hotswap', ['eye', 'hotswap']);
  await show('3b read', ['skill', 'read', 'on-load']);
}

const npm = 'npm';
async function main() {
  await step(`get npm ${NPM_MAJOR}`, npm, ['install', '-g', '--prefix', tool, `npm@${NPM_MAJOR}`]);
  const v = (await step('npm --version', npm, ['--version'])).out.trim();
  if (v.split('.')[0] !== NPM_MAJOR) { why.push(`npm is ${v}, not ${NPM_MAJOR}`); return; }
  if (MODE === 'control') {
    await step('claude-code without permission', npm, ['install', '-g', '@anthropic-ai/claude-code']);
    console.log(`without permission: claude.exe is ${size(claudeExe())} bytes`);
    await step('remove it', npm, ['uninstall', '-g', '@anthropic-ai/claude-code']);
    await step('claude-code allowed', npm, ['install', '-g', '--allow-scripts=@anthropic-ai/claude-code', '@anthropic-ai/claude-code']);
    await claudeAnswers();
    return;
  }
  if (MODE === 'with-ai-clis' && !repair) { skipped = 'needs the repair'; return; }
  if (MODE === 'update' && (PACKAGE || process.env.KIH_REF)) { skipped = 'published to published, says nothing about the package under test'; return; }
  if (['update-packed', 'auto-update', 'auto-update-off'].includes(MODE)) {
    if (!PACKAGE) { skipped = 'needs the repair'; return; }
    return MODE === 'update-packed' ? updatePacked() : autoUpdate(MODE === 'auto-update-off');
  }
  const spec = MODE === 'update' ? 'wkappbot-code@1.2.16' : PACKAGE || `wkappbot-code@${VERSION}`;
  const got = await step('npm install', npm, ['install', '-g', spec]);
  need(got.rc === 0, `npm install rc ${got.rc}`);
  const flags = { full: [], 'no-npm': ['--no-npm'], 'no-ai-clis': ['--no-ai-clis'], 'with-ai-clis': ['--with-ai-clis'], update: ['--no-npm'] }[MODE];
  const inst = await step('wkappbot-code install', 'wkappbot-code', ['install', ...flags]);
  need(inst.rc === 0, `installer rc ${inst.rc}`);
  await measure();
  if (MODE === 'update') {
    const up = await step('wkappbot-code update', 'wkappbot-code', ['update', '--no-npm']);
    need(up.rc === 0, `update rc ${up.rc}`);
  }
  const lazy = repair && (MODE === 'full' || MODE === 'no-ai-clis' || MODE === 'no-npm');
  if (lazy) alone('after install');
  const doc = await step('wkappbot-code doctor', 'wkappbot-code', ['doctor']);
  const fails = /doctor: .*?(\d+) FAIL/.exec(doc.out);
  need(!!fails && fails[1] === '0', fails ? `doctor ${fails[1]} FAIL` : 'doctor printed no tally');
  if (lazy) alone('after doctor');
  if (MODE === 'full') await (repair ? firstAndSecondCall() : claudeAnswers());
  if (MODE === 'with-ai-clis') {
    const h = held();
    need(h.join() === [...AI_TOOLS, 'wkappbot-code'].sort().join(), `--with-ai-clis left ${h.join(' ') || 'nothing'}, not the four AI tools and wkappbot-code`);
    await claudeAnswers();
  }
  if (MODE === 'update') {
    const newest = (await step('newest version', npm, ['view', 'wkappbot-code', 'version'])).out.trim();
    let now = 'missing';
    try { now = JSON.parse(fs.readFileSync(path.join(modules, 'wkappbot-code', 'package.json'), 'utf8')).version; } catch {}
    need(now === newest, `update left ${now}, newest is ${newest}`);
  }
  if (MODE === 'no-npm' || MODE === 'update') await onlyOurPackage();
}

let skipped = ''; // why the cell was not judged
try { await main(); } catch (e) { why.push(e.message); }
const row = {
  os: process.env.CELL_OS, npm: NPM_MAJOR, mode: MODE, verdict: skipped ? 'SKIP' : why.length ? 'RED' : 'GREEN', why, steps,
  seconds: Math.round(steps.reduce((n, s) => n + s.seconds, 0)), mb: Math.round(steps.reduce((n, s) => n + (s.mb || 0), 0)),
};
fs.writeFileSync(path.join(RUNNER_TEMP, 'cell.json'), JSON.stringify(row, null, 1));
console.log(`\nCELL ${row.os} npm${row.npm} ${row.mode}: ${row.verdict}${why.length ? ' -- ' + why.join('; ') : ''}${skipped ? ` (${skipped})` : ''}`);
process.exit(why.length ? 1 : 0);
