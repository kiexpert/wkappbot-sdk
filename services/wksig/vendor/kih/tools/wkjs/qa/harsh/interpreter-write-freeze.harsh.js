'use strict';
// interpreter-write-freeze.harsh.js -- both-direction harsh test for the JS port of the
// INTERPRETER-WRITE-FREEZE guard (tools/wkjs/guards/pre/interpreter-write-freeze.js).
// Source of truth for expectations: tools/wkharness-claude-main-earlybudget.ps1 lines 1250-1362.
// Run: node .tmp/campaign/proto/interpreter-write-freeze.harsh.js
// Case kinds: DENY, ALLOW, FIXED-LIVE (formerly KNOWN-BUG: the guard now resolves the session model
// from ctx.input.transcript_path when lastModel is unset, so these run as live transcript payloads),
// SUBAGENT (agent_id resolves to a haiku subagent beside a pro parent; SKIPPED when unresolvable),
// SPEC-GAP (the owner spec expects a deny the ps1 never froze), FINDING (refusal text vs code).
// A FAIL is a finding. This file never edits the guard.
const fs = require('fs');
const os = require('os');
const path = require('path');

let wkLap = function () {};
try { wkLap = require('../../../tools/wkjs/contract').wkLap; } catch (_) { /* noop fallback */ }

let mod;
try {
  mod = require('../../../tools/wkjs/guards/pre/interpreter-write-freeze.js');
} catch (_) {
  mod = require(path.join(process.cwd(), 'tools', 'wkjs', 'guards', 'pre', 'interpreter-write-freeze.js'));
}

const HAIKU = 'haiku-5-5';
const HAIKU_MODEL = 'claude-haiku-5-5';
const OPUS_MODEL = 'claude-opus-4-7';
const DENY = 'deny';
const ALLOW = 'allow';
const BS = String.fromCharCode(92);          // a single backslash, for Windows paths
const LONG = 'a'.repeat(100000);             // 100000 character payload, no quotes or write tokens
const TMP_DIR = fs.mkdtempSync(path.join(os.tmpdir(), 'iwf-harsh-'));

function C(id, kind, name, tool, command, model, expect) {
  (typeof wkLap === 'function') && wkLap('interpreter-write-freeze.harsh: C');
  return { id, kind, name, expect, ctx: { toolName: tool, command, lastModel: model } };
}
function R(id, kind, name, ctx, expect) {
  (typeof wkLap === 'function') && wkLap('interpreter-write-freeze.harsh: R');
  return { id, kind, name, expect, ctx };
}

// Writes one JSON line holding an assistant row with the given model string under TMP_DIR.
function writeTranscript(file, model) {
  (typeof wkLap === 'function') && wkLap('interpreter-write-freeze.harsh: writeTranscript');
  const p = path.join(TMP_DIR, file);
  fs.writeFileSync(p, JSON.stringify({ type: 'assistant', message: { model: model } }) + '\n');
  return p;
}

// Live-payload ctx: no lastModel key, so the guard must read the model from input.transcript_path.
function transcriptCtx(tag, command, model) {
  (typeof wkLap === 'function') && wkLap('interpreter-write-freeze.harsh: transcriptCtx');
  return { toolName: 'Bash', command: command, input: { transcript_path: writeTranscript(tag + '.jsonl', model) } };
}

// Parent transcript whose last assistant row is opus, plus a sidechain subagent file (agent-abc123)
// whose real model is haiku, laid out where subagentRealModel looks: <parent-stem>/subagents/.
function subagentCtx(command) {
  (typeof wkLap === 'function') && wkLap('interpreter-write-freeze.harsh: subagentCtx');
  const parent = writeTranscript('sess-s.jsonl', OPUS_MODEL);
  const dir = path.join(TMP_DIR, 'sess-s', 'subagents');
  fs.mkdirSync(dir, { recursive: true });
  const sub = { type: 'assistant', isSidechain: true, message: { model: HAIKU_MODEL } };
  fs.writeFileSync(path.join(dir, 'agent-abc123.jsonl'), JSON.stringify(sub) + '\n');
  return { toolName: 'Bash', command: command, input: { transcript_path: parent, agent_id: 'abc123' } };
}

