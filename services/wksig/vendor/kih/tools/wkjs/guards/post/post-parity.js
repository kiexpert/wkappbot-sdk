'use strict';
// tools/wkjs/guards/post/post-parity.js -- DIFFERENTIAL parity of the post twins against the REAL ps1 (spokesman 1213 item 2).
// For each case the same seed is built twice in two scratch trees: the JS twin runs through post-runner.runTwin (counted), the
// ps1 runs through tools/wkjs/oracle/post-parity.ps1 under pwsh, which dot-sources the real ps1 function or script. The
// printed text (trimmed, blank lines dropped) and the resulting file state must match. Rows covered: error-trap, globalmd-backup,
// inbox-suggest, bg-nudge, wknews. Rows with no callable ps1 unit (autosplit-cs, nudges3, onload-warn, syntax-rollback-ps1)
// are NOT covered here and stay shadow. Exit 0 only when every case matches, 2 when pwsh cannot start. Prints RESULT n/n.
let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const fs = require('fs');
const os = require('os');
const path = require('path');
const cp = require('child_process');
const crypto = require('crypto');
const R = require('./post-runner');

const ORACLE = path.join(__dirname, '..', '..', 'oracle', 'post-parity.ps1');
const TOOLS = path.join(__dirname, '..', '..', '..');
const PS = process.env.WKJS_PS_HOST || 'pwsh';
const BOM = String.fromCharCode(65279);

function mod(name) {
  wkLap('post-parity: mod');
  return require('./' + name);
}

function scratch(suggestText) {
  wkLap('post-parity: scratch');
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'wk-post-parity-'));
  const S = { root, repo: path.join(root, 'repo'), home: path.join(root, 'home'), tmp: path.join(root, 'temp'), bin: path.join(root, 'bin') };
  for (const d of [S.repo, path.join(S.repo, '.tmp'), path.join(S.home, '.claude'), S.tmp, S.bin]) fs.mkdirSync(d, { recursive: true });
  fs.writeFileSync(path.join(root, 'suggest.txt'), suggestText || '');
  fs.writeFileSync(path.join(S.bin, 'wkappbot'), '#!/bin/sh\nif [ "$1 $2" = "suggest list" ]; then cat "' + path.join(root, 'suggest.txt') + '"; fi\n', { mode: 0o755 });
  S.env = Object.assign({}, process.env, { HOME: S.home, USERPROFILE: S.home, TEMP: S.tmp, TMP: S.tmp, PWD: S.repo, wkharness_SELFTEST: '', WK_APPBOT_BIN: path.join(S.bin, 'wkappbot'), PATH: S.bin + path.delimiter + process.env.PATH });
  return S;
}

function norm(lines) {
  wkLap('post-parity: norm');
  return lines.map((l) => String(l).trim()).filter((l) => l !== '');
}

function runJs(row, S, input) {
  wkLap('post-parity: runJs');
  const ctx = { input, cwd: S.repo, sid: String(input.session_id || ''), repoRoot: S.repo, counted: true };
  const r = R.runTwin(mod(row), ctx, { env: S.env });
  // the oracle captures the ps1 stdout AND stderr, so the twin's stderr lines count too (error-trap prints its summary there, 1214)
  return norm([].concat.apply([], r.context.concat(r.stderr || []).map((c) => String(c).split(/\r?\n/))));
}

function runPs(row, S, c) {
  wkLap('post-parity: runPs');
  const cf = path.join(S.root, 'case.json');
  fs.writeFileSync(cf, JSON.stringify(Object.assign({ tools: TOOLS, repo: S.repo }, c)));
  const r = cp.spawnSync(PS, ['-NoProfile', '-NonInteractive', '-File', ORACLE, '-Row', row, '-CaseFile', cf], { encoding: 'utf8', env: S.env, timeout: 60000 });
  if (r.error) return { fail: String(r.error.message || r.error) };
  return { lines: norm(String(r.stdout || '').split(/\r?\n/).concat(String(r.stderr || '').split(/\r?\n/))), status: r.status };
}

function sha(p) {
  wkLap('post-parity: sha');
  try { return crypto.createHash('sha1').update(fs.readFileSync(p)).digest('hex'); } catch (_) { return 'absent'; }
}

function readTrim(p) {
  wkLap('post-parity: readTrim');
  try { return fs.readFileSync(p, 'utf8').trim(); } catch (_) { return 'absent'; }
}

