'use strict';
// agent-evidence-compare -- runs the ps1 oracle over the agent-evidence corpus and feeds the JS port the SAME injected state.
// Usage: node /home/user/wkappbot-kih/tools/wkjs/oracle/agent-evidence-compare.js   (no arguments)
// Prints DISAGREE rows first, then PS1-VS-SOURCE rows (ps1 verdict != the verdict the ps1 source text implies), per-guard counts,
// and a RESULT line. The same text is written to /home/user/wkappbot-kih/.tmp/s1201c/agent-evidence-oracle.txt.
// A disagreement is a FINDING: the port is never edited here to force agreement.

const fs = require('fs');
const path = require('path');
const cp = require('child_process');
const { wkLap } = require('../contract');

const ROOT = path.resolve(__dirname, '..', '..', '..');
const STATE = path.join(ROOT, '.tmp/s1201c/agent-evidence-oracle-state');
const FAKE_REPO = path.join(STATE, 'fakerepo');
const ORACLE = path.join(ROOT, 'tools/wkjs/oracle/agent-evidence.ps1');
const CORPUS = path.join(ROOT, 'tools/wkjs/corpus/agent-evidence.jsonl');
const REPORT = path.join(ROOT, '.tmp/s1201c/agent-evidence-oracle.txt');
const MOD = require(path.join(ROOT, 'tools/wkjs/guards/pre/agent-evidence.js'));

const GUARDS = Object.keys(MOD)
  .filter((k) => MOD[k] && typeof MOD[k].check === 'function')
  .map((k) => MOD[k])
  .sort((a, b) => a.order - b.order);

const TAGS = ['agent-debrief-gate', 'agent-brief', 'reflex-pulse-gate', 'dialectic-incomplete', 'brief-ref-tier-score',
  'claude-md-diet-score', 'harness:slow', 'watchdog', 'pending-protect', 'bg-task', 'harness:block'];

// The ps1 source each guard's verdict comes from (line numbers as read on 2026-12-01).
const SOURCE = {
  'agent-debrief-gate': 'tools/wkharness-guards-agent.ps1:153-198 (Agent) and :343-353 (cross-family, non-Agent)',
  'agent-brief': 'tools/wkharness-guards-agent.ps1:234-259',
  'reflex-pulse-gate': 'tools/wkharness-guards-agent.ps1:275-289 (not Agent-gated)',
  'dialectic-incomplete': 'tools/wkharness-guards-evidence.ps1:327 (Agent-only gate) and :352-372',
  'brief-ref-tier-score': 'tools/wkharness-guards-evidence.ps1:376-412 (inside the Agent gate at :327)',
  'claude-md-diet-score': 'tools/wkharness-guards-evidence.ps1:113-197, called WarnOnly at :420 (Agent gate at :327)',
  'harness:slow': 'tools/wkharness.ps1:1297-1300',
  'watchdog': 'tools/wkharness-guards-infra.ps1:78-104',
  'pending-protect': 'tools/wkharness-guards-infra.ps1:107-120',
  'bg-task': 'tools/wkharness-guards-infra.ps1:256-296',
  'harness:block': 'tools/wkharness-guards-rules.ps1:45-155',
};

const KINDS = ['block', 'allow', 'prose', 'boundary'];

function loadRows() {
  wkLap('agent-evidence-compare: loadRows');
  return fs.readFileSync(CORPUS, 'utf8').split(/\r?\n/)
    .filter((l) => l.trim() !== '')
    .map((l) => JSON.parse(l.split('__REPO__').join(FAKE_REPO)));
}

function runOracle() {
  wkLap('agent-evidence-compare: runOracle');
  return cp.spawnSync('pwsh', ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', ORACLE,
    '-CorpusFile', CORPUS, '-RepoRoot', ROOT], { encoding: 'utf8', maxBuffer: 256 * 1024 * 1024 });
}

function parseOracle(run) {
  wkLap('agent-evidence-compare: parseOracle');
  const out = { ps1: new Map(), ctx: new Map(), block: new Map(), outPort: [], errs: 0, verdictLines: 0 };
  for (const line of String(run.stdout || '').split(/\r?\n/)) {
    const m = /^VERDICT (\S+) (allow|deny)$/.exec(line);
    if (m) { out.verdictLines += 1; out.ps1.set(m[1], m[2]); }
  }
  for (const line of String(run.stderr || '').split(/\r?\n/)) {
    let m = /^CTX (\S+) (\{.*\}|null)$/.exec(line);
    if (m) { out.ctx.set(m[1], JSON.parse(m[2]) || {}); continue; }
    m = /^BLOCK (\S+) (.*)$/.exec(line);
    if (m && !out.block.has(m[1])) { out.block.set(m[1], m[2]); continue; }
    m = /^OUTOFPORT (\S+) (\S*)$/.exec(line);
    if (m) { out.outPort.push(m[2]); continue; }
    if (/^ERR /.test(line)) out.errs += 1;
  }
  return out;
}

function tagOf(text) {
  wkLap('agent-evidence-compare: tagOf');
  const m = /^\[([^\]]+)\]/.exec(text || '');
  return m ? m[1] : '';
}

function skillScoreOf(row) {
  wkLap('agent-evidence-compare: skillScoreOf');
  return (id) => {
    const map = row.skillScores || {};
    return Object.prototype.hasOwnProperty.call(map, id) ? map[id] : null;
  };
}

function priorRefOf(row) {
  wkLap('agent-evidence-compare: priorRefOf');
  return () => row.priorRefCount === undefined ? 0 : row.priorRefCount;
}

