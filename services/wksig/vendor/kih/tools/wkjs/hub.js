#!/usr/bin/env node
'use strict';
// tools/wkjs/hub.js <pre|post|prompt|session|stop> [--authoritative | --js-only | --shadow --ps1-rc N --ps1-stderr FILE]
// Reads one hook payload on stdin, runs the guards registry.json lists for that event, and answers the hook.
//   --authoritative  the NO-PowerShell road: only guards in mode "js" and the risk floor decide; a shadow guard is NOT YET
//                    PROVEN, so it is evaluated and logged to <repo>/.tmp/wkjs-shadow.jsonl (mode "authoritative") but allows.
//   --js-only        a PowerShell seat, BEFORE the ps1 hub: only guards flipped to mode "js" count; exit 2 refuses.
//   --shadow         a PowerShell seat, AFTER the ps1 hub: print nothing, exit 0, and append one row per guard to
//                    <repo>/.tmp/wkjs-shadow.jsonl: {ts,event,guard,ps1Verdict,jsVerdict,tool,sid}. The ps1 verdict of a
//                    guard is deny when the ps1 hub exited 2 and its stderr names the guard's ps1Tag ("[tag]").
//                    Each shadow invocation first appends ONE {kind:"input"} row (inv id, tool, command and prompt cut to
//                    400 chars) and stamps the same inv on its verdict rows, so an off guard can be replayed (seat 1130).
// Every failure inside this file allows (exit 0); the risk floor in contract.js is the one fail-closed class.
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const C = require('./contract');
const { effectiveMode } = require('./rowmode');

function parseArgs(argv) {
  C.wkLap('hub: parseArgs');
  const a = { event: argv[0] || '', mode: 'js-only', ps1Rc: null, ps1Stderr: '', inputFile: '' };
  for (let i = 1; i < argv.length; i++) {
    const k = argv[i];
    if (k === '--authoritative') a.mode = 'authoritative';
    else if (k === '--js-only') a.mode = 'js-only';
    else if (k === '--shadow') a.mode = 'shadow';
    else if (k === '--ps1-rc') a.ps1Rc = Number(argv[++i]);
    else if (k === '--ps1-stderr') a.ps1Stderr = argv[++i] || '';
    else if (k === '--input-file') a.inputFile = argv[++i] || '';
  }
  return a;
}

function loadRegistry(file) {
  C.wkLap('hub: loadRegistry');
  try { return JSON.parse(fs.readFileSync(file || path.join(__dirname, 'registry.json'), 'utf8')); } catch { return { events: {} }; }
}

// Load the guard modules of one event. A row whose module fails to load is skipped (fail-open), named on stderr.
function loadGuards(registry, event, baseDir) {
  C.wkLap('hub: loadGuards ' + event);
  const rows = (registry.events && registry.events[event]) || [];
  const guards = [];
  const errors = [];
  const failedPostTwinNames = []; // a post twin that fails to load is the init failure the ps1 init guard answers (ps1 lines 43-51)
  for (const row of rows) {
    if (!row || !row.path || effectiveMode(row) === 'off') continue;
    try {
      const mod = require(path.resolve(baseDir || __dirname, row.path));
      const m = row.export ? mod && mod[row.export] : mod; // a row "export" names one guard object of a multi-guard module (1201c port batches)
      if (m && row.adapter === 'post-ctx' && typeof m.check === 'function') { // a ctx twin (hub ctx in, ps1 notice text out): post-runner.js maps text to stderr and context to additionalContext
        const w = require('./guards/post/post-runner').wrapCtxGuard(m);
        guards.push({ ...w, name: row.name || m.name, tag: row.tag || m.tag || row.name, order: row.order !== undefined ? row.order : m.order, mode: effectiveMode(row), event, ps1Tag: row.ps1Tag || row.tag || m.tag || row.name, ps1Grant: row.ps1Grant || '', ps1Re: row.ps1Re || '' });
        continue;
      }
      if (m && row.adapter === 'post-twin' && (typeof m.decide === 'function' || typeof m.check === 'function')) { // a post twin (payload, ctx) or decide(): post-runner.js reads its result and performs its actions
        const w = require('./guards/post/post-runner').wrapGuard(m);
        guards.push({ ...w, name: row.name || m.name, tag: row.tag || m.tag || row.name, order: row.order !== undefined ? row.order : m.order, mode: effectiveMode(row), event, ps1Tag: row.ps1Tag || row.tag || m.tag || row.name, ps1Grant: row.ps1Grant || '', ps1Re: row.ps1Re || '' });
        continue;
      }
      if (!m || typeof m.check !== 'function') { errors.push(`[wkjs] ${row.name}: no check() export`); continue; }
      guards.push({ ...m, name: row.name || m.name, tag: row.tag || m.tag || row.name, order: row.order !== undefined ? row.order : m.order, mode: effectiveMode(row), event, ps1Tag: row.ps1Tag || row.tag || m.tag || row.name, ps1Grant: row.ps1Grant || '', ps1Re: row.ps1Re || '' });
    } catch (e) {
      errors.push(`[wkjs] ${row.name}: load failed: ${String((e && e.message) || e).split('\n')[0]}`);
      if (event === 'post' && row.adapter && /^post-/.test(row.adapter)) failedPostTwinNames.push(row.name);
    }
  }
  return { guards, errors, failedPostTwinNames };
}

