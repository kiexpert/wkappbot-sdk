// Windows proof for the launcher behind a symlink. Run by .github/workflows/launcher-symlink-proof.yml.
//   --before / --after : folders holding the published launcher of main and of the change
//   --stub             : folder with the argument-echo stand-in for wkappbot-core.exe
//   --core             : the real wkappbot-core.exe (version / skill list / timing)
//   --selftest         : the pure helpers, runs anywhere
import fs from 'node:fs';
import path from 'node:path';
import { run as runProc, envWith, killImage, netQuote } from './win-proc.mjs';

export const stubArgs = out => out.split('\n').filter(l => l.startsWith('ARG:')).map(l => Buffer.from(l.slice(4).trim(), 'base64').toString('utf8'));
export const sameList = (a, b) => a.length === b.length && a.every((v, i) => v === b[i]);
export const nonEmpty = t => t.split('\n').filter(l => l.trim());
export const median = times => { const s = [...times].sort((a, b) => a - b); return { med: (s[9] + s[10]) / 2, max: s[19] }; };
const tail = r => `${r.err} ${r.out}`.replace(/\s+/g, ' ').slice(-160);
// ProductVersion string of a PE version resource (UTF-16LE); informational only.
export function productVersion(buf) {
  const key = Buffer.from('ProductVersion\0', 'utf16le');
  let i = buf.indexOf(key);
  if (i < 0) return '';
  i += key.length;
  while (i + 1 < buf.length && buf.readUInt16LE(i) === 0) i += 2;
  let j = i;
  while (j + 1 < buf.length && buf.readUInt16LE(j) !== 0) j += 2;
  return buf.toString('utf16le', i, j);
}

const argv = process.argv.slice(2);
const opt = n => { const i = argv.indexOf(`--${n}`); return i < 0 || !argv[i + 1] ? '' : path.resolve(argv[i + 1]); };

if (argv.includes('--selftest')) {
  const { default: assert } = await import('node:assert/strict');
  const b = s => Buffer.from(s, 'utf8').toString('base64');
  assert.deepEqual(stubArgs(`STUB\r\nARG:${b('a b')}\r\nARG:${b('한')}\r\nBUDGET:1\n`), ['a b', '한']);
  assert.ok(!sameList(['a'], ['A']));   // failing control: comparison is case-sensitive
  assert.equal(netQuote('plain'), 'plain');
  assert.equal(netQuote(''), '""');
  assert.equal(netQuote('line1\nline2'), '"line1\nline2"');
  assert.equal(netQuote('say "hi"'), '"say \\"hi\\""');
  assert.equal(netQuote('trail\\'), 'trail\\');
  assert.equal(netQuote('a b\\'), '"a b\\\\"');
  assert.deepEqual(median([...Array(20).keys()].reverse()), { med: 9.5, max: 19 });
  assert.equal(productVersion(Buffer.from('xxProductVersion\0\x001.2.3\0', 'utf16le')), '1.2.3');
  assert.equal(productVersion(Buffer.from('nothing')), '');
  console.log('selftest PASS');
  process.exit(0);
}

const before = opt('before'), after = opt('after'), stub = opt('stub'), core = opt('core');
if (!after) { console.log('usage: launcher-symlink-proof.mjs --before DIR --after DIR --stub DIR --core EXE (CI only)'); process.exit(0); }
const temp = path.resolve(process.env.RUNNER_TEMP);
const root = path.join(temp, 'lsp');
let afterFails = 0;
function result(variant, c, ok, detail = '') {
  console.log(`RESULT ${variant} ${c} ${ok ? 'PASS' : 'FAIL'} ${detail}`);
  if (!ok && variant === 'after') afterFails++;
}
const invoke = (exe, args, envx = {}) =>
  runProc(exe, args, { cwd: temp, env: envWith({ WKAPPBOT_WORKER: '1', ...envx }, ['WKAPPBOT_OUTPUT_BUDGET']) });

