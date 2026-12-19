'use strict';
// tools/wkjs/contract.js -- THE SHARED CONTRACT of the JavaScript harness (owner order 2026-11-06: the PowerShell
// harness is ported guard by guard behind this layer, strangler pattern, never a big-bang rewrite). CommonJS, zero npm
// dependencies, node >= 18. ROOT A owns this file; a guard author only adds tools/wkjs/guards/<event>/<name>.js and a
// registry.json row. Read tools/wkjs/README.md for the guard module shape.
//
// FAIL DIRECTION: a guard that throws, times out or returns garbage ALLOWS (fail-open), because one broken guard must
// never refuse every call in the fleet. The ONE exception is the RISK FLOOR -- git --no-verify, git push --force, a
// core.hooksPath change, rm -r of HOME or / or the project source, a write under .git -- which is refused whenever this
// layer is the authority, using riskClass from wkappbot-code/lib/wk-hook.js (reused, never forked: the same function
// the OpenCode plugin and tools/wkharness-lite.sh's classes enforce).
const fs = require('fs');
const path = require('path');

const VERDICTS = ['allow', 'deny', 'context', 'grant', 'rewrite'];
const EVENT_NAMES = { pre: 'PreToolUse', post: 'PostToolUse', prompt: 'UserPromptSubmit', session: 'SessionStart', stop: 'Stop' };

// ---- profile marks (owner directive 2026-09-14, applied to JS: the FIRST executable line of every new function) ----
const _laps = [];
const _t0 = process.hrtime.bigint();
function wkLap(label) {
  // No wkLap call here: this IS the mark, and a self-call would recurse.
  _laps.push([Number(process.hrtime.bigint() - _t0) / 1e6, String(label)]);
}
function laps() {
  wkLap('contract: laps');
  return _laps.slice();
}
// WKJS_PROFILE=1 prints the spans (next mark minus this one) to stderr; a span over 1000 ms breaks the sub-1s mandate.
function lapReport() {
  wkLap('contract: lapReport');
  const out = [];
  for (let i = 0; i < _laps.length; i++) {
    const next = i + 1 < _laps.length ? _laps[i + 1][0] : _laps[i][0];
    out.push(`[wkjs:lap] ${(next - _laps[i][0]).toFixed(1)}ms ${_laps[i][1]}`);
  }
  return out.join('\n');
}

// ---- hook input ---------------------------------------------------------------------------------------------------
function readHookInput(text) {
  wkLap('contract: readHookInput');
  let raw = text;
  if (raw === undefined) {
    try { raw = fs.readFileSync(0, 'utf8'); } catch { raw = ''; }
  }
  raw = String(raw || '').replace(/^﻿/, '');
  if (!raw.trim()) return {};
  try {
    const j = JSON.parse(raw);
    return j && typeof j === 'object' ? j : {};
  } catch {
    return {};
  }
}

// ---- repo root: the payload cwd is a HINT to walk up from, CLAUDE_PROJECT_DIR / WKHARNESS_REPO_ROOT win ---------
function findRepoRoot(start) {
  wkLap('contract: findRepoRoot');
  let d = path.resolve(String(start || process.cwd()));
  for (let i = 0; i < 64; i++) {
    try { if (fs.existsSync(path.join(d, '.git'))) return d; } catch {}
    const p = path.dirname(d);
    if (p === d) break;
    d = p;
  }
  return '';
}
function repoRootFor(input) {
  wkLap('contract: repoRootFor');
  // The payload's own repo wins when it carries the JS harness (ROOT B 2026-11-06: a hook run from a worktree with an
  // exported WKHARNESS_REPO_ROOT resolved the CANONICAL repo's tools, so the worktree's guards were never the ones judged).
  const cwd = (input && input.cwd) || process.cwd();
  const own = findRepoRoot(cwd);
  if (own && fs.existsSync(path.join(own, 'tools', 'wkjs', 'registry.json'))) return own;
  const env = process.env.WKHARNESS_REPO_ROOT || process.env.CLAUDE_PROJECT_DIR || '';
  if (env && fs.existsSync(env)) return path.resolve(env);
  return own || path.resolve(cwd);
}