// The ps1 hub's verdict for ONE guard, read from the whole hub's rc and stderr:
//   grant-type guard (row ps1Grant = its grant marker): "grant" when the marker is printed, else "allow";
//   deny when rc is 2 and stderr names the guard's tag "[tag]" at a line start;
//   "masked" when rc is 2 for ANOTHER guard (the ps1 hub stops at its first refusal, so this guard's say is unknown);
//   else "allow".
//   a row's ps1Re (a regex over stderr lines) replaces the tag rule when the ps1 prints one tag for two JS guards.
function ps1VerdictFor(tag, rc, stderr, grantMarker, ps1Re) {
  C.wkLap('hub: ps1VerdictFor');
  const err = String(stderr || '');
  if (grantMarker) return err.includes(grantMarker) ? 'grant' : 'allow';
  if (rc !== 2) return 'allow';
  if (ps1Re) { try { return new RegExp(ps1Re, 'm').test(err) ? 'deny' : 'masked'; } catch {} }
  const tags = (Array.isArray(tag) ? tag : [tag]).filter(Boolean);
  const lines = err.split(/\r?\n/);
  return tags.some((t) => lines.some((l) => l.startsWith('[' + t + ']') || l.startsWith('[' + t + ':'))) ? 'deny' : 'masked';
}

// Append the uncounted (shadow) verdicts of an authoritative run to <repo>/.tmp/wkjs-shadow.jsonl. Never throws.
function logShadow(event, input, verdicts) {
  C.wkLap('hub: logShadow');
  if (!verdicts || !verdicts.length) return;
  const ts = new Date().toISOString();
  const rows = verdicts.map((v) => JSON.stringify({ ts, event, guard: v.guard, mode: 'authoritative', jsVerdict: v.raw === 'grant' ? 'grant' : v.verdict, ...(v.text ? { text: String(v.text).slice(0, 200) } : {}), tool: String(input.tool_name || ''), sid: String(input.session_id || '').slice(0, 8), ms: v.ms }));
  try { const root = C.repoRootFor(input); fs.mkdirSync(path.join(root, '.tmp'), { recursive: true }); fs.appendFileSync(path.join(root, '.tmp', 'wkjs-shadow.jsonl'), rows.join('\n') + '\n'); } catch {}
}

// a short random id shared by one invocation's input row and all its verdict rows.
function newInv() {
  C.wkLap('hub: newInv');
  return crypto.randomBytes(6).toString('hex');
}

// the replayable input of one invocation. command and prompt are cut to 400 chars; never the full content.
function inputRow(event, input, inv, ps1Rc, ps1Err) {
  C.wkLap('hub: inputRow');
  const ti = input.tool_input && typeof input.tool_input === 'object' ? input.tool_input : {};
  const txt = (v, n) => String(Array.isArray(v) ? v.join(' ') : (v === undefined || v === null ? '' : v)).slice(0, n);
  return {
    ts: new Date().toISOString(),
    kind: 'input',
    inv,
    event,
    ps1Rc: typeof ps1Rc === 'number' && Number.isFinite(ps1Rc) ? ps1Rc : null,
    ps1Lines: String(ps1Err || '').split(/\r?\n/).filter((l) => l.startsWith('[')).slice(0, 8).map((l) => l.slice(0, 200)),
    sid: String(input.session_id || '').slice(0, 8),
    agentId: txt(input.agent_id, 64),
    tool: txt(input.tool_name, 64),
    cwd: txt(input.cwd, 400),
    model: txt(input.model, 80),
    transcript_path: txt(input.transcript_path, 400),
    command: txt(ti.command, 400),
    file_path: txt(ti.file_path || ti.notebook_path || ti.path, 400),
    prompt_head: txt(ti.prompt, 400),
  };
}

// where shadow rows go. WKJS_SHADOW_LOG wins (selftests), else the repo's .tmp log as before.
function shadowLogPath(repoRoot) {
  C.wkLap('hub: shadowLogPath');
  return process.env.WKJS_SHADOW_LOG || path.join(repoRoot, '.tmp', 'wkjs-shadow.jsonl');
}

