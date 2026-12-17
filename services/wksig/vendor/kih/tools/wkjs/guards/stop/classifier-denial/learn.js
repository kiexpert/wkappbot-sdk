'use strict';
// tools/wkjs/guards/stop/classifier-denial/learn.js -- the logic of the classifier-denial learner, ported from
// tools/wkharness-claude-allows-learn.py (the functions harvest-transcript and --apply reach) and the two Claude row
// parsers it reads through wkhippo: wkhippo_reflex_claude_blocked.py (BlockedCalls, refusal_tag) and
// wkhippo_reflex_claude_approved.py (ApprovedCalls). Pure string logic plus small fs reads and writes. Every named
// function opens with a profile mark (owner directive 2026-09-14).
// PROTO (.tmp/c9a): this copy runs from a flat .tmp folder, so the repo modules are found by walking up from __dirname
// to the folder that holds tools/wkjs, not by relative paths.
const fs = require('fs');
const os = require('os');
const path = require('path');

const C = require('../../../contract');
const { wkLap } = C;

// The one allow-row merge rule lives in wkappbot-code/lib/allow-compact.js (ESM). This learner is synchronous CommonJS, so
// it loads that module with require(), which Node 22.12 and later allow; an older Node keeps the rows unmerged, never fails.
let allowCompact = null;
for (const p of [
  path.join(__dirname, '..', '..', '..', '..', '..', 'wkappbot-code', 'lib', 'allow-compact.js'), // the kih checkout
  path.join(__dirname, '..', '..', '..', '..', '..', '..', 'lib', 'allow-compact.js'), // the npm package
]) {
  try { if (fs.existsSync(p)) { allowCompact = require(p); break; } } catch (_) { /* fail-open: no merge */ }
}

const DENY_HEAD = 'Permission for this action was denied by the Claude Code auto mode classifier';
const USER_REJECT_HEAD = "The user doesn't want to proceed with this tool use";
const SHELLS = ['Bash', 'PowerShell'];
const FILE_TOOLS = ['Write', 'Edit', 'Read', 'NotebookEdit'];
const RULE_RE = /^(\w+)\((.*)\)$/s;
const MCP_RE = /^mcp__[\w-]+__[\w-]+$/;
const STOP_TOKENS = ['|', ';', '&&', '||', '>', '>>', '2>&1', '2>'];
const TOKEN_RE = /"[^"]*"|'[^']*'|\S+/g;
const REASON_RE = /Reason:\s*\[([^\]]+)\]/;
const ARG_KEYS = ['command', 'file_path', 'path', 'pattern', 'url', 'description', 'prompt'];
const TAG_RE = /\[([A-Za-z0-9][A-Za-z0-9:\-]*)\]/g;
const HOOK_TAG_RE = /\[([a-z0-9][a-z0-9:\-]*)\]/;
const PREAMBLE_TAGS = ['emergency-edit', 'heart-v2'];
const ROW_RE = /^(classifier:[\w-]+|user-approved): ([\w-]+)(?: (.*))?$/s;
const BLANKET_RE = /^(?:Bash|PowerShell)\((?:(?:env|sudo|xargs|exec|nohup|time|command|eval) [^ *()]+|(?:sh|bash|zsh|pwsh|powershell) -[^ *()]*) \*\)$/; const APPLY_RE = /^(?:(?:Bash|PowerShell)\([^ *()`$]+ [^ *()`$]+ \*\)|(?:Write|Edit|Read|NotebookEdit)\((?![^*()]*\/\.\.(?:\/|\*))(?:\/|~\/|[A-Za-z]:\/)[^*()]*\/\*\*\)|mcp__[\w-]+__[\w-]+)$/;

function isDict(v) {
  wkLap('classifier-denial: isDict');
  return v !== null && typeof v === 'object' && !Array.isArray(v);
}

function stripQuotes(s) {
  wkLap('classifier-denial: stripQuotes');
  let a = 0;
  let b = s.length;
  while (a < b && (s[a] === '"' || s[a] === "'")) a++;
  while (b > a && (s[b - 1] === '"' || s[b - 1] === "'")) b--;
  return s.slice(a, b);
}