function newInstall(name, launcherDir, stubCore, marker) {
  const inst = path.join(root, name, 'inst'), link = path.join(root, name, 'link'), hard = path.join(root, name, 'hard');
  for (const d of [inst, link, hard]) fs.mkdirSync(d, { recursive: true });
  const exe = path.join(inst, 'wkappbot.exe');
  fs.copyFileSync(path.join(launcherDir, 'wkappbot.exe'), exe);
  if (stubCore) fs.cpSync(stub, inst, { recursive: true, force: true });
  else fs.copyFileSync(core, path.join(inst, 'wkappbot-core.exe'));
  if (marker) fs.writeFileSync(path.join(inst, '.wkappbot-code-install'), 'qa\r\n');
  const sym = n => { const p = path.join(link, n); fs.symlinkSync(exe, p, 'file'); return p; };
  const hln = n => { const p = path.join(hard, n); fs.linkSync(exe, p); return p; };
  return {
    direct: exe, symlink: sym('wkappbot.exe'), busybox: sym('a11y.exe'), hardlink: hln('wkappbot.exe'),
    wkchatSymlink: sym('wkchat.exe'), wkchatHardlink: hln('wkchat.exe'), inst,
  };
}

const korean = String.fromCharCode(0xD55C, 0xAE00, 0x20, 0xC778, 0xC790);
const tricky = ['probe', 'two words', 'say "hi"', "it's", korean, 'line1\nline2', 'trail\\', '%PATH% & | < > ^'];
const stubRan = r => /STUB/i.test(r.out);
const refused = r => r.rc === 3 && nonEmpty(r.err).length === 1 && !stubRan(r);
const refusedDetail = r => `rc=${r.rc} stderrLines=${nonEmpty(r.err).length} coreRan=${stubRan(r)}`;
for (const variant of ['before', 'after']) {
  const dir = variant === 'before' ? before : after;
  const st = newInstall(`${variant}-stub`, dir, true, true);
  const dev = newInstall(`${variant}-dev`, dir, true, false);
  for (const how of ['direct', 'symlink', 'hardlink']) {
    let r = await invoke(st[how], tricky);
    const got = stubArgs(r.out), same = sameList(got, tricky);
    result(variant, `${how}-args`, r.rc === 0 && same, `rc=${r.rc} got=${got.length}/${tricky.length} ${same ? '' : tail(r)}`);
    r = await invoke(st[how], ['probe', '--stub-exit=7']);
    result(variant, `${how}-exitcode`, r.rc === 7, `rc=${r.rc}`);
    r = await invoke(st[how], ['probe']);
    result(variant, `${how}-budget-default`, /^BUDGET:7777\s*$/im.test(r.out), `rc=${r.rc}`);
    r = await invoke(st[how], ['probe'], { WKAPPBOT_OUTPUT_BUDGET: '123' });
    result(variant, `${how}-budget-explicit`, /^BUDGET:123\s*$/im.test(r.out), `rc=${r.rc}`);
    for (const verb of ['ask', 'AGENT', 'Chat']) {
      r = await invoke(st[how], [verb, 'gpt', 'qa']);
      result(variant, `${how}-refuse-${verb}`, refused(r), refusedDetail(r));
    }
    r = await invoke(dev[how], ['ask', 'gpt', 'qa']);
    result(variant, `${how}-devcopy-ask-unchanged`, r.rc !== 3 && !/BUDGET:7777/i.test(r.out), `rc=${r.rc} coreRan=${stubRan(r)}`);
  }
  // The refusal tests the command that would really run: launcher flags, --args-file and busybox names included.
  const argsFile = path.join(root, `${variant}-args.txt`);
  fs.writeFileSync(argsFile, 'ask\r\ngpt\r\nqa\r\n');
  const refusals = {
    'only-core-ask': [st.direct, ['--only-core', 'ask', 'gpt', 'qa']],
    'two-flags-agent': [st.symlink, ['--only-core', '--stderr', 'agent', 'qa']],
    'timeout-ask': [st.direct, ['--timeout', '5', '--timeout-exit', '9', 'ask', 'qa']],
    'sudo-chat': [st.direct, ['--sudo', 'chat', 'qa']],
    'core-flag-ask': [st.direct, ['--core', 'other.exe', 'ASK', 'qa']],
    'args-file-ask': [st.direct, ['--args-file', argsFile]],
    'wkchat-symlink': [st.wkchatSymlink, ['qa']],
    'wkchat-hardlink': [st.wkchatHardlink, ['claude', 'qa']],
    'wkchat-noargs': [st.wkchatSymlink, []],
    'chat-provider': [st.direct, ['chat', 'codex', 'qa']],
  };
  for (const [k, [exe, args]] of Object.entries(refusals)) {
    const r = await invoke(exe, args);
    result(variant, `refuse-${k}`, refused(r), refusedDetail(r));
  }
  for (const ok of [['skill', 'search', 'ask'], ['skill', 'read', 'agent-cmd'], ['--only-core', 'skill', 'search', 'chat']]) {
    const r = await invoke(st.direct, ok);
    result(variant, `allow-${ok.join('-')}`, r.rc === 0 && stubRan(r), `rc=${r.rc} coreRan=${stubRan(r)}`);
  }

  let r = await invoke(st.busybox, ['qa-word']);
  const got = stubArgs(r.out);
  result(variant, 'busybox-symlink-a11y', got.length >= 2 && /^a11y$/i.test(got[0]) && /^qa-word$/i.test(got[1]), `rc=${r.rc} got=${got.join('|')}`);

  const real = newInstall(`${variant}-real`, dir, false, true);
  for (const how of ['direct', 'symlink', 'hardlink']) {
    for (const cmd of [['--version'], ['skill', 'list']]) {
      r = await invoke(real[how], cmd);
      result(variant, `${how}-${cmd.join('-')}`, r.rc === 0, `rc=${r.rc} ms=${Math.round(r.ms)} ${r.rc !== 0 ? tail(r) : ''}`);
    }
  }

  const coreExe = path.join(real.inst, 'wkappbot-core.exe');
  const fromCore = (await invoke(coreExe, ['--version'])).out;
  const product = productVersion(fs.readFileSync(coreExe));
  for (const how of ['direct', 'symlink', 'hardlink']) {
    r = await invoke(real[how], ['--version']);
    result(variant, `${how}-version-same-as-core`, r.out === fromCore && r.rc === 0, `launcher=[${r.out.trim()}] core=[${fromCore.trim()}] product=[${product}]`);
  }

  // Speed: 20 runs each, median and max in ms. wkappbot.cmd here is a minimal stand-in shim for the installed one.
  const shim = path.join(real.inst, 'wkappbot.cmd');
  fs.writeFileSync(shim, '@"%~dp0wkappbot.exe" %*\r\n', 'ascii');
  const cmdExe = path.join(process.env.SystemRoot, 'System32', 'cmd.exe');
  const cases = {
    'cmd-exit': [cmdExe, ['/c', 'exit']],
    'cmd-shim': [cmdExe, ['/c', shim, '--version']],
    'exe-direct': [real.direct, ['--version']],
    'exe-symlink': [real.symlink, ['--version']],
  };
  for (const [k, [exe, args]] of Object.entries(cases)) {
    const times = [];
    let bad = 0;
    for (let i = 0; i < 20; i++) { r = await invoke(exe, args); times.push(r.ms); if (r.rc !== 0) bad++; }
    const { med, max } = median(times);
    console.log(`RESULT ${variant} speed-${k} median=${Math.round(med)}ms max=${Math.round(max)}ms nonzero=${bad}/20`);
    if (k.startsWith('exe-') && med > 1000) {
      r = await invoke(exe, args, { WKAPPBOT_PROFILE: '1' });
      r.err.split('\n').filter(l => /\[LAUNCHER\]/i.test(l)).forEach(l => console.log(`PROFILE ${variant} ${k} ${l.trim()}`));
    }
  }
  killImage('wkappbot-core');
}
console.log(`RESULT summary after-fails=${afterFails}`);
process.exit(afterFails ? 1 : 0);
