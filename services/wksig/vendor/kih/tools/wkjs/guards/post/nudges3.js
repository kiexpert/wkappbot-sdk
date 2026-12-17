'use strict';
// tools/wkjs/guards/post/nudges3.js -- JS twin of three print-only PostToolUse nudges in
// tools/wkharness-claude-post.ps1:
//   N1 skill-currency edit nudge     lines 402-466 (printed text built at 455-456)
//   N2 codex multiline Agent.cmd tip lines 599-608 (printed text at 605)
//   N3 tool-first-use pending nudge  lines 610-614 (text returned by Get-WkToolFirstUseNudgePendingContext,
//                                    tools/wkharness-common-nudge.ps1:184-198, composed at PreToolUse)
// Event: post. Print-only: check() returns the text and the caller prints it. The module is pure: every read goes
// through ctx, so it has no filesystem, no process and no network access of its own.
// N1 reads the study-lock detail for the edited file through ctx.lockDetail (ps1: Get-WkAggregatedSkillLockRules).
//   The runner supplies it with makeLockDetail(rules, opts), where rules is the injected study-lock module
//   (tools/wkjs/guards/pre/study-lock/rules.js). The factory calls rules.aggregate, which is a read; the port writes nothing.
// N3 reads through ctx.pendingToolFirstUse, which must be a PEEK. The ps1 reader also deletes the pending file;
//   that removal is NOT ported and stays with the ps1 consumer. A wired port must remove the file itself, after check().
//   N3 stays silent until a JS writer of the pending file exists (tools/wkjs/guards/pre/wk-tool.js writes none today).
// Gates mirrored from the ps1: N1 and N2 are skipped when env wkharness_SELFTEST is '1'; N3 is not gated.
// CHANNELS (ps1): N1 joins the study-lock context and N3 the nudge context, both in the additionalContext the ps1 emits
//   in the order nudge context, knowledge, study-lock, so check() returns context [N3, N1]. N2 is written with
//   [Console]::Error.WriteLine, so it is returned as stderr, not context.
// INPUT READERS (tools/wkharness-common-utils.ps1:93-142): the input object is tool_input, else input, else arguments;
//   a field is looked up case-insensitively, first on that object then on the payload, an empty value skipped; file_path
//   falls back to AbsolutePath, TargetFile, path, absolute_path; the command text is the first of CommandLine, command,
//   prompt, content, file_path; an array value stringifies space-joined. Tool names compare case-insensitively (-in).
// REGEXES: the ps1 patterns run on .NET, so \w, \s and \b are spelled out as .NET classes (Unicode letters and digits,
//   \x85 and \p{Z} as space) and the (?m) anchors of the patch pattern match at \n only.
// N3 gets no call for an empty command text: the ps1 Mandatory [string] -Command parameter refuses '' and its catch drops it.
// Fail-open: any throw inside one nudge drops only that nudge; check() never throws.
// order: placeholder 90. ROOT sets the real slot against the post-hook order table before wiring.

let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const TAG = 'nudges3';

const EDIT_TOOLS = ['Edit', 'Write', 'MultiEdit', 'Update'];
const NATIVE_WRITE_TOOLS = ['write_file', 'replace', 'edit_file', 'create_file',
  'apply_patch', 'replace_file_content', 'multi_replace_file_content'];
const SHELL_TOOLS = ['Bash', 'PowerShell', 'shell_command'];
const CODEX_TOOLS = ['Bash', 'PowerShell'];
const PATH_ALTS = ['AbsolutePath', 'TargetFile', 'path', 'absolute_path', 'file_path'];
const COMMAND_FIELDS = ['CommandLine', 'command', 'prompt', 'content', 'file_path'];

// .NET classes: \w is [\p{L}\p{Mn}\p{Nd}\p{Pc}], \s is [\f\n\r\t\v\x85\p{Z}], and \b also counts ZWNJ and ZWJ as word chars.
const W = '\\p{L}\\p{Mn}\\p{Nd}\\p{Pc}';
const SP = '\\t\\n\\v\\f\\r\\x85\\p{Z}';
const END_WORD = '(?![' + W + '\\u200c\\u200d])';
// ps1 line 416, case-insensitive, anchored at the start of the command text.
const APPBOT_EDIT_RE = new RegExp('^[' + SP + ']*(?:[' + W + './\\\\-]*[/\\\\])?(?:wkappbot(?:-core(?:\\.exe)?)?[' + SP + ']+file[' + SP + ']+edit' +
  END_WORD + '|wkedit' + END_WORD + ')', 'iu');
// ps1 lines 436-437.
const APPBOT_PATH_RE = new RegExp('(?:wkappbot(?:-core(?:\\.exe)?)?[' + SP + ']+file[' + SP + ']+edit|wkedit)[' + SP + ']+(?:--[^' + SP + ']+[' + SP +
  ']+)*([^' + SP + ']+)', 'iu');
// ps1 line 423: (?m)^---\s+(?:a/)?(.+?)\s*$ -- .NET (?m) anchors at \n only and its dot stops at \n only.
const PATCH_PATH_RE = new RegExp('(?:^|(?<=\\n))---[' + SP + ']+(?:a/)?([^\\n]+?)[' + SP + ']*(?=\\n|$)', 'u');

