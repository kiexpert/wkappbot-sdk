'use strict';
// skill-ref-parity.js -- differential parity for the skill-ref Stop check.
// JS port (tools/wkjs/guards/stop/skill-ref.js stopSkillRef) vs the ps1 Test-WkStopSkillRef in
// tools/wkharness-claude-stop/Test-WkStopGates.ps1, driven through skill-ref-parity-ps1.ps1 beside this file.
// Usage: node skill-ref-parity.js [--record] [--no-pwsh] [--history DIR] [--limit N] [--record-file FILE]
// Inputs (identical on both sides):
//   subject  = last assistant text reply of each *.jsonl under history (text parts joined by LF)
//   tail     = last 400 lines of the same transcript, passed as tailOverride / -TailOverride
//   store    = a pinned EMPTY skill store (no skills folder, no sibling parents), set on both sides
//   likes    = none; sessionId = file name without .jsonl
// Output row per case: verdict (pass|refuse|error) and reasonHash (first 16 hex of SHA-256 of the reason text).
// Record: --record writes hashes and verdicts only, never reason text.
// wkappbot skill read harness-stop-guard-howto  # Usage: the skill-ref gate this compares
// wkappbot skill read proto-to-live-wiring  # Impl: proto plus one wrapper; ROOT wires canonical
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: run from canonical, with and without pwsh

const path = require('path');
const CANON_REPO = path.resolve(__dirname, '..', '..', '..', '..');
const CANON_STOP = path.join(__dirname);
const CANON_WKJS = path.join(CANON_REPO, 'tools', 'wkjs');
const PS1_WRAPPER = path.join(__dirname, 'skill-ref-parity-ps1.ps1');
const DEFAULT_RECORD = path.join(__dirname, 'skill-ref-parity-recorded.json');
const TAIL_LINES = 400;

