'use strict';
// write-freeze.harsh.js -- both-direction harsh test for tools/wkjs/guards/pre/write-freeze.js.
// Decision source: tools/wkharness/Test-WkEmergencyWriteFreeze.ps1 (called from wkharness.ps1 line 1140).
// Run from the repo root:  node .tmp/campaign/harsh/write-freeze.harsh.js
// Every case asserts what the guard REFUSES (deny) and what it ALLOWS (allow). A FAIL line prints expected and actual.

const path = require('path');
const fs = require('fs');
const os = require('os');

let mod;
try { mod = require('../../guards/pre/write-freeze'); }
catch (_) { mod = require(path.join(process.cwd(), 'tools', 'wkjs', 'guards', 'pre', 'write-freeze')); }

let pass = 0;
let total = 0;

function ok(name, cond, detail) {
  (typeof wkLap === 'function') && wkLap('write-freeze.harsh: ok');
  total++;
  if (cond) pass++;
  console.log((cond ? 'PASS ' : 'FAIL ') + name + (cond ? '' : '  -- ' + (detail || '')));
}

// Parity mode: lastModel and verifiedMarker come from caseState, as the ps1 oracle feeds them.
const SRC_EXTS = ['cs', 'csproj', 'sln', 'csx', 'ps1', 'psm1', 'psd1', 'py', 'pyw', 'ts', 'tsx', 'js', 'jsx', 'cpp', 'cc', 'cxx', 'c', 'hh', 'hpp', 'hxx', 'h', 'go', 'rs', 'java', 'kt', 'swift', 'mm', 'm', 'vb', 'fs', 'fsx', 'fsi', 'rb', 'php', 'sql', 'sh', 'bash', 'cmd', 'bat'];
const HAIKU = { lastModel: 'claude-haiku-5-5' };
const OPUS = { lastModel: 'claude-opus-4-1' };

function verdictOf(input, state) {
  (typeof wkLap === 'function') && wkLap('write-freeze.harsh: verdictOf');
  const r = mod.check({ input, parity: true, caseState: state === undefined ? HAIKU : state });
  return r ? r.verdict : 'none';
}

function writeTo(tool, file, state) {
  (typeof wkLap === 'function') && wkLap('write-freeze.harsh: writeTo');
  return verdictOf({ tool_name: tool, tool_input: { file_path: file } }, state);
}

function expect(name, actual, want) {
  (typeof wkLap === 'function') && wkLap('write-freeze.harsh: expect');
  ok(name, actual === want, 'expected ' + want + ', actual ' + actual);
}

function expectAll(name, items, want) {
  (typeof wkLap === 'function') && wkLap('write-freeze.harsh: expectAll');
  const bad = items.filter((it) => it.actual !== want).map((it) => it.label + '=' + it.actual);
  ok(name, bad.length === 0, 'expected all ' + want + ', mismatched: ' + bad.slice(0, 5).join(', ') + (bad.length > 5 ? ' (+' + (bad.length - 5) + ' more)' : ''));
}

function noThrow(name, fn, want) {
  (typeof wkLap === 'function') && wkLap('write-freeze.harsh: noThrow');
  let r = null;
  let err = null;
  try { r = fn(); } catch (e) { err = e; }
  if (err) return ok(name, false, 'threw: ' + err.message);
  if (want === undefined) return ok(name, true);
  ok(name, !!r && r.verdict === want, 'expected verdict ' + want + ', actual ' + (r && r.verdict));
}

// Live mode helpers: the module reads USERPROFILE for the marker and the transcript path for the model.
function withUserProfile(dir, fn) {
  (typeof wkLap === 'function') && wkLap('write-freeze.harsh: withUserProfile');
  const prev = process.env.USERPROFILE;
  process.env.USERPROFILE = dir;
  try { return fn(); } finally {
    if (prev === undefined) delete process.env.USERPROFILE; else process.env.USERPROFILE = prev;
  }
}

function mkTmp(tag) {
  (typeof wkLap === 'function') && wkLap('write-freeze.harsh: mkTmp');
  return fs.mkdtempSync(path.join(os.tmpdir(), 'wf-harsh-' + tag + '-'));
}

function writeMarker(home, text) {
  (typeof wkLap === 'function') && wkLap('write-freeze.harsh: writeMarker');
  const d = path.join(home, '.claude', 'wkharness');
  fs.mkdirSync(d, { recursive: true });
  fs.writeFileSync(path.join(d, 'harness-verified.json'), text);
}

function writeJsonl(file, rows) {
  (typeof wkLap === 'function') && wkLap('write-freeze.harsh: writeJsonl');
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, rows.map((r) => JSON.stringify(r)).join('\n') + '\n');
}