// N1 text, ps1 lines 455-456 (head + leaf + mid, then tail + id list).
const N1_HEAD = '[skill-currency] you EDITED ';
const N1_MID = ' -- keep its related skill(s) FRESH/in-sync: ';
const N1_TAIL = "if this edit changed behavior, refresh via 'wkappbot skill edit <id> --add-step ...' for: ";
// N2 text, ps1 line 605.
const N2_TEXT = '[codex-nudge] multiline Agent.cmd: pipe a single-quoted here-string to stdin (see: wkappbot skill read codex-opus-agent-delegation step 10)';

// PowerShell -in / -eq on strings: case-insensitive.
function inList(name, list) {
  wkLap('nudges3: inList');
  const n = String(name).toLowerCase();
  return list.some((x) => x.toLowerCase() === n);
}

// $obj.PSObject.Properties[$Name]: case-insensitive, exact spelling first. undefined when the object has no such field.
function propOf(obj, name) {
  wkLap('nudges3: propOf');
  if (!obj || typeof obj !== 'object' || Array.isArray(obj)) return undefined;
  if (Object.prototype.hasOwnProperty.call(obj, name)) return obj[name];
  const low = name.toLowerCase();
  for (const k of Object.keys(obj)) { if (k.toLowerCase() === low) return obj[k]; }
  return undefined;
}

// [string]$v: an array joins with a space ($OFS), a boolean reads True/False, null is '', an object reads @{k=v; ...}.
function psString(v) {
  wkLap('nudges3: psString');
  if (v === undefined || v === null) return '';
  if (Array.isArray(v)) return v.map(psString).join(' ');
  if (typeof v === 'boolean') return v ? 'True' : 'False';
  if (typeof v === 'object') return '@{' + Object.keys(v).map((k) => k + '=' + psString(v[k])).join('; ') + '}';
  return String(v);
}

// PowerShell truthiness of a JSON value.
function psTrue(v) {
  wkLap('nudges3: psTrue');
  if (v === undefined || v === null || v === false || v === '' || v === 0) return false;
  if (Array.isArray(v)) return v.length > 1 || (v.length === 1 && psTrue(v[0]));
  return true;
}

// Get-wkharnessInputObject: tool_input, else input, else arguments.
function inputObjectOf(payload) {
  wkLap('nudges3: inputObjectOf');
  for (const k of ['tool_input', 'input', 'arguments']) {
    const v = propOf(payload, k);
    if (psTrue(v)) return v;
  }
  return null;
}

// Get-wkharnessInputValue: the input object first, then the payload; file_path and path try the alternate names.
function inputValue(payload, name) {
  wkLap('nudges3: inputValue');
  const obj = inputObjectOf(payload);
  const pick = (o, k) => { const v = propOf(o, k); return v !== undefined && v !== null && psString(v) !== '' ? v : undefined; };
  let v = pick(obj, name);
  if (v === undefined) v = pick(payload, name);
  if (v === undefined && (name === 'file_path' || name === 'path')) {
    for (const alt of PATH_ALTS) {
      v = pick(obj, alt);
      if (v === undefined) v = pick(payload, alt);
      if (v !== undefined) break;
    }
  }
  return v === undefined ? null : v;
}

// Get-wkharnessCommandText: the first truthy of CommandLine, command, prompt, content, file_path, as a string.
function commandText(payload) {
  wkLap('nudges3: commandText');
  for (const name of COMMAND_FIELDS) {
    const v = inputValue(payload, name);
    if (psTrue(v)) return psString(v);
  }
  return '';
}

function toolNameOf(payload) {
  wkLap('nudges3: toolNameOf');
  return psString(propOf(payload, 'tool_name'));
}

function leafOf(p) {
  wkLap('nudges3: leafOf');
  const parts = String(p).split(/[\\/]/);
  return parts[parts.length - 1];
}

// Path.GetExtension equivalent: keeps a leading-dot name such as .bashrc whole, as .NET does.
function extOf(leaf) {
  wkLap('nudges3: extOf');
  const i = leaf.lastIndexOf('.');
  return i >= 0 ? leaf.slice(i).toLowerCase() : '';
}

// Returns the file the tool call edits, or '' when it edits none. Mirrors ps1 lines 407-439.
function editedPath(payload) {
  wkLap('nudges3: editedPath');
  const tool = toolNameOf(payload);
  if (inList(tool, EDIT_TOOLS) || inList(tool, NATIVE_WRITE_TOOLS)) {
    if (tool.toLowerCase() === 'apply_patch') {
      const m = PATCH_PATH_RE.exec(psString(inputValue(payload, 'patch')));
      return m ? m[1].trim() : '';
    }
    let fp = psString(inputValue(payload, 'file_path'));
    if (!fp) {
      const edits = inputValue(payload, 'edits');
      if (psTrue(edits)) {
        const first = Array.isArray(edits) ? edits[0] : edits; // @($_scEdits)[0]
        const efp = propOf(first, 'file_path');
        if (psTrue(efp)) fp = psString(efp);
      }
    }
    return fp;
  }
  if (inList(tool, SHELL_TOOLS)) {
    const cmd = commandText(payload);
    if (APPBOT_EDIT_RE.test(cmd)) {
      const m = APPBOT_PATH_RE.exec(cmd);
      return m ? m[1] : '';
    }
  }
  return '';
}

