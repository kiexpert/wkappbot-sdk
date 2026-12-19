#!/usr/bin/env node
'use strict';
// tools/wkjs/parity.js -- runs each registered guard over its corpus and prints, per guard:
//   RESULT <guard-id> <pass>/<total>
//   MISMATCH <guard-id> <case-id> ps1=<verdict> js=<verdict>      (case ids and verdicts only, NEVER a payload:
//                                                                    the SDK CI logs of a public repo are public)
//   DETAIL <guard-id> <case-id> ps1.status=N ps1.verdict=V js.verdict=V ps1.stderr=TEXT   (only with env
//                                                                    WKJS_PARITY_VERBOSE=1: one per MISMATCH, stderr cut to 400)
//   DETAIL <row> script exit=N out=TEXT   (a row judged by its own parity script under 100 percent: always printed,
//                                          exit status, spawn or timeout error, then first 400 chars of stdout+stderr)
//   NOCORPUS <guard-id>   (a registry row with NO corpus cases and no parity script: nothing to compare, so it is
//                          reported as RESULT <guard-id> 0/0 and does NOT fail the run)
//   RESULT ALL <pass>/<total>
// Usage: node tools/wkjs/parity.js (--all | --guard NAME ...) [--event pre] [--against-ps1] [--ps-host pwsh|powershell]
//                                  [--refresh-expect] [--registry FILE]
//   --against-ps1    the ps1 verdict of each case comes from the guard's ps1 ORACLE (registry row "oracle", a script
//                    that reads the corpus and prints "VERDICT <case-id> <allow|deny>"); without it the corpus row's
//                    recorded "expect" is the ps1 side (rows still "unknown" are not counted).
//   --ps-host        pwsh | powershell (Windows PowerShell 5.1); env WKJS_PS_HOST=pwsh|powershell|none is the same.
//                    The host is never swapped for another one silently: if it cannot start, exit 2.
//   --refresh-expect with --against-ps1: write each ps1 verdict back into the corpus row's "expect".
// Exit: 0 every guard 100% (NOCORPUS rows excepted); 1 any mismatch, any guard below 100% with cases, or nothing
//       counted at all; 2 the ps host cannot start.
const fs = require('fs');
const os = require('os');
const path = require('path');
const cp = require('child_process');
const { effectiveMode } = require('./rowmode');
const C = require('./contract'); delete process.env.WKHARNESS_AGENT_MODEL; delete process.env.wkharness_AGENT_MODEL; // parity judges each verdict from the corpus row alone: a sector's lineage variable must not make the JS side an Agent.cmd child (spokesman repro 2026-12-06: 146/192 in a sector, 192/192 at a root)

function parseArgs(argv) {
  C.wkLap('parity: parseArgs');
  const a = { all: false, guards: [], event: '', againstPs1: false, psHost: process.env.WKJS_PS_HOST || '', refresh: false, registry: process.env.WKJS_REGISTRY || path.join(__dirname, 'registry.json'), quiet: false };
  for (let i = 0; i < argv.length; i++) {
    const k = argv[i];
    if (k === '--all') a.all = true;
    else if (k === '--guard') a.guards.push(argv[++i]);
    else if (k === '--event') a.event = argv[++i] || '';
    else if (k === '--against-ps1') a.againstPs1 = true;
    else if (k === '--ps-host') a.psHost = argv[++i] || '';
    else if (k === '--refresh-expect') a.refresh = true;
    else if (k === '--registry') a.registry = path.resolve(argv[++i]);
    else if (k === '--quiet') a.quiet = true;
  }
  if (a.psHost === 'none') { a.psHost = ''; a.againstPs1 = false; }
  return a;
}

function readJsonl(file) {
  C.wkLap('parity: readJsonl');
  const rows = [];
  let txt = '';
  try { txt = fs.readFileSync(file, 'utf8'); } catch { return rows; }
  for (const ln of txt.split('\n')) { if (!ln.trim()) continue; try { rows.push(JSON.parse(ln)); } catch {} }
  return rows;
}

function hostBinary(name) {
  C.wkLap('parity: hostBinary');
  if (name === 'powershell') return process.platform === 'win32' ? 'powershell.exe' : 'powershell';
  if (name === 'pwsh') return process.platform === 'win32' ? 'pwsh.exe' : 'pwsh';
  return name;
}