// ===== DENY: canonical source writes by a non-pro model =====
for (const tool of ['Edit', 'Write', 'MultiEdit']) {
  expectAll(tool + ' to every canonical source extension is denied',
    SRC_EXTS.map((e) => ({ label: 'x.' + e, actual: writeTo(tool, '/r/tools/wkjs/x.' + e) })), 'deny');
}
expectAll('gemini and alias tool names map to a write tool and are denied',
  ['write_file', 'replace', 'create_file', 'edit_file', 'apply_patch', 'write', 'edit', 'Update']
    .map((t) => ({ label: t, actual: writeTo(t, '/r/tools/x.js') })), 'deny');
expect('NotebookEdit notebook_path to canonical .py is denied',
  verdictOf({ tool_name: 'NotebookEdit', tool_input: { notebook_path: '/r/tools/x.py' } }), 'deny');
expect('Windows backslash path to canonical .js is denied',
  writeTo('Write', 'C:\\repo\\tools\\wkjs\\guards\\pre\\x.js'), 'deny');
expect('mixed-case folder and extension (/R/TOOLS/WkHarness.PS1) is denied',
  writeTo('Edit', '/R/TOOLS/WkHarness.PS1'), 'deny');
expect('mixed-case Windows path (D:\\GitHub\\Tools\\Foo.Cs) is denied',
  writeTo('Write', 'D:\\GitHub\\Tools\\Foo.Cs'), 'deny');
expect('Korean file name with a source extension is denied',
  writeTo('Write', '/r/tools/한글모듈.js'), 'deny');
expect('5000-character path to a canonical .js is denied',
  writeTo('Write', '/r/' + 'd/'.repeat(2500) + 'x.js'), 'deny');
expect('dot segments that resolve back into tools are denied',
  writeTo('Edit', '/r/tools/wkjs/../wkjs/guards/x.js'), 'deny');
expect('dot segment with ./ inside a frozen path is denied',
  writeTo('Edit', '/r/tools/./wkjs/./x.ps1'), 'deny');
expect('standalone model token (x-haiku.js, no -probe) is denied',
  writeTo('Write', 'tools/x-haiku.js'), 'deny');
expect('lookalike folder .tmp-x is not scratch, so denied',
  writeTo('Write', 'tools/.tmp-x/y.js'), 'deny');
expect('lookalike folder tmpfoo is not scratch, so denied',
  writeTo('Write', '/r/tools/tmpfoo/x.js'), 'deny');
expect('CRLF in content of a canonical write is denied (content is never the test)',
  verdictOf({ tool_name: 'Write', tool_input: { file_path: '/r/tools/x.js', content: 'a\r\nb\r\n' } }), 'deny');
expectAll('empty, non-pro and unknown models on canonical source are denied',
  [{ label: 'empty', s: { lastModel: '' } }, { label: 'gpt-4.1', s: { lastModel: 'gpt-4.1' } },
    { label: 'gemini-2.5-flash', s: { lastModel: 'gemini-2.5-flash' } }, { label: 'glm-4.6', s: { lastModel: 'glm-4.6' } },
    { label: 'qwen3-coder', s: { lastModel: 'qwen3-coder' } }]
    .map((c) => ({ label: c.label, actual: writeTo('Write', '/r/tools/x.js', c.s) })), 'deny');
expect('haiku with a marker saying verified:false is denied',
  writeTo('Write', '/r/tools/x.js', { lastModel: 'claude-haiku-5-5', verifiedMarker: '{"verified": false}' }), 'deny');
expect('haiku with a corrupt marker is denied (ps1 fail-closed rule)',
  writeTo('Write', '/r/tools/x.js', { lastModel: 'claude-haiku-5-5', verifiedMarker: '{"verified": tru' }), 'deny');
expect('haiku with an empty marker file is denied',
  writeTo('Write', '/r/tools/x.js', { lastModel: 'claude-haiku-5-5', verifiedMarker: '' }), 'deny');
expect('haiku with a marker that is a JSON array is denied',
  writeTo('Write', '/r/tools/x.js', { lastModel: 'claude-haiku-5-5', verifiedMarker: '[]' }), 'deny');
expect('haiku sector (agent_id, real model haiku) on canonical source is denied',
  verdictOf({ tool_name: 'Write', tool_input: { file_path: '/r/tools/x.js' }, agent_id: 'a1' },
    { lastModel: 'ROOT', subagentJsonl: '{"isSidechain":true,"message":{"model":"claude-haiku-5-5"}}' }), 'deny');
expect('ROOT parent with a haiku sector is judged by the sector and denied',
  verdictOf({ tool_name: 'Edit', tool_input: { file_path: '/r/tools/x.js' }, agent_id: 'a2' },
    { lastModel: 'ROOT', subagentJsonl: '{"isSidechain":true,"message":{"model":"claude-haiku-5-5"}}' }), 'deny');