// ---- ledger: per-session state under <repo>/.tmp/wkjs-ledger/<sid>/ (never shared OS temp) ----------------------
function safeName(s) {
  wkLap('contract: safeName');
  return String(s || 'nosid').replace(/[^A-Za-z0-9._-]/g, '_').slice(0, 120) || 'nosid';
}
function makeLedger(repoRoot, sid) {
  wkLap('contract: makeLedger');
  const dir = path.join(repoRoot || process.cwd(), '.tmp', 'wkjs-ledger', safeName(sid));
  const file = (name) => path.join(dir, safeName(name));
  return {
    dir,
    read(name, dflt = '') {
      wkLap('ledger: read');
      try { return fs.readFileSync(file(name), 'utf8'); } catch { return dflt; }
    },
    readJson(name, dflt = null) {
      wkLap('ledger: readJson');
      try { return JSON.parse(fs.readFileSync(file(name), 'utf8')); } catch { return dflt; }
    },
    write(name, data) {
      wkLap('ledger: write');
      try { fs.mkdirSync(dir, { recursive: true }); fs.writeFileSync(file(name), typeof data === 'string' ? data : JSON.stringify(data)); return true; } catch { return false; }
    },
    append(name, line) {
      wkLap('ledger: append');
      try { fs.mkdirSync(dir, { recursive: true }); fs.appendFileSync(file(name), String(line).replace(/\n?$/, '\n')); return true; } catch { return false; }
    },
  };
}

// ---- the risk floor: riskClass from wkappbot-code/lib/wk-hook.js (ESM), loaded by dynamic import ------------------
let _riskFn; // undefined = not tried, null = unavailable
function riskModuleCandidates() {
  wkLap('contract: riskModuleCandidates');
  const c = [];
  if (process.env.WKJS_RISK_MODULE) c.push(process.env.WKJS_RISK_MODULE);
  c.push(path.join(__dirname, '..', '..', 'wkappbot-code', 'lib', 'wk-hook.js')); // the kih checkout
  c.push(path.join(__dirname, '..', '..', '..', 'lib', 'wk-hook.js')); // the npm package: <pkg>/harness/tools/wkjs
  c.push(path.join(__dirname, '..', '..', 'lib', 'wk-hook.js'));
  return c;
}
async function loadRiskClass() {
  wkLap('contract: loadRiskClass');
  if (_riskFn !== undefined) return _riskFn;
  _riskFn = null;
  for (const p of riskModuleCandidates()) {
    try {
      if (!fs.existsSync(p)) continue;
      const url = require('url').pathToFileURL(path.resolve(p)).href;
      const m = await import(url);
      if (typeof m.riskClass === 'function') { _riskFn = m.riskClass; break; }
    } catch {}
  }
  return _riskFn;
}