function hostStarts(bin) {
  C.wkLap('parity: hostStarts');
  const r = cp.spawnSync(bin, ['-NoProfile', '-NonInteractive', '-Command', 'exit 0'], { encoding: 'utf8', timeout: 60000 });
  return !r.error && r.status === 0;
}

// The case's hook payload. The recorded cwd may be another machine's path, so the payload runs in THIS repo; a case
// may override any field with "input".
// Seat portability (one corpus serves every seat): a corpus row writes the repo root as the literal "{REPO}" and a
// transcript as a repo-relative path. Applied to every case BEFORE the JS run and the ps1 oracle file, so both sides
// see the same paths. Rewrites tool_input, input and state (deep); a relative input.transcript_path resolves to the root.
function portableCase(cs, repoRoot) {
  C.wkLap('parity: portableCase');
  const root = String(repoRoot).replace(/\\/g, '/');
  const sub = (v) => {
    if (typeof v === 'string') return v.split('{REPO}').join(root);
    if (Array.isArray(v)) return v.map(sub);
    if (v && typeof v === 'object') return Object.fromEntries(Object.entries(v).map(([k, x]) => [k, sub(x)]));
    return v;
  };
  const out = { ...cs };
  for (const k of ['tool_input', 'input', 'state']) if (cs[k] !== undefined) out[k] = sub(cs[k]);
  if (out.input && typeof out.input.transcript_path === 'string' && !path.isAbsolute(out.input.transcript_path)) {
    out.input = { ...out.input, transcript_path: path.resolve(repoRoot, out.input.transcript_path).replace(/\\/g, '/') };
  }
  return out;
}

function caseInput(cs0, event, repoRoot) {
  C.wkLap('parity: caseInput');
  const cs = portableCase(cs0, repoRoot);
  const base = { session_id: 'wkjs-parity-' + String(cs.id || ''), cwd: repoRoot, hook_event_name: C.EVENT_NAMES[event] || event, tool_name: cs.tool_name || '', tool_input: cs.tool_input || {} };
  if (cs.subagent) base.agent_id = 'wkjs-parity-agent';
  return { ...base, ...(cs.input || {}) };
}

async function jsVerdict(guard, cs, event, repoRoot) {
  C.wkLap('parity: jsVerdict');
  const r = await C.runGuards(event, caseInput(cs, event, repoRoot), [{ ...guard, mode: 'js' }], { authoritative: true, riskFloor: false, repoRoot, ctx: { parity: true, caseState: portableCase(cs, repoRoot).state || null, caseId: cs.id } });
  const v = r.verdicts.find((x) => x.guard === guard.name);
  // A grant (the emergency-edit door) is its own verdict here: allow and grant must not compare equal.
  return v ? (v.raw === 'grant' ? 'grant' : v.verdict) : 'allow';
}

function ps1Verdicts(bin, oracle, cases, repoRoot, event) {
  C.wkLap('parity: ps1Verdicts');
  const tmp = path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'wkjs-parity-')), 'cases.jsonl');
  fs.writeFileSync(tmp, cases.map((cs) => JSON.stringify({ ...portableCase(cs, repoRoot), input: caseInput(cs, event, repoRoot), raw: JSON.stringify(caseInput(cs, event, repoRoot)) })).join('\n') + '\n');
  const r = cp.spawnSync(bin, ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', oracle, '-CorpusFile', tmp, '-RepoRoot', repoRoot], { encoding: 'utf8', timeout: (path.basename(String(bin)).toLowerCase().replace('.exe', '') === 'powershell' ? 4800000 : 2400000), maxBuffer: 1 << 28, cwd: repoRoot, env: { ...process.env, WKHARNESS_REPO_ROOT: repoRoot } });
  const out = new Map(); const tms = [];
  for (const ln of String(r.stdout || '').split(/\r?\n/)) {
    const m = ln.match(/^VERDICT (\S+) (allow|deny|grant)\b/);
    if (m) out.set(m[1], m[2]); const tm = ln.match(/^TIMING (\S+) (\d+)/); if (tm) tms.push([tm[1], Number(tm[2])]);
  }
  if (process.env.WKJS_PARITY_VERBOSE === '1' && tms.length) process.stdout.write('DETAIL TIMING-TOP ' + tms.slice().sort((a, b) => b[1] - a[1]).slice(0, 8).map((x) => x[0] + '=' + x[1]).join(' ') + ' SUM=' + tms.reduce((s, x) => s + x[1], 0) + ' ROWS=' + tms.length + '\n'); try { fs.rmSync(path.dirname(tmp), { recursive: true, force: true }); } catch {}
  return { map: out, status: r.status, error: r.error ? String(r.error.message || r.error) : '', stderr: String(r.stderr || '') };
}