function jsCtx(row, ps1ctx) {
  wkLap('agent-evidence-compare: jsCtx');
  const ti = row.tool_input || {};
  return {
    toolName: row.tool_name,
    command: String(ti.command || ''),
    toolInput: ti,
    filePath: String(ti.file_path || ''),
    cleanCommand: ps1ctx.cleanCommand,
    repoRoot: FAKE_REPO,
    cwd: FAKE_REPO,
    sid: row.sid ? String(row.sid) : 'oracle-sid',
    isSubagent: row.isSubagent === true,
    lastModel: row.model ? String(row.model) : 'claude-opus-4-7',
    debrief: row.debrief,
    freshness: row.freshness,
    freshnessCross: row.freshnessCross,
    freshnessWaived: row.freshnessWaived === true,
    opusParallelTarget: ps1ctx.opusParallelTarget === true,
    pulse: row.pulse,
    forcedLikeNote: '',
    internalSpawn: row.internalSpawn === true,
    stallExempt: row.stallExempt === true,
    recentCounts: row.recentCounts,
    skillScore: skillScoreOf(row),
    priorRefCount: priorRefOf(row),
    briefRefBlock: row.briefRefBlock === true,
    dietScore: row.dietScore,
    claudeMdLines: row.claudeMdLines === undefined ? 10 : row.claudeMdLines,
    dietWarnOnly: row.dietWarnOnly !== false,
    elapsedMs: row.elapsedMs,
    harnessFlags: row.harnessFlags === true,
    slowExempt: row.slowExempt === true,
    hotspotText: '',
    ramLoadPct: row.ramLoadPct,
    watchdogGatePct: row.watchdogGatePct,
    recoveryCommand: ps1ctx.recoveryCommand === true,
    pendingMark: row.pendingMark ? { sessionId: row.pendingMark.sessionId, maxCount: row.pendingMark.maxCount, mdText: row.pendingMark.mdText } : undefined,
    bgPending: row.bgPending,
    ruleTexts: [(row.rules || []).join('\n')],
    family: '',
  };
}

function jsVerdict(row, ps1ctx) {
  wkLap('agent-evidence-compare: jsVerdict');
  const ctx = jsCtx(row, ps1ctx);
  for (const g of GUARDS) {
    const r = g.check(ctx);
    if (r && r.verdict === 'deny') return { verdict: 'deny', text: r.text, tag: tagOf(r.text) };
  }
  return { verdict: 'allow', text: '', tag: '' };
}

function judge(row, oracle) {
  wkLap('agent-evidence-compare: judge');
  const p = oracle.ps1.has(row.id) ? oracle.ps1.get(row.id) : 'missing';
  const ptag = tagOf(oracle.block.get(row.id));
  const j = jsVerdict(row, oracle.ctx.get(row.id) || {});
  const agree = p === j.verdict && (p !== 'deny' || ptag === j.tag);
  let side = 'neither';
  if (p === row.expect) side = 'ps1';
  else if (j.verdict === row.expect) side = 'js';
  return { id: row.id, guard: row.guard, kind: row.kind, expect: row.expect, p: p, ptag: ptag, j: j.verdict, jtag: j.tag, agree: agree, side: side };
}

function fmtDisagree(r) {
  wkLap('agent-evidence-compare: fmtDisagree');
  return 'DISAGREE ' + r.id + ' guard=' + r.guard + ' kind=' + r.kind + ' ps1=' + r.p + (r.ptag ? '[' + r.ptag + ']' : '') +
    ' js=' + r.j + (r.jtag ? '[' + r.jtag + ']' : '') + ' expect=' + r.expect +
    ' matches-ps1-source=' + r.side + ' source=' + (SOURCE[r.guard] || 'n/a');
}

function countLine(tag, results) {
  wkLap('agent-evidence-compare: countLine');
  const rs = results.filter((r) => r.guard === tag);
  const agree = rs.filter((r) => r.agree).length;
  const kinds = KINDS.map((k) => k + '=' + rs.filter((r) => r.kind === k).length).join(' ');
  return 'GUARD ' + tag + ' agree=' + agree + '/' + rs.length + ' ' + kinds;
}

function main() {
  wkLap('agent-evidence-compare: main');
  const rows = loadRows();
  const run = runOracle();
  const oracle = parseOracle(run);
  const results = rows.map((row) => judge(row, oracle));
  const lines = [];

  // DISAGREEMENTS FIRST, before any count.
  for (const r of results) { if (!r.agree) lines.push(fmtDisagree(r)); }
  for (const r of results) {
    if (r.p !== r.expect) lines.push('PS1-VS-SOURCE ' + r.id + ' ps1=' + r.p + ' expect=' + r.expect + ' guard=' + r.guard);
  }
  for (const tag of TAGS) lines.push(countLine(tag, results));
  const agreeAll = results.filter((r) => r.agree).length;
  const inPort = results.filter((r) => TAGS.indexOf(r.guard) >= 0).length;
  const eqExpect = results.filter((r) => r.p === r.expect).length;
  const missing = results.filter((r) => r.p === 'missing').length;
  const outTags = Array.from(new Set(oracle.outPort)).sort();
  lines.push('OUT-OF-PORT BLOCKS (hub guards not in this port, never counted): ' + oracle.outPort.length + ' ' + outTags.join(', '));
  lines.push('RESULT rows=' + rows.length + ' oracle_VERDICT_lines=' + oracle.verdictLines + ' missing_ps1=' + missing +
    ' agree_all=' + agreeAll + '/' + rows.length + ' guards=' + TAGS.length + ' rows_for_port_guards=' + inPort +
    ' ps1_eq_expect=' + eqExpect + '/' + rows.length + ' oracle_stderr_errors=' + oracle.errs + ' oracle_exit=' + run.status);

  const text = lines.join('\n') + '\n';
  process.stdout.write(text);
  fs.writeFileSync(REPORT, text);
  return results;
}

main();
