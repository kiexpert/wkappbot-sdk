#!/usr/bin/env node
'use strict';
// PORT13 replayer. Usage: node replay.js <shadow-log> <guard-module.js> [last-MB=8] [guard-name=basename]
// Groups the last N MB of a shadow log by inv id, rebuilds each hook input from its {kind:"input"} row, runs the guard
// module through contract.runGuards (the same ctx builder hub.js uses; nothing duplicated), and compares its verdict
// with the ps1 verdict logged on that guard's verdict row of the same inv.
// Counts: both-allow, both-deny, js-only-deny, ps1-only-deny; up to 5 examples per disagreement.
// Read-only on the log. The guard runs in mode "shadow" (counted=false), with repoRoot pinned to a scratch dir.
const fs = require('fs');
const path = require('path');
const C = require('./contract');
const HUB = require('./hub');

function tailLines(file, mb) {
  C.wkLap('replay: tailLines');
  const fd = fs.openSync(file, 'r');
  try {
    const size = fs.fstatSync(fd).size;
    const want = Math.min(size, Math.floor(mb * 1024 * 1024));
    const buf = Buffer.alloc(want);
    fs.readSync(fd, buf, 0, want, size - want);
    let text = buf.toString('utf8');
    if (want < size) { const nl = text.indexOf('\n'); text = nl >= 0 ? text.slice(nl + 1) : ''; } // drop the partial first line
    return text.split('\n').filter(Boolean);
  } finally { fs.closeSync(fd); }
}

function hookInputFrom(row) {
  C.wkLap('replay: hookInputFrom');
  const ti = {};
  if (row.command) ti.command = row.command;
  if (row.file_path) ti.file_path = row.file_path;
  if (row.prompt_head) ti.prompt = row.prompt_head;
  return {
    session_id: row.sid || '',
    agent_id: row.agentId || undefined,
    tool_name: row.tool || '',
    tool_input: ti,
    cwd: row.cwd || process.cwd(),
    model: row.model || undefined,
    transcript_path: row.transcript_path || undefined,
  };
}

// the registry of the guards: WKJS_REGISTRY wins (selftests), else the registry.json beside this file. Fail-open to none.
function loadRegistry() {
  C.wkLap('replay: loadRegistry');
  try { return JSON.parse(fs.readFileSync(process.env.WKJS_REGISTRY || path.join(__dirname, 'registry.json'), 'utf8')); } catch { return { events: {} }; }
}

// the ps1 verdict of a guard for an input row that has NO verdict row (the guard was off, so it never wrote one).
// The ps1 hub's rc and stderr were stored on the input row by hub.js --shadow; the registry row supplies the tag rule.
function ps1VerdictForSlot(input, name, registry) {
  C.wkLap('replay: ps1VerdictForSlot');
  const rows = Object.values((registry && registry.events) || {}).flat();
  const row = rows.find((r) => r && r.name === name) || {};
  return HUB.ps1VerdictFor(row.ps1Tag || name, input.ps1Rc, (input.ps1Lines || []).join('\n'), row.ps1Grant, row.ps1Re);
}

async function main() {
  C.wkLap('replay: main');
  const [logFile, guardPath, mbArg, nameArg] = process.argv.slice(2);
  if (!logFile || !guardPath) { process.stderr.write('usage: replay.js <shadow-log> <guard-module.js> [last-MB] [guard-name]\n'); return 2; }
  const mb = Number(mbArg) > 0 ? Number(mbArg) : 8;
  const mod = require(path.resolve(guardPath));
  const name = nameArg || path.basename(guardPath, '.js');
  if (!mod || typeof mod.check !== 'function') { process.stderr.write('[replay] no check() export\n'); return 2; }

  const byInv = new Map(); // inv -> {input, verdicts: []}
  for (const line of tailLines(logFile, mb)) {
    let r; try { r = JSON.parse(line); } catch { continue; }
    if (!r || !r.inv) continue;
    if (!byInv.has(r.inv)) byInv.set(r.inv, { input: null, verdicts: [] });
    const slot = byInv.get(r.inv);
    if (r.kind === 'input') slot.input = r; else if (r.guard === name) slot.verdicts.push(r);
  }

  const scratch = path.join(require('os').tmpdir(), 'wkjs-replay-root');   // never inside tools/
  fs.mkdirSync(scratch, { recursive: true });
  const counts = { 'both-allow': 0, 'both-deny': 0, 'js-only-deny': 0, 'ps1-only-deny': 0 };
  const ex = { 'js-only-deny': [], 'ps1-only-deny': [] };
  let skipped = 0;
  let masked = 0;
  const registry = loadRegistry();
  for (const [inv, slot] of byInv) {
    if (!slot.input) { skipped++; continue; }
    let v = slot.verdicts[0];
    if (!v) {
      // an OFF guard writes no verdict row: replay it from the ps1 verdict the input row carries (old rows stay skipped)
      if (slot.input.ps1Rc === undefined || slot.input.ps1Rc === null) { skipped++; continue; }
      const ps1V = ps1VerdictForSlot(slot.input, name, registry);
      if (ps1V === 'masked') { masked++; continue; }
      v = { ps1Verdict: ps1V };
    }
    const input = hookInputFrom(slot.input);
    const guard = { ...mod, name, tag: name, mode: 'shadow' };
    let js = 'allow';
    let text = '';
    try {
      const r = await C.runGuards(slot.input.event, input, [guard], { authoritative: false, evaluateAll: true, riskFloor: false, repoRoot: scratch });
      const row = r.verdicts.find((x) => x.guard === name);
      js = row ? (row.raw === 'grant' ? 'grant' : row.verdict) : 'allow';
      text = (row && row.text) || '';
    } catch (e) { js = 'allow'; text = 'replay error: ' + String((e && e.message) || e); }
    const ps1Deny = v.ps1Verdict === 'deny';
    const jsDeny = js === 'deny';
    let k;
    if (jsDeny && ps1Deny) k = 'both-deny';
    else if (!jsDeny && !ps1Deny) k = 'both-allow';
    else k = jsDeny ? 'js-only-deny' : 'ps1-only-deny';
    counts[k]++;
    if (k in ex && ex[k].length < 5) ex[k].push({ inv, event: slot.input.event, tool: slot.input.tool, command: (slot.input.command || slot.input.file_path || slot.input.prompt_head || '').slice(0, 160), ps1: v.ps1Verdict, js, text: String(text).slice(0, 160) });
  }
  const total = counts['both-allow'] + counts['both-deny'] + counts['js-only-deny'] + counts['ps1-only-deny'];
  process.stdout.write(`REPLAY guard=${name} log=${logFile} last-MB=${mb} invocations-compared=${total} skipped=${skipped}\n`);
  process.stdout.write(`both-allow=${counts['both-allow']} both-deny=${counts['both-deny']} js-only-deny=${counts['js-only-deny']} ps1-only-deny=${counts['ps1-only-deny']} masked=${masked}\n`);
  for (const k of ['js-only-deny', 'ps1-only-deny']) {
    for (const e of ex[k]) process.stdout.write(`EXAMPLE ${k} ${JSON.stringify(e)}\n`);
  }
  return 0;
}

main().then((rc) => { process.exitCode = rc; }, (e) => { process.stderr.write('[replay] error: ' + String((e && e.message) || e) + '\n'); process.exitCode = 1; });