const _delegatedRuns = new Map();
function delegated(script, a, repoRoot) {
  C.wkLap('parity: delegated');
  if (_delegatedRuns.has(script)) return _delegatedRuns.get(script);
  const r = cp.spawnSync(process.execPath, [script], { encoding: 'utf8', timeout: 900000, maxBuffer: 1 << 28, cwd: repoRoot, env: { ...process.env, WKJS_PS_HOST: a.againstPs1 ? a.psHost : 'none' } });
  const lines = String(r.stdout || '').split(/\r?\n/);
  let res = { pass: 0, total: 0 };
  for (const ln of lines) {
    const m = ln.match(/^RESULT (?:\S+ )?(\d+)\/(\d+)\s*$/);
    if (m) res = { pass: Number(m[1]), total: Number(m[2]) };
    if (/^(MISMATCH|FAIL)\b/.test(ln)) process.stdout.write(ln.split(' ').slice(0, 4).join(' ') + '\n');
    // WKJS_PARITY_VERBOSE=1: one DETAIL line per mismatch for the SDK Windows legs (SDK PR 467 masks paths, caps 40 lines, 600 chars each).
    if (process.env.WKJS_PARITY_VERBOSE === '1' && /^(MISMATCH|FAIL)\b/.test(ln)) process.stdout.write(`DETAIL ${ln.replace(/\r/g, '').slice(0, 400)}\n`);
  }
  if (r.status !== 0 && res.pass === res.total) res = { pass: 0, total: Math.max(1, res.total) };
  // Keep what the script printed for a row under 100 percent: exit status, a spawn or timeout error, then stdout and stderr.
  res.exit = r.status;
  res.out = (r.error ? 'spawn-error: ' + String(r.error.message || r.error) + ' ' : '') + String(r.stdout || '') + String(r.stderr || '');
  _delegatedRuns.set(script, res);
  return res;
}

