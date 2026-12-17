'use strict';
// spec-gate.harsh.js -- both-direction harsh test for the spec-gate PreToolUse module.
// Run from the repo root:  node .tmp/campaign/harsh/spec-gate.harsh.js
// Prints PASS or FAIL per case (FAIL shows expected and actual), then RESULT n/n. Exit 1 on any FAIL.
// The module is never edited here. A FAIL is a finding.

const path = require('path');

let wkLap;
try { ({ wkLap } = require(path.join(__dirname, '..', '..', 'contract'))); }
catch (_a) {
  try { ({ wkLap } = require(path.join(process.cwd(), 'tools', 'wkjs', 'contract'))); }
  catch (_b) { wkLap = () => {}; }
}

let SG;
try { SG = require(path.join(__dirname, '..', '..', 'guards', 'pre', 'spec-gate')); }
catch (_c) { SG = require(path.join(process.cwd(), 'tools', 'wkjs', 'guards', 'pre', 'spec-gate')); }

let pass = 0;
let total = 0;

function ok(name, cond, detail) {
  (typeof wkLap === 'function') && wkLap('spec-gate-harsh: ok');
  total++;
  if (cond) { pass++; process.stdout.write('PASS ' + name + '\n'); }
  else { process.stdout.write('FAIL ' + name + (detail ? ' -- ' + detail : '') + '\n'); }
}

function verdictOf(ctx) {
  (typeof wkLap === 'function') && wkLap('spec-gate-harsh: verdictOf');
  try {
    const r = SG.check(ctx);
    return r && r.verdict ? r.verdict : 'NO-VERDICT ' + JSON.stringify(r);
  } catch (e) {
    return 'THREW ' + (e && e.message);
  }
}

function expectVerdict(name, ctx, want) {
  (typeof wkLap === 'function') && wkLap('spec-gate-harsh: expectVerdict');
  const got = verdictOf(ctx);
  ok(name, got === want, 'expected ' + want + ', actual ' + got);
}

// Agent-tool context in the shape wkharness passes: toolName plus toolInput.
function agentCtx(model, prompt) {
  (typeof wkLap === 'function') && wkLap('spec-gate-harsh: agentCtx');
  return { toolName: 'Agent', toolInput: { model: model, prompt: prompt } };
}

// Raw payload context: the whole hook JSON under ctx.input.
function inputCtx(obj) {
  (typeof wkLap === 'function') && wkLap('spec-gate-harsh: inputCtx');
  return { input: obj };
}

const HEREDOC_OPUS = "Agent.cmd --model opus <<'EOF'\nWrite the module\nEOF";
const HEREDOC_HAIKU_SPEC = "wkhaiku --file brief.txt <<'EOF'\nSPEC: keep it small\nEOF";

function denyCases() {
  (typeof wkLap === 'function') && wkLap('spec-gate-harsh: denyCases');
  expectVerdict('D01 deny: Agent opus, no SPEC (toolName form)', agentCtx('opus', 'Write the module now.'), 'deny');
  expectVerdict('D02 deny: Agent opus, no SPEC (ctx.input form)',
    inputCtx({ tool_name: 'Agent', tool_input: { model: 'opus', prompt: 'Write the module now.' } }), 'deny');
  expectVerdict('D03 deny: model spelled Opus', agentCtx('Opus', 'Write it.'), 'deny');
  expectVerdict('D04 deny: model spelled OPUS', agentCtx('OPUS', 'Write it.'), 'deny');
  expectVerdict('D05 deny: model claude-opus-4', agentCtx('claude-opus-4', 'Write it.'), 'deny');
  expectVerdict('D06 deny: opus model with a 5000 char prompt and no SPEC',
    agentCtx('opus', 'Filler line. '.repeat(400) + 'Decide the thing.'), 'deny');
  expectVerdict('D07 deny: Korean prompt, opus, no SPEC',
    agentCtx('opus', '이 모듈을 작성하세요. 스펙 줄 없음.'), 'deny');
  expectVerdict('D08 deny: CRLF prompt text with no SPEC line',
    agentCtx('opus', 'Goal line\r\nFiles line\r\nExit line'), 'deny');
  expectVerdict('D09 deny: 200000 char prompt with no SPEC',
    agentCtx('opus', 'a'.repeat(200000)), 'deny');
  expectVerdict('D10 deny: lowercase spec mid-line does not count',
    agentCtx('opus', 'please write the spec for this module'), 'deny');
  expectVerdict('D11 deny: uppercase SPEC: mid-line does not count',
    agentCtx('opus', 'the decision is SPEC: keep it'), 'deny');
  expectVerdict('D12 deny: SPEC: behind a bullet dash is not a line start',
    agentCtx('opus', 'Goals:\n- SPEC: keep it'), 'deny');
  expectVerdict('D13 deny: lowercase tool name agent still triggers (ps1 -match is case-insensitive)',
    { toolName: 'agent', toolInput: { model: 'opus', prompt: 'x' } }, 'deny');
  expectVerdict('D14 deny: SPEC without a colon does not count',
    agentCtx('opus', 'SPEC decide the thing'), 'deny');
  expectVerdict('D15 deny: SPEC: glued inside a word does not count',
    agentCtx('opus', 'inspec: keep it'), 'deny');
  expectVerdict('D16 deny: SPEC: after a TAB is not a line start',
    agentCtx('opus', 'Goal\tSPEC: keep it'), 'deny');
  expectVerdict('D17 deny: empty prompt, opus, no SPEC', agentCtx('opus', ''), 'deny');
  expectVerdict('D18 deny: ctx.input has model, no prompt field',
    inputCtx({ tool_name: 'Agent', tool_input: { model: 'opus' } }), 'deny');
  expectVerdict('D19 deny: ctx.input null falls back to toolName fields and still denies',
    { input: null, toolName: 'Agent', toolInput: { model: 'opus', prompt: 'x' } }, 'deny');
  expectVerdict('D20 deny: model claude-opus with uppercase SPEC on a bullet line',
    agentCtx('claude-opus', 'Plan\n  - SPEC: x'), 'deny');
  expectVerdict('D21 deny: word spec at line start without colon',
    agentCtx('opus', 'spec it out\nthen go'), 'deny');
  expectVerdict('D22 deny: Agent opus, Korean SPEC word without colon',
    agentCtx('opus', '작업\n스펙 결정'), 'deny');
}

