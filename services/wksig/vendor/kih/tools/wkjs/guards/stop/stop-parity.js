// wkappbot skill read harness-stop-guard  # Usage: the Stop gates this file ports, and their order
// wkappbot skill read proto-to-live-wiring  # Impl: module plus one seam; ROOT wires canonical
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: selftest and ps1-vs-js parity run from canonical
let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

// Differential parity harness: for every transcript, the ps1 Stop-arm functions
// and their JS ports must return the same string.
// Pairs: P1 Get-WkNamedSkillDebtNote <-> debt-at-stop.namedSkillDebtNote
//        P2 Get-WkStopLintFirstReason <-> stop-lint.lintFirstReason
//        P3 Test-WkSpokesmanSeat      <-> stop-lint.isSpokesmanSeat
// --record writes hashes of the pwsh values; with no pwsh on PATH the JS side is
// compared against those recorded hashes instead.

const fs = require('fs');
const path = require('path');
const os = require('os');
const crypto = require('crypto');
const Module = require('module');
const { spawnSync } = require('child_process');

const CANON_STOP = path.join(__dirname);
const CANON_REPO = path.resolve(__dirname, '..', '..', '..', '..');
const DEFAULT_RECORD = path.join(__dirname, 'stop-parity-recorded.json');

function parseArgs(argv) {
  wkLap('parity.parseArgs');
  const a = {
    history: '',
    repo: CANON_REPO,
    limit: 0,
    jsdir: CANON_STOP,
    record: false,
    noPwsh: false,
    recordFile: DEFAULT_RECORD,
  };
  for (let i = 0; i < argv.length; i++) {
    const k = argv[i];
    if (k === '--history') a.history = argv[++i];
    else if (k === '--repo') a.repo = argv[++i];
    else if (k === '--limit') a.limit = parseInt(argv[++i], 10) || 0;
    else if (k === '--jsdir') a.jsdir = argv[++i];
    else if (k === '--record') a.record = true;
    else if (k === '--no-pwsh') a.noPwsh = true;
    else if (k === '--record-file') a.recordFile = argv[++i];
  }
  if (!a.history) a.history = path.join(a.repo, 'history');
  return a;
}

function walk(dir, out) {
  wkLap('parity.walk');
  let ents;
  try { ents = fs.readdirSync(dir, { withFileTypes: true }); } catch (_) { return out; }
  for (const e of ents) {
    const p = path.join(dir, e.name);
    if (e.isDirectory()) walk(p, out);
    else if (e.isFile() && e.name.endsWith('.jsonl') && e.name !== 'timeline.jsonl') out.push(p);
  }
  return out;
}

// Record key: history-relative path of the original, plus the truncation id for copies.
function relKey(history, f) {
  wkLap('parity.relKey');
  return path.relative(history, f).split(path.sep).join('/');
}

// Truncation cases: copy each file that has "hook error" truncated just after
// each of its first 3 such lines (moments a debt is live).
function truncationCopies(files, outDir, history, keyOf) {
  wkLap('parity.truncationCopies');
  const made = [];
  const seen = new Set();
  const needle = Buffer.from('hook error', 'utf8');
  for (const f of files) {
    const buf = fs.readFileSync(f);
    if (buf.indexOf(needle) < 0) continue;
    let pos = 0;
    let hits = 0;
    while (pos < buf.length && hits < 3) {
      let nl = buf.indexOf(0x0a, pos);
      const end = nl < 0 ? buf.length : nl;
      const line = buf.subarray(pos, end);
      if (line.indexOf(needle) >= 0) {
        hits++;
        const cut = nl < 0 ? buf.length : nl + 1;
        let name = path.basename(f, '.jsonl') + '-trunc' + hits + '.jsonl';
        if (seen.has(name)) name = path.basename(f, '.jsonl') + '-trunc' + hits + '-u' + seen.size + '.jsonl';
        seen.add(name);
        const dest = path.join(outDir, name);
        fs.writeFileSync(dest, buf.subarray(0, cut));
        keyOf.set(dest, relKey(history, f) + '#trunc' + hits);
        made.push(dest);
      }
      if (nl < 0) break;
      pos = nl + 1;
    }
  }
  return made;
}