// The first two command words of one shell line, stopping at a pipe, a separator or a redirect (python _words).
function words(cmd) {
  wkLap('classifier-denial: words');
  const s = cmd.trim().replace(/^&+/, '').trim();
  const out = [];
  for (const tok of s.match(TOKEN_RE) || []) {
    if (STOP_TOKENS.includes(tok) || '|;>'.includes(tok[0])) break;
    out.push(stripQuotes(tok));
    if (out.length === 2) break;
  }
  return out;
}

function firstLine(text) {
  wkLap('classifier-denial: firstLine');
  return text.split(/\r\n|[\n\r\v\f]/)[0];
}

// A prefix rule of 2+ command words (shell) or a 3+ segment folder (file tools), else null (python normalize).
function normalize(tool, arg) {
  wkLap('classifier-denial: normalize');
  if (MCP_RE.test(tool || '')) return tool;
  if (typeof arg !== 'string' || !arg.trim()) return null;
  if (SHELLS.includes(tool)) {
    const w = words(firstLine(arg.trim()));
    if (w.length < 2 || w.some((x) => !x || x.includes('*') || x.includes('(') || x.includes(')'))) return null;
    if (w[0].startsWith('$') || w[1] === '=') return null;
    return `${tool}(${w[0]} ${w[1]} *)`;
  }
  if (FILE_TOOLS.includes(tool)) {
    const p = arg.replace(/\\/g, '/').replace(/\/+$/, '');
    const parent = p.includes('/') ? p.slice(0, p.lastIndexOf('/')) : '';
    if (parent.includes('*') || parent.split('/').filter((s) => s).length < 3) return null;
    return `${tool}(${parent}/**)`;
  }
  return null;
}

// Widen a settings allow entry such as Bash(git log -5) to its two-word prefix rule (python rule_from_allow).
function ruleFromAllow(entry) {
  wkLap('classifier-denial: ruleFromAllow');
  const m = RULE_RE.exec(entry.trim());
  if (!m) return null;
  const tool = m[1];
  let body = m[2];
  if (SHELLS.includes(tool)) {
    body = body.replace(/:?\*\s*$/, '').trim();
    return normalize(tool, body);
  }
  if (FILE_TOOLS.includes(tool)) {
    body = body.replace(/\/\*\*?$/, '/x');
    return normalize(tool, body);
  }
  return null;
}

// The text of one tool_result block (python _text / _result_text: a string, or the text parts of a list).
function resultText(block) {
  wkLap('classifier-denial: resultText');
  const c = block.content;
  if (typeof c === 'string') return c;
  if (Array.isArray(c)) return c.filter(isDict).map((x) => String(x.text || '')).join(' ');
  return '';
}

function causeTag(text, fallback) {
  wkLap('classifier-denial: causeTag');
  for (const m of (text || '').matchAll(TAG_RE)) {
    if (!PREAMBLE_TAGS.includes(m[1])) return m[1];
  }
  return fallback;
}

// The refusal tag when a tool_result is a PreToolUse hook refusal, else null (python is_hook_block).
function isHookBlock(block) {
  wkLap('classifier-denial: isHookBlock');
  if (!isDict(block) || block.type !== 'tool_result' || !block.is_error) return null;
  const t = resultText(block).trimStart();
  if (!t.startsWith('PreToolUse')) return null;
  const m = HOOK_TAG_RE.exec(t);
  return m ? m[1] : 'PreToolUse-blocked';
}

// The refusal tag of one tool_result block, or null when the call was not refused before it ran (python refusal_tag).
function refusalTag(block) {
  wkLap('classifier-denial: refusalTag');
  try {
    if (!isDict(block) || block.type !== 'tool_result') return null;
    const t = resultText(block).trimStart();
    if (t.startsWith(DENY_HEAD)) {
      const m = REASON_RE.exec(t.slice(0, 400));
      if (!m) return 'classifier:unknown';
      return 'classifier:' + m[1].toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-+|-+$/g, '');
    }
    if (t.startsWith(USER_REJECT_HEAD)) return 'user-rejected';
    const tag = isHookBlock(block);
    return tag ? causeTag(t, tag) : null;
  } catch {
    return null;
  }
}

// The tool name and its first argument, as the reflex rows print a call (python _call_head).
function callHead(block) {
  wkLap('classifier-denial: callHead');
  const inp = isDict(block.input) ? block.input : {};
  const key = ARG_KEYS.find((k) => inp[k]);
  const arg = key ? String(inp[key]) : '';
  const name = block.name ? String(block.name) : '?';
  return (name + ' ' + arg.split(/\s+/).filter((x) => x).join(' ')).trim();
}