function allowCases() {
  (typeof wkLap === 'function') && wkLap('spec-gate-harsh: allowCases');
  expectVerdict('A01 allow: SPEC: at the start of the prompt', agentCtx('opus', 'SPEC: decide the module\nGoal: x'), 'allow');
  expectVerdict('A02 allow: SPEC: after a newline', agentCtx('opus', 'Goal line\nSPEC: decide'), 'allow');
  expectVerdict('A03 allow: SPEC: after a CRLF', agentCtx('opus', 'Goal line\r\nSPEC: decide'), 'allow');
  expectVerdict('A04 allow: SPEC: inside quotes', agentCtx('opus', 'brief says "SPEC: decide" here'), 'allow');
  expectVerdict('A05 allow: lowercase spec: at a line start (documented: ps1 regex is case-insensitive)',
    agentCtx('opus', 'Goal\nspec: decide'), 'allow');
  expectVerdict('A06 allow: sonnet model, no SPEC', agentCtx('sonnet', 'no spec here'), 'allow');
  expectVerdict('A07 allow: haiku model, no SPEC', agentCtx('haiku', 'no spec here'), 'allow');
  expectVerdict('A08 allow: non-Agent tool (Bash) with opus model field',
    inputCtx({ tool_name: 'Bash', tool_input: { model: 'opus', command: 'ls' } }), 'allow');
  expectVerdict('A09 allow: invoke_subagent with opus model, no SPEC (condition A is Agent only)',
    inputCtx({ tool_name: 'invoke_subagent', tool_input: { model: 'opus', prompt: 'x' } }), 'allow');
  expectVerdict('A10 allow: invoke_subagent toolName form with opus model',
    { toolName: 'invoke_subagent', toolInput: { model: 'opus', prompt: 'x' } }, 'allow');
  expectVerdict('A11 allow: empty object context', {}, 'allow');
  expectVerdict('A12 allow: null context', null, 'allow');
  expectVerdict('A13 allow: undefined context', undefined, 'allow');
  expectVerdict('A14 allow: Agent tool with no model and no prompt', { toolName: 'Agent' }, 'allow');
  expectVerdict('A15 allow: payload is a JSON string (not parsed, fails open)',
    { input: '{"tool_name":"Agent","tool_input":{"model":"opus"}}' }, 'allow');
  expectVerdict('A16 allow: bare string as the context', 'Agent', 'allow');
  expectVerdict('A17 allow: circular ctx.input fails open without throwing',
    (function () { const c = { tool_name: 'Agent', tool_input: { model: 'opus' } }; c.self = c; return { input: c }; })(), 'allow');
  expectVerdict('A18 allow: circular toolInput fails open without throwing',
    (function () { const ti = { model: 'opus' }; ti.me = ti; return { toolName: 'Agent', toolInput: ti }; })(), 'allow');
  expectVerdict('A19 allow: SPEC: after leading spaces', agentCtx('opus', '   SPEC: x'), 'allow');
  expectVerdict('A20 allow: 200000 char prompt with SPEC: on the last line',
    agentCtx('opus', 'a'.repeat(200000) + '\nSPEC: end'), 'allow');
  expectVerdict('A21 allow: opus word in prompt only, model field is haiku',
    agentCtx('haiku', 'opus is great'), 'allow');
  expectVerdict('A22 allow: model sonnet with opus word in prompt', agentCtx('sonnet', 'opus opus opus'), 'allow');
  expectVerdict('A23 allow: SPEC: on the third line of a multi-line prompt',
    agentCtx('opus', 'Goal: a\nFiles: b\nSPEC: c'), 'allow');
  expectVerdict('A24 allow: Korean prompt with SPEC: line start',
    agentCtx('opus', '작업\nSPEC: 결정'), 'allow');
  expectVerdict('A25 allow: toolName Agent, toolInput undefined, no model',
    { toolName: 'Agent', toolInput: undefined, input: undefined }, 'allow');
  expectVerdict('A26 allow: uppercase SPEC: at a line start after CRLF CRLF',
    agentCtx('opus', 'a\r\n\r\nSPEC: x'), 'allow');
}

