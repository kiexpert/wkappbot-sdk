'use strict';
// interpreter-write-freeze.js -- JS port of the INTERPRETER-WRITE-FREEZE block in
//   tools/wkharness-claude-main-earlybudget.ps1
//   helpers:   lines 1250-1342 ($script:_interpreters, RunsScriptFile, ContainsFileWrite,
//              ExtractWriteTarget, IsStudyLocked, Test-InterpreterWriteFreeze)
//   call site: lines 1351-1362 (pro/non-pro formula, Bash/PowerShell only, fail-open)
// Regexes, exemptions and the refusal text are copied verbatim from the ps1.
// PowerShell -match is case-insensitive, so every ps1 pattern is ported with the JS i flag.
// Gates the Bash and PowerShell tools only. Pro models (ROOT, opus, human, gpt-5, ...) pass.
// Fail direction: any throw ALLOWS (the contract).
// Session model and ROOT-ness: the ps1 $lastModel (wkharness.ps1:753-758 for a subagent) is read from
//   the hook input, exactly as write-freeze.js does: transcript tail for the session model (write-freeze.js:66
//   transcriptModel), and the subagent's own agent-<id>.jsonl when agent_id is present (write-freeze.js:118
//   subagentModel, :101 modelFromSubagentLines, :198-202 the agent_id branch). Those helpers are not exported
//   by write-freeze.js, so they are mirrored here line for line rather than imported from a sibling guard.
const fs = require('fs');
const path = require('path');
let wkLap = function () {};
try { wkLap = require('../../contract').wkLap; } catch (_) { /* keep noop */ }

// ps1 line 1250: $script:_interpreters
const INTERPRETERS = ['python', 'python3', 'py', 'node', 'nodejs', 'ruby', 'perl', 'php'];

// ps1 lines 1255-1260: RunsScriptFile (applied to the lowercased command)
const SCRIPT_FILE_RES = [
  /python[0-3]?\s+(?!-)[^\s]+\.(?:py|pyw)/,
  /node(?:js)?\s+(?!-)[^\s]+\.(?:js|mjs)/,
  /ruby\s+(?!-)[^\s]+\.rb/,
  /perl\s+(?!-)[^\s]+\.pl/,
  /php\s+(?!-)[^\s]+\.php/,
  /(?:bash|sh)\s+(?!-)[^\s]+\.sh/,
];

// ps1 line 1266: ContainsFileWrite
const FILE_WRITE_RE = /open\s*\(|writefile|writealltext|file\.open|shutil\.copy|fs\.write/;

// ps1 line 1338: $_ifSrcExtRe
const SRC_EXT_RE = /\.(cs|csproj|sln|csx|ps1|psm1|psd1|py|pyw|ts|tsx|js|jsx|cpp|cc|cxx|c|hh|hpp|hxx|h|go|rs|java|kt|swift|mm|m|vb|fs|fsx|fsi|rb|php|sql|sh|bash|cmd|bat)$/i;

// ps1 line 1300: IsStudyLocked list (matched as "*pattern*" on the leaf name)
const STUDY_LOCKED = ['settings.json', 'CLAUDE.md', 'AGENTS.md', 'HANDOFF.md', 'wkharness', 'wkappbot'];

// ps1 line 1352: pro test on the call site (ROOT or the pro regex)
const PRO_INTERP_RE = /opus|human|gpt-5|gpt5|gemini.*\bpro\b|(^|[-_])o3|(^|[-_])o4|-pro$|-pro-/i;

// ps1 line 1356: refusal text, verbatim
const REFUSAL =
  '[interpreter-write-freeze] Non-pro interpreter execution may write to a source or study-locked file. Forbidden. ' +
  'Freeze applies to python -c, node -e, ruby, perl, php -r, bash -c, and sh -c that attempt a file write. ' +
  'If this is genuinely read-only, use the Read tool instead; if you need to write, use a pro model, or write only to a .tmp/ sandbox path. ' +
  '-> wkappbot skill read harness-source-edit-requires-skill-lock';

// ps1 lines 1269-1294: ExtractWriteTarget. Returns a path string, or null when unresolved.
function extractWriteTarget(command) {
  wkLap('interpreter-write-freeze: extractWriteTarget');
  const cmd = String(command);
  let m = /python[0-3]?\s+-c\s+"([^"]+)"/i.exec(cmd);
  if (m) {
    const code = m[1];
    if (/shutil\.copy/i.test(code)) return null;
    if (/open\s*\(\s*[a-z_]+\s*\+/i.test(code)) return null;
    if (/open\s*\(\s*f["']/i.test(code)) return null;
    let t = /open\s*\(\s*'([^']+)'/i.exec(code);
    if (t) return t[1];
    t = /open\s*\(\s*"([^"]+)"/i.exec(code);
    if (t) return t[1];
  }
  m = /python[0-3]?\s+-c\s+'([^']+)'/i.exec(cmd);
  if (m) {
    const code = m[1];
    if (/shutil\.copy/i.test(code)) return null;
    if (/open\s*\(\s*[a-z_]+\s*\+/i.test(code)) return null;
    if (/open\s*\(\s*f["']/i.test(code)) return null;
    let t = /open\s*\(\s*"([^"]+)"/i.exec(code);
    if (t) return t[1];
    t = /open\s*\(\s*'([^']+)'/i.exec(code);
    if (t) return t[1];
  }
  m = /node(?:js)?\s+-e\s+"([^"]+)"/i.exec(cmd);
  if (m) {
    const code = m[1];
    if (/writeFileSync\s*\(\s*[a-z_]+\s*\+/i.test(code)) return null;
    let t = /writeFileSync\s*\(\s*'([^']+)'/i.exec(code);
    if (t) return t[1];
    t = /writeFileSync\s*\(\s*"([^"]+)"/i.exec(code);
    if (t) return t[1];
  }
  return null;
}

