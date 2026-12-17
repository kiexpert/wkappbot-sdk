'use strict';
// wk-tool.js -- JS port of the [wk-tool] first-use skill nudge (PreToolUse).
// Source of truth: handover/port-specs/port-spec-wktool-noise.md section 1, read from
// tools/wkharness-guards.ps1 L129-134, tools/wkharness-common-nudge.ps1 L20-161 (ps1 line numbers
// quoted in the comments below). Refuses the FIRST use of a wk* tool in a session until its skill
// has been read. Fail-open on any error. Pure: no git spawn, no filesystem access of its own.
const path = require('path');

let wkLap = function () {};
try {
  ({ wkLap } = require('../../contract'));
} catch (_) {
  try {
    ({ wkLap } = require(path.join(__dirname, '..', '..', 'contract')));
  } catch (_e) {
    wkLap = function () {};
  }
}

// Injected ctx fields (every spec UNKNOWN and every host-side lookup is supplied by the caller):
//   toolName        string   tool name (wkharness.ps1:551). Only Bash, PowerShell, shell_command pass G1.
//   command         string   the shell command (wkharness.ps1:555).
//   sessionId       string   current session id (wkharness.ps1:552, fallback 439). Used for marker validity.
//   repoRoot        string   repo root. REPLACES `git rev-parse --show-toplevel` (nudge.ps1:103), which
//                            spawned git on every eligible call. Empty string = no lookups possible.
//   listDir         fn(absDir) -> string[]  directory listing used for skill and bin lookups
//                            (nudge.ps1:105-106, 115-123, 129-137). Must return [] on error. The caller
//                            backs it with fs; the module never touches fs itself.
//   sessionSkillReadIds  string[]  skill ids read this session. UNKNOWN in spec: the JSONL parse beyond
//                            skillscore.ps1:213 was not read, so the caller supplies the result.
//   markers         object   {key: sessionId} carried by claude_wktool_nudge_<key>.json (nudge.ps1:84).
//                            UNKNOWN in spec: the per-repo TEMP redirect (utils.ps1:89) was not verified,
//                            so the caller resolves the file and passes its sessionId.
//   shellSegments   fn(command) -> string[]  optional. UNKNOWN in spec: the Get-WkShellSegments body
//                            (used by Get-wkharnessFirstToken, utils.ps1:199-214) was not read. When
//                            absent, defaultSegments below is used.

// Key -> skill id map (nudge.ps1:2-17), with the two DEAD rows dropped:
//   `agy`    -> dead: G3 (key must start with `wk`) returns first for the bare key `agy`.
//   `wkcodex` -> dead: G4 (launcher regex) exempts `wkcodex` before the map is read.
// Spec note (1c) also says the `wkagy` row is unreachable in practice (G4 exempts it). It is KEPT here
// because the brief drops exactly two rows. ROOT to decide whether to drop it too.
// Values marked TRUNCATED-IN-READ in the spec (wkhippo, wkdoctor, wkjobs, wktasklist, wkagy) show only
// the visible id; a trailing part of the value may have been elided by the reader. Verify before wiring.
const WK_MAP = {
  wkhippo: 'hippocampus-living-memory-howto',
  wkedit: 'wkedit',
  wkdoctor: 'wkdoctor-system-physician',
  wkjobs: 'wkjobs-ai-process-monitor',
  wkdr: 'wkdr-emergency-doctor',
  wkagy: 'antigravity-cli-agy-integration-guide',
  wktasklist: 'wktasklist-intelligent-management',
  'wkcdp-mon': 'wkcdp-mon',
  wkfind: 'wkfind',
  wkask: 'wktool-pattern',
  wkcdp: 'wktool-pattern',
  wkpace: 'harness-pace-guard',
};

// G4 (nudge.ps1:58): delegation launchers, exempt.
const LAUNCHER_RE = /^wk(?:codex|claude|gpt|opus|sonnet|haiku|gemini|agy|groq|cerebras)(?:\.(?:sh|cmd|ps1|exe))?$/i;
// G5 (nudge.ps1:67): wkhippo, exempt.
const HIPPO_RE = /^wkhippo(?:\.(?:sh|cmd|ps1|exe))?$/i;
const FORM_EXTS = ['.ps1', '.cmd', '.sh', '.exe']; // nudge.ps1:129-137 form order
const BLOCK_TAIL = '  -> wkappbot skill read wk-tool-first-use-skill-nudge';