function heredocCases() {
  (typeof wkLap === 'function') && wkLap('spec-gate-harsh: heredocCases');
  const I = SG._internal;
  const hdOpusRaw = JSON.stringify({ tool_name: 'Bash', tool_input: { command: HEREDOC_OPUS, model: 'opus' } });

  ok('H01 heredoc: isHeredocLaunch true for Agent.cmd with <<',
    I.isHeredocLaunch(hdOpusRaw) === true, 'expected true, actual ' + I.isHeredocLaunch(hdOpusRaw));
  ok('H02 heredoc: outerTrigger true for the same Bash payload',
    I.outerTrigger(hdOpusRaw) === true, 'expected true, actual ' + I.outerTrigger(hdOpusRaw));
  expectVerdict('H03 heredoc: Agent.cmd opus heredoc with no SPEC is refused (intent inferred from outerTrigger including heredoc launches)',
    inputCtx({ tool_name: 'Bash', tool_input: { command: HEREDOC_OPUS, model: 'opus' } }), 'deny');
  expectVerdict('H04 allow: heredoc launcher whose body carries a SPEC: line at line start',
    inputCtx({ tool_name: 'Bash', tool_input: { command: HEREDOC_HAIKU_SPEC, model: 'haiku' } }), 'allow');
  expectVerdict('H05 allow: non-launcher heredoc (cat <<EOF) never triggers',
    inputCtx({ tool_name: 'Bash', tool_input: { command: "cat <<'EOF'\nx\nEOF", model: 'opus' } }), 'allow');
  ok('H06 heredoc: a command that only mentions Agent.cmd after cat is not a launcher',
    I.isHeredocLaunch(JSON.stringify({ tool_name: 'Bash', tool_input: { command: "echo Agent.cmd <<'EOF'" } })) === false,
    'expected false');
  ok('H07 heredoc: specGateTrips false for a Bash tool_name payload even with opus (Agent condition not met)',
    I.specGateTrips(hdOpusRaw) === false, 'expected false, actual ' + I.specGateTrips(hdOpusRaw));
}

function textCases() {
  (typeof wkLap === 'function') && wkLap('spec-gate-harsh: textCases');
  const I = SG._internal;
  const v = SG.check(agentCtx('opus', 'Write it.'));
  ok('T01 text: deny text equals _internal.S1 exactly',
    v && v.verdict === 'deny' && v.text === I.S1, 'expected _internal.S1, actual ' + JSON.stringify(v && v.text));
  ok('T02 text: S1 opens with the spec-gate tag and names the SPEC: marker',
    /^\[spec-gate\] Opus call requires/.test(I.S1) && /SPEC:/.test(I.S1),
    'actual ' + JSON.stringify(I.S1.slice(0, 80)));
  ok('T03 text: module tag and name are spec-gate', SG.tag === 'spec-gate' && SG.name === 'spec-gate',
    'actual tag ' + SG.tag + ' name ' + SG.name);
  ok('T04 raw: specGateTrips true for opus Agent with no SPEC',
    I.specGateTrips(I.rawPayload(agentCtx('opus', 'x'))) === true, 'expected true');
  ok('T05 raw: specGateTrips false once a SPEC: line start is present',
    I.specGateTrips(I.rawPayload(agentCtx('opus', 'SPEC: x'))) === false, 'expected false');
}

function main() {
  (typeof wkLap === 'function') && wkLap('spec-gate-harsh: main');
  denyCases();
  allowCases();
  heredocCases();
  textCases();
  process.stdout.write('RESULT ' + pass + '/' + total + '\n');
  process.exitCode = pass === total ? 0 : 1;
}

main();