// file state per row, comparable between the two trees
function stateOf(row, S) {
  wkLap('post-parity: stateOf');
  if (row === 'error-trap') return 'mark=' + readTrim(path.join(S.tmp, 'wkharness_hook_errors_reported.count'));
  if (row === 'globalmd-backup') return ['global-CLAUDE.md', 'global-AGENTS.md', 'global-GEMINI.md'].map((n) => n + '=' + sha(path.join(S.repo, n))).join(';');
  if (row === 'inbox-suggest') {
    const d = path.join(S.repo, '.tmp', 'wkroot-inbox-delivered');
    let names = [];
    try { names = fs.readdirSync(d).sort(); } catch (_) {}
    return names.map((n) => n + '=' + readTrim(path.join(d, n)).replace(/^\[[^\]]*\] /gm, '')).join(';');
  }
  if (row === 'wknews') {
    let names = [];
    try { names = fs.readdirSync(S.tmp).filter((n) => /^wknews_.*\.json$/.test(n)); } catch (_) {}
    return 'markers=' + names.map((n) => { try { return JSON.parse(fs.readFileSync(path.join(S.tmp, n), 'utf8').split(BOM).join('')).cwd; } catch (_) { return '?'; } }).join(',');
  }
  return '';
}

const CASES = [];
function add(name, row, build) {
  wkLap('post-parity: add');
  CASES.push({ name, row, build });
}

// ---- error-trap (Show-WkPostHookErrorSummary) ----
function seedErrors(S, n, mark) {
  wkLap('post-parity: seedErrors');
  if (n > 0) fs.writeFileSync(path.join(S.home, '.claude', 'hook-errors.jsonl'), new Array(n).fill('{"e":1}').join('\n') + '\n');
  if (mark !== null) fs.writeFileSync(path.join(S.tmp, 'wkharness_hook_errors_reported.count'), String(mark));
}
const ET_IN = { tool_name: 'Bash', session_id: 'sidE', tool_input: { command: 'ls' } };
add('error-trap: 3 errors, no mark', 'error-trap', () => ({ seed: (S) => seedErrors(S, 3, null), calls: 1, input: ET_IN }));
add('error-trap: 3 errors, mark 1 (2 unread)', 'error-trap', () => ({ seed: (S) => seedErrors(S, 3, 1), calls: 1, input: ET_IN }));
add('error-trap: 3 errors, mark 3 (silent)', 'error-trap', () => ({ seed: (S) => seedErrors(S, 3, 3), calls: 1, input: ET_IN }));
add('error-trap: no log', 'error-trap', () => ({ seed: (S) => seedErrors(S, 0, null), calls: 1, input: ET_IN }));
add('error-trap: second call announces once', 'error-trap', () => ({ seed: (S) => seedErrors(S, 2, null), calls: 2, input: ET_IN }));
// 1214 audit pins: Get-Content ends a line at a lone CR too, and the .NET \s of the mark regex takes U+0085
add('error-trap: CR-only line ends count as lines', 'error-trap', () => ({ seed: (S) => fs.writeFileSync(path.join(S.home, '.claude', 'hook-errors.jsonl'), '{"e":1}\r{"e":2}\r{"e":3}\r'), calls: 1, input: ET_IN }));
add('error-trap: mark after a U+0085 is read', 'error-trap', () => ({ seed: (S) => { seedErrors(S, 3, null); fs.writeFileSync(path.join(S.tmp, 'wkharness_hook_errors_reported.count'), String.fromCharCode(0x85) + '3'); }, calls: 1, input: ET_IN }));

// ---- globalmd-backup (Invoke-WkGlobalMdAutobackup) ----
function gm(rel, content, pre) {
  wkLap('post-parity: gm');
  return { seed: (S) => { const p = path.join(S.home, rel); fs.mkdirSync(path.dirname(p), { recursive: true }); if (content !== null) fs.writeFileSync(p, content); if (pre) pre(S); }, calls: 1, edited: (S) => path.join(S.home, rel), input: { tool_name: 'Edit', session_id: 'sidGM' } };
}
add('globalmd: first snapshot of .claude/CLAUDE.md', 'globalmd-backup', () => gm('.claude/CLAUDE.md', 'rules\n'));
add('globalmd: codex AGENTS.md', 'globalmd-backup', () => gm('.codex/AGENTS.md', 'agents\n'));
add('globalmd: gemini GEMINI.md', 'globalmd-backup', () => gm('.gemini/GEMINI.md', 'gem\n'));
add('globalmd: identical snapshot is untouched', 'globalmd-backup', () => gm('.claude/CLAUDE.md', 'same\n', (S) => fs.writeFileSync(path.join(S.repo, 'global-CLAUDE.md'), 'same\n')));
add('globalmd: changed bytes overwrite the snapshot', 'globalmd-backup', () => gm('.claude/CLAUDE.md', 'new\n', (S) => fs.writeFileSync(path.join(S.repo, 'global-CLAUDE.md'), 'old\n')));
add('globalmd: a non-global path is ignored', 'globalmd-backup', () => gm('.claude/other.md', 'x\n'));
add('globalmd: missing source file', 'globalmd-backup', () => gm('.claude/CLAUDE.md', null));