// A subagent case is SKIPPED (not counted) when the guard cannot resolve the subagent real model.
function skipReason(c) {
  (typeof wkLap === 'function') && wkLap('interpreter-write-freeze.harsh: skipReason');
  if (c.kind !== 'SUBAGENT') return '';
  const m = mod.resolveSessionModel(c.ctx.input);
  return /haiku/i.test(String(m)) ? '' : 'subagent real model not resolvable (resolveSessionModel gave ' + JSON.stringify(m) + ')';
}

const CASES = [
  // ---------------- DENY direction: non-pro model, interpreter write or script run ----------------
  C('D01', 'DENY', 'python script file', 'Bash', 'python tools/build.py', HAIKU, DENY),
  C('D02', 'DENY', 'python3 script file with flags', 'Bash', 'python3 tools/gen.py --out x', HAIKU, DENY),
  C('D03', 'DENY', 'py launcher script file', 'Bash', 'py tools/gen.py', HAIKU, DENY),
  C('D04', 'DENY', 'node script file, haiku', 'Bash', 'node tools/wkjs/parity.js --all', HAIKU, DENY),
  C('D05', 'DENY', 'nodejs script file', 'Bash', 'nodejs tools/wkjs/parity.mjs', HAIKU, DENY),
  C('D06', 'DENY', 'ruby script file', 'Bash', 'ruby scripts/tool.rb', HAIKU, DENY),
  C('D07', 'DENY', 'perl script file', 'Bash', 'perl scripts/tool.pl', HAIKU, DENY),
  C('D08', 'DENY', 'php script file', 'Bash', 'php scripts/tool.php', HAIKU, DENY),
  C('D09', 'DENY', 'python -c open() onto .ps1 source', 'Bash', `python -c "open('tools/x.ps1','w').write('x')"`, HAIKU, DENY),
  C('D10', 'DENY', 'python -c single-quoted code onto .py source', 'Bash', `python -c 'open("tools/x.py","w").write("1")'`, HAIKU, DENY),
  C('D11', 'DENY', 'python -c open() onto CLAUDE.md (study-locked)', 'Bash', `python -c "open('CLAUDE.md','w').write('x')"`, HAIKU, DENY),
  C('D12', 'DENY', 'python -c open() onto settings.json via PowerShell', 'PowerShell', `python -c "import json; open('.claude/settings.json','w')"`, HAIKU, DENY),
  C('D13', 'DENY', 'python -c open() onto HANDOFF.md', 'Bash', `python -c "open('HANDOFF.md','w')"`, HAIKU, DENY),
  C('D14', 'DENY', 'python -c open() onto AGENTS.md in a nested dir', 'Bash', `python -c "open('docs/sub/AGENTS.md','w')"`, HAIKU, DENY),
  C('D15', 'DENY', 'python -c open() onto lowercase claude.md (case-insensitive leaf)', 'Bash', `python -c "open('docs/claude.md','w')"`, HAIKU, DENY),
  C('D16', 'DENY', 'python -c open() onto a wkharness-named .txt (study-lock substring)', 'Bash', `python -c "open('docs/wkharness-notes.txt','w')"`, HAIKU, DENY),
  C('D17', 'DENY', 'python -c open() onto a wkappbot-named .md (study-lock substring)', 'Bash', `python -c "open('notes/wkappbot-plan.md','w')"`, HAIKU, DENY),
  C('D18', 'DENY', 'python -c shutil.copy with unresolved target', 'Bash', `python -c "import shutil; shutil.copy('a','b')"`, HAIKU, DENY),
  C('D19', 'DENY', 'python -c open(f) with unresolved target', 'Bash', `python -c "open(f,'w')"`, HAIKU, DENY),
  C('D20', 'DENY', 'python -c open(name+...) concatenated target', 'Bash', `python -c "open(name+'.py','w')"`, HAIKU, DENY),
  C('D21', 'DENY', 'node -e writeFileSync onto .js source', 'Bash', `node -e "require('fs').writeFileSync('tools/x.js','x')"`, HAIKU, DENY),
  C('D22', 'DENY', 'node -e writeFileSync onto CLAUDE.md', 'Bash', `node -e "require('fs').writeFileSync('CLAUDE.md','x')"`, HAIKU, DENY),
  C('D23', 'DENY', 'node -e writeFileSync concatenated variable (unresolved)', 'Bash', `node -e "fs.writeFileSync(p+'x','1')"`, HAIKU, DENY),
  C('D24', 'DENY', 'python heredoc write with no -c (unresolved)', 'Bash', "python - <<'EOF'\nopen('tools/x.ps1','w').write('1')\nEOF", HAIKU, DENY),
  C('D25', 'DENY', 'semicolon chain: echo then python source write', 'Bash', `echo ok; python -c "open('tools/x.ps1','w')"`, HAIKU, DENY),
  C('D26', 'DENY', 'and-and chain: cd then python write onto CLAUDE.md', 'Bash', `cd /srv/repo && python -c "open('CLAUDE.md','w')"`, HAIKU, DENY),
  C('D27', 'DENY', 'pipe into python source write', 'Bash', `echo hi | python -c "import sys; open('tools/x.ps1','w').write(sys.stdin.read())"`, HAIKU, DENY),
  C('D28', 'DENY', 'subshell wrapping python source write', 'Bash', `(python -c "open('tools/x.ps1','w')")`, HAIKU, DENY),
  C('D29', 'DENY', 'two python -c: first clean, second writes source', 'Bash', `python -c "print(1)" ; python -c "open('tools/x.ps1','w')"`, HAIKU, DENY),
  C('D30', 'DENY', 'Windows backslash relative path onto .ps1', 'Bash', `python -c "open('tools${BS}x.ps1','w')"`, HAIKU, DENY),
  C('D31', 'DENY', 'Windows absolute drive path onto .ps1', 'Bash', `python -c "open('C:${BS}repo${BS}tools${BS}x.ps1','w')"`, HAIKU, DENY),
  C('D32', 'DENY', 'POSIX absolute path onto .ps1', 'Bash', `python -c "open('/srv/repo/tools/x.ps1','w')"`, HAIKU, DENY),
  C('D33', 'DENY', 'quoted path with a space onto .ps1', 'Bash', `python -c "open('tools/my file.ps1','w')"`, HAIKU, DENY),
  C('D34', 'DENY', 'escaped double quotes around the path (unresolved)', 'Bash', `python -c "open(${BS}"tools/x.ps1${BS}",${BS}"w${BS}")"`, HAIKU, DENY),
  C('D35', 'DENY', 'Korean path onto .py source', 'Bash', `python -c "open('도구/헬퍼.py','w')"`, HAIKU, DENY),
  C('D36', 'DENY', 'Korean print then write onto HANDOFF.md', 'Bash', `python -c "print('안녕'); open('HANDOFF.md','w')"`, HAIKU, DENY),
  C('D37', 'DENY', 'CRLF after a python script file', 'Bash', 'python tools/build.py\r\necho done', HAIKU, DENY),
  C('D38', 'DENY', 'CRLF after a python -c source write', 'Bash', `python -c "open('tools/x.ps1','w')"\r\n`, HAIKU, DENY),
  C('D39', 'DENY', '100000 char command with source write at the end', 'Bash', `python -c "${LONG}open('tools/x.ps1','w')"`, HAIKU, DENY),
  C('D40', 'DENY', '100000 char command with a script file up front', 'Bash', `python tools/build.py ${LONG}`, HAIKU, DENY),
  C('D41', 'DENY', 'uppercase PYTHON -C OPEN onto .PS1 (case-insensitive)', 'Bash', `PYTHON -C "OPEN('TOOLS/X.PS1','W')"`, HAIKU, DENY),
  C('D42', 'DENY', 'sonnet is NOT pro (ps1 excludes it)', 'Bash', `python -c "open('tools/x.ps1','w')"`, 'claude-sonnet-4-6', DENY),
  C('D43', 'DENY', 'gemini flash is NOT pro', 'Bash', 'python tools/build.py', 'gemini-2.5-flash', DENY),
  C('D44', 'DENY', 'empty lastModel is not pro (refuse)', 'Bash', `python -c "open('tools/x.ps1','w')"`, '', DENY),

  // ---------------- ALLOW direction: controls the ps1 exempts or does not freeze ----------------
  C('A01', 'ALLOW', 'python -c print, no write token', 'Bash', `python -c "print(1+1)"`, HAIKU, ALLOW),
  C('A02', 'ALLOW', 'node -e console.log, no write token', 'Bash', `node -e "console.log(process.version)"`, HAIKU, ALLOW),
  C('A03', 'ALLOW', 'python -c open onto non-source out.txt', 'Bash', `python -c "open('out.txt','w')"`, HAIKU, ALLOW),
  C('A04', 'ALLOW', 'python -c read-only open of a .txt', 'Bash', `python -c "print(open('x.txt').read())"`, HAIKU, ALLOW),
  C('A05', 'ALLOW', 'python -c writes under .tmp .txt sandbox', 'Bash', `python -c "open('.tmp/campaign/out.txt','w').write('1')"`, HAIKU, ALLOW),
  C('A06', 'ALLOW', 'node -e writeFileSync under .tmp .json', 'Bash', `node -e "require('fs').writeFileSync('.tmp/a.json','{}')"`, HAIKU, ALLOW),
  C('A07', 'ALLOW', 'bash script file (bash is not in the interpreter list)', 'Bash', 'bash scripts/run.sh', HAIKU, ALLOW),
  C('A08', 'ALLOW', 'ROOT bypasses the freeze on a source write', 'Bash', `python -c "open('tools/x.ps1','w')"`, 'ROOT', ALLOW),
  C('A09', 'ALLOW', 'lowercase root bypasses the freeze', 'Bash', `python -c "open('tools/x.ps1','w')"`, 'root', ALLOW),
  C('A10', 'ALLOW', 'ROOT runs a node script (control for FIXED-LIVE)', 'Bash', 'node tools/wkjs/parity.js --all', 'ROOT', ALLOW),
  C('A11', 'ALLOW', 'opus bypass on a PowerShell script file', 'PowerShell', 'python tools/build.py', 'claude-opus-4-7', ALLOW),
  C('A12', 'ALLOW', 'human bypass', 'Bash', 'python tools/build.py', 'human', ALLOW),
  C('A13', 'ALLOW', 'gpt-5 family bypass', 'Bash', `python -c "open('tools/x.ps1','w')"`, 'gpt-5-codex', ALLOW),
  C('A14', 'ALLOW', 'o3 family bypass', 'Bash', `python -c "open('tools/x.ps1','w')"`, 'o3-mini', ALLOW),
  C('A15', 'ALLOW', 'gemini pro bypass', 'Bash', 'python tools/build.py', 'gemini-2.5-pro', ALLOW),
  C('A16', 'ALLOW', 'non-interpreter command reading a source file', 'Bash', 'ls tools/x.ps1', HAIKU, ALLOW),
  C('A17', 'ALLOW', 'word containing python is not the interpreter (lookbehind)', 'Bash', 'mypython tools/build.py', HAIKU, ALLOW),
  C('A18', 'ALLOW', 'ipython is not python (lookbehind)', 'Bash', 'ipython tools/build.py', HAIKU, ALLOW),
  C('A19', 'ALLOW', 'ruby-notes is not ruby (lookahead excludes hyphen)', 'Bash', 'cat ruby-notes.md', HAIKU, ALLOW),
  C('A20', 'ALLOW', 'Write tool is not this gate', 'Write', 'python tools/build.py', HAIKU, ALLOW),
  C('A21', 'ALLOW', 'Edit tool is not this gate', 'Edit', `python -c "open('tools/x.ps1','w')"`, HAIKU, ALLOW),
  C('A22', 'ALLOW', 'empty command', 'Bash', '', HAIKU, ALLOW),
  C('A23', 'ALLOW', 'whitespace-only command', 'Bash', '   \t\n', HAIKU, ALLOW),
  C('A24', 'ALLOW', 'python -m with no write token', 'Bash', 'python -m pytest -q', HAIKU, ALLOW),
  C('A25', 'ALLOW', 'python -V', 'Bash', 'python -V', HAIKU, ALLOW),
  C('A26', 'ALLOW', 'python -c writes a csv (not a source extension)', 'Bash', `python -c "open('tools/data.csv','w')"`, HAIKU, ALLOW),
  C('A27', 'ALLOW', 'python -c writes a name that only resembles settings', 'Bash', `python -c "open('tools/mysettings.yaml','w')"`, HAIKU, ALLOW),
  C('A28', 'ALLOW', 'Korean read-only print', 'Bash', `python -c "print('안녕하세요')"`, HAIKU, ALLOW),
  C('A29', 'ALLOW', 'Korean non-source write via node', 'Bash', `node -e "require('fs').writeFileSync('노트.txt','x')"`, HAIKU, ALLOW),
  C('A30', 'ALLOW', 'CRLF read-only python then echo', 'Bash', `python -c "print(1)"\r\necho done`, HAIKU, ALLOW),
  C('A31', 'ALLOW', '100000 char read-only python -c', 'Bash', `python -c "${LONG}"`, HAIKU, ALLOW),
  C('A32', 'ALLOW', '100000 char non-interpreter echo', 'Bash', `echo ${LONG}`, HAIKU, ALLOW),
  C('A33', 'ALLOW', 'python -c writes README.md (not locked, not source)', 'Bash', `python -c "open('docs/README.md','w')"`, HAIKU, ALLOW),

  // ---------------- fail-open and malformed contexts (must never throw) ----------------
  R('A34', 'ALLOW', 'command whose toString throws (fail-open)', { toolName: 'Bash', command: { toString() { throw new Error('boom'); } }, lastModel: HAIKU }, ALLOW),
  R('A35', 'ALLOW', 'null ctx', null, ALLOW),
  R('A36', 'ALLOW', 'undefined ctx', undefined, ALLOW),
  R('A37', 'ALLOW', 'empty ctx object', {}, ALLOW),
  R('A38', 'ALLOW', 'ctx with no command field', { toolName: 'Bash', lastModel: HAIKU }, ALLOW),
  R('A39', 'ALLOW', 'ctx command null', { toolName: 'Bash', command: null, lastModel: HAIKU }, ALLOW),
  R('A40', 'ALLOW', 'toolName null with a python source write', { toolName: null, command: `python -c "open('tools/x.ps1','w')"`, lastModel: HAIKU }, ALLOW),
  R('A41', 'ALLOW', 'toolName numeric with a python source write', { toolName: 5, command: `python -c "open('tools/x.ps1','w')"`, lastModel: HAIKU }, ALLOW),

  // ---------------- FIXED-LIVE: lastModel unset; the guard reads the pro model from input.transcript_path ----------------
  // Was KNOWN-BUG when the hub never sent ctx.lastModel. Each row writes a real transcript tail with an opus row.
  R('K01', 'FIXED-LIVE', 'node tools/wkjs/parity.js --all, transcript tail opus, lastModel unset', transcriptCtx('K01', 'node tools/wkjs/parity.js --all', OPUS_MODEL), ALLOW),
  R('K02', 'FIXED-LIVE', 'node selftest path, transcript tail opus, lastModel unset', transcriptCtx('K02', 'node tools/wkjs/guards/pre/interpreter-write-freeze.selftest.js', OPUS_MODEL), ALLOW),
  R('K03', 'FIXED-LIVE', 'node grievance-replay, transcript tail opus, lastModel unset', transcriptCtx('K03', 'node tools/wkjs/qa/grievance-replay.js', OPUS_MODEL), ALLOW),
  R('K04', 'FIXED-LIVE', 'nodejs parity, transcript tail opus, lastModel unset', transcriptCtx('K04', 'nodejs tools/wkjs/parity.js --all', OPUS_MODEL), ALLOW),
  R('K05', 'FIXED-LIVE', 'node scripts/check.mjs, transcript tail opus, lastModel unset', transcriptCtx('K05', 'node scripts/check.mjs --all', OPUS_MODEL), ALLOW),

  // ---------------- H: same node commands, transcript tail haiku, lastModel unset -> not pro, refuse ----------------
  R('H01', 'DENY', 'node tools/wkjs/parity.js --all, transcript tail haiku, lastModel unset', transcriptCtx('H01', 'node tools/wkjs/parity.js --all', HAIKU_MODEL), DENY),
  R('H02', 'DENY', 'node selftest path, transcript tail haiku, lastModel unset', transcriptCtx('H02', 'node tools/wkjs/guards/pre/interpreter-write-freeze.selftest.js', HAIKU_MODEL), DENY),
  R('H03', 'DENY', 'node grievance-replay, transcript tail haiku, lastModel unset', transcriptCtx('H03', 'node tools/wkjs/qa/grievance-replay.js', HAIKU_MODEL), DENY),
  R('H04', 'DENY', 'nodejs parity, transcript tail haiku, lastModel unset', transcriptCtx('H04', 'nodejs tools/wkjs/parity.js --all', HAIKU_MODEL), DENY),
  R('H05', 'DENY', 'node scripts/check.mjs, transcript tail haiku, lastModel unset', transcriptCtx('H05', 'node scripts/check.mjs --all', HAIKU_MODEL), DENY),

  // ---------------- N: transcript path does not exist -> no pro model known -> refuse a node script, never throw ----------------
  R('N01', 'DENY', 'node script, transcript path does not exist (no pro model known), must not throw', { toolName: 'Bash', command: 'node tools/wkjs/parity.js --all', input: { transcript_path: path.join(TMP_DIR, 'no-such-transcript.jsonl') } }, DENY),

  // ---------------- S: last parent row is opus, agent_id names a haiku subagent -> subagent real model wins ----------------
  R('S01', 'SUBAGENT', 'node script, opus parent tail, agent_id names a haiku subagent', subagentCtx('node tools/wkjs/parity.js --all'), DENY),

  // ---------------- SPEC-GAP: owner spec lists these as frozen; the ps1 interpreter list does not ----------------
  C('G01', 'SPEC-GAP', 'pwsh -c writes a source file (pwsh not in interpreter list)', 'Bash', `pwsh -c "Set-Content -Path tools/x.ps1 -Value 'a'"`, HAIKU, DENY),
  C('G02', 'SPEC-GAP', 'bash -c redirect onto a source file', 'Bash', `bash -c "echo a > tools/x.ps1"`, HAIKU, DENY),
  C('G03', 'SPEC-GAP', 'bash heredoc writing a source file', 'Bash', "bash <<'EOF'\necho a > tools/x.ps1\nEOF", HAIKU, DENY),
  C('G04', 'SPEC-GAP', 'echo piped to tee onto a source file', 'Bash', 'echo a | tee tools/x.ps1', HAIKU, DENY),
  C('G05', 'SPEC-GAP', 'python print piped to tee onto a source file', 'Bash', `python -c "print(1)" | tee tools/x.ps1`, HAIKU, DENY),

  // ---------------- FINDING: refusal text names a .tmp/ sandbox as the remedy, but .py under .tmp is denied ----------------
  C('F01', 'FINDING', 'refusal remedy says write to .tmp/ sandbox; .py under .tmp is denied', 'Bash', `python -c "open('.tmp/campaign/x.py','w')"`, HAIKU, ALLOW),
];

