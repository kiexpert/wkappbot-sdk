'use strict';
// wkappbot skill read intent-lock  # Usage: the Stop coverage verdict whose JS twin this proves
// wkappbot skill read proto-to-live-wiring  # Impl: differential run, python oracle and JS port over the same transcripts
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: a port is judged by what it returns on the real corpus, never by reading it
// tools/wkjs/guards/stop/intent-coverage-parity.js -- for every history transcript (same corpus stop-parity.js walks), cut it at 3 points and judge three replies
// (the real last reply, an empty one, and one that echoes every passed chain in a single paragraph): python verdict_both and the JS verdictBoth must print the
// same JSON. Usage: node intent-coverage-parity.js [--history DIR] [--limit N] [--max-bytes N] [--python python3]  -> MISMATCH lines, then RESULT intent-coverage-parity n/n
// No python on PATH: exit 2 naming it (the corpus is not recorded here; the SDK legs install python).
const fs = require('fs');
const os = require('os');
const path = require('path');
const { spawnSync } = require('child_process');
const cov = require('./intent-coverage');
let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) { /* standalone */ }

const REPO = path.resolve(__dirname, '..', '..', '..', '..');
const PY_FILE = path.join(REPO, 'tools', 'wkharness-claude-stop', 'stop_intent_coverage.py');

function parseArgs(argv) {
  wkLap('coverage-parity.parseArgs');
  const a = { history: path.join(REPO, 'history'), limit: 0, maxBytes: 3 * 1024 * 1024, python: 'python3' };
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === '--history') a.history = argv[++i];
    else if (argv[i] === '--limit') a.limit = parseInt(argv[++i], 10) || 0;
    else if (argv[i] === '--max-bytes') a.maxBytes = parseInt(argv[++i], 10) || a.maxBytes;
    else if (argv[i] === '--python') a.python = argv[++i];
  }
  return a;
}

function walk(dir, out) {
  wkLap('coverage-parity.walk');
  let ents;
  try { ents = fs.readdirSync(dir, { withFileTypes: true }); } catch (_) { return out; }
  for (const e of ents) {
    const p = path.join(dir, e.name);
    if (e.isDirectory()) walk(p, out);
    else if (e.isFile() && e.name.endsWith('.jsonl') && e.name !== 'timeline.jsonl') out.push(p);
  }
  return out;
}

// The three replies, derived from the entries the same way on both sides: python receives the reply TEXT, never derives it.
function lastReply(entries) {
  wkLap('coverage-parity.lastReply');
  for (let i = entries.length - 1; i >= 0; i--) {
    const e = entries[i];
    const c = e && e.message && e.message.content;
    if (e && e.type === 'assistant' && Array.isArray(c) && !c.some((b) => b && b.type === 'tool_use')) {
      const t = c.filter((b) => b && b.type === 'text').map((b) => String(b.text || '')).join('\n');
      if (t.trim()) return t;
    }
  }
  return '';
}
function echoReply(entries) {
  wkLap('coverage-parity.echoReply');
  const chains = cov.passedChains(entries, false);
  const words = [];
  for (const ch of chains) { const s = ch.split('='); words.push(s[s.length - 1]); words.push(s[0]); }
  return 'Done: ' + words.join(' ') + '.';
}

const a = parseArgs(process.argv.slice(2));
let files = walk(a.history, []).filter((f) => { try { return fs.statSync(f).size <= a.maxBytes; } catch (_) { return false; } }).sort();
if (a.limit) files = files.slice(0, a.limit);
const probe = spawnSync(a.python, ['-I', '-c', 'print(1)'], { encoding: 'utf8' });
if (probe.error || probe.status !== 0) { console.log('[coverage-parity] no usable python (' + a.python + '): cannot build the oracle side'); process.exit(2); }

const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'covparity-'));
const cases = []; const expected = [];
for (const f of files) {
  const entries = cov.readJsonl(f);
  const n = entries.length;
  const cuts = Array.from(new Set([Math.floor(n / 4), Math.floor(n / 2), n].filter((c) => c > 0)));
  for (const cut of cuts) {
    const sub = entries.slice(0, cut);
    for (const [kind, reply] of [['last', lastReply(sub)], ['empty', ''], ['echo', echoReply(sub)]]) {
      cases.push({ path: f, cut, kind, reply });
      expected.push(cov.verdictBoth(sub, reply, undefined, { tags: false }));   // the python twin reads reply prose only; the tag route is JS-only (see the selftest t01-t11)
    }
  }
}
const casesFile = path.join(tmp, 'cases.json');
fs.writeFileSync(casesFile, JSON.stringify(cases.map((c) => ({ path: c.path, cut: c.cut, reply: c.reply }))));
const driver = [
  'import importlib.util, json, sys',
  'spec = importlib.util.spec_from_file_location("sic", sys.argv[1])',
  'm = importlib.util.module_from_spec(spec); spec.loader.exec_module(m)',
  'cases = json.load(open(sys.argv[2], encoding="utf-8"))',
  'cache = {}',
  'res = []',
  'for c in cases:',
  '    if c["path"] not in cache:',
  '        es = []',
  '        with open(c["path"], encoding="utf-8", errors="replace") as f:',
  '            for line in f:',
  '                try: es.append(json.loads(line))',
  '                except ValueError: pass',
  '        cache = {c["path"]: es}',
  '    res.append(m.verdict_both(cache[c["path"]][:c["cut"]], c["reply"]))',
  'json.dump(res, open(sys.argv[3], "w", encoding="utf-8"))',
].join('\n');
const outFile = path.join(tmp, 'py.json');
const py = spawnSync(a.python, ['-I', '-c', driver, PY_FILE, casesFile, outFile], { encoding: 'utf8', maxBuffer: 64 * 1024 * 1024, timeout: 20 * 60 * 1000 });
if (py.status !== 0) { console.log('[coverage-parity] python oracle failed: ' + String(py.stderr).slice(0, 300)); process.exit(2); }
const got = JSON.parse(fs.readFileSync(outFile, 'utf8'));

function same(x, y) {
  wkLap('coverage-parity.same');
  return JSON.stringify(x) === JSON.stringify(y);
}
let ok = 0; let shown = 0;
cases.forEach((c, i) => {
  if (same(JSON.parse(JSON.stringify(expected[i])), got[i])) ok++;
  else if (shown++ < 8) console.log('MISMATCH ' + path.relative(REPO, c.path).split(path.sep).join('/') + ' cut=' + c.cut + ' reply=' + c.reply.slice(0, 30).replace(/\s+/g, ' ') + ' js=' + JSON.stringify(expected[i]).slice(0, 160) + ' py=' + JSON.stringify(got[i]).slice(0, 160));
});
if (cases.length === 0) { console.log('RESULT intent-coverage-parity 0/0 VACUOUS'); process.exit(1); }
console.log('RESULT intent-coverage-parity ' + ok + '/' + cases.length);
try { fs.rmSync(tmp, { recursive: true, force: true }); } catch (_) { /* best effort */ }
process.exit(ok === cases.length ? 0 : 1);