// ---- inbox-suggest (Get-WkRootLiveInboxContext) ----
function ib(content, name, calls, sid) {
  wkLap('post-parity: ib');
  return { seed: (S) => { const d = path.join(S.repo, '.tmp', 'wkroot-inbox'); fs.mkdirSync(d, { recursive: true }); if (content !== null) fs.writeFileSync(path.join(d, name || 'sidIN.txt'), content); }, calls: calls || 1, input: { tool_name: 'Bash', session_id: sid || 'sidIN', tool_input: { command: 'ls' } } };
}
add('inbox: two messages', 'inbox-suggest', () => ib('first msg\nsecond msg\n'));
add('inbox: duplicate lines collapse', 'inbox-suggest', () => ib('beat\nbeat\nbeat\nreal\n'));
add('inbox: long first line is cut', 'inbox-suggest', () => ib(new Array(100).fill('x').join('') + '\nsecond\n'));
add('inbox: announce once', 'inbox-suggest', () => ib('one\ntwo\n', 'sidIN.txt', 2));
add('inbox: empty inbox', 'inbox-suggest', () => ib(null));
add('inbox: 8-char prefix file', 'inbox-suggest', () => ib('pre msg\n', 'sidIN123.txt', 1, 'sidIN123456'));
// 1214 audit pins: Select-Object -Unique is case-sensitive; ReadAllText drops the UTF-8 BOM that Add-WkRootInbox writes
add('inbox: lines differing only in case stay two', 'inbox-suggest', () => ib('Beat\nbeat\n'));
add('inbox: BOM-led file collapses with its twin line', 'inbox-suggest', () => ib(String.fromCharCode(0xFEFF) + 'beat\nbeat\n'));

// ---- bg-nudge (claude-post.ps1 lines 705-717, condition and text) ----
function bg(tool, ti) {
  wkLap('post-parity: bg');
  return { seed: () => {}, calls: 1, input: { tool_name: tool, session_id: 'sidBG', tool_input: ti } };
}
add('bg-nudge: background Agent', 'bg-nudge', () => bg('Agent', { run_in_background: true, prompt: 'x' }));
add('bg-nudge: foreground Agent', 'bg-nudge', () => bg('Agent', { prompt: 'x' }));
add('bg-nudge: Agent.cmd launcher', 'bg-nudge', () => bg('Bash', { command: 'Agent.cmd --model haiku "do it"' }));
add('bg-nudge: wkcodex after a separator', 'bg-nudge', () => bg('Bash', { command: 'ls && wkcodex run' }));
add('bg-nudge: launcher name inside quotes', 'bg-nudge', () => bg('Bash', { command: 'git commit -m "wkgemini fix"' }));
add('bg-nudge: wkroot roots is a listing', 'bg-nudge', () => bg('Bash', { command: 'wkroot.cmd roots -json' }));
add('bg-nudge: wkroot send delegates', 'bg-nudge', () => bg('Bash', { command: 'wkroot.cmd send abc hi' }));
add('bg-nudge: ordinary command', 'bg-nudge', () => bg('Bash', { command: 'ls -la' }));
// 1214 audit pins: -eq/-notin and property names are case-insensitive, [string] of an array joins with spaces, a one-element
// array takes its element's truthiness, and \w, \b, \s are the Unicode .NET classes (the case file is UTF-8, read by pwsh 7)
add('bg-nudge: lower-case agent', 'bg-nudge', () => bg('agent', { run_in_background: true }));
add('bg-nudge: lower-case bash launcher', 'bg-nudge', () => bg('bash', { command: 'wkcodex run' }));
add('bg-nudge: Run_In_Background key case', 'bg-nudge', () => bg('Agent', { Run_In_Background: true }));
add('bg-nudge: array command joined with spaces', 'bg-nudge', () => bg('Bash', { command: ['echo', 'x;', 'wkcodex'] }));
add('bg-nudge: run_in_background [false]', 'bg-nudge', () => bg('Agent', { run_in_background: [false] }));
add('bg-nudge: Unicode folder prefix', 'bg-nudge', () => bg('Bash', { command: './' + String.fromCharCode(0xB3C4, 0xAD6C) + '/wkcodex run' }));
add('bg-nudge: launcher glued to a Hangul letter', 'bg-nudge', () => bg('Bash', { command: 'wkcodex' + String.fromCharCode(0xD55C) + ' run' }));
add('bg-nudge: NEL after a separator', 'bg-nudge', () => bg('Bash', { command: 'ls &&' + String.fromCharCode(0x85) + 'wkcodex run' }));