function show(ctx) {
  if (typeof wkLap === 'function') wkLap('harsh: show');
  try {
    if (!ctx) return 'ctx=' + ctx;
    const c = ctx.command;
    const s = typeof c === 'string' ? c : Object.prototype.toString.call(c);
    return 'tool=' + ctx.toolName + ' model=' + ctx.lastModel + ' cmd=' + JSON.stringify(s.slice(0, 80)) +
      (s.length > 80 ? '...(' + s.length + ' chars)' : '');
  } catch (_) {
    return 'ctx=unprintable';
  }
}

let total = 0;
let passed = 0;
const failed = [];
const skipped = [];
let denyCount = 0;
let allowCount = 0;

function ok(name, cond, detail) {
  if (typeof wkLap === 'function') wkLap('harsh: ok');
  total++;
  if (cond) {
    passed++;
    console.log('PASS ' + name);
  } else {
    failed.push(name);
    console.log('FAIL ' + name + (detail !== undefined ? ' -- ' + detail : ''));
  }
}

function runCase(c) {
  if (typeof wkLap === 'function') wkLap('harsh: runCase');
  const label = c.id + ' [' + c.kind + '] ' + c.name;
  const why = skipReason(c);
  if (why) {
    skipped.push(label + ' -- ' + why);
    console.log('SKIPPED ' + label + ' -- ' + why);
    return;
  }
  if (c.expect === DENY) denyCount++; else allowCount++;
  let v;
  try {
    v = mod.check(c.ctx);
  } catch (e) {
    return ok(label, false, 'check() threw: ' + (e && e.message));
  }
  const got = v && v.verdict === 'deny' ? DENY : ALLOW;
  ok(label, got === c.expect, 'expected ' + c.expect + ' got ' + got + ' | ' + show(c.ctx));
}

