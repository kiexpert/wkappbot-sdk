// wkappbot skill read harness-stop-guard  # Usage: the open-loops Stop duty, JS twin of Get-WkOpenLoops.ps1
// wkappbot skill read proto-to-live-wiring  # Impl: module plus one seam; ROOT wires canonical tools/wkjs/guards/stop/
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: open-loops.selftest.js run from a scratch layout
// open-loops: Stop gate that detects up to five open loops in a session transcript.
// Four types, the same as Get-WkOpenLoops.ps1: (1) local commits not on origin,
// (2) background task started without a later result read, (3) order sent to a root
// without a later wkhippo/git check, (4) owner question without tool evidence.
// NEVER BLOCKS: check() returns { systemMessage } or null. Every error fails open.
// Budget: 1000 ms. Detector steps not started before the deadline are skipped.
// Zero npm dependencies. Node 18+ CommonJS.
'use strict';

let wkLap = function () {};
for (const p of ['../../contract', '../../tools/wkjs/contract']) {
  try { const c = require(p); if (c && typeof c.wkLap === 'function') { wkLap = c.wkLap; break; } } catch (_) {}
}
const fs = require('fs');
const path = require('path');
const { execFileSync } = require('child_process');

const HEADER = '=== open loops detected ===';
const BUDGET_MS = 1000;

function escapeRe(s) {
  wkLap('open-loops: escapeRe');
  return String(s).replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

// Runs git with -C <repoDir>. Returns stdout, or null on any failure (stderr is discarded, as 2>$null does).
function gitRaw(repoDir, args) {
  wkLap('open-loops: gitRaw');
  try {
    return execFileSync('git', ['-C', repoDir].concat(args), { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] });
  } catch (_) {
    return null;
  }
}

function gitLines(repoDir, args) {
  wkLap('open-loops: gitLines');
  const out = gitRaw(repoDir, args);
  if (out == null) return [];
  const lines = out.split(/\r?\n/);
  if (lines.length && lines[lines.length - 1] === '') lines.pop();
  return lines;
}

// Resolves a session path to the repo directory it names, or null.
function repoDirOf(sessionPath) {
  wkLap('open-loops: repoDirOf');
  if (!sessionPath) return null;
  try {
    const resolved = path.resolve(String(sessionPath));
    if (resolved.endsWith('.git') && fs.existsSync(resolved)) return path.dirname(resolved);
    if (fs.existsSync(path.join(resolved, '.git'))) return resolved;
  } catch (_) {}
  return null;
}

// Type 1: first line of commits ahead of the first remote-tracking ref that resolves, else the last 5 commits.
function localCommitLine(sessionPath) {
  wkLap('open-loops: localCommitLine');
  const repoDir = repoDirOf(sessionPath);
  if (!repoDir || !fs.existsSync(path.join(repoDir, '.git'))) return null;
  let commits = [];
  const hasHead = gitRaw(repoDir, ['rev-parse', '--verify', 'HEAD']);
  if (hasHead && hasHead.trim() !== '') {
    const branches = gitLines(repoDir, ['branch', '-r']);
    let targetRef = null;
    for (const raw of branches) {
      const b = raw.trim();
      if (!b) continue;
      const ok = gitRaw(repoDir, ['rev-parse', '--verify', b + '^{commit}']);
      if (ok && ok.trim() !== '') { targetRef = b; break; }
    }
    if (targetRef) {
      commits = gitLines(repoDir, ['-c', 'core.autocrlf=false', 'log', targetRef + '..HEAD', '--format=%h %s']);
    }
    if (commits.length === 0) {
      commits = gitLines(repoDir, ['-c', 'core.autocrlf=false', 'log', '-n', '5', '--format=%h %s']);
    }
  }
  if (commits.length > 0 && commits[0]) return 'LOCAL COMMITS: ' + commits[0];
  return null;
}

// The transcript text, or null. A path containing a backslash-.git segment is skipped, as the ps1 does;
// a directory reads as null, which is what Get-Content -Raw gives under SilentlyContinue.
function readTranscript(sessionPath) {
  wkLap('open-loops: readTranscript');
  if (!sessionPath) return null;
  if (String(sessionPath).toLowerCase().indexOf('\\.git') >= 0) return null;
  try {
    if (!fs.existsSync(sessionPath)) return null;
    if (fs.statSync(sessionPath).isDirectory()) return null;
    let text = fs.readFileSync(sessionPath, 'utf8');
    if (text.charCodeAt(0) === 0xfeff) text = text.slice(1);
    return text || null;
  } catch (_) {
    return null;
  }
}

// Type 2: first background task whose task_id never appears again after its start.
function backgroundTaskLine(content) {
  wkLap('open-loops: backgroundTaskLine');
  const re = /"run_in_background":\s*true[^}]*"task_id":\s*"([^"]+)"/gi;
  let m;
  while ((m = re.exec(content)) !== null) {
    const taskId = m[1];
    const after = content.slice(m.index + m[0].length);
    if (taskId && !new RegExp(escapeRe(taskId), 'i').test(after)) {
      return 'BACKGROUND TASK: ' + taskId + ' (no result read)';
    }
  }
  return null;
}

// Type 3: the last 'wkroot send' with no wkhippo/git check after it, and under 2000 characters of tail.
function orderLine(content) {
  wkLap('open-loops: orderLine');
  if (!/wkroot\s+(send|tell)/i.test(content)) return null;
  const idx = content.lastIndexOf('wkroot send');
  const after = content.slice(Math.max(0, idx));
  if (!/(wkhippo|git fetch|git show)/i.test(after) && after.length < 2000) {
    return 'ORDER TO ROOT: sent without later check (wkhippo/git)';
  }
  return null;
}

// Type 4: the last user turn has no tool_use after it and more than 100 characters follow it.
function ownerQuestionLine(content) {
  wkLap('open-loops: ownerQuestionLine');
  const re = /"role":\s*"user"/gi;
  let last = null;
  let m;
  while ((m = re.exec(content)) !== null) last = m;
  if (!last) return null;
  const after = content.slice(last.index + last[0].length);
  if (!/tool_use/i.test(after) && after.length > 100) return 'OWNER QUESTION: last turn has no tool evidence';
  return null;
}

// Returns the REPORTED lines, at most maxLines, in the ps1 order: types 1, 2, 3, 4.
function openLoops(sessionPath, maxLines) {
  wkLap('open-loops: openLoops');
  const cap = Number.isFinite(maxLines) ? maxLines : 5;
  const results = [];
  const deadline = Date.now() + BUDGET_MS;
  try {
    const c1 = localCommitLine(sessionPath);
    if (c1) results.push(c1);
    const content = Date.now() < deadline ? readTranscript(sessionPath) : null;
    if (content) {
      for (const detect of [backgroundTaskLine, orderLine, ownerQuestionLine]) {
        if (Date.now() >= deadline) break;
        const r = detect(content);
        if (r) results.push(r);
      }
    }
  } catch (_) {
    // Fail open: return what was gathered.
  }
  return results.slice(0, cap);
}

// Stop-hook check entry. Never blocks: a non-empty result comes back as systemMessage, else null.
function check(ctx) {
  wkLap('open-loops: check');
  try {
    const input = (ctx && ctx.input) || {};
    const lines = openLoops(input.transcript_path, 5);
    if (lines.length === 0) return null;
    return { verdict: 'context', text: [HEADER].concat(lines).join('\n') };
  } catch (_) {
    return null;
  }
}

module.exports = { name: 'open-loops', event: 'stop', tag: 'open-loops', order: 36, check, openLoops, HEADER };