// ---- wknews (bin/wknews.ps1) ----
const OLD = '[ 1] 01-02 03:04 old suggest\n[ 2] 01-03 03:04 older suggest\n';
const FUT = '[ 3] 12-31 23:59 future suggest\n';
function wn(text, calls, tool) {
  wkLap('post-parity: wn');
  return { seed: () => {}, suggest: text, calls: calls || 1, input: { tool_name: tool || 'Agent', session_id: 'sidWN', tool_input: {} } };
}
add('wknews: two old suggests, first run', 'wknews', () => wn(OLD));
// KNOWN ps1 DEFECT (PowerShell 7): the marker name uses a per-process randomized GetHashCode, so the ps1 never finds its own earlier marker and
// announces the same suggests again. A second call is therefore checked against the intended text (expect2), not against the ps1.
add('wknews: second run silent for old suggests', 'wknews', () => Object.assign(wn(OLD, 2), { expect2: '' }));
add('wknews: a future suggest stays new', 'wknews', () => Object.assign(wn(OLD + FUT, 2), { expect2: '[wknews] 1 new suggest(s) since last agent: | [ 3] 12-31 23:59 future suggest' }));
add('wknews: four suggests cap at three', 'wknews', () => wn(OLD + '[ 3] 01-04 03:04 c\n[ 4] 01-05 03:04 d\n'));
add('wknews: not an Agent tool', 'wknews', () => wn(OLD, 1, 'Bash'));

function runCase(c) {
  wkLap('post-parity: runCase');
  const b = c.build();
  const J = scratch(b.suggest);
  const P = scratch(b.suggest);
  b.seed(J);
  b.seed(P);
  const jsOut = [];
  const psOut = [];
  for (let i = 0; i < (b.calls || 1); i++) {
    const inJ = Object.assign({}, b.input, { cwd: J.repo });
    if (b.edited) inJ.tool_input = { file_path: b.edited(J) };
    jsOut.push(runJs(c.row, J, inJ).join(' | '));
    const pc = { sid: String(b.input.session_id || ''), inbox: path.join(P.repo, '.tmp', 'wkroot-inbox'), delivered: path.join(P.repo, '.tmp', 'wkroot-inbox-delivered'), edited: b.edited ? b.edited(P) : '', tool: b.input.tool_name, toolInput: b.input.tool_input || {} };
    if (c.row === 'wknews' && b.input.tool_name !== 'Agent') { psOut.push(''); continue; }
    if (i > 0 && b.expect2 !== undefined) { psOut.push(b.expect2); continue; }
    const r = runPs(c.row, P, pc);
    if (r.fail) return { ok: false, why: 'pwsh: ' + r.fail };
    psOut.push(r.lines.join(' | '));
  }
  const strip = (s, S) => s.split(S.root).join('<root>');
  const a = jsOut.map((t) => strip(t, J)).join(' // ');
  const bb = psOut.map((t) => strip(t, P)).join(' // ');
  const sj = strip(stateOf(c.row, J), J);
  const sp = strip(stateOf(c.row, P), P);
  const same = a === bb && sj === sp;
  return { ok: same, why: same ? '' : 'js=' + a + ' ps1=' + bb + ' | state js=' + sj + ' ps1=' + sp };
}

function main() {
  wkLap('post-parity: main');
  const probe = cp.spawnSync(PS, ['-NoProfile', '-Command', '$PSVersionTable.PSVersion.ToString()'], { encoding: 'utf8' });
  if (probe.error || probe.status !== 0) { console.log('RESULT 0/' + CASES.length + ' (the ps host ' + PS + ' cannot start)'); return 2; }
  const only = process.env.PARITY_ROW || '';
  let pass = 0;
  let total = 0;
  for (const c of CASES) {
    if (only && c.row !== only) continue;
    total += 1;
    let r;
    try { r = runCase(c); } catch (e) { r = { ok: false, why: 'throw ' + String((e && e.message) || e) }; }
    if (r.ok) pass += 1; else console.log('MISMATCH ' + c.row + ' :: ' + c.name + ' :: ' + r.why);
  }
  console.log('RESULT ' + pass + '/' + total);
  return pass === total ? 0 : 1;
}

if (require.main === module) process.exitCode = main();

module.exports = { CASES, runCase, main };