// Feeds one transcript entry at a time (python BlockedCalls.feed). Returns row texts "<tag>: <head>".
function makeBlockedCalls() {
  wkLap('classifier-denial: makeBlockedCalls');
  const heads = new Map();
  return {
    feed(entry) {
      wkLap('classifier-denial: blockedFeed');
      try {
        if (!isDict(entry)) return [];
        const msg = entry.message || {};
        if (!isDict(msg)) return [];
        const c = msg.content;
        if (!Array.isArray(c)) return [];
        if (entry.type === 'assistant') {
          for (const b of c) {
            if (isDict(b) && b.type === 'tool_use' && b.id) heads.set(b.id, callHead(b));
          }
          return [];
        }
        if (entry.type !== 'user') return [];
        const rows = [];
        for (const b of c) {
          const tag = refusalTag(b);
          if (!tag) continue;
          const key = b.tool_use_id === undefined ? '' : b.tool_use_id;
          let head = '?';
          if (heads.has(key)) { head = heads.get(key); heads.delete(key); }
          rows.push(`${tag}: ${head}`.slice(0, 200));
        }
        return rows;
      } catch {
        return [];
      }
    },
  };
}

// Feeds one transcript entry at a time (python ApprovedCalls.feed): a dialog that was asked and then ran unrefused.
function makeApprovedCalls(requests) {
  wkLap('classifier-denial: makeApprovedCalls');
  const heads = new Map();
  return {
    feed(entry) {
      wkLap('classifier-denial: approvedFeed');
      try {
        if (!isDict(entry)) return [];
        const sid = String(entry.sessionId || '');
        const asked = requests.get(sid);
        const msg = entry.message || {};
        if (!isDict(msg)) return [];
        const c = msg.content;
        if (!asked || asked.size === 0 || !Array.isArray(c)) return [];
        if (entry.type === 'assistant') {
          for (const b of c) {
            if (isDict(b) && b.type === 'tool_use' && b.id) heads.set(b.id, callHead(b));
          }
          return [];
        }
        if (entry.type !== 'user') return [];
        const rows = [];
        for (const b of c) {
          if (!isDict(b) || b.type !== 'tool_result') continue;
          const key = b.tool_use_id === undefined ? '' : b.tool_use_id;
          let head = null;
          if (heads.has(key)) { head = heads.get(key); heads.delete(key); }
          if (head && asked.has(head) && !refusalTag(b)) {
            asked.delete(head);
            rows.push(`user-approved: ${head}`.slice(0, 200));
          }
        }
        return rows;
      } catch {
        return [];
      }
    },
  };
}

// The PermissionRequest log: {session_id: Set of call heads} (python load_requests). Missing file gives an empty map.
function loadRequests(logPath) {
  wkLap('classifier-denial: loadRequests');
  const req = new Map();
  let text = '';
  try { text = fs.readFileSync(logPath, 'utf8'); } catch { return req; }
  for (const line of text.split('\n')) {
    let r;
    try { r = JSON.parse(line); } catch { continue; }
    if (!isDict(r)) continue;
    const head = callHead({ name: r.tool_name, input: r.tool_input });
    const sid = String(r.session_id || '');
    if (!req.has(sid)) req.set(sid, new Set());
    req.get(sid).add(head);
  }
  return req;
}

// Rules from the row texts of the reflex reader: only classifier denials and owner approvals are learned
// (python parse_reflex_rows; user-rejected and hook rows never match ROW_RE).
function rulesFromRows(texts) {
  wkLap('classifier-denial: rulesFromRows');
  const rules = new Set();
  for (const text of texts) {
    const m = ROW_RE.exec(text.trim());
    if (!m) continue;
    const r = normalize(m[2], m[3] || '');
    if (r && !BLANKET_RE.test(r)) rules.add(r);
  }
  return rules;
}

// The whole harvest of one transcript: every denial and approval row, then rules (python --harvest-transcript).
function harvestRules(transcriptText, requests) {
  wkLap('classifier-denial: harvestRules');
  const bc = makeBlockedCalls();
  const ac = makeApprovedCalls(requests);
  const texts = [];
  for (const line of transcriptText.split('\n')) {
    if (!line.trim()) continue;
    let e;
    try { e = JSON.parse(line); } catch { continue; }
    texts.push(...bc.feed(e), ...ac.feed(e));
  }
  return rulesFromRows(texts);
}