// ---- verdict normalisation ------------------------------------------------------------------------------------------
// A guard may return null/undefined (no opinion = allow), {deny:text}, {context:text}, {grant:text}, or the explicit
// form {verdict:"allow"|"deny"|"context"|"grant", text}. Guards SHOULD use the explicit form on both branches: the SDK
// CI negative proof swaps every "allow"/"deny" literal in a guard file and expects the parity run to turn RED.
function normalize(r) {
  wkLap('contract: normalize');
  if (r === null || r === undefined || r === false) return { verdict: 'allow', text: '' };
  if (typeof r !== 'object') return { verdict: 'allow', text: '', invalid: true };
  if (typeof r.verdict === 'string') {
    const v = r.verdict.toLowerCase();
    if (!VERDICTS.includes(v)) return { verdict: 'allow', text: '', invalid: true };
    if (v === 'rewrite') {
      // explicit {verdict:'rewrite', updatedInput:{...}, text}; a non-object updatedInput is garbage and allows.
      if (!r.updatedInput || typeof r.updatedInput !== 'object' || Array.isArray(r.updatedInput)) return { verdict: 'allow', text: '', invalid: true };
      return { verdict: v, text: String(r.text || r.reason || ''), updatedInput: r.updatedInput };
    }
    const out = { verdict: v, text: String(r.text || r.reason || r[v] || '') };
    if (typeof r.stderr === 'string' && r.stderr) out.stderr = r.stderr; // a post twin's own stderr lines ride beside its verdict
    return out;
  }
  if (r.deny !== undefined) return { verdict: 'deny', text: String(r.deny) };
  if (r.grant !== undefined) return { verdict: 'grant', text: String(r.grant) };
  if (r.context !== undefined) return { verdict: 'context', text: String(r.context) };
  return { verdict: 'allow', text: '' };
}

function withTimeout(p, ms) {
  wkLap('contract: withTimeout');
  let to;
  return Promise.race([p, new Promise((_, rej) => { to = setTimeout(() => rej(new Error('timeout ' + ms + 'ms')), ms); })]).finally(() => clearTimeout(to));
}

function commandText(cmd) { /* argv array -> script text: shell -lc/-c/-Command script, else parts joined by spaces */ wkLap('contract: commandText'); if (!Array.isArray(cmd)) return String(cmd || ''); const parts = cmd.map((x) => String(x)); const exe = path.basename(parts[0] || '').toLowerCase().replace(/\.exe$/, ''); const i = parts.length - 2; if (['bash', 'sh', 'zsh', 'pwsh'].includes(exe) && i >= 1) { const f = parts[i].toLowerCase(); if (f === '-lc' || f === '-c' || (exe === 'pwsh' && f === '-command')) return parts[i + 1]; } return parts.join(' '); } function producersCtx(input, repoRoot) { wkLap('contract: producersCtx'); try { return Object.assign({}, require('./ctx-shell').shellCtx(input, process.env, require('fs'), {}), require('./ctx-producers').writePathCtx(input, process.env, require('fs'), { roots: [path.join(repoRoot, 'skills')] }), require('./ctx-producers').dietCtx(input, require('fs'))); } catch (e) { return {}; } } function buildCtx(event, input, extra = {}) {
  wkLap('contract: buildCtx');
  const repoRoot = extra.repoRoot || repoRootFor(input);
  const sid = String(input.session_id || input.sessionId || '');
  const ti = input.tool_input && typeof input.tool_input === 'object' ? input.tool_input : {};
  return {
    event,
    input,
    cwd: String(input.cwd || process.cwd()),
    sid,
    agentId: String(input.agent_id || ''),
    isSubagent: !!input.agent_id,
    repoRoot,
    toolsRoot: path.join(repoRoot, 'tools'),
    toolName: String(input.tool_name || ''),
    toolInput: ti,
    ...producersCtx(input, repoRoot), command: commandText(ti.command),
    filePath: String(ti.file_path || ti.notebook_path || ti.path || ''),
    toolResponse: input.tool_response, tool_response: input.tool_response, // post twins read the tool output from these (hub ctx carried none)
    toolOutput: typeof input.tool_response === 'string' ? input.tool_response : String((input.tool_response && (input.tool_response.output || input.tool_response.stdout)) || ''),
    // post only: stall-reset reads the base score of an edited skill here (the ps1 Get-WkSkillBaseScore); a pre guard stays without it
    ...(event === 'post' ? { skillScore: (id) => { try { const roots = require('./guards/common/skill-roots').resolverRoots({ cwdRepo: repoRoot, env: process.env }).map((r) => r.dir); return require('./guards/common/skill-score-cache').baseScore(String(id), { roots, repoRoot }); } catch (_) { return undefined; } } } : {}),
    ledger: (s) => makeLedger(repoRoot, s === undefined ? sid : s),
    wkLap,
    initFailure: event === 'post' && Array.isArray(extra.failedPostTwinNames) && extra.failedPostTwinNames.length > 0 ? extra.failedPostTwinNames[0] : undefined, // the hub names the post twin that failed to load (init-rollback trigger, ps1 lines 43-51)
    ...extra.ctx,
  };
}