async function main() {
  C.wkLap('parity: main');
  const a = parseArgs(process.argv.slice(2));
  const baseDir = path.dirname(a.registry);
  const repoRoot = path.resolve(__dirname, '..', '..');
  let reg;
  try { reg = JSON.parse(fs.readFileSync(a.registry, 'utf8')); } catch (e) { process.stdout.write('RESULT ALL 0/0\n'); process.stderr.write('[parity] registry unreadable: ' + e.message + '\n'); return 1; }
  let bin = '';
  if (a.againstPs1) {
    if (!a.psHost) a.psHost = 'pwsh';
    bin = hostBinary(a.psHost);
    if (!hostStarts(bin)) { process.stdout.write(`PSHOST ${a.psHost} cannot be started (${bin}); no fallback host is tried\n`); return 2; }
  }
  const hub = require('./hub');
  let pass = 0, total = 0, bad = false, nocorpus = 0;
  for (const event of Object.keys(reg.events || {})) {
    if (a.event && a.event !== event) continue;
    const rows = (reg.events[event] || []).filter((r) => r && r.path && effectiveMode(r) !== 'off' && (a.all || a.guards.includes(r.name)));
    if (!rows.length) continue;
    const { guards, errors } = hub.loadGuards({ events: { [event]: rows } }, event, baseDir);
    for (const e of errors) process.stderr.write(e + '\n');
    for (const row of rows) {
      const g = guards.find((x) => x.name === row.name);
      const corpusFile = path.resolve(baseDir, row.corpus || path.join('corpus', String(row.tag || row.name).replace(/[^a-z0-9-]/g, '_') + '.jsonl'));
      // A row with its own differential script ("parity", e.g. ROOT B's stop arm) and no corpus file is judged by that
      // script: its last "RESULT p/t" line becomes this guard's result (one run per script, shared by its rows).
      if (row.parity && !fs.existsSync(corpusFile)) {
        const d = delegated(path.resolve(baseDir, row.parity), a, repoRoot);
        process.stdout.write(`RESULT ${row.name} ${d.pass}/${d.total}\n`);
        // Under 100 percent the row always says why: the script's exit status and its first 400 characters of output.
        if (d.total === 0 || d.pass !== d.total) process.stdout.write(`DETAIL ${row.name} script exit=${d.exit} out=${(function (s) { s = s.replace(/\r/g, '').replace(/\n/g, '\\n'); return s.length > 800 ? s.slice(0, 300) + ' ...[cut]... ' + s.slice(-500) : s; })(String(d.out || ''))}\n`);
// A VACUOUS script with no history folder has no corpus to judge: SKIPPED, not a failure (same default as stop-parity.js).
        const skipped = /VACUOUS/.test(String(d.out || "")) && !fs.existsSync(path.join(repoRoot, "history"));
        if (skipped) process.stdout.write(`SKIPPED ${row.name} no history corpus\n`);
        else if (d.total === 0 || d.pass !== d.total) bad = true;
        pass += d.pass; total += d.total;
        continue;
      }
      const cases = readJsonl(corpusFile);
      // A row with NO corpus cases and no parity script has nothing to compare: report it as NOCORPUS, never as a failure.
      // (Zero-case rows are not judged, so the oracle branch below is never reached for them.)
      if (cases.length === 0) {
        process.stdout.write(`NOCORPUS ${row.name}\n`);
        process.stdout.write(`RESULT ${row.name} 0/0\n`);
        nocorpus++;
        continue;
      }
      let ps1 = null;
      if (a.againstPs1) {
        if (!row.oracle && ((Array.isArray(row.ps1Source) && row.ps1Source.length === 0) || row.oracleRetired === true)) { ps1 = null; } else {  // no ps1 twin: the corpus expect values judge the JS side alone (stale-lock-sweep, web-result-skill-edit, patrol-nudge)
          if (!row.oracle) { process.stdout.write(`NOORACLE ${row.name}\n`); process.stdout.write(`RESULT ${row.name} 0/0\n`); bad = true; continue; }
          ps1 = ps1Verdicts(bin, path.resolve(baseDir, row.oracle), cases, repoRoot, event);
        }
        if (ps1 && ps1.error) process.stderr.write(`[parity] ${row.name} oracle error: ${ps1.error}\n`);
      }
      let gp = 0, gt = 0;
      for (const cs of cases) {
        const want = (ps1 && cs.stalePs1 !== true) ? (ps1.map.get(String(cs.id)) || 'error') : cs.expect; // stalePs1: the ps1 oracle predates an intended JS rule, judge the row against its own expect
        if (!ps1 && want !== 'allow' && want !== 'deny' && want !== 'grant') continue;
        const got = g ? await jsVerdict(g, cs, event, repoRoot) : 'error';
        gt++;
        if (got === want) gp++;
        else process.stdout.write(`MISMATCH ${row.name} ${cs.id} ps1=${want} js=${got}\n`);
        // WKJS_PARITY_VERBOSE=1: one DETAIL line per mismatch for the SDK Windows legs (SDK PR 467 masks paths, caps 40 lines, 600 chars each).
        if (got !== want && ps1 && process.env.WKJS_PARITY_VERBOSE === '1') process.stdout.write(`DETAIL ${row.name} ${cs.id} ps1.status=${ps1.status === null && /ETIMEDOUT|timed out/i.test(String(ps1.error || "")) ? "TIMEOUT" : ps1.status} ps1.verdict=${want} js.verdict=${got} ps1.stderr=${String(ps1.stderr || '').replace(/\r?\n/g, '\\n').slice(0, 400)}\n`);
        if (a.refresh && ps1 && (want === 'allow' || want === 'deny' || want === 'grant')) { cs.expect = want; cs.refreshed = new Date().toISOString().slice(0, 10) + ' ' + a.psHost; }
      }
      if (a.refresh && ps1) fs.writeFileSync(corpusFile, cases.map((r) => JSON.stringify(r)).join('\n') + (cases.length ? '\n' : ''));
      process.stdout.write(`RESULT ${row.name} ${gp}/${gt}\n`);
      // Cases exist but none was judged (gt === 0), or any count differs: a real failure.
      if (gt === 0 || gp !== gt) bad = true;
      pass += gp; total += gt;
    }
  }
  process.stdout.write(`RESULT ALL ${pass}/${total}\n`);
  // Nothing counted fails the run, unless every row was NOCORPUS (then there was simply nothing to compare).
  return bad || (total === 0 && nocorpus === 0) ? 1 : 0;
}

if (require.main === module) {
  main().then((rc) => { process.exitCode = rc; }, (e) => { process.stderr.write('[parity] ' + ((e && e.stack) || e) + '\n'); process.exitCode = 1; });
}
module.exports = { parseArgs, caseInput, jsVerdict, ps1Verdicts, hostBinary };
