'use strict';
// tools/wkjs/guards/pre/write-path.js -- JS twins of nine PS1-only PreToolUse write-path refusals (census 1201c rows
// 17, 31-34, 38-42). Each guard is one object shaped like agent-leak-guard.js: { name, event, tag, order, check }.
// Mode is SHADOW in the registry: this module never runs as the live verdict until a parity log proves it.
//
// SOURCES (ps1 line numbers as read 2026-12-01):
//   edit-bg-guard          tools/wkharness-guards-write.ps1:133-140
//   root-wkedit-only       tools/wkharness-guards-write.ps1:216-221 (inside the paid-tier pace block, line 201)
//   cp949                  tools/wkharness-guards-write.ps1:297-305
//   wk-only-gate           tools/wkharness-guards-shell-cluster-3.ps1:140-160 (Bash) and
//                          tools/wkharness-guards-write.ps1:307-330 (Edit/Write)
//   study-lock-integrity   tools/wkharness-guards.ps1:23-37
//   delete-step-verify     tools/wkharness-guards.ps1:313-315
//   harness-sandbox        tools/wkharness-guards.ps1:457-464 (TIER1) and :579-583; predicates in
//                          tools/wkharness-common-session.ps1:114-153
//   knowledge-op           tools/wkharness-guards.ps1:549-552, classifier reused from heart-v2/knowledge.js
//   claude-md-opus-autoroute  tools/wkharness-guards-write.ps1:163-186 (the write path only)
//
// REUSED HELPERS: heart-v2/knowledge.js getWkKnowledgeOpVerdict (knowledge-op); study-lock/rules.js aggregate and
// isSourcePath (root-wkedit-only). No logic is copied from them.
//
// GAPS (named, never silently dropped). Each one is state the JS side cannot read, so it is injected through ctx:
//   - edit-bg-guard: ctx.isBg is the tool's background flag. Live wiring must supply it.
//   - root-wkedit-only: ctx.isPaidTier, ctx.isSubagent, ctx.wkappbotOnPath. The aggregate runs repo scope only
//     (includeGlobal false); the ps1 aggregator's scope is not verified. The refusal text carries the ps1 expansion
//     of $script:isSubagent, which is always False on the refusal path, so the text reads "detected via False".
//   - cp949: the ps1 uses Windows CP949 GetBytes. Node has no CP949 encoder, so the encodable set is built from
//     TextDecoder('euc-kr'), which WHATWG defines as windows-949. A code point is encodable when a single byte or a
//     lead/trail pair decodes to exactly that code point. The ps1 text interpolates $filePath, reproduced here.
//   - wk-only-gate: the shell-cluster-3 entry gate (ps1 lines 1-100: tier exemptions and the pace load) is NOT ported.
//     ctx.pace must carry { exceeded, sonnetHogging, hard95 } already computed by the runner. The Bash branch ports
//     only the hard95 arm: the ps1 wraps the 95 block and the over-target text at shell-cluster-3.ps1:157 in the same
//     if ($wkOnlyHard95) snippet, so that text is unreachable as written and is not ported. The Edit arm skips
//     sonnetHogging because that branch prints the sonnet-solo-run tag, which is another census row.
//   - study-lock-integrity: the flag path defaults to ~/.claude/wkharness/study-lock-broken.flag (ctx.studyLockBrokenFlag
//     overrides it). The source-extension regex is the literal fallback from the ps1, not the hoisted
//     $script:WkSourceFileExtRegex, so a drifted hoisted copy would not be seen here.
//   - delete-step-verify: the sibling check reads skill stores and scores, which the JS side does not port. Live wiring
//     must inject ctx.deleteStepSibling(cmd) returning null (not a delete-step), { found, candidates }. When it is absent
//     this guard allows, and that gap is named here.
//   - harness-sandbox: the cheap-tier test reads ctx.model (haiku|flash|codex-mini|gpt-mini), the same regex as
//     Test-WkIsCheapAgentSession. The ps1 reads the committer model live.
//   - claude-md-opus-autoroute: ctx.isHaikuSession, ctx.isSonnetSession and ctx.autorouteMode ('active' or 'shadow',
//     default shadow) replace the ps1 env reads. The env reads are not ported: WKHARNESS_SELFTEST=1 silences the
//     ps1 guard, a caller-settable backdoor the reflex says to delete, so this twin is stricter there.
//     The ps1 active branch (guards-write.ps1:183) sits inside a try whose bare catch (line 185) may swallow the Block
//     throw, so live parity must be checked before any active mode. The active-mode Start-Process handoff (line 182)
//     and the review spawn (line 194) are side effects and are NOT ported. The shell-cluster-1.ps1:58-66 wkedit branch
//     (a synchronous wkopus call that prints its own tag) is NOT ported.
//
// NOT PORTED (census rows owned elsewhere): sonnet-solo-run (guards-write.ps1:325, 290), harness:study-lock
// (guards.ps1:471,600,625; the study-lock.js module covers the tag).