function readOptional(file) {
  wkLap('classifier-denial: readOptional');
  try { return fs.readFileSync(file, 'utf8'); } catch { return null; }
}

// Adds new rules to the learned file, merge only (python merge_learned). Returns the sorted new rules.
function mergeLearned(rules, learnedPath, opts) {
  wkLap('classifier-denial: mergeLearned');
  const raw = readOptional(learnedPath);
  const old = new Set((raw || '').split('\n').map((l) => l.trim()).filter((l) => l));
  const added = [...rules].filter((r) => !old.has(r)).sort();
  if (added.length) {
    if (opts && opts.dryRun) return added; const all = new Set([...old, ...rules]);
    fs.writeFileSync(learnedPath, [...all].sort().join('\n') + '\n');
  }
  return added;
}

// The shared allow-row merge (allow-compact.js mergeAllowRows). protect = the rows the settings file already holds: a
// protected row is never dropped for being covered (rule C9, owner 2026-11-26). Rows pass unmerged when the module did not load.
function mergeRows(rows, protect) {
  wkLap('classifier-denial: mergeRows');
  return allowCompact ? allowCompact.mergeAllowRows(rows, protect || []) : { rows, lines: [] };
}

// Merges the valid learned rules into permissions.allow of one settings file (python apply_learned). Merge only: a
// missing file is created, an unreadable one is left alone. A learned row that a wider row already in the file covers is
// not added and is reported "kept W, not added N". Returns the rules added to the file.
function applyLearned(settingsPath, learnedPath, opts) {
  wkLap('classifier-denial: applyLearned');
  const raw = readOptional(learnedPath);
  if (raw === null) return [];
  const rules = raw.split('\n').map((l) => l.trim()).filter((l) => APPLY_RE.test(l) && !BLANKET_RE.test(l));
  let cfg = {};
  const sraw = readOptional(settingsPath);
  if (sraw !== null) {
    try { cfg = JSON.parse(sraw.replace(/^﻿/, '')); } catch { return []; }
    if (!isDict(cfg)) return [];
  }
  if (cfg.permissions === undefined) cfg.permissions = {};
  if (!isDict(cfg.permissions)) throw new Error('permissions is not an object');
  const perms = cfg.permissions;
  if (perms.allow === undefined) perms.allow = [];
  if (!Array.isArray(perms.allow)) throw new Error('permissions.allow is not a list');
  const allow = perms.allow;
  const protect = allow.slice(); // the rows the file already holds: never dropped for being covered
  const fresh = rules.filter((r) => !allow.includes(r));
  const merged = mergeRows(allow.concat(fresh), protect);
  const added = fresh.filter((r) => merged.rows.includes(r));
  const notAdded = fresh.filter((r) => !merged.rows.includes(r));
  // A dropped learned row is reported as "not added", never as a drop of a row the file had.
  const lines = merged.lines.map((l) => notAdded.reduce((acc, r) => (
    acc.endsWith(', dropped ' + r) ? acc.slice(0, -(', dropped ' + r).length) + ', not added ' + r : acc), l));
  if (added.length || lines.length) {
    if (opts && opts.dryRun) return added;
    for (const l of lines) process.stderr.write(l + '\n');
    perms.allow = merged.rows;
    fs.mkdirSync(path.dirname(path.resolve(settingsPath)), { recursive: true });
    const tmp = settingsPath + '.wk-tmp';
    fs.writeFileSync(tmp, JSON.stringify(cfg, null, 2) + '\n');
    fs.renameSync(tmp, settingsPath);
  }
  return added;
}

// Lines of the transcript that carry the classifier denial text (grep -c of the sh).
function countDenialLines(text) {
  wkLap('classifier-denial: countDenialLines');
  return text.split('\n').filter((l) => l.includes(DENY_HEAD)).length;
}

function permissionRequestLog() {
  wkLap('classifier-denial: permissionRequestLog');
  return path.join(os.homedir(), '.claude', '.wk-permission-requests.jsonl');
}

module.exports = {
  DENY_HEAD, normalize, ruleFromAllow, refusalTag, isHookBlock, callHead, makeBlockedCalls, makeApprovedCalls,
  loadRequests, rulesFromRows, harvestRules, mergeLearned, applyLearned, countDenialLines, permissionRequestLog,
  readOptional,
};
