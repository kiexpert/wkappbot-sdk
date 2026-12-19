'use strict';
// tools/wkjs/guards/pre/on-load/exempt.js -- the pre-exemptions the ps1 applies before ANY on-load or forced-study
// verdict. Ported in the ps1's order from wkharness-guards-onload-enforce-demix.ps1 Test-WkOnLoadComplianceBlock
// (the Agent, read-only, shell-read, bookkeeping, knowledge-op, markdown and sandbox exemptions), with the helpers:
//   Split-WkCommandSegments (demix L5-38), Test-WkIsPureKnowledgeOpChain (demix L40-66),
//   Test-WkSimpleGetContentRead (wkharness-common-nudge.ps1 L419-470), Test-wkharnessSourceIsSandboxed
//   (wkharness-common-session.ps1 L146). NOT ported: the codex-family exemption (the port is the Claude branch).
const path = require('path');
const { wkLap } = require('../../../contract');

const READ_ONLY = ['Read', 'Glob', 'Grep', 'LS', 'WebSearch', 'WebFetch', 'view_file', 'read_file', 'grep_search', 'list_dir'];
const SHELL = ['Bash', 'PowerShell', 'shell_command'];
const BOOKKEEPING = ['TaskCreate', 'TaskUpdate', 'TaskList', 'TaskGet'];
const MD_WRITE = ['Write', 'Edit', 'Update', 'NotebookEdit', 'MultiEdit', 'write_file', 'replace', 'replace_file_content', 'multi_replace_file_content'];
const SANDBOX_WRITE = ['Write', 'Edit', 'Update', 'write_file', 'replace', 'replace_file_content', 'multi_replace_file_content'];