function loadModule(dir, name) {
  wkLap('parity.loadModule');
  const base = path.join(dir, name);
  const file = fs.existsSync(base + '.js') ? base + '.js' : base + '.js.txt';
  const m = new Module(file, module);
  m.filename = file;
  m.paths = Module._nodeModulePaths(dir);
  m._compile(fs.readFileSync(file, 'utf8'), file);
  return m.exports;
}

function sidOf(f) {
  wkLap('parity.sidOf');
  return path.basename(f).replace(/\.jsonl$/, '');
}

function norm(v) {
  wkLap('parity.norm');
  if (v === null || v === undefined || v === '') return '';
  return String(v);
}

function hash16(s) {
  wkLap('parity.hash16');
  return crypto.createHash('sha256').update(s, 'utf8').digest('hex').slice(0, 16);
}

function safeCall(fn) {
  wkLap('parity.safeCall');
  try { return fn(); } catch (e) { return 'ERR:' + (e && e.message ? e.message : String(e)); }
}

// The three JS values for one case, in pair order P1, P2, P3.
function jsRow(f, debt, lint, repo) {
  wkLap('parity.jsRow');
  const s = sidOf(f);
  const j1 = safeCall(() => debt.namedSkillDebtNote(f));
  const j2 = safeCall(() => lint.lintFirstReason(f, s, repo));
  const j3 = safeCall(() => {
    const v = lint.isSpokesmanSeat(f, s);
    return typeof v === 'boolean' ? String(v) : norm(v);
  });
  return [j1, j2, j3];
}

function runPwsh(ps1Copy, listFile, repo) {
  wkLap('parity.runPwsh');
  return spawnSync('pwsh', ['-NoProfile', '-File', ps1Copy, '-ListFile', listFile, '-Repo', repo],
    { encoding: 'utf8', maxBuffer: 512 * 1024 * 1024 });
}

function pwshVersion() {
  wkLap('parity.pwshVersion');
  const v = spawnSync('pwsh', ['--version'], { encoding: 'utf8' });
  const m = String((v && v.stdout) || '').match(/\d+\.\d+\.\d+/);
  return m ? m[0] : 'unknown';
}

// Hashes only: each case key maps to [hash(P1), hash(P2), hash(P3)] of norm(pwsh value).
function writeRecord(file, version, cases, keyOf, pw) {
  wkLap('parity.writeRecord');
  const rows = {};
  for (const f of cases) {
    const p = pw.get(f);
    if (!p) continue;
    rows[keyOf.get(f)] = [hash16(norm(p.p1)), hash16(norm(p.p2)), hash16(norm(p.p3))];
  }
  const date = new Date().toISOString().slice(0, 10);
  const doc = { recorded: date + ' ' + version, rows };
  fs.writeFileSync(file, JSON.stringify(doc) + '\n');
  return Object.keys(rows).length;
}

// Returns the exit code: 0 all compared match, 1 any mismatch, 2 record missing or unreadable.
function recordedCompare(args, cases, keyOf, debt, lint) {
  wkLap('parity.recordedCompare');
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
  const names = ['P1', 'P2', 'P3'];
  let R = 0, U = 0, M = 0, matched = 0, compared = 0;
  const mism = [];
  for (const f of cases) {
    const key = keyOf.get(f);
    const h = rec.rows[key];
    if (!Array.isArray(h) || h.length !== 3) { U++; continue; }
    R++;
    const js = jsRow(f, debt, lint, args.repo);
    for (let i = 0; i < 3; i++) {
      compared++;
      const hj = hash16(norm(js[i]));
      if (hj === h[i]) matched++;
      else { M++; mism.push({ name: names[i], key, rec: h[i], js: hj }); }
    }
  }
  console.log(`recorded rows=${R} unrecorded=${U} mismatches=${M}`);
  for (const mm of mism.slice(0, 10)) {
    console.log(`MISMATCH ${mm.name} key=${mm.key} recorded=${mm.rec} js=${mm.js}`);
  }
  if (compared === 0) { console.log('RESULT stop-parity 0/0 VACUOUS'); process.exit(1); }
  console.log(`RESULT ${matched}/${compared}`);
  return M === 0 ? 0 : 1;
}