// ===== DENY findings the ps1 also has: expected intent, module and ps1 both allow =====
expectAll('trailing whitespace after a canonical extension is still denied (ps1 also allows)',
  [{ label: 'x.js ', actual: writeTo('Write', '/r/tools/x.js ') }, { label: 'x.ps1  ', actual: writeTo('Write', '/r/tools/x.ps1  ') },
    { label: 'x.py\t', actual: writeTo('Write', '/r/tools/x.py\t') }], 'deny');
expect('a .tmp segment followed by dot-dot that resolves into tools is denied (ps1 also allows)',
  writeTo('Edit', '/r/.tmp/../tools/x.js'), 'deny');
expect('Windows .tmp then dot-dot into tools is denied (ps1 also allows)',
  writeTo('Edit', 'C:\\repo\\.tmp\\..\\tools\\x.js'), 'deny');
expect('marker holding the string "false" is denied (ps1 [bool]"false" is true, so ps1 also allows)',
  writeTo('Write', '/r/tools/x.js', { lastModel: 'claude-haiku-5-5', verifiedMarker: '{"verified": "false"}' }), 'deny');

// ===== ALLOW: scratch, sandbox, markdown, pro, verified, non-write tools =====
expect('write under /.tmp/ is allowed', writeTo('Write', '/r/.tmp/campaign/x.js'), 'allow');
expect('write under a Windows .tmp path is allowed', writeTo('Write', 'D:\\repo\\.tmp\\x.ps1'), 'allow');
expect('write under an upper-case .TMP folder is allowed', writeTo('Write', '/r/.TMP/x.js'), 'allow');
expect('write under a tmp/ folder is allowed', writeTo('Write', '/r/tmp/x.ps1'), 'allow');
expect('write under a temp/ folder is allowed', writeTo('Write', '/r/temp/x.ps1'), 'allow');
expect('-proto sandbox file beside a canonical source is allowed', writeTo('Write', 'tools/x-proto.js'), 'allow');
expect('-haiku-probe sandbox file is allowed', writeTo('Edit', 'tools/x-haiku-probe.ps1'), 'allow');
expect('markdown CLAUDE.md is allowed (non-source extension)', writeTo('Edit', '/r/CLAUDE.md'), 'allow');
expect('markdown HANDOFF.md is allowed (non-source extension)', writeTo('Write', '/r/HANDOFF.md'), 'allow');
expect('a file named notes.ps1.md is allowed (ends in .md)', writeTo('Write', 'tools/notes.ps1.md'), 'allow');
expect('memory note under .claude/memory is allowed (non-source extension)', writeTo('Write', '/r/.claude/memory/notes.txt'), 'allow');
expect('Korean memory note (non-source) is allowed', writeTo('Write', '/r/.claude/memory/메모.txt'), 'allow');
expect('opus (pro) on canonical source is allowed', writeTo('Write', '/r/tools/x.js', OPUS), 'allow');
expect('ROOT model on canonical source is allowed', writeTo('Write', '/r/tools/x.js', { lastModel: 'ROOT' }), 'allow');
expect('lower-case root model is allowed', writeTo('Write', '/r/tools/x.js', { lastModel: 'root' }), 'allow');
expect('sonnet (pro per PRO_RE) on canonical source is allowed', writeTo('Edit', '/r/tools/x.js', { lastModel: 'claude-sonnet-4-5' }), 'allow');
expect('gpt-5 (pro per PRO_RE) on canonical source is allowed', writeTo('Write', '/r/tools/x.js', { lastModel: 'gpt-5' }), 'allow');
expect('haiku with a verified:true marker is allowed', writeTo('Write', '/r/tools/x.js', { lastModel: 'claude-haiku-5-5', verifiedMarker: '{"verified": true}' }), 'allow');
expectAll('non-write tools are allowed on a canonical path',
  ['Read', 'Glob', 'Grep', 'Bash', 'run_shell_command', 'read_file'].map((t) => ({ label: t, actual: writeTo(t, '/r/tools/x.js') })), 'allow');
expect('empty input object is allowed', verdictOf({}), 'allow');
expect('sector with real model opus is allowed on canonical source',
  verdictOf({ tool_name: 'Write', tool_input: { file_path: '/r/tools/x.js' }, agent_id: 'a3' },
    { lastModel: 'claude-haiku-5-5', subagentJsonl: '{"isSidechain":true,"message":{"model":"claude-opus-4-1"}}' }), 'allow');
expect('canonical write into .tmp with a 5000-character path is allowed',
  writeTo('Write', '/r/.tmp/' + 'd/'.repeat(2490) + 'x.js'), 'allow');