let wkLap;
try { ({ wkLap } = require('../../contract')); } catch (e1) {
  try { ({ wkLap } = require(require('path').join(__dirname, '..', '..', 'contract'))); } catch (e2) {
    wkLap = function noopLap() {};
  }
}

const fs = require('fs');
const os = require('os');
const path = require('path');
const { getWkKnowledgeOpVerdict } = require('./heart-v2/knowledge');
const rules = require('./study-lock/rules');

const EDIT_TOOLS = ['Edit', 'Write', 'Update', 'replace_file_content', 'write_to_file', 'multi_replace_file_content'];
const HARNESS_TOOLS = ['Edit', 'Write', 'Update', 'replace', 'write_file', 'write_to_file', 'replace_file_content', 'multi_replace_file_content'];
const INTEGRITY_TOOLS = ['Edit', 'Write', 'Update', 'replace', 'write_file'];
const SHELL_TOOLS = ['Bash', 'PowerShell', 'shell_command'];

// ps1 -in is case-insensitive, so the tool comparison is too.
function inList(list, tool) {
  wkLap('write-path: inList');
  const t = String(tool || '').toLowerCase();
  return list.some((x) => x.toLowerCase() === t);
}

function normPath(p) {
  wkLap('write-path: normPath');
  return String(p || '').replace(/\\/g, '/');
}

// ---- edit-bg-guard (guards-write.ps1:133-140) ----
const MSG_EDIT_BG_SHELL = '[edit-bg-guard] BLOCKED: wkedit must not run in background -- file edits must be sequential.  -> wkappbot skill read harness-edit-bg-guard';
const MSG_EDIT_BG_EDIT = '[edit-bg-guard] BLOCKED: Edit/Write/Update must not run in background -- always sequential.  -> wkappbot skill read harness-edit-bg-guard';

function editBgRefusal(ctx) {
  wkLap('write-path: editBgRefusal');
  if (!ctx.isBg) return '';
  const cmd = String(ctx.command || '');
  if (inList(SHELL_TOOLS, ctx.toolName) && !/^\s*(wkclaude|wkcodex|codex)\b/i.test(cmd) && /(^|[|&;\n\s])wkedit\.(sh|exe|cmd)/i.test(cmd)) return MSG_EDIT_BG_SHELL;
  if (inList(EDIT_TOOLS, ctx.toolName)) return MSG_EDIT_BG_EDIT;
  return '';
}

// ---- root-wkedit-only (guards-write.ps1:216-221) ----
const MSG_ROOT_WKEDIT = "[root-wkedit-only] Edit SOURCE via wkedit (pace-exempt). EXISTING file: wkappbot file edit <old> <new> <path> . MULTILINE, one call and no temp files: wkappbot.exe file edit --old-string @'<NL>OLD LINES<NL>'@ --text @'<NL>NEW LINES<NL>'@ --path <path> (PowerShell here-strings; name wkappbot.exe because the wkappbot.cmd shim cuts arguments at the first newline). NEW file: wkappbot file write <path> --file <srcfile> (file edit CANNOT create -- naming only 'file edit' here previously left a create with no legal path at all, and two agents correctly concluded none existed, 2026-07-27). The Edit/Write tool is blocked for source -- it is the fallback only when wkedit is broken. NOTE 2026-08-02: a genuine SUBAGENT (native Agent-tool child, detected via False isSubagent) is now correctly EXEMPT from this specific guard, so it can use the Write/Edit tool directly on files a skill-lock rule matches -- e.g. a .tmp/ sandbox file registered under a wksplit-lock glob. This was previously BROKEN (the detector was a hardcoded tautology, fixed same day) and blocked every subagent unconditionally; see wkharness-guards-howto. A subagent still cannot write CANONICAL source -- that is emergency-write-freeze's job, a separate guard, unaffected by this fix. NOTE 2026-08-01, measured: neither the file-write subcommand nor git mv creates a MISSING PARENT DIRECTORY, so promoting into a NEW folder needs a bare mkdir first -- and the folder-named-after-parent placement rule makes a new folder the normal case, not the exception. -> wkappbot skill read wkedit";