function runUnitChecks() {
  if (typeof wkLap === 'function') wkLap('harsh: runUnitChecks');
  ok('U01 module exports check()', typeof mod.check === 'function');
  ok('U02 extractWriteTarget single-quoted python -c returns the target',
    mod.extractWriteTarget(`python -c 'open("out/a.txt","w")'`) === 'out/a.txt');
  ok('U03 extractWriteTarget shutil.copy returns null',
    mod.extractWriteTarget(`python -c "import shutil; shutil.copy('a','b')"`) === null);
  ok('U04 extractWriteTarget node concatenated writeFileSync returns null',
    mod.extractWriteTarget(`node -e "fs.writeFileSync(p+'x','1')"`) === null);
  ok('U05 testInterpreterWriteFreeze of empty and null is false',
    mod.testInterpreterWriteFreeze('') === false && mod.testInterpreterWriteFreeze(null) === false);
  ok('U06 testInterpreterWriteFreeze of a python script file is true',
    mod.testInterpreterWriteFreeze('python tools/build.py') === true);
  let text = '';
  try { text = mod.check({ toolName: 'Bash', command: 'python tools/build.py', lastModel: HAIKU }).text || ''; } catch (_) { text = ''; }
  ok('U07 deny text starts with the guard tag', text.indexOf('[interpreter-write-freeze]') === 0);
  ok('U08 deny text names harness-source-edit-requires-skill-lock', text.indexOf('harness-source-edit-requires-skill-lock') >= 0);
}

function cleanup() {
  if (typeof wkLap === 'function') wkLap('harsh: cleanup');
  try { fs.rmSync(TMP_DIR, { recursive: true, force: true }); } catch (_) { /* best effort */ }
}

runUnitChecks();
for (const c of CASES) runCase(c);
cleanup();

console.log('');
console.log('case-counts deny=' + denyCount + ' allow-direction=' + allowCount + ' total-cases=' + CASES.length);
console.log('skipped=' + skipped.length + (skipped.length ? ' :: ' + skipped.join(' | ') : ''));
console.log('failing-cases=' + failed.length + (failed.length ? ' :: ' + failed.join(' | ') : ''));
console.log('RESULT ' + passed + '/' + total);
process.exit(passed === total ? 0 : 1);