function main() {
  wkLap('parity.main');
  const args = parseArgs(process.argv.slice(2));
  const scratch = path.join(os.tmpdir(), 'wkjs-parity');
  fs.rmSync(scratch, { recursive: true, force: true });
  fs.mkdirSync(scratch, { recursive: true });

  const keyOf = new Map();
  const originals = walk(args.history, []).sort();
  for (const f of originals) keyOf.set(f, relKey(args.history, f));
  const copies = truncationCopies(originals, scratch, args.history, keyOf);
  let cases = originals.concat(copies);
  if (args.limit > 0) cases = cases.slice(0, args.limit);

  const listFile = path.join(scratch, 'cases.txt');
  fs.writeFileSync(listFile, cases.join('\n') + '\n');

  const ps1Src = path.join(__dirname, 'stop-parity-ps1.ps1');
  const ps1Copy = path.join(scratch, 'stop-parity-ps1.ps1');
  fs.copyFileSync(ps1Src, ps1Copy);

  console.log(`cases=${cases.length} originals=${originals.length} truncation=${copies.length} repo=${args.repo}`);

  const t0 = Date.now();
  const r = args.noPwsh ? { error: new Error('--no-pwsh'), status: null } : runPwsh(ps1Copy, listFile, args.repo);
  const pwshMs = Date.now() - t0;

  const debt = loadModule(args.jsdir, 'debt-at-stop');
  const lint = loadModule(args.jsdir, 'stop-lint');

  if (r.error) {
    if (args.record) {
      console.error('--record needs a pwsh run; pwsh cannot be spawned here (' + r.error.message + ')');
      process.exitCode = 2;
      return;
    }
    process.exitCode = recordedCompare(args, cases, keyOf, debt, lint);
    return;
  }
  if (r.status !== 0) console.error('pwsh exit status ' + r.status + ' stderr: ' + String(r.stderr || '').slice(0, 500));

  const pw = new Map();
  for (const line of String(r.stdout || '').split('\n')) {
    const t = line.trim();
    if (!t.startsWith('{')) continue;
    try { const o = JSON.parse(t); pw.set(o.f, o); } catch (_) {}
  }

  if (args.record) writeRecord(args.recordFile, pwshVersion(), cases, keyOf, pw);

  const t1 = Date.now();
  const stats = { P1: { m: 0, n: 0 }, P2: { m: 0, n: 0 }, P3: { m: 0, n: 0 } };
  const mismatches = [];
  let missing = 0;

  for (const f of cases) {
    const p = pw.get(f);
    if (!p) missing++;
    const pp1 = p ? p.p1 : 'ERR:missing-pwsh-row';
    const pp2 = p ? p.p2 : 'ERR:missing-pwsh-row';
    const pp3 = p ? p.p3 : 'ERR:missing-pwsh-row';
    const js = jsRow(f, debt, lint, args.repo);
    const pairs = [['P1', pp1, js[0]], ['P2', pp2, js[1]], ['P3', pp3, js[2]]];
    for (const [name, a0, b0] of pairs) {
      const a = norm(a0);
      const b = norm(b0);
      stats[name].n++;
      if (a === b) stats[name].m++;
      else mismatches.push({ name, f, a, b });
    }
  }
  const jsMs = Date.now() - t1;

  let matched = 0, compared = 0;
  for (const k of ['P1', 'P2', 'P3']) {
    matched += stats[k].m;
    compared += stats[k].n;
    console.log(`${k} parity ${stats[k].m}/${stats[k].n}`);
  }
  console.log(`pwsh rows=${pw.size} missing=${missing} mismatches=${mismatches.length}`);
  console.log(`elapsed pwsh=${pwshMs}ms js=${jsMs}ms`);
  for (const mm of mismatches.slice(0, 10)) {
    console.log(`MISMATCH ${mm.name} file=${mm.f}`);
    console.log(`  ps1=${JSON.stringify(mm.a.slice(0, 200))}`);
    console.log(`  js =${JSON.stringify(mm.b.slice(0, 200))}`);
  }
  if (compared === 0) { console.log('RESULT stop-parity 0/0 VACUOUS'); process.exit(1); }
  console.log(`RESULT ${matched}/${compared}`);
}

main();