let wkLap = function () {};
try { const c = require(CANON_WKJS + '/contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const fs = require('fs');
const os = require('os');
const crypto = require('crypto');
const { spawnSync } = require(  'child_process');

// Same module instances the guard uses: identical absolute filenames share one cache.
const SKILL_REF = require(CANON_STOP + '/skill-ref.js');
const LIB = require(CANON_STOP + '/skillref-lib.js');

function parseArgs(argv) {
  wkLap('skillref.parseArgs');
  const a = { history: path.join(CANON_REPO, 'history'), limit: 0, record: false, noPwsh: false, recordFile: DEFAULT_RECORD };
  for (let i = 0; i < argv.length; i++) {
    const k = argv[i];
    if (k === '--history') a.history = argv[++i];
    else if (k === '--limit') a.limit = parseInt(argv[++i], 10) || 0;
    else if (k === '--record') a.record = true;
    else if (k === '--no-pwsh') a.noPwsh = true;
    else if (k === '--record-file') a.recordFile = argv[++i];
  }
  return a;
}

function pinnedStore() {
  wkLap('skillref.pinnedStore');
  const base = path.join(os.tmpdir(), 'wkjs-skillref-parity');
  const repo = path.join(base, 'empty-repo');
  fs.mkdirSync(repo, { recursive: true });
  return { base, repo };
}

function walk(dir, out) {
  wkLap('skillref.walk');
  let ents;
  try { ents = fs.readdirSync(dir, { withFileTypes: true }); } catch (_) { return out; }
  for (const e of ents) {
    const p = path.join(dir, e.name);
    if (e.isDirectory()) walk(p, out);
    else if (e.isFile() && e.name.endsWith('.jsonl')) out.push(p);
  }
  return out;
}

function relKey(history, f) {
  wkLap('skillref.relKey');
  return path.relative(history, f).split(path.sep).join('/');
}

function readText(file) {
  wkLap('skillref.readText');
  let t = fs.readFileSync(file, 'utf8');
  if (t.charCodeAt(0) === 0xFEFF) t = t.slice(1);
  return t;
}

function lastAssistantText(file) {
  wkLap('skillref.lastAssistantText');
  const lines = readText(file).split('\n');
  for (let i = lines.length - 1; i >= 0; i--) {
    const ln = lines[i];
    if (ln.trim() === '') continue;
    let o;
    try { o = JSON.parse(ln); } catch (_) { continue; }
    if (!o || o.type !== 'assistant' || !o.message || !Array.isArray(o.message.content)) continue;
    const texts = o.message.content.filter((p) => p && p.type === 'text' && typeof p.text === 'string').map((p) => p.text);
    if (texts.length > 0) return texts.join('\n');
  }
  return '';
}

function tailOf(file) {
  wkLap('skillref.tailOf');
  return readText(file).split('\n').slice(-TAIL_LINES).join('\n');
}

function norm(v) {
  wkLap('skillref.norm');
  if (v === null || v === undefined || v === '') return '';
  return String(v);
}

function hash16(s) {
  wkLap('skillref.hash16');
  return crypto.createHash('sha256').update(s, 'utf8').digest('hex').slice(0, 16);
}

// JS side for one case: { verdict, reasonHash }.
function jsCase(file) {
  wkLap('skillref.jsCase');
  const sid = path.basename(file).replace(/\.jsonl$/, '');
  try {
    const reply = lastAssistantText(file);
    const tail = tailOf(file);
    const r = SKILL_REF.stopSkillRef(reply, file, null, tail, sid);
    const pass = !!(r && r.pass);
    return { verdict: pass ? 'pass' : 'refuse', reasonHash: hash16(norm(r && r.reason)) };
  } catch (e) {
    return { verdict: 'error', reasonHash: hash16('ERR:' + (e && e.message ? e.message : String(e))) };
  }
}

function runPwsh(listFile, store) {
  wkLap('skillref.runPwsh');
  return spawnSync('pwsh', ['-NoProfile', '-File', PS1_WRAPPER, '-ListFile', listFile, '-Repo', CANON_REPO, '-StoreRoot', store.repo],
    { encoding: 'utf8', maxBuffer: 512 * 1024 * 1024 });
}

function pwshVersion() {
  wkLap('skillref.pwshVersion');
  const v = spawnSync('pwsh', ['--version'], { encoding: 'utf8' });
  const m = String((v && v.stdout) || '').match(/\d+\.\d+\.\d+/);
  return m ? m[0] : 'unknown';
}

function parsePwshRows(stdout) {
  wkLap('skillref.parsePwshRows');
  const pw = new Map();
  for (const line of String(stdout || '').split('\n')) {
    const t = line.trim();
    if (!t.startsWith('{')) continue;
    try { const o = JSON.parse(t); pw.set(o.key, { verdict: o.verdict, reasonHash: o.reasonHash }); } catch (_) {}
  }
  return pw;
}

function writeRecord(file, version, pw) {
  wkLap('skillref.writeRecord');
  const rows = {};
  for (const [key, v] of pw) rows[key] = [v.verdict, v.reasonHash];
  const date = new Date().toISOString().slice(0, 10);
  fs.writeFileSync(file, JSON.stringify({ recorded: date + ' ' + version, rows }) + '\n');
  return Object.keys(rows).length;
}

// Compares JS against the live pwsh rows. Returns exit code 0 or 1.
function pwshCompare(cases, keyOf, js, pw, missing) {
  wkLap('skillref.pwshCompare');
  let matched = 0, compared = 0, mism = 0;
  const shown = [];
  for (const f of cases) {
    const key = keyOf(f);
    const p = pw.get(key);
    compared++;
    const j = js.get(key);
    if (p && p.verdict === j.verdict && p.reasonHash === j.reasonHash) { matched++; continue; }
    mism++;
    shown.push({ key, p, j });
  }
  console.log(`pwsh rows=${pw.size} missing=${missing} mismatches=${mism}`);
  for (const m of shown.slice(0, 10)) {
    console.log(`MISMATCH key=${m.key} ps1=${m.p ? m.p.verdict + '/' + m.p.reasonHash : 'missing'} js=${m.j.verdict}/${m.j.reasonHash}`);
  }
  if (compared === 0) { console.log('RESULT skill-ref-parity 0/0 VACUOUS'); process.exit(1); }
  console.log(`RESULT ${matched}/${compared}`);
  return mism === 0 ? 0 : 1;
}

// No pwsh: compare JS against the recorded ps1 verdicts. Exit 2 only when the record is missing.
function recordedCompare(args, cases, keyOf, js) {
  wkLap('skillref.recordedCompare');
  let rec = null;
  try {
    rec = JSON.parse(fs.readFileSync(args.recordFile, 'utf8'));
  } catch (e) {
    console.error('record missing or unreadable: ' + args.recordFile + ' (' + e.message + ')');
    return 2;
  }
  if (!rec || typeof rec.rows !== 'object' || rec.rows === null || typeof rec.recorded !== 'string') {
    console.error('record malformed (needs recorded and rows): ' + args.recordFile);
    return 2;
  }
  console.log(`PS1 HOST: none -- comparing JS against recorded ps1 verdicts (${rec.recorded})`);
  let R = 0, U = 0, M = 0, matched = 0, compared = 0;
  const mism = [];
  for (const f of cases) {
    const key = keyOf(f);
    const h = rec.rows[key];
    if (!Array.isArray(h) || h.length !== 2) { U++; continue; }
    R++;
    compared++;
    const j = js.get(key);
    if (h[0] === j.verdict && h[1] === j.reasonHash) matched++;
    else { M++; mism.push({ key, rec: h, j }); }
  }
  console.log(`recorded rows=${R} unrecorded=${U} mismatches=${M}`);
  for (const m of mism.slice(0, 10)) {
    console.log(`MISMATCH key=${m.key} recorded=${m.rec[0]}/${m.rec[1]} js=${m.j.verdict}/${m.j.reasonHash}`);
  }
  if (compared === 0) { console.log('RESULT skill-ref-parity 0/0 VACUOUS'); process.exit(1); }
  console.log(`RESULT ${matched}/${compared}`);
  return M === 0 ? 0 : 1;
}

function main() {
  wkLap('skillref.main');
  const args = parseArgs(process.argv.slice(2));
  const store = pinnedStore();
  LIB.configure({ tmpDir: store.base, repoRoot: store.repo, siblingParents: [], pinStore: true });

  let cases = walk(args.history, []).sort();
  if (args.limit > 0) cases = cases.slice(0, args.limit);
  const keyOf = (f) => relKey(args.history, f);

  const listFile = path.join(store.base, 'skillref-cases.txt');
  fs.writeFileSync(listFile, cases.map((f) => keyOf(f) + '\t' + f).join('\n') + '\n');

  const js = new Map();
  for (const f of cases) js.set(keyOf(f), jsCase(f));
  console.log(`cases=${cases.length} history=${args.history} store=${store.repo}`);

  const r = args.noPwsh ? { error: new Error('--no-pwsh'), status: null } : runPwsh(listFile, store);

  if (r.error) {
    if (args.record) {
      console.error('--record needs a pwsh run; pwsh cannot be spawned here (' + r.error.message + ')');
      process.exitCode = 2;
      return;
    }
    process.exitCode = recordedCompare(args, cases, keyOf, js);
    return;
  }
  if (r.status !== 0) console.error('pwsh exit status ' + r.status + ' stderr: ' + String(r.stderr || '').slice(0, 500));

  const pw = parsePwshRows(r.stdout);
  let missing = 0;
  for (const f of cases) if (!pw.has(keyOf(f))) missing++;

  if (args.record) {
    const n = writeRecord(args.recordFile, pwshVersion(), pw);
    console.log(`recorded rows=${n} -> ${args.recordFile}`);
  }
  process.exitCode = pwshCompare(cases, keyOf, js, pw, missing);
}

main();