// N1: skill-currency edit nudge. Returns the text, or null when it does not fire.
function nudgeSkillCurrency(payload, ctx) {
  wkLap('nudges3: nudgeSkillCurrency');
  const fp = editedPath(payload);
  if (!fp) return null;
  const leaf = leafOf(fp);
  if (extOf(leaf) === '.md') return null;
  const detail = (typeof ctx.lockDetail === 'function') ? (ctx.lockDetail(fp) || []) : [];
  if (!Array.isArray(detail) || detail.length === 0) return null;
  // Select-Object -ExpandProperty Id -Unique: an entry with no Id is skipped, the first of equal ids kept (case-sensitive).
  const seen = new Set();
  const ids = [];
  for (const d of detail) {
    const raw = propOf(d, 'Id');
    if (raw === undefined || raw === null) continue;
    const id = psString(raw);
    if (!seen.has(id)) { seen.add(id); ids.push(id); }
  }
  return N1_HEAD + leaf + N1_MID + N1_TAIL + ids.join(', ');
}

// N1 seam factory (the runner calls this once per hub ctx). rules is the injected study-lock module; opts is
// {repoRoot, globalClaudeMd?, scores?}. Returns lockDetail(fp) -> [{Id, ...}] shaped like the ps1 Detail array.
// Any missing input yields [] (fail-open: N1 stays silent, never throws).
function makeLockDetail(rules, opts) {
  wkLap('nudges3: makeLockDetail');
  const o = opts || {};
  return function lockDetail(fp) {
    wkLap('nudges3: lockDetail');
    try {
      if (!rules || typeof rules.aggregate !== 'function' || !o.repoRoot || !fp) return [];
      const agg = rules.aggregate({
        target: String(fp),
        repoRoot: String(o.repoRoot),
        scores: o.scores || new Map(),
        includeGlobal: !!o.globalClaudeMd,
        globalClaudeMd: String(o.globalClaudeMd || ''),
      });
      const detail = agg && Array.isArray(agg.detail) ? agg.detail : [];
      return detail.map((d) => ({ Id: d.id, Score: d.score, Low: d.low, Source: d.source, Comment: d.comment }));
    } catch (_) {
      return [];
    }
  };
}

// N2: codex multiline Agent.cmd tip. Fires for Bash/PowerShell when the agent model name contains codex.
function nudgeCodexMultiline(payload, ctx) {
  wkLap('nudges3: nudgeCodexMultiline');
  if (!inList(toolNameOf(payload), CODEX_TOOLS)) return null;
  const model = String((ctx.env && ctx.env.wkharness_AGENT_MODEL) || '');
  if (model && /codex/i.test(model)) return N2_TEXT;
  return null;
}

// N3: tool-first-use pending nudge. The text is whatever the pending reader returns, unchanged.
function nudgeToolFirstUse(payload, ctx) {
  wkLap('nudges3: nudgeToolFirstUse');
  const tool = toolNameOf(payload);
  if (!inList(tool, SHELL_TOOLS)) return null;
  if (typeof ctx.pendingToolFirstUse !== 'function') return null;
  const cmd = commandText(payload);
  if (!cmd) return null; // the ps1 Mandatory [string] -Command refuses '' and the catch drops the nudge
  const msg = ctx.pendingToolFirstUse(tool, cmd);
  return msg ? String(msg) : null;
}

module.exports = {
  name: TAG,
  event: 'post',
  tag: TAG,
  order: 90,
  check(payload, ctx) {
    wkLap('nudges3: check');
    const context = [];
    const stderr = [];
    const p = payload || {};
    const c = ctx || {};
    const env = c.env || {};
    const selftest = env.wkharness_SELFTEST === '1';
    const run = (fn) => { try { const t = fn(p, c); return t ? String(t) : ''; } catch (_) { return ''; } }; // fail-open per nudge
    const n1 = selftest ? '' : run(nudgeSkillCurrency);
    const n2 = selftest ? '' : run(nudgeCodexMultiline);
    const n3 = run(nudgeToolFirstUse);
    if (n3) context.push(n3); // ps1 _wkPostNudgeContext precedes _wkPostStudyLockContext in the merged additionalContext
    if (n1) context.push(n1);
    if (n2) stderr.push(n2); // ps1 [Console]::Error.WriteLine
    return { context: context, stderr: stderr };
  },
  makeLockDetail,
  _internals: { inList, propOf, psString, psTrue, inputObjectOf, inputValue, toolNameOf, APPBOT_EDIT_RE, APPBOT_PATH_RE, PATCH_PATH_RE,
    commandText, leafOf, extOf, editedPath, nudgeSkillCurrency, nudgeCodexMultiline, nudgeToolFirstUse,
    makeLockDetail, N1_HEAD, N1_MID, N1_TAIL, N2_TEXT },
};