function rootWkeditRefusal(ctx) {
  wkLap('write-path: rootWkeditRefusal');
  if (!ctx.isPaidTier) return '';
  if (!inList(EDIT_TOOLS, ctx.toolName) || !ctx.filePath) return '';
  if (ctx.isSubagent) return '';
  if (/\.md$/i.test(String(ctx.filePath))) return '';
  if (!ctx.wkappbotOnPath) return '';
  const agg = rules.aggregate({ target: ctx.filePath, repoRoot: ctx.repoRoot || process.cwd(), scores: new Map(), includeGlobal: false });
  return agg.hasExplicit ? MSG_ROOT_WKEDIT : '';
}

// ---- cp949 (guards-write.ps1:297-305) ----
let CP949_SET = null;
function cp949Set() {
  wkLap('write-path: cp949Set');
  if (CP949_SET) return CP949_SET;
  const dec = new TextDecoder('euc-kr');
  const set = new Set();
  const add = (bytes) => {
    const cps = Array.from(dec.decode(Uint8Array.from(bytes)));
    if (cps.length === 1 && cps[0].codePointAt(0) !== 0xfffd) set.add(cps[0].codePointAt(0));
  };
  for (let b = 0; b < 0x80; b++) add([b]);
  for (let lead = 0x81; lead <= 0xfe; lead++) for (let trail = 0x41; trail <= 0xfe; trail++) add([lead, trail]);
  CP949_SET = set;
  return set;
}

function cp949Refusal(ctx) {
  wkLap('write-path: cp949Refusal');
  if (String(ctx.toolName || '').toLowerCase() !== 'write') return '';
  const content = String(ctx.content || '');
  if (!content) return '';
  const set = cp949Set();
  for (const ch of content) {
    const cp = ch.codePointAt(0);
    if (cp >= 0x80 && !set.has(cp)) return `[cp949] non-CP949 chars in ${ctx.filePath || ''}. TRY: ASCII or Hangul only  -> wkappbot skill read harness-cp949-guard`;
  }
  return '';
}