function esc(s) {
  wkLap('wk-tool: esc');
  return String(s).replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

function defaultSegments(command) {
  wkLap('wk-tool: defaultSegments');
  // UNKNOWN in spec (Get-WkShellSegments body not read). Assumed split on && || ; | and newline.
  return String(command || '').split(/&&|\|\||;|\||\r?\n/);
}

// Get-wkharnessFirstToken (utils.ps1:199-214), steps as stated in spec 1b.
function firstToken(command, segFn) {
  wkLap('wk-tool: firstToken');
  const segs = segFn(command);
  let seg = String(segs[0] || '');
  // strip leading KEY=val env assigns
  seg = seg.replace(/^(?:\s*[A-Za-z_][A-Za-z0-9_]*=\S*)+\s*/, '');
  // strip a leading "& "
  seg = seg.replace(/^&\s+/, '');
  const tok = seg.trim().split(/\s+/)[0] || '';
  let key = tok.replace(/["']/g, '');
  // drop directory prefix
  key = key.replace(/^.*[\\/]/, '');
  // strip .ps1|.cmd|.sh|.exe, lower-case
  key = key.replace(/\.(?:ps1|cmd|sh|exe)$/i, '').toLowerCase();
  return key;
}

// G2 helper: Test-WkSimpleGetContentRead (nudge.ps1:42-50). Returns the path of a simple
// Get-Content or `wkappbot file read` command, or null. UNKNOWN in spec: the tail past nudge.ps1:439
// was not read, so the full-line anchor below is an assumption about the accepted shapes.
function simpleReadPath(command) {
  wkLap('wk-tool: simpleReadPath');
  const m = /^\s*(?:Get-Content|wkappbot\s+file\s+read)\s+["']?([^"'\s]+)["']?\s*$/i.exec(String(command || ''));
  return m ? m[1] : null;
}

function skillExists(ctx, skillId) {
  wkLap('wk-tool: skillExists');
  if (!ctx.repoRoot || !skillId) return false;
  const list = (dir) => {
    try {
      return ctx.listDir(dir) || [];
    } catch (_) {
      return [];
    }
  };
  // nudge.ps1:105-106 and 115-123: two skill roots. Match `<id>.skill.json` directly,
  // or `SKILL.md` inside a directory named `<id>` (spec 1b wording; the exact nesting is assumed).
  const roots = [path.join(ctx.repoRoot, 'skills'), path.join(ctx.repoRoot, 'bin', 'wkappbot.hq', 'skills')];
  for (const base of roots) {
    if (list(base).includes(skillId + '.skill.json')) return true;
    if (list(path.join(base, skillId)).includes('SKILL.md')) return true;
  }
  return false;
}

// nudge.ps1:129-137: callable forms of the key from <repo>/bin, in extension order.
function formsFor(ctx, key) {
  wkLap('wk-tool: formsFor');
  if (!ctx.repoRoot || !key) return [];
  let names = [];
  try {
    names = ctx.listDir(path.join(ctx.repoRoot, 'bin')) || [];
  } catch (_) {
    names = [];
  }
  const lower = names.map((n) => String(n).toLowerCase());
  const out = [];
  for (const ext of FORM_EXTS) {
    const i = lower.indexOf(key + ext);
    if (i >= 0) out.push(names[i]);
  }
  return out;
}

function nudgeMessage(ctx, wkKey, skillId, fromMap, command) {
  wkLap('wk-tool: nudgeMessage');
  const forms = formsFor(ctx, wkKey);
  // formsHint is empty when the key has no bin forms (spec 1d, nudge.ps1:137 only when forms exist).
  const formsHint = forms.length ? ' callable forms: ' + forms.join(', ') : '';
  let msg;
  if (skillExists(ctx, skillId)) {
    // nudge.ps1:142
    msg = '[wk-tool-nudge] first use of ' + wkKey + ' this session -- read its skill once: wkappbot skill read ' + skillId + formsHint;
  } else {
    // nudge.ps1:144
    msg =
      '[wk-tool-nudge] first use of ' + wkKey + " this session -- no skill yet. The fix IS to create it (do NOT route around the gate): wkappbot skill contribute --app <app> --id " + wkKey +
      " --title " + wkKey + " --desc '<what it does>' --steps 'WHAT @@ USAGE @@ SEE ALSO' --requirement 'cmd => expect' (>=3 --requirement flags REQUIRED, and --id MUST equal '" + wkKey + "' so this gate clears next run)." +
      formsHint;
  }
  // nudge.ps1:150-151 TIP. Reconstructed: the exact ps1 regex text was not quoted in the spec; the rule
  // used is "a [\\/] directly before the key", which the spec states and case 6 confirms (`./wkfoo`).
  const tipRe = new RegExp('(?:^|[\\s&"\'])[^\\s"\']*[\\\\/]' + esc(wkKey), 'i');
  if (tipRe.test(String(command || ''))) {
    msg += " | TIP: use the bare '" + wkKey + "' command (on PATH) instead of an absolute path -- the bare wk form passes the pace-gate.";
  }
  // fromMap is recorded for ROOT; it does not change the text.
  void fromMap;
  return msg;
}

// Get-WkToolFirstUseNudgeState (nudge.ps1:20-161) gates G1..G7 in spec order.
// Returns { shouldNudge, keyword, skillId, message }.
function evaluate(ctx) {
  wkLap('wk-tool: evaluate');
  const state = { shouldNudge: false, keyword: '', skillId: '', message: '' };
  const command = String(ctx.command || '');
  const segFn = typeof ctx.shellSegments === 'function' ? ctx.shellSegments : defaultSegments;

  // G1 (nudge.ps1:37): tool filter, authoritative.
  if (!['Bash', 'PowerShell', 'shell_command'].includes(ctx.toolName)) return state;

  // G2 (nudge.ps1:42-50): simple read of a SKILL.md or .skill.json. Always no-nudge.
  const readPath = simpleReadPath(command);
  if (readPath !== null && /(?:SKILL\.md|\.skill\.json)$/i.test(readPath)) {
    state.keyword = 'gc-skill-read';
    return state;
  }

  // G3 (nudge.ps1:52-53): key must start with `wk`.
  const wkKey = firstToken(command, segFn);
  if (!wkKey || !/^wk/.test(wkKey)) return state;

  // G4 (nudge.ps1:58): launchers exempt.
  if (LAUNCHER_RE.test(wkKey)) return state;

  // G5 (nudge.ps1:67): wkhippo exempt.
  if (HIPPO_RE.test(wkKey)) return state;

  // G6 (nudge.ps1:74-83): mapped key, else repo-local `./` invocation, else no-nudge.
  let skillId = '';
  let fromMap = false;
  if (Object.prototype.hasOwnProperty.call(WK_MAP, wkKey)) {
    skillId = WK_MAP[wkKey];
    fromMap = true;
  } else {
    const repoLocal = new RegExp('(?:^|\\s|&)\\s*\\.[\\\\/]["\']?' + esc(wkKey), 'i').test(command);
    if (repoLocal) skillId = wkKey;
    else return state;
  }

  // G7 (nudge.ps1:84-99): already read this session, or a valid marker for this session.
  // No host fills sessionSkillReadIds, so the live hook read an empty list and refused every first use
  // forever, even after the skill was read (seat 1210: ./wk-test.cmd blocked after wkappbot skill read wk-test).
  // Fall back to the study-lock session read set built from transcript_path; null keeps the old empty list.
  let read = Array.isArray(ctx.sessionSkillReadIds) ? ctx.sessionSkillReadIds : null;
  if (read === null) {
    read = [];
    try {
      const set = require('./study-lock/reads').sessionReadSet(ctx);
      if (set) read = [...set];
    } catch (_) {
      read = [];
    }
  }
  if (read.some((id) => String(id).toLowerCase() === skillId.toLowerCase())) return state;
  const markers = ctx.markers || {};
  if (ctx.sessionId && markers[wkKey] === ctx.sessionId) return state;

  // Nudge (nudge.ps1:141-159).
  state.shouldNudge = true;
  state.keyword = wkKey; // ASSUMED: spec does not state the nudge Keyword; wkKey used.
  state.skillId = skillId;
  state.message = nudgeMessage(ctx, wkKey, skillId, fromMap, command);
  return state;
}

// Guard wrapper text (guards.ps1:132).
function denyText(state) {
  wkLap('wk-tool: denyText');
  return "[wk-tool] BLOCKED -- first use of '" + state.keyword + "' this session without studying its skill.\n  " + state.message + BLOCK_TAIL;
}

module.exports = {
  name: 'wk-tool',
  event: 'pre',
  tag: 'wk-tool',
  // ASSUMED: the numeric order scheme is not in the spec. [wk-tool] sits before [noise] (cd-noise is 28.7)
  // because guards.ps1 L129 precedes L145. ROOT to confirm the number when wiring the registry row.
  order: 28.5,
  check(ctx) {
    wkLap('wk-tool: check');
    try {
      const st = evaluate(ctx);
      if (st.shouldNudge) return { verdict: 'deny', text: denyText(st) };
      return { verdict: 'allow' };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
  evaluate,
  denyText,
  WK_MAP,
};