// ps1 lines 1296-1305: IsStudyLocked (leaf name, -like "*pattern*", case-insensitive)
function isStudyLocked(p) {
  wkLap('interpreter-write-freeze: isStudyLocked');
  if (!p) return false;
  const leaf = String(p).split(/[\\/]/).pop().toLowerCase();
  return STUDY_LOCKED.some((pat) => leaf.indexOf(pat.toLowerCase()) >= 0);
}

// s1201c: a script-file run with no inline file write is read-only. It is refused only when a shell
// redirect (> or >>), a tee, or an output-path flag (--out / --output / -o) names a source or
// study-locked target; an unresolved target (a $variable, a backtick, an empty path) is refused.
function destIsSourceOrLocked(raw) {
  wkLap('interpreter-write-freeze: destIsSourceOrLocked');
  const t = String(raw).replace(/^["']|["']$/g, '');
  if (!t || /[$`]/.test(t)) return true;
  if (SRC_EXT_RE.test(t) || isStudyLocked(t)) return true;
  return /(^|[\\/])(tools|bin)[\\/]/i.test(t);
}

function scriptRunWritesSource(command) {
  wkLap('interpreter-write-freeze: scriptRunWritesSource');
  const cmd = String(command);
  const dests = [];
  const pats = [
    /(?:^|[^>&])>>?(?!&)\s*("[^"]*"|'[^']*'|[^\s|&;<>]*)/g,
    /\btee\s+(?:-a\s+)?("[^"]*"|'[^']*'|[^\s|&;<>]+)/gi,
    /(?:^|\s)(?:--out(?:put)?(?:=|\s+)|-o\s+)("[^"]*"|'[^']*'|[^\s|&;<>]+)/g,
  ];
  for (const re of pats) {
    let m;
    while ((m = re.exec(cmd)) !== null) dests.push(m[1]);
  }
  return dests.some(destIsSourceOrLocked);
}

// ps1 lines 1317-1342: Test-InterpreterWriteFreeze. True = the command is refused.
function testInterpreterWriteFreeze(command) {
  wkLap('interpreter-write-freeze: testInterpreterWriteFreeze');
  if (command === null || command === undefined || !String(command).trim()) return false;
  const lower = String(command).toLowerCase();

  let runsInterpreter = false;
  for (const interp of INTERPRETERS) {
    const re = new RegExp('(?<![a-z0-9_-])' + interp + '(?![a-z0-9_-])');
    if (re.test(lower)) { runsInterpreter = true; break; }
  }
  if (!runsInterpreter) return false;

  if (SCRIPT_FILE_RES.some((re) => re.test(lower))) {               // ps1 line 1332: RunsScriptFile
    if (FILE_WRITE_RE.test(lower)) return true;                     // an inline write rides along: refuse
    return scriptRunWritesSource(command);                          // s1201c: read-only unless it writes a source
  }
  if (!FILE_WRITE_RE.test(lower)) return false;                     // ps1 line 1333
  const target = extractWriteTarget(command);
  if (!target) return true;                                         // ps1 line 1336: unresolved = refuse
  if (SRC_EXT_RE.test(target)) return true;                         // ps1 line 1339
  if (isStudyLocked(target)) return true;                           // ps1 line 1340
  return false;
}

// Newest assistant row message.model, read from the transcript tail (bounded 256 KB read).
// Mirrors write-freeze.js:66 transcriptModel.
function transcriptTailModel(p) {
  wkLap('interpreter-write-freeze: transcriptTailModel');
  if (!p) return '';
  let fd = null;
  try {
    fd = fs.openSync(p, 'r');
    const size = fs.fstatSync(fd).size;
    const len = Math.min(size, 262144);
    const buf = Buffer.alloc(len);
    fs.readSync(fd, buf, 0, len, size - len);
    const lines = buf.toString('utf8').split('\n');
    for (let i = lines.length - 1; i >= 0; i--) {
      const ln = lines[i].trim();
      if (!ln || ln.indexOf('"assistant"') < 0) continue;
      try {
        const o = JSON.parse(ln);
        const m = o && o.message && o.message.model;
        if (o.type === 'assistant' && typeof m === 'string' && m) return m;
      } catch (_) { /* skip a partial first line */ }
    }
  } catch (_) {
    return '';
  } finally {
    if (fd !== null) { try { fs.closeSync(fd); } catch (_) { /* ignore */ } }
  }
  return '';
}

// First isSidechain assistant row inside the first 40 lines of a subagent transcript.
// Mirrors write-freeze.js modelFromSubagentLines.
function modelFromSubagentLines(lines) {
  wkLap('interpreter-write-freeze: modelFromSubagentLines');
  const n = Math.min(lines.length, 40);
  for (let i = 0; i < n; i++) {
    const ln = String(lines[i]).trim();
    if (!ln) continue;
    try {
      const o = JSON.parse(ln);
      const m = o && o.message && o.message.model;
      if (m && o.isSidechain === true) return String(m);
    } catch (_) { /* skip a bad line */ }
  }
  return '';
}

// Real model of a subagent: agent-<id>.jsonl beside the parent transcript.
// Mirrors write-freeze.js:118 subagentModel.
function subagentRealModel(transcriptPath, agentId) {
  wkLap('interpreter-write-freeze: subagentRealModel');
  if (!agentId || !transcriptPath) return '';
  try {
    const tp = String(transcriptPath);
    const jsonl = /[\\/]subagents[\\/]agent-[^\\/]+\.jsonl$/i.test(tp)
      ? tp
      : path.join(tp.replace(/\.jsonl$/, ''), 'subagents', 'agent-' + agentId + '.jsonl');
    if (!fs.existsSync(jsonl)) return '';
    return modelFromSubagentLines(fs.readFileSync(jsonl, 'utf8').split(/\r?\n/).slice(0, 40));
  } catch (_) {
    return '';
  }
}

// The ps1 $lastModel for this call: the session transcript tail, replaced by the subagent's own
// model when agent_id is present (write-freeze.js:198-202, wkharness.ps1:753-758).
function resolveSessionModel(input) {
  wkLap('interpreter-write-freeze: resolveSessionModel');
  if (!input || typeof input !== 'object') return '';
  let lm = transcriptTailModel(input.transcript_path);
  if (input.agent_id) {
    const real = subagentRealModel(input.transcript_path, String(input.agent_id));
    if (real) lm = real;
  }
  return lm;
}

// ps1 lines 1351-1362: call site. Returns REFUSAL or ''.
function decide(toolName, command, lastModel) {
  wkLap('interpreter-write-freeze: decide');
  if (!/^(Bash|PowerShell)$/i.test(String(toolName || ''))) return '';
  if (!command) return '';
  const lm = String(lastModel || '');
  const pro = lm.toLowerCase() === 'root' || PRO_INTERP_RE.test(lm);
  if (pro) return '';
  return testInterpreterWriteFreeze(command) ? REFUSAL : '';
}

module.exports = {
  name: 'interpreter-write-freeze',
  event: 'pre',
  tag: 'interpreter-write-freeze',
  order: 30,
  decide,
  extractWriteTarget,
  testInterpreterWriteFreeze,
  resolveSessionModel,
  check(ctx) {
    wkLap('interpreter-write-freeze: check');
    try {
      const toolName = (ctx && ctx.toolName) || '';
      if (!/^(Bash|PowerShell)$/i.test(String(toolName))) return { verdict: 'allow' };
      // An explicit lastModel (parity or test caller) wins; the live hook has none, so the model is read from the input.
      // Parity rows carry the model in caseState.lastModel, as write-freeze.js reads it.
      const stModel = ctx && ctx.parity && ctx.caseState && typeof ctx.caseState.lastModel === 'string' ? ctx.caseState.lastModel : '';
      const lastModel = typeof ctx.lastModel === 'string' && ctx.lastModel
        ? ctx.lastModel
        : (stModel || resolveSessionModel(ctx.input));
      const text = decide(toolName, (ctx && ctx.command) || '', lastModel);
      if (text) return { verdict: 'deny', text };
      return { verdict: 'allow' };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
};