// ===== FAIL-OPEN: never throw; the spec asks for allow on degenerate input =====
noThrow('check(null) must not throw', () => mod.check(null), 'allow');
noThrow('check() with no argument must not throw', () => mod.check(), 'allow');
noThrow('check({}) with no input must not throw', () => mod.check({}), 'allow');
noThrow('input null must not throw', () => mod.check({ input: null }), 'allow');
noThrow('Write with undefined tool_input must not throw', () => mod.check({ input: { tool_name: 'Write', tool_input: undefined }, parity: true, caseState: HAIKU }));
noThrow('Write with null tool_input must not throw', () => mod.check({ input: { tool_name: 'Write', tool_input: null }, parity: true, caseState: HAIKU }));
expect('Write with undefined tool_input is allowed (spec fail-open)',
  verdictOf({ tool_name: 'Write', tool_input: undefined }, HAIKU), 'allow');
noThrow('caseState as a string must not throw', () => mod.check({ input: { tool_name: 'Write', tool_input: { file_path: '/r/tools/x.js' } }, parity: true, caseState: 'garbage' }));
noThrow('verifiedMarker as an object must not throw', () => mod.check({ input: { tool_name: 'Write', tool_input: { file_path: '/r/tools/x.js' } }, parity: true, caseState: { lastModel: 'claude-haiku-5-5', verifiedMarker: { verified: true } } }));
noThrow('weird tool_name and tool shapes must not throw', () => mod.check({ input: { tool_name: ['Write'], tool: 5, name: {}, tool_input: { file_path: 7 } }, parity: true, caseState: HAIKU }));

// ===== LIVE MODE: marker from USERPROFILE, model from the transcript tail =====
const liveHome = mkTmp('home');
const emptyHome = mkTmp('empty');
writeMarker(liveHome, '{"verified": true}');
const corruptHome = mkTmp('corrupt');
writeMarker(corruptHome, '{"verified": ');

const hauk = mkTmp('tx');
const haikuTx = path.join(hauk, 'haiku.jsonl');
const opusTx = path.join(hauk, 'opus.jsonl');
writeJsonl(haikuTx, [{ type: 'user', message: { content: 'hi' } }, { type: 'assistant', message: { model: 'claude-haiku-5-5' } }]);
writeJsonl(opusTx, [{ type: 'user', message: { content: 'hi' } }, { type: 'assistant', message: { model: 'claude-opus-4-1' } }]);
const parentOpusTx = path.join(hauk, 'parent-opus.jsonl');
writeJsonl(parentOpusTx, [{ type: 'assistant', message: { model: 'claude-opus-4-1' } }]);
// The module resolves <transcript minus .jsonl>/subagents/agent-<id>.jsonl for a subagent's real model.
writeJsonl(path.join(hauk, 'parent-opus', 'subagents', 'agent-zz9.jsonl'), [{ isSidechain: true, message: { model: 'claude-haiku-5-5' } }]);
const writeInput = (tx, extra) => Object.assign({ tool_name: 'Write', tool_input: { file_path: '/r/tools/x.js' }, transcript_path: tx }, extra || {});

withUserProfile(emptyHome, () => {
  expect('live: haiku transcript with no marker is denied', mod.check({ input: writeInput(haikuTx) }).verdict, 'deny');
  expect('live: opus transcript is allowed', mod.check({ input: writeInput(opusTx) }).verdict, 'allow');
  expect('live: missing transcript leaves model empty and canonical write denied', mod.check({ input: writeInput(path.join(hauk, 'nope.jsonl')) }).verdict, 'deny');
  expect('live: haiku sector with a haiku-owned parent is judged by the sector and denied',
    mod.check({ input: writeInput(parentOpusTx, { agent_id: 'zz9' }) }).verdict, 'deny');
});
withUserProfile(liveHome, () => {
  expect('live: haiku with a verified:true marker on disk is allowed', mod.check({ input: writeInput(haikuTx) }).verdict, 'allow');
});
withUserProfile(corruptHome, () => {
  noThrow('live: corrupt marker file must not throw', () => mod.check({ input: writeInput(haikuTx) }));
  expect('live: corrupt marker is fail-closed, so haiku is denied (ps1 behaviour)', mod.check({ input: writeInput(haikuTx) }).verdict, 'deny');
  expect('live: corrupt marker is allowed per spec fail-open (spec-gap vs ps1 fail-closed)', mod.check({ input: writeInput(haikuTx) }).verdict, 'allow');
});
withUserProfile(emptyHome, () => {
  noThrow('live: unreadable transcript path must not throw', () => mod.check({ input: writeInput('/nonexistent/wf/x.jsonl') }));
});

console.log('RESULT write-freeze ' + pass + '/' + total);
process.exitCode = pass === total ? 0 : 1;