const SKILL_RX = /^wkappbot(?:-core(?:\.exe)?)?\s+skill\s+(?:(?:read|search|contribute|edit|add)\s+\S+|list(?:\s+\S+)?)(?:\s+\S+)*\s*$/;
// reflex: the hippocampus study the on-load gate itself prescribes (owner 2026-12-02 seat 1202: add wkhippo reflex
// to the knowledge pattern); without it forced-study refused the remedy on-load had just demanded.
const HIPPO_RX = /^wkhippo\s+(?:recall|foresee|export|status|recent|studied|reflex)(?:\s+\S+)*\s*$/;
const NAV_RX = /^(?:cd|chdir|pushd|popd|Set-Location|sl)(?:\s+\/d)?(?:\s+(?:"[^"$;&|<>]*"|'[^'$;&|<>]*'|[^\s"'$;&|<>]+))?\s*$/;

function ciIn(list, value) {
  wkLap('exempt: ciIn');
  const v = String(value || '').toLowerCase();
  return list.some((x) => x.toLowerCase() === v);
}

// Split-WkCommandSegments: null on ANY parse ambiguity (the caller treats null as NOT a knowledge chain).
function splitSegments(cmd) {
  wkLap('exempt: splitSegments');
  const s = String(cmd || '');
  if (/\$\(|`|<\(/.test(s)) return null;
  const segs = [];
  let cur = '';
  let inS = false;
  let inD = false;
  const push = () => { const t = cur.trim(); if (t.length) segs.push(t); cur = ''; };
  let i = 0;
  while (i < s.length) {
    const c = s[i];
    if (c === "'" && !inD) { inS = !inS; cur += c; i++; continue; }
    if (c === '"' && !inS) {
      if (i > 0 && s[i - 1] === '\\') { cur += c; i++; continue; }
      inD = !inD; cur += c; i++; continue;
    }
    if (inS || inD) { cur += c; i++; continue; }
    if (c === '\\' && i + 1 < s.length) { cur += c + s[i + 1]; i += 2; continue; }
    if (c === '\n' || c === '\r') { push(); i++; continue; }
    if (i + 1 < s.length) {
      const two = s.substr(i, 2);
      if (two === '&&' || two === '||' || two === '|&') { push(); i += 2; continue; }
    }
    if (c === ';' || c === '|' || c === '&') { push(); i++; continue; }
    cur += c;
    i++;
  }
  if (inS || inD) return null;
  push();
  if (segs.length === 0) return null;
  const raw = s.trimEnd();
  if (raw.length > 0) {
    const last = raw[raw.length - 1];
    if (last === '&' || last === '|' || last === ';') return null;
  }
  return segs;
}

// Test-WkIsPureKnowledgeOpChain: true ONLY when every segment is a bare skill/wkhippo op or a directory change.
function isPureKnowledgeOpChain(cmd) {
  wkLap('exempt: isPureKnowledgeOpChain');
  if (!String(cmd || '').trim()) return false;
  const segs = splitSegments(cmd);
  if (segs === null) return false;
  for (const seg of segs) {
    const t = seg.trim();
    if (!t) return false;
    if (!(SKILL_RX.test(t) || HIPPO_RX.test(t) || NAV_RX.test(t))) return false;
  }
  return true;
}

// Test-WkSimpleGetContentRead: the one file a single unchained read command names, or null.
function simpleGetContentRead(cmd) {
  wkLap('exempt: simpleGetContentRead');
  if (!String(cmd || '').trim()) return null;
  const t = String(cmd).trim();
  if (/^wkappbot\s+file\s+read\s+/i.test(t)) {
    if (/>|<</.test(t)) return null;
    const stripped = t.replace(/'[^']*'/g, '').replace(/"[^"]*"/g, '');
    if (/[|;]|&&|\|\|/.test(stripped)) return null;
    const m = t.match(/^wkappbot\s+file\s+read\s+(\S+)/i);
    if (m) {
      const p = m[1].trim().replace(/^"+|"+$/g, '').replace(/^'+|'+$/g, '');
      if (p) return p;
    }
    return null;
  }
  if (!/^(?:\.[\/])?(?:Get-Content|gc|cat|type)\b/i.test(t)) return null;
  if (/>/.test(t)) return null;
  if (/<</.test(t)) return null;
  const stripped = t.replace(/'[^']*'/g, '').replace(/"[^"]*"/g, '');
  if (/[|;]|&&|\|\|/.test(stripped)) return null;
  const tokens = [];
  let cur = '';
  let inSq = false;
  let inDq = false;
  for (const ch of t) {
    if (ch === "'" && !inDq) { inSq = !inSq; cur += ch; continue; }
    if (ch === '"' && !inSq) { inDq = !inDq; cur += ch; continue; }
    if (!inSq && !inDq && /\s/.test(ch)) { if (cur.length) { tokens.push(cur); cur = ''; } continue; }
    cur += ch;
  }
  if (cur.length) tokens.push(cur);
  if (!tokens.length) return null;
  const switchOnly = ['-Raw', '-Wait', '-AsByteStream', '-Force', '-Verbose', '-Debug', '-WhatIf', '-Confirm'];
  const valueTaking = ['-Encoding', '-TotalCount', '-Tail', '-ReadCount', '-Delimiter', '-Stream', '-Filter'];
  const pathParam = ['-LiteralPath', '-Path'];
  let i = 1;
  let pathCandidate = null;
  while (i < tokens.length) {
    const tok = tokens[i];
    if (ciIn(switchOnly, tok)) { i++; continue; }
    if (ciIn(valueTaking, tok)) { i += 2; continue; }
    if (ciIn(pathParam, tok)) {
      i++;
      if (i < tokens.length) { pathCandidate = tokens[i]; i++; continue; }
      return null;
    }
    if (tok.startsWith('-')) return null;
    if (pathCandidate !== null) return null;
    pathCandidate = tok;
    i++;
  }
  if (!pathCandidate || !pathCandidate.trim()) return null;
  const p = pathCandidate.trim().replace(/^"+|"+$/g, '').replace(/^'+|'+$/g, '');
  return p || null;
}

// Test-wkharnessSourceIsSandboxed: a scratch leaf (-proto, -probe or any hyphenated last segment), never a live harness name.
function isSandboxed(filePath) {
  wkLap('exempt: isSandboxed');
  if (!filePath) return false;
  const base = path.basename(String(filePath).replace(/\\/g, '/'));
  const leaf = base.replace(/\.[^.]*$/, '');
  return /-(?:proto|probe|[a-z][a-z0-9]*)$/i.test(leaf) &&
    !/^(?:wkharness-guards|wkharness-common|wkharness-post|wkharness|wkharness-status)$/i.test(leaf);
}

// Returns the reason the call is exempt ('' when it is not exempt). Same order as the ps1.
function preExempt(ctx) {
  wkLap('exempt: preExempt');
  const tool = String(ctx.toolName || '');
  const cmd = String(ctx.command || '');
  const fp = String(ctx.filePath || '');
  if (tool === 'Agent') return 'agent dispatch';
  if (ciIn(READ_ONLY, tool)) return 'read-only tool';
  if (ciIn(SHELL, tool) && simpleGetContentRead(cmd)) return 'shell read';
  if (ciIn(BOOKKEEPING, tool)) return 'bookkeeping tool';
  // ps1 twin (demix L388): a pure knowledge chain is exempt on its own. The old second test called an undefined
  // knowledgeOp(), so every pure chain THREW and passed only through the hub's fail-open (seat 1203 probe).
  if (isPureKnowledgeOpChain(cmd)) return 'knowledge op';
  if (ciIn(MD_WRITE, tool) && fp && /\.md$/i.test(fp)) return 'markdown edit';
  if (ciIn(SANDBOX_WRITE, tool) && fp && isSandboxed(fp)) return 'sandbox write';
  return '';
}

module.exports = { preExempt, splitSegments, isPureKnowledgeOpChain, simpleGetContentRead, isSandboxed };