function hookJson(event, text, extraFields) {
  wkLap('contract: hookJson');
  const name = EVENT_NAMES[event] || event;
  if (event === 'stop') return JSON.stringify({ systemMessage: text, ...(extraFields || {}) });
  if (event === 'post') return JSON.stringify({ hookSpecificOutput: { hookEventName: name, additionalContext: text }, ...(extraFields || {}) }); // the ps1 post hook prints additionalContext only; a systemMessage beside it shows the same text to the user a second time
  return JSON.stringify({ systemMessage: text, hookSpecificOutput: { hookEventName: name, additionalContext: text }, ...(extraFields || {}) });
}

// runGuards(event, input, guards, opts) -> Promise<{rc, stdout, stderr, verdicts}>
//   guards: [{name, event, tag, order, check(ctx), onDeny?(ctx, denial), mode?}] (mode "shadow" guards are evaluated
//   and reported in verdicts[] but never change rc unless opts.authoritative is true).
//   opts.authoritative: every guard counts and the risk floor is enforced (the no-PowerShell road); with opts.countOnlyJs
//   (what hub.js passes) only mode "js" rows count -- a shadow row is evaluated, reported, and never refuses.
//   opts.riskFloor: force the risk floor on/off (default = authoritative && event === 'pre').
//   opts.timeoutMs: per-guard budget (default 900 ms, the sub-1s mandate); a timeout allows.
async function runGuards(event, input, guards, opts = {}) {
  wkLap('contract: runGuards ' + event);
  const authoritative = !!opts.authoritative;
  const ctx = buildCtx(event, input || {}, opts);
  const verdicts = [];
  const errs = [];
  const contexts = [];
  let denial = null;

  const floorOn = opts.riskFloor !== undefined ? !!opts.riskFloor : (authoritative && event === 'pre');
  if (floorOn && ctx.toolName) {
    const rc = await loadRiskClass();
    if (rc) {
      let cls = '';
      try { cls = rc(ctx.toolName, ctx.toolInput, ctx.repoRoot || ctx.cwd) || ''; } catch { cls = ''; }
      // riskClass compares rm targets with the project dir; also try the payload cwd.
      if (!cls && ctx.cwd && ctx.cwd !== ctx.repoRoot) { try { cls = rc(ctx.toolName, ctx.toolInput, ctx.cwd) || ''; } catch {} }
      verdicts.push({ guard: 'risk-floor', tag: 'risk-floor', verdict: cls ? 'deny' : 'allow', counted: true });
      if (cls) denial = { guard: 'risk-floor', tag: 'risk-floor', text: `[risk-floor] refused: ${cls} -- this class is refused fail-closed by the kih harness on every seat (tools/wkjs/contract.js riskClass). Do the work another way; never bypass a git hook, force-push, retarget core.hooksPath, or delete HOME, / or the project source.` };
    } else {
      errs.push('[wkjs] risk floor module wk-hook.js not found; tools/wkharness-lite.sh still enforces the floor');
    }
  }

  const list = (guards || []).filter((g) => g && typeof g.check === 'function' && (!g.event || g.event === event)).sort((a, b) => (Number(a.order) || 0) - (Number(b.order) || 0));
  let granted = null;
  let rewrite = null;
  for (const g of list) {
    if (denial && !opts.evaluateAll) break;
    if (granted && !opts.evaluateAll && !g.runAfterGrant) continue; // owner 2026-11-13: the study lock still runs after the emergency door granted
    const counted = g.mode === 'js' || (authoritative && !opts.countOnlyJs); // countOnlyJs: a shadow row is not yet proven, so it never refuses
    ctx.counted = counted; // a guard with side effects (emergency9 E3/E19) acts only when its verdict counts
    let n;
    const t0 = Date.now();
    try {
      n = normalize(await withTimeout(Promise.resolve().then(() => g.check(ctx)), Number(opts.timeoutMs) || 900));
    } catch (e) {
      n = { verdict: 'allow', text: '', error: String((e && e.message) || e) };
    }
    const row = { guard: g.name, tag: g.tag || g.name, verdict: (n.verdict === 'context' || n.verdict === 'grant' || n.verdict === 'rewrite') ? 'allow' : n.verdict, raw: n.verdict, counted, ms: Date.now() - t0 };
    if (n.error) row.error = n.error;
    if (n.invalid) row.invalid = true;
    if (n.verdict === 'deny') row.text = n.text;
    verdicts.push(row);
    if (!counted) continue;
    if (n.stderr && n.verdict !== 'deny') errs.push(n.stderr);
    if (n.verdict === 'deny' && !denial && (!granted || g.runAfterGrant)) denial = { guard: g.name, tag: g.tag || g.name, text: n.text, module: g };
    else if (n.verdict === 'grant' && !denial && !granted) { granted = { guard: g.name, text: n.text }; if (n.text) errs.push(n.text); }
    else if (n.verdict === 'rewrite' && !denial && !granted && !rewrite) rewrite = { guard: g.name, text: n.text, updatedInput: n.updatedInput };
    else if (n.verdict === 'context' && n.text) contexts.push(require('./notice-dedupe').dedupeNotice({ sid: ctx.sid, tag: g.name, text: n.text, dir: ctx.repoRoot }));
  }

  if (denial) {
    // A denial lets each counted guard record it (the emergency-edit stamp half); every error is swallowed. A string an
    // onDeny returns is printed AFTER the refusal, so the reason always leads (the ps1 hub's order).
    const notes = [];
    for (const g of list) {
      if (typeof g.onDeny !== 'function' || !(g.mode === 'js' || (authoritative && !opts.countOnlyJs))) continue;
      try { const n = await withTimeout(Promise.resolve().then(() => g.onDeny(ctx, denial)), 500); if (typeof n === 'string' && n.trim()) notes.push(n.trim()); } catch {}
    }
    let msg = String(denial.text || `[${denial.tag}] refused`);
    if (!msg.startsWith('[')) msg = `[${denial.tag}] ${msg}`;
    if (event === 'stop') { try { msg = require('./stop-brief').briefStopDeny(denial.tag, msg, ctx.sid); } catch {} } // owner 2026-11-16: a Stop refusal is one short reason plus one road
    return { rc: 2, stdout: '', stderr: [msg, ...notes, ...errs].join('\n'), verdicts, denial: { guard: denial.guard, tag: denial.tag } };
  }
  const ctxText = contexts.join(' ').trim();
  if (rewrite && event === 'pre') {
    // a counted rewrite with no denial and no grant: the allow carries updatedInput; contexts text rides in the same object.
    const hso = { hookEventName: 'PreToolUse', permissionDecision: 'allow', permissionDecisionReason: rewrite.text, updatedInput: rewrite.updatedInput };
    if (ctxText) hso.additionalContext = ctxText;
    return { rc: 0, stdout: JSON.stringify({ hookSpecificOutput: hso }), stderr: errs.join('\n'), verdicts, granted: granted ? granted.guard : '', rewritten: rewrite.guard };
  }
  return { rc: 0, stdout: ctxText ? hookJson(event, ctxText) : '', stderr: errs.join('\n'), verdicts, granted: granted ? granted.guard : '' };
}

module.exports = { wkLap, laps, lapReport, readHookInput, runGuards, normalize, buildCtx, makeLedger, repoRootFor, findRepoRoot, loadRiskClass, hookJson, VERDICTS, EVENT_NAMES };
