// Windows cases for the launcher's eye-first road. Run by .github/workflows/launcher-eye-qa-1211b.yml from the repo root.
//   node scripts/qa/launcher-eye-qa.mjs eye-first | broken-pipe | slow-eye | no-slack | selftest
import { spawn, spawnSync } from 'node:child_process';
import fs from 'node:fs';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { sleep, run, killImage, pidsOf } from './win-proc.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));
const w = path.resolve('bin', 'wkappbot.exe');
const PIPE = '\\\\.\\pipe\\WKAppBotCmdPipe';
const say = s => console.log(s);
let fail = 0;
const check = (name, ok, detail = '') => { say(`CASE ${name} ${ok ? 'PASS' : 'FAIL'}${detail ? ` ${detail}` : ''}`); if (!ok) fail++; };
export const marked = (t, extra) => t.split('\n').map(l => l.trimEnd()).filter(l => (extra ?? /\[launcher\]|\[PIPE\]/i).test(l));
export const eyeCommandLine = c => /\seye\s*("|$)/i.test(c);
const REASON = /\[launcher\] eye unavailable: .+, core spawned/i;

async function Run(args) {
  const r = await run(w, args, { timeoutMs: 300000, keepPartial: true });
  return { out: r.all.trim(), rc: r.rc };
}
// the eye is the core process started with the bare `eye` verb (no tick/hotswap/..): pid + command line
function eyePids() {
  const ids = pidsOf('wkappbot-core');
  if (!ids.length) return '';
  const r = spawnSync('python', [path.join(here, 'win-cmdline.py'), ...ids.map(String)], { encoding: 'utf8' });
  if (r.status !== 0) throw new Error(`win-cmdline.py failed: ${r.error?.message ?? r.stderr}`);
  return r.stdout.split('\n').map(l => l.trimEnd().split('\t')).filter(([, c]) => c && eyeCommandLine(c)).map(([id]) => id).join(' ');
}
const cores = () => pidsOf('wkappbot-core').length;
const pipes = () => fs.readdirSync('\\\\.\\pipe\\');
const killCores = () => killImage('wkappbot-core');
const listen = onConn => new Promise(resolve => {
  const srv = net.createServer(onConn);
  srv.on('error', e => { say(`fake eye: ${e.message}`); resolve(srv); });
  srv.listen(PIPE, () => resolve(srv));
});

async function eyeFirst() {
  say(`CASE version: ${(await Run(['version'])).out}`);
  // 1. eye down -> core + reason line
  killCores();
  let r = await Run(['skill', 'list']);
  say(`CASE eye-down rc=${r.rc}`); say(marked(r.out).join('\n'));
  check('eye-down-reason-line', REASON.test(r.out));
  check('eye-down-route-core', /\[PIPE\] route=core/i.test(r.out));
  // 2. start the eye daemon (`wkappbot eye` with no subcommand IS the daemon), wait for its pipe, then an eye-first hit
  const tmp = process.env.RUNNER_TEMP ?? os.tmpdir();
  const eyeOut = path.join(tmp, 'eye.out.txt'), eyeErr = path.join(tmp, 'eye.err.txt');
  const fdOut = fs.openSync(eyeOut, 'w'), fdErr = fs.openSync(eyeErr, 'w');
  spawn(w, ['eye'], { stdio: ['ignore', fdOut, fdErr], windowsHide: true }).unref();
  for (let i = 1; i <= 40; i++) {
    await sleep(1000);
    if (pipes().some(n => /WKAppBotCmdPipe/i.test(n))) { say(`eye pipe up after ${i - 1} s`); break; }
  }
  say(`pipes: ${pipes().filter(n => /WKAppBot/i.test(n)).join(', ')}`);
  const head = f => fs.readFileSync(f, 'utf8').split(/\r?\n/).slice(0, 15).join(' | ');
  say(`eye stdout: ${head(eyeOut)}`); say(`eye stderr: ${head(eyeErr)}`);
  for (let i = 0; i < 3; i++) await Run(['version']);   // warm the eye past the 100 ms first-output guard
  // eye hit: up to 3 tries. A loaded runner can miss the 100 ms first-output guard once, so a try that falls back must
  // print its reason line (a silent core route fails); at least one try MUST be route=eye with no new core pid, so
  // fallbacks alone can never pass.
  let hit = false, tries = 0;
  for (let t = 1; t <= 3 && !hit; t++) {
    tries = t;
    const before = eyePids(), cb = cores();
    r = await Run(['version']);
    const after = eyePids(), ca = cores();
    say(`CASE eye-hit try=${t} rc=${r.rc} eye ${before} -> ${after}, core processes ${cb} -> ${ca}`); say(marked(r.out).join('\n'));
    const viaEye = /\[PIPE\] route=eye/i.test(r.out);
    if (viaEye && before === after && ca <= cb) hit = true;
    else if (!viaEye && !REASON.test(r.out)) { say(`CASE eye-hit-silent-core-route FAIL try=${t}`); fail++; }
  }
  if (hit) { say(`CASE eye-hit-route-eye PASS (try ${tries})`); say('CASE eye-hit-no-new-core-pid PASS'); }
  else { say('CASE eye-hit-route-eye FAIL (3 tries, none through the eye)'); fail++; }
  r = await Run(['skill', 'list']); say(`INFO skill list via eye: ${marked(r.out).join(' ')}`);
  // 3. a write through the eye (suggest) -> eye route, or a printed reason
  r = await Run(['suggest', 'launcher eye-first qa probe: ignore']);
  say(`CASE suggest rc=${r.rc}`); say(marked(r.out).join('\n'));
  // core swap / eye pid across a hot-swap is proved by the relay hot-swap QA, not here
}

async function brokenPipe() {
  // A fake eye accepts the connection and drops it at once: the launcher connected, then its write throws. The line must
  // name that, never "unknown" (EyeCmdPipeClient.BrokenAfterConnectReason).
  killCores(); await sleep(2000);
  let seen = false;
  for (let t = 1; t <= 6 && !seen; t++) {
    let served = false;
    const srv = await listen(c => { if (served) return c.destroy(); served = true; c.on('error', () => {}); c.destroy(); srv.close(); });
    const o = (await Run(['version'])).out;
    if (srv.listening) srv.close();
    say(`CASE broken-pipe try=${t} out: ${marked(o).join(' | ')}`);
    if (/unknown, core spawned/i.test(o)) { say(`CASE broken-pipe-reason-not-unknown FAIL try=${t}`); fail++; }
    if (/eye pipe broke after connect: \w+/i.test(o)) seen = true;
  }
  if (seen) say('CASE broken-pipe-reason PASS'); else { say('CASE broken-pipe-reason FAIL (6 tries, none named the broken pipe)'); fail++; }
}

async function slowEye() {
  // A fake eye answers LAUNCH + [CMD] + output + end marker 500 ms after the request. The old 100 ms first-output guard
  // fell back to Core here; the launcher must take the eye route and spawn no core at all.
  killCores(); await sleep(2000);
  const srv = await listen(c => {
    let got = '';
    c.on('error', () => {});
    c.on('data', d => {
      if (got.includes('\n') || !(got += d).includes('\n')) return;
      setTimeout(() => {
        c.write('{"_":"LAUNCH","pid":1}\r\n[CMD] version\r\nfake eye answer\r\n\0END0\r\n');
        setTimeout(() => { c.destroy(); srv.close(); }, 300);
      }, 500);
    });
  });
  const o = (await Run(['version'])).out;
  if (srv.listening) srv.close();
  const n = cores();
  say(`CASE slow-eye out: ${marked(o, /\[launcher\]|\[PIPE\]|fake eye/i).join(' | ')} cores=${n}`);
  check('slow-eye-route-eye', /\[PIPE\] route=eye/i.test(o));
  check('slow-eye-no-fallback-line', !/eye unavailable/i.test(o));
  check('slow-eye-answer-shown', /fake eye answer/i.test(o));
  if (n !== 0) { say(`CASE slow-eye-zero-core-spawns FAIL (${n})`); fail++; } else say('CASE slow-eye-zero-core-spawns PASS');
}

export function sourceHits(dir) {
  const hits = [];
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const p = path.join(dir, e.name);
    if (e.isDirectory()) { if (e.name.toLowerCase() !== '.bak') hits.push(...sourceHits(p)); }
    else if (/\.(cs|csproj)$/i.test(e.name)) {
      fs.readFileSync(p, 'utf8').split(/\r?\n/).forEach((l, i) => { if (/slack|newchat/i.test(l)) hits.push(`${p}:${i + 1}: ${l.trim()}`); });
    }
  }
  return hits;
}