// append rows in one write. Any error is swallowed (fail-open).
function writeShadowRows(repoRoot, rows) {
  C.wkLap('hub: writeShadowRows');
  try {
    const file = shadowLogPath(repoRoot);
    fs.mkdirSync(path.dirname(file), { recursive: true });
    fs.appendFileSync(file, rows.join('\n') + '\n');
  } catch {}
}

async function main() {
  C.wkLap('hub: main');
  const args = parseArgs(process.argv.slice(2));
  if (!C.EVENT_NAMES[args.event]) {
    process.stderr.write('usage: hub.js <pre|post|prompt|session|stop> [--authoritative|--js-only|--shadow --ps1-rc N --ps1-stderr FILE]\n');
    return 0;
  }
  let raw;
  if (args.inputFile) { try { raw = fs.readFileSync(args.inputFile, 'utf8'); } catch { raw = ''; } }
  const input = C.readHookInput(raw);
  const registry = loadRegistry(process.env.WKJS_REGISTRY);
  const { guards, errors, failedPostTwinNames } = loadGuards(registry, args.event, process.env.WKJS_REGISTRY ? path.dirname(process.env.WKJS_REGISTRY) : __dirname);

  if (args.mode === 'shadow') {
    const r = await C.runGuards(args.event, input, guards.map((g) => ({ ...g, mode: 'shadow' })), { authoritative: false, evaluateAll: true, riskFloor: false });
    let ps1Err = '';
    try { ps1Err = args.ps1Stderr ? fs.readFileSync(args.ps1Stderr, 'utf8') : ''; } catch {}
    const repoRoot = C.repoRootFor(input);
    const inv = newInv();
    const rows = [];
    const ts = new Date().toISOString();
    for (const v of r.verdicts) {
      const g = guards.find((x) => x.name === v.guard);
      rows.push(JSON.stringify({ ts, inv, event: args.event, guard: v.guard, ps1Verdict: ps1VerdictFor(g ? g.ps1Tag : v.tag, args.ps1Rc, ps1Err, g && g.ps1Grant, g && g.ps1Re), jsVerdict: v.raw === 'grant' ? 'grant' : v.verdict, tool: String(input.tool_name || ''), sid: String(input.session_id || '').slice(0, 8), ms: v.ms, ...(v.error ? { error: v.error.slice(0, 160) } : {}) }));
    }
    // The input row goes FIRST, one per invocation, even when no guard ran (a replay needs it either way).
    let inputLine = '';
    try { inputLine = JSON.stringify(inputRow(args.event, input, inv, args.ps1Rc, ps1Err)); } catch {}
    writeShadowRows(repoRoot, [...(inputLine ? [inputLine] : []), ...rows]);
    return 0;
  }

  const authoritative = args.mode === 'authoritative';
  const pick = authoritative ? guards : guards.filter((g) => g.mode === 'js');
  if (!authoritative && pick.length === 0) return 0;
  // A shadow row is not yet proven (spokesman 2026-11-06): its stop-lint refusal of a fresh install's wk-verify made the
  // installer exit 4, so on this road only mode "js" rows and the risk floor refuse; shadow verdicts are logged instead.
  const r = await C.runGuards(args.event, input, pick, { authoritative, countOnlyJs: authoritative, failedPostTwinNames });
  if (authoritative) logShadow(args.event, input, r.verdicts.filter((v) => v.counted === false));
  // spokesman 1213 2026-12-13: a skill read pointer reaches a user only when that skill exists in the installed store (tools/wkjs/skill-pointer.js)
  const spo = { cwdRepo: C.repoRootFor(input), env: process.env };
  const SP = require('./skill-pointer');
  if (r.stdout) process.stdout.write(SP.scrubJson(r.stdout, spo) + '\n');
  const err = SP.scrubPointers([r.stderr, ...(authoritative ? errors : [])].filter(Boolean).join('\n'), spo);
  if (err) process.stderr.write(err + '\n');
  if (process.env.WKJS_PROFILE === '1') process.stderr.write(C.lapReport() + '\n');
  // Codex Stop loop breaker (1217a): a Codex turn refused 3 times in a row is released (stop_hook_active, rollout hook_prompt count); a missing module keeps the verdict
  if (r.rc === 2 && args.event === 'stop') { try { const rel = require('./guards/stop/codex-stop-release').release(input); if (rel) { process.stderr.write(rel + '\n'); return 0; } } catch {} }
  return r.rc === 2 ? 2 : 0;
}

if (require.main === module) {
  main().then((rc) => { process.exitCode = rc; }, (e) => {
    try { process.stderr.write('[wkjs] hub error, allowing: ' + String((e && e.message) || e) + '\n'); } catch {}
    process.exitCode = 0;
  });
}

module.exports = { parseArgs, loadRegistry, loadGuards, ps1VerdictFor, logShadow, newInv, inputRow, shadowLogPath, writeShadowRows, main };
