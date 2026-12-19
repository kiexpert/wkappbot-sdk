'use strict';

const { wkLap } = require('../../contract');

function unquotedShellText(cmd) {
  wkLap('busy-fleet: unquotedShellText');
  // Get-WkUnquotedShellText: quoted text is data. A single-quoted span vanishes; a double-quoted span keeps only $ and
  // backtick, which still execute there; unbalanced quotes return the raw text so an ambiguous command is judged as before.
  const s = String(cmd === null || cmd === undefined ? '' : cmd);
  let out = ''; let sq = false; let dq = false; let esc = false;
  for (const c of s) {
    if (esc) { esc = false; if (!dq) out += c; continue; }
    if (c === '\\' && !sq) { esc = true; if (!dq) out += c; continue; }
    if (c === "'" && !dq) { sq = !sq; continue; }
    if (c === '"' && !sq) { dq = !dq; continue; }
    if (sq) continue;
    if (dq) { if (c === '$' || c === '`') out += c; continue; }
    out += c;
  }
  return (sq || dq) ? s : out;
}

function knowledgeOp(toolName, cmd) {
  wkLap('busy-fleet: knowledgeOp');
  // The knowledge-ops early exit: ONE clean `wkappbot skill|suggest|file read` command (no unquoted chain character) is never blockable.
  if (!/^(?:Bash|PowerShell)$/i.test(String(toolName))) return false;
  const c = String(cmd || '');
  const head = /^\s*(?:[\w./\\-]*[/\\])?wkappbot(?:-core(?:\.exe)?)?/i;
  const ok = new RegExp(head.source + '\\s+(?:skill|suggest)\\b', 'i').test(c) ||
    new RegExp(head.source + '\\s+file\\s+read\\b', 'i').test(c) ||
    new RegExp(head.source + "(?:\\s+--(?:keep|budget|timeout)\\s+(?:'[^']*'|\"[^\"]*\"|[^\\s'\"]+))+\\s+(?:file\\s+read|skill\\s+(?:read|search|list))\\b", 'i').test(c);
  if (!ok) return false;
  return !/[;&|`]|\$\(/.test(unquotedShellText(c));
}

// Split on OUT-OF-QUOTE semicolons only; null when a quote is left open (an ambiguous line is never a chain).
function splitUnquotedSemicolons(cmd) {
  wkLap('busy-fleet: splitUnquotedSemicolons');
  const parts = []; let cur = ''; let sq = false; let dq = false; let esc = false;
  for (const c of String(cmd || '')) {
    if (esc) { esc = false; cur += c; continue; }
    if (c === '\\' && !sq) { esc = true; cur += c; continue; }
    if (c === "'" && !dq) sq = !sq;
    else if (c === '"' && !sq) dq = !dq;
    else if (c === ';' && !sq && !dq) { parts.push(cur); cur = ''; continue; }
    cur += c;
  }
  if (sq || dq) return null;
  parts.push(cur);
  return parts;
}

// A pure KNOWLEDGE CHAIN (harness-guard-exemption-ladder-spec, SEMICOLON ONLY; seat 1204a 2026-12-03): the segments are joined by an
// out-of-quote semicolon and nothing else, and each one is a clean knowledgeOp once a trailing stderr redirect (2>&1 or 2>/dev/null)
// is dropped. A stdout redirect, a pipe or an && in any segment keeps the whole line out. One segment alone is the stderr-only case.
function knowledgeChain(toolName, cmd) {
  wkLap('busy-fleet: knowledgeChain');
  if (!/^(?:Bash|PowerShell)$/i.test(String(toolName))) return false;
  const segs = splitUnquotedSemicolons(cmd);
  if (!segs) return false;
  const parts = segs.map((s) => s.replace(/\s+2>(?:&1|\/dev\/null)\s*$/, '').trim());
  if (parts.length && parts[parts.length - 1] === '') parts.pop();   // one trailing semicolon is harmless
  return parts.length > 0 && parts.every((p) => p !== '' && !/[<>]/.test(unquotedShellText(p)) && knowledgeOp(toolName, p));
}

module.exports = { knowledgeOp, knowledgeChain, unquotedShellText };