async function noSlack() {
  // Owner order 2026-12-18: slack and newchat are deleted verbs. The launcher source must name neither, and neither verb
  // may reach the eye pipe.
  const hits = sourceHits(path.join('csharp', 'src', 'WKAppBot.Launcher'));
  hits.forEach(h => say(`HIT ${h}`));
  check('no-slack-newchat-in-launcher-source', hits.length === 0);
  for (const v of ['slack', 'newchat']) {
    const o = (await Run([v])).out;
    say(`INFO ${v} -> ${o.split('\n').slice(0, 3).map(l => l.trimEnd()).join(' | ')}`);
    check(`${v}-not-routed-through-eye`, !/\[PIPE\] route=eye/i.test(o));
  }
}

async function selftest() {
  const { default: assert } = await import('node:assert/strict');
  const d = fs.mkdtempSync(path.join(os.tmpdir(), 'eyeqa-'));
  fs.writeFileSync(path.join(d, 'a.cs'), '// clean\n');
  fs.mkdirSync(path.join(d, '.bak'));
  fs.writeFileSync(path.join(d, '.bak', 'old.cs'), 'slack\n');
  assert.equal(sourceHits(d).length, 0);
  fs.writeFileSync(path.join(d, 'b.cs'), 'var v = "NewChat";\n');   // failing control: a planted verb is found
  assert.equal(sourceHits(d).length, 1);
  fs.rmSync(d, { recursive: true, force: true });
  assert.ok(eyeCommandLine('"C:\\b\\wkappbot-core.exe" eye') && eyeCommandLine('core.exe eye "'));
  assert.ok(!eyeCommandLine('wkappbot-core.exe eye tick'));
  assert.ok(REASON.test('[launcher] eye unavailable: no pipe, core spawned'));
  assert.ok(!REASON.test('[launcher] core spawned'));
  assert.deepEqual(marked('a\r\n[PIPE] route=eye\r\nb'), ['[PIPE] route=eye']);
  say('selftest PASS');
}

const cases = { 'eye-first': eyeFirst, 'broken-pipe': brokenPipe, 'slow-eye': slowEye, 'no-slack': noSlack, selftest };
const cmd = process.argv[2];
if (!cases[cmd]) { say(`usage: launcher-eye-qa.mjs ${Object.keys(cases).join(' | ')}`); process.exit(2); }
await cases[cmd]();
if (cmd !== 'selftest') say(`FAILS=${fail}`);
process.exit(fail);