// ---- wk-only-gate (shell-cluster-3.ps1:140-160 and guards-write.ps1:307-330) ----
const MSG_WK95 = '[wk-only-gate] At 95%+ budget; wk-tools only. TRY: Agent.cmd --model haiku "<task>". -> wkappbot skill read wkharness-wk-only-gate';
const MSG_SOLO_EDIT = '[sonnet-solo-run] Sonnet usage pace exceeds its fair-share target (running solo vs other tiers). TRY: Agent.cmd --model haiku -> wkappbot skill read harness-wk-only-gate'; const MSG_WK_EDIT = '[wk-only-gate] over target. TRY: Agent.cmd --model haiku  -> wkappbot skill read harness-wk-only-gate';
const RE_ALLOW_WK = /^\s*((?:\.[\/])?wk[-\w]+|git|gh|Agent\.cmd|codex)\b/i;
const RE_ALLOW_WKTEST = /wkharness[\w-]*\.ps1\b.+-(?:Test|Status)\b/i;
const RE_ALLOW_STOPLINT = /^\s*pwsh\s+-NoProfile\s+-File\s+[^\s;&|<>`$]*[\/\\]wkharness-claude-stop[\/\\]wk-stop-lint\.ps1(?:\s+-(?:DraftFile|SessionId)\s+[^\s;&|<>`$]+)*\s*$/i;
const RE_CD_ONLY = /^\s*cd\s+([^\s;&|<>`$]+)\s*$/;

function isGitRoot(dir) {
  wkLap('write-path: isGitRoot');
  try { return fs.existsSync(path.join(dir, '.git')); } catch (e) { return false; }
}

function allowed95(stripped) {
  wkLap('write-path: allowed95');
  return RE_ALLOW_WK.test(stripped) || RE_ALLOW_WKTEST.test(stripped) || RE_ALLOW_STOPLINT.test(stripped);
}

function wkOnlyRefusal(ctx) {
  wkLap('write-path: wkOnlyRefusal');
  const pace = ctx.pace || {};
  if (inList(SHELL_TOOLS, ctx.toolName)) {
    if (!pace.hard95) return '';
    const cmd = String(ctx.command || '');
    const stripped = cmd.split('\n').filter((l) => !l.trimStart().startsWith('#')).join(' ').trim();
    if (allowed95(stripped)) return '';
    const cd = stripped.match(RE_CD_ONLY);
    const probe = ctx.isGitRoot || isGitRoot;
    if (cd && probe(cd[1])) return '';
    return MSG_WK95;
  }
  if (!inList(EDIT_TOOLS, ctx.toolName) || !ctx.filePath) return '';
  if (/\.md$/i.test(String(ctx.filePath))) return '';
  if (/\/skills\/|\/\.agents\/skills\//i.test(normPath(ctx.filePath))) return '';
  if (ctx.isHaikuSession) return '';
  if (pace.sonnetHogging) return MSG_SOLO_EDIT;
  return (pace.exceeded || pace.totalExceeded || pace.sonnetExceeded || pace.monthlyExceeded) ? MSG_WK_EDIT : '';
}

// ---- study-lock-integrity (guards.ps1:23-37) ----
const MSG_INTEGRITY = '[study-lock-integrity] the core gate is broken -- editing forbidden until repaired (run wkdoctor)';
const RE_SRC_EXT = /\.(?:py|ps1|psm1|psd1|cs|csproj|cpp|cc|cxx|c|h|hpp|hxx|ts|tsx|js|jsx|kt|swift|m|mm|go|rs|java|rb|php|sql|sh)$/i;
const RE_HARNESS_SRC = /[\/\\]wkappbot-kih[\/\\]tools[\/\\][^\/\\]*\.ps1$|[\/\\]wkappbot\.hq[\/\\]doctor[\/\\][^\/\\]*\.ps1$/i;

function integrityFlag(ctx) {
  wkLap('write-path: integrityFlag');
  if (typeof ctx.studyLockBrokenFlag === 'boolean') return ctx.studyLockBrokenFlag;
  try { return fs.existsSync(path.join(os.homedir(), '.claude', 'wkharness', 'study-lock-broken.flag')); } catch (e) { return false; }
}

function integrityRefusal(ctx) {
  wkLap('write-path: integrityRefusal');
  if (!integrityFlag(ctx)) return '';
  if (!inList(INTEGRITY_TOOLS, ctx.toolName) || !ctx.filePath) return '';
  const fp = String(ctx.filePath);
  if (RE_SRC_EXT.test(fp) || RE_HARNESS_SRC.test(normPath(fp))) return MSG_INTEGRITY;
  return '';
}

// ---- delete-step-verify (guards.ps1:313-315) ----
function deleteStepRefusal(ctx) {
  wkLap('write-path: deleteStepRefusal');
  if (typeof ctx.deleteStepSibling !== 'function') return '';   // NAMED GAP: live wiring injects the sibling check
  const cmd = String(ctx.command || '');
  if (!cmd) return '';
  const r = ctx.deleteStepSibling(cmd);
  if (!r || r.found) return '';
  const cands = Array.isArray(r.candidates) ? r.candidates : [];
  return `[delete-step-verify] BLOCKED: this step's content was not found in any sibling tier (${cands.join(', ')}). Deleting it would destroy knowledge with no surviving copy. MOVE IT FIRST: wkappbot skill edit <id> --find <a verbatim fragment of the step> --move-to <id>-ref (the step lands in the ref tier and the core score rises), or leave it in the ref; never retry the bare delete-step, and prefer --find over step numbers because the printed numbers are off by one when a hidden DEV step exists. Spec: wkappbot skill read harness-skill-delete-guard`;
}

// ---- harness-sandbox (guards.ps1:457-464, :579-583; predicates common-session.ps1:114-153) ----
const MSG_SANDBOX = "[harness-sandbox] SANDBOX WORK GRANTED: Create/edit a scratch copy with a sandbox suffix like -proto, -probe, -<yourmodel> (haiku/sonnet/opus/codex), or -<yourfamily> (claude/openai/codex) -- e.g., 'wkharness-guards-proto.ps1' or 'wkharness-guards-haiku.ps1'. Do your full work there; ROOT will review and promote. Canonical harness edits require ROOT session only.";
const RE_HARNESS_SRC_TIER1 = /(wkhippo|wkpace|wkagent-name|session-find|wk-keyword-builder|wk-translate|wk-memory-index|wkcodex)\.ps1$|[\/\\](?:wkappbot-kih[\/\\]tools|bin[\/\\]wkappbot\.hq[\/\\]doctor)[\/\\][^\/\\]*\.ps1$/i;
const RE_CHEAP = /haiku|flash|codex-mini|gpt-mini/i;

function sandboxed(fp) {
  wkLap('write-path: sandboxed');
  const norm = normPath(fp);
  const leaf = path.basename(norm, path.extname(norm));
  return /-(?:proto|probe|[a-z][a-z0-9]*)$/i.test(leaf) && !/^(wkharness-guards|wkharness-common|wkharness-post|wkharness|wkharness-status)$/i.test(leaf);
}

function sandboxRefusal(ctx) {
  wkLap('write-path: sandboxRefusal');
  if (!inList(HARNESS_TOOLS, ctx.toolName) || !ctx.filePath) return '';
  if (!RE_HARNESS_SRC_TIER1.test(String(ctx.filePath))) return '';
  if (!RE_CHEAP.test(String(ctx.model || ''))) return '';
  return sandboxed(String(ctx.filePath)) ? '' : MSG_SANDBOX;
}

// ---- knowledge-op (guards.ps1:549-552; verdict from heart-v2/knowledge.js) ----
const MSG_KNOWLEDGE = "[knowledge-op] do NOT mix a knowledge command with normal commands -- run the CLEAN canonical skill line ALONE, or chain ONLY with other 'wkappbot skill' ops (multi-skill chains are fine and save tokens). No pipe, no >redirect, no command-substitution/backtick/variable, no absolute path, no .exe/.cmd extension; stderr (2> / 2>&1) is fine. Mixing a normal command into a skill chain is blocked for your education. See: wkappbot skill read wk-tool-first-use-skill-nudge";

function knowledgeOpRefusal(ctx) {
  wkLap('write-path: knowledgeOpRefusal');
  return getWkKnowledgeOpVerdict(ctx.toolName, ctx.command, ctx.filePath) === 'block' ? MSG_KNOWLEDGE : '';
}

// ---- claude-md-opus-autoroute, write path (guards-write.ps1:163-186) ----
const MSG_AUTOROUTE = '[claude-md-opus-autoroute] HANDED OFF to Opus. change saved in background.  -> wkappbot skill read wkharness-guards';

function autorouteRefusal(ctx) {
  wkLap('write-path: autorouteRefusal');
  if (!inList(EDIT_TOOLS, ctx.toolName) || !ctx.filePath) return '';
  if (!/(^|\/)CLAUDE\.md$/i.test(normPath(ctx.filePath))) return '';
  if (!(ctx.isHaikuSession || ctx.isSonnetSession)) return '';
  if (ctx.autorouteMode !== 'active') return '';   // shadow: the ps1 only appends a log line here
  return MSG_AUTOROUTE;
}

function guard(name, tag, order, refusal) {
  wkLap('write-path: guard');
  return {
    name,
    event: 'pre',
    tag,
    order,
    refusal,
    check(ctx) {
      wkLap('write-path: check');
      try {
        const text = refusal(ctx);
        return text ? { verdict: 'deny', text } : { verdict: 'allow' };
      } catch (e) {
        return { verdict: 'allow' };   // fail-open: a thrown error never refuses
      }
    },
  };
}

module.exports = {
  editBgGuard: guard('edit-bg-guard', 'edit-bg-guard', 10.0, editBgRefusal),
  rootWkeditOnly: guard('root-wkedit-only', 'root-wkedit-only', 10.1, rootWkeditRefusal),
  cp949: guard('cp949', 'cp949', 10.2, cp949Refusal),
  wkOnlyGate: guard('wk-only-gate', 'wk-only-gate', 10.3, wkOnlyRefusal),
  studyLockIntegrity: guard('study-lock-integrity', 'study-lock-integrity', 10.4, integrityRefusal),
  deleteStepVerify: guard('delete-step-verify', 'delete-step-verify', 10.5, deleteStepRefusal),
  harnessSandbox: guard('harness-sandbox', 'harness-sandbox', 10.6, sandboxRefusal),
  knowledgeOp: guard('knowledge-op', 'knowledge-op', 10.7, knowledgeOpRefusal),
  claudeMdOpusAutoroute: guard('claude-md-opus-autoroute', 'claude-md-opus-autoroute', 10.8, autorouteRefusal),
};
