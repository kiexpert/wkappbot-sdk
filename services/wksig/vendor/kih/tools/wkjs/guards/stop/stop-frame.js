// wkappbot skill read harness-stop-guard  # Usage: the Stop frame is the first decision the Stop hook makes
// wkappbot skill read proto-to-live-wiring  # Impl: module plus one seam; ROOT wires canonical
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: selftest and ps1 differential run from canonical
// stop-frame -- JS port of the Claude Stop frame decision (phase 4 item c, shadow, order 20).
// Ports: tools/wkharness-claude-stop/Get-WkStopFrameVerdict.ps1            (frameVerdict, check)
//        tools/wkharness-guards-stop-checks/Get-WkDescentPassState.ps1     (paceLine, wishStateText)
//        tools/wkharness-claude-stop/Get-WkStopAllFailures.ps1             (allFailures)
// PORTED here: queued root mail (inboxContext), spokesman state (spokesmanState), stop-consecutive, descent-done,
// by-design wish filter, wish scoring (wishScore), the size ladder (ladderText), and the wkroot lease
// (spokesmanStop = wkroot-lease.ps1 Test-WkSpokesmanStop: POSIX ps walk; Windows one CIM query via powershell.exe).
// NOT PORTED: Get-WkAsyncPendingFromIndex (wkhippo index). spokesmanState falls back to its transcript tail scan, as the
// ps1 does when that index is absent. Deps stay injectable through opts.deps; see DEFAULT_DEPS.
// The size ladder IS ported (ladderText, from Get-WkLetterSizeLadder.ps1); its markers live under os.tmpdir(). The stop-lint engine itself (Invoke-WkStopLint.ps1) runs as a child process.
// FAIL DIRECTION: any missing file, throw or empty frame returns ALLOW ({decision:'allow'}).
// Zero npm dependencies. Node 18+ CommonJS. The pace stamp uses the prefix wkjs-stoppace- and the
// lint draft uses wkjs-allfail-, both under os.tmpdir(), never the ps1 names.
let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}
const fs = require('fs');
const os = require('os');
const path = require('path');
const crypto = require('crypto');
const { spawnSync } = require('child_process');

// wish-grep-cache seam (1217a): the two git grep sweeps of the wish filters are cached by argv + HEAD + dirty tracked files; a missing module runs the raw grep
let cachedGrep = function (args, run) { return run(args); };
try { const w = require('./wish-grep-cache'); if (w && typeof w.cachedGrep === 'function') cachedGrep = w.cachedGrep; } catch (_) {}
const NL = '\n';
const CAP_CHARS = 2500;

// Stubs for the ps1 dependencies this shadow does not port. Each default keeps the frame on the
// ps1 branch that a fixture with no such file takes, and is named here so nobody mistakes it for a port.
const DEFAULT_DEPS = {
  inboxContext,                                            // PORTED: Get-WkRootLiveInboxContext (below)
  spokesmanState,                                          // PORTED: Get-WkSpokesmanStopState.ps1 (below)
  stopConsecutive,                                         // PORTED: Get-WkStopConsecutive.ps1 (below)
  spokesmanStop: spokesmanStopLease,                       // PORTED: wkroot-lease.ps1 Test-WkSpokesmanStop (below)
  descentDone,                                             // PORTED: Test-WkStopDescentDoneInSession.ps1 (below)
  wishScore,                                               // PORTED: Get-WkWishScoreFromCommits (below)
  byDesign,                                                // PORTED: Get-WkWishByDesignFilter.ps1 (below)
  ladderText,                                              // PORTED: Get-WkLetterSizeLadder.ps1 (defined below)
  markerDir: null,                                         // null = os.tmpdir()
  runLint: null,                                           // null = spawn pwsh/powershell with the ps1 command
};

// ---- PORTED: Get-WkStopConsecutive.ps1 (Test-WkStopConsecutive) ----
// Last 60000 bytes of the transcript, noise rows dropped, last 3 chat rows checked for a Stop marker.
// Regexes are case-insensitive, as PowerShell -match is. A hit appends one audit row under os.tmpdir().
const CONSEC_NOISE_RX = [
  /"type"\s*:\s*"(attachment|queue-operation|summary|system)"/i,
  /"type"\s*:\s*"total_tokens_reminder"/i,
  /"type"\s*:\s*"(last-prompt|ai-title|mode|atis-latch|permission-mode|file-history-snapshot|bridge-session)"/i,
  /"type"\s*:\s*"(token_usage_record|event_msg)"/i,
  /"type"\s*:\s*"(function_call|function_call_output|reasoning)"/i,
  /"payload"\s*:\s*\{\s*"type"\s*:\s*"(function_call|function_call_output|reasoning)"/i,
];
function consecIsNoise(line) {
  wkLap('consecIsNoise');
  if (!line || !line.trim()) return true;
  return CONSEC_NOISE_RX.some((rx) => rx.test(line));
}
function consecHasStop(ln) {
  wkLap('consecHasStop');
  if (/"hookName"\s*:\s*"Stop"/i.test(ln)) return true;
  if (/stop_hook|Stop hook/i.test(ln) && !/"type"\s*:\s*"tool_use"/i.test(ln)) return true;
  if (/\[codex-stop\]|stop-hook-enter|stop-hook-exit/i.test(ln)) return true;
  return /PACE:/i.test(ln) && /WISHES/i.test(ln);
}
// root = module root; the module must be present under its directory name (the ps1 dot-sources it from there).
function stopConsecutive(tp, sid, root) {
  wkLap('stopConsecutive');
  try {
    if (!str(tp).trim() || !fs.existsSync(tp)) return false;
    if (root && !fs.existsSync(path.join(root, 'wkharness-common-stopconsec', 'Get-WkStopConsecutive.ps1'))) return false;
    const len = fs.statSync(tp).size;
    if (len <= 0) return false;
    const take = Math.min(60000, len);
    const buf = Buffer.alloc(take);
    const fd = fs.openSync(tp, 'r');
    try { fs.readSync(fd, buf, 0, take, len - take); } finally { fs.closeSync(fd); }
    const text = buf.toString('utf8');
    if (!text.trim()) return false;
    const lines = text.split('\n').filter((l) => !consecIsNoise(l));
    if (lines.length === 0) return false;
    if (!lines.slice(-3).some(consecHasStop)) return false;
    try {
      const d = new Date();
      const stamp = '' + d.getFullYear() + pad2(d.getMonth() + 1) + pad2(d.getDate());
      fs.appendFileSync(path.join(os.tmpdir(), 'wkjs-stop-twice-' + stamp + '.log'),
        d.toISOString() + '\tSTOPPED-TWICE-NO-WORK\tsession=' + str(sid) + '\twindow=3\n', 'utf8');
    } catch (_) { /* audit only */ }
    return true;
  } catch (_) { return false; }
}

// ---- PORTED: Test-WkStopDescentDoneInSession.ps1 (descentDone) ----
// Edit or Write of HANDOFF.md AND the claude-session-handoff read, both in the transcript, with HANDOFF.md
// clean in git. Otherwise a letter commit on a remote counts. The ps1 turns the rev-parse root's '/' into '\'
// before git -C, and on Linux that literal path fails, so this port does the same: false on Linux, by design.
function gitRun(args, cwdDir) {
  wkLap('gitRun');
  const r = spawnSync('git', args, { cwd: cwdDir || undefined, encoding: 'utf8', timeout: 8000, windowsHide: true, maxBuffer: 8 * 1024 * 1024 });
  if (r.error) return null;
  return { status: r.status, out: String(r.stdout || '') };
}
function descentDone(tp, root, cwd) {
  wkLap('descentDone');
  try {
    if (!str(tp).trim() || !fs.existsSync(tp)) return false;
    let sawWrite = false;
    let sawRead = false;
    for (const ln of fs.readFileSync(tp, 'utf8').split(/\r?\n/)) {
      if (!sawWrite && /"name"\s*:\s*"(Edit|Write)"/i.test(ln) && /HANDOFF\.md/i.test(ln)) sawWrite = true;
      if (!sawRead && /wkappbot\s+skill\s+read\s+claude-session-handoff/i.test(ln)) sawRead = true;
      if (sawWrite && sawRead) break;
    }
    const top = gitRun(['rev-parse', '--show-toplevel'], cwd);
    const topDir = top ? top.out.trim() : '';
    if (!topDir) return false;
    const rootLit = topDir.replace(/\//g, '\\');
    const st = gitRun(['-C', rootLit, 'status', '--porcelain', '--', 'HANDOFF.md']);
    if (!st || st.status !== 0) return false;
    if (st.out.split(/\r?\n/).some((l) => l.trim())) return false;
    if (sawWrite && sawRead) return true;
    const since = fs.statSync(tp).birthtime.toISOString();
    const lg = gitRun(['-C', rootLit, 'log', '-1', '--all', '--format=%H', '--since=' + since, '--', 'HANDOFF.md']);
    const sha = lg ? (lg.out.split(/\r?\n/).map((s) => s.trim()).find((s) => s) || '') : '';
    if (!sha) return false;
    const br = gitRun(['-C', rootLit, 'branch', '-r', '--contains', sha]);
    return !!br && br.out.split(/\r?\n/).some((l) => l.trim());
  } catch (_) { return false; }
}

// ---- PORTED: Get-WkWishByDesignFilter.ps1 (Remove-WkByDesignWishes) ----
// A wish drops out only when EVERY tracked copy of its name carries a "no production caller ... by design"
// receipt AND no other tracked file names it (not .md, .bak, selftest, proto, probe). Fail open: keep it.
const BD_CLAIM_RX = [
  /no\s+(?:production\s+)?caller[^.\r\n]{0,80}by\s+design/i,
  /by\s+design[^.\r\n]{0,80}no\s+(?:production\s+)?caller/i,
];
function fileClaimsByDesign(full) {
  wkLap('fileClaimsByDesign');
  try {
    if (!fs.existsSync(full) || !fs.statSync(full).isFile()) return false;
    const text = fs.readFileSync(full, 'utf8');
    if (!text.trim()) return false;
    return BD_CLAIM_RX.some((rx) => rx.test(text));
  } catch (_) { return false; }
}
function trackedNamesWithCaller(leaves, repo) {
  wkLap('trackedNamesWithCaller');
  const found = new Set();
  try {
    if (!leaves.length) return found;
    const args = ['-C', repo, 'grep', '-o', '-F', '-I'];
    for (const l of leaves) args.push('-e', l);
    const r0 = cachedGrep(args, (a) => { const q = spawnSync('git', a, { encoding: 'utf8', timeout: 8000, windowsHide: true, maxBuffer: 16 * 1024 * 1024 }); return q.error ? null : { status: q.status, out: String(q.stdout || '') }; });
    if (!r0) return found;
    for (const ln of String(r0.out || '').split(/\r?\n/)) {
      const i = ln.indexOf(':');
      if (i < 1) continue;
      const file = ln.substring(0, i);
      const hit = ln.substring(i + 1);
      if (/(\.md$|[\/\\]\.bak[\/\\]|\.bak-|[-_]selftest|-proto|-probe)/i.test(file)) continue;
      if (path.basename(file).toLowerCase() === hit.toLowerCase()) continue;
      found.add(hit.toLowerCase());
    }
  } catch (_) { return new Set(); }
  return found;
}
function byDesign(names, repo) {
  wkLap('byDesign');
  try {
    if (!names || names.length === 0) return [];
    if (!str(repo).trim() || !fs.existsSync(repo)) return names.slice();
    const kept = [];
    for (const n of names) {
      const name = str(n);
      if (!name.trim()) continue;
      let keep = true;
      try {
        const leaf = path.basename(name);
        const ls = spawnSync('git', ['-C', repo, 'ls-files', '--', '*/' + leaf, leaf], { encoding: 'utf8', timeout: 8000, windowsHide: true });
        const hits = String(ls.stdout || '').split(/\r?\n/).filter((t) => t.trim())
          .map((t) => path.join(repo, t)).filter((f) => fs.existsSync(f) && fs.statSync(f).isFile());
        if (hits.length >= 1 && hits.every((f) => fileClaimsByDesign(f))) keep = false;
      } catch (_) { keep = true; }
      if (keep) kept.push(name);
    }
    const callers = trackedNamesWithCaller(kept.map((k) => path.basename(k)), repo);
    return kept.filter((k) => !callers.has(path.basename(k).toLowerCase()));
  } catch (_) { return names.slice(); }
}

// ---- PORTED: Get-WkWishScoreFromCommits (Get-WkDescentPassState.ps1 line 144) and its helpers ----
// Helpers: WishParagraphDetect.ps1 (Get-WkWishUnits), Test-WkWishReceiptLine.ps1, Get-WkSiblingChangedPaths.ps1,
// Get-WkWishWiredFilter.ps1 (Remove-WkWiredWishNames, Remove-WkSandboxOnlyWishNames).
// Returns {granted, penalty, total, ungranted}; a field that could not be measured stays null (ps1 $null, rendered "?").
// Total counts paragraph UNITS; granted, ungranted and the wired filter work on distinct NAMES, as in the ps1.
const WISH_FILE_SRC = '\\b([A-Za-z0-9][\\w.-]*\\.(?:ps1|psm1|sh|py|cs|ts|js))\\b';
const WISH_SKILL_SRC = 'wkappbot\\s+skill\\s+read\\s+(\\S+)';

function wishSplitHeading(lines) {
  wkLap('wishSplitHeading');
  const chunks = [];
  let buf = [];
  for (const ln of lines) {
    if (/^#+\s/.test(ln)) { if (buf.length > 0) { chunks.push(buf); buf = []; } continue; }
    buf.push(ln);
  }
  if (buf.length > 0) chunks.push(buf);
  return chunks;
}
function wishSplitBlank(lines) {
  wkLap('wishSplitBlank');
  const chunks = [];
  let buf = [];
  for (const ln of lines) {
    if (ln.trim().length === 0) { if (buf.length > 0) { chunks.push(buf); buf = []; } continue; }
    buf.push(ln);
  }
  if (buf.length > 0) chunks.push(buf);
  return chunks;
}
function wishSplitAnchor(lines, skillRx) {
  wkLap('wishSplitAnchor');
  const idx = [];
  lines.forEach((l, i) => { if (skillRx.test(l)) idx.push(i); });
  const units = [];
  let start = 0;
  for (const i of idx) { units.push(lines.slice(start, i + 1)); start = i + 1; }
  if (start < lines.length) units.push(lines.slice(start));
  return units;
}
function wishAnchorCount(lines, skillRx) {
  wkLap('wishAnchorCount');
  let c = 0;
  for (const l of lines) if (skillRx.test(l)) c++;
  return c;
}
// THE CASCADE: a chunk with <=1 anchor is final; 2+ anchors escalate to a blank-line split, then per-anchor cut.
function wishEscalate(lines, skillRx) {
  wkLap('wishEscalate');
  if (wishAnchorCount(lines, skillRx) <= 1) return [lines];
  const blank = wishSplitBlank(lines);
  if (blank.length > 1) {
    let out = [];
    for (const bp of blank) out = out.concat(wishEscalate(bp, skillRx));
    return out;
  }
  return wishSplitAnchor(lines, skillRx);
}
// Get-WkWishUnits: one entry per anchor-bearing unit that names at least one file (its distinct file names).
function wishUnits(lines) {
  wkLap('wishUnits');
  const fileRx = new RegExp(WISH_FILE_SRC, 'gi');
  const skillRx = new RegExp(WISH_SKILL_SRC, 'i');
  const units = [];
  for (const chunk of wishSplitHeading(lines)) {
    for (const u of wishEscalate(chunk, skillRx)) {
      const text = u.join('\n');
      if (!skillRx.test(text)) continue;
      const names = [];
      const seen = new Set();
      fileRx.lastIndex = 0;
      let m;
      while ((m = fileRx.exec(text)) !== null) {
        const k = m[1].toLowerCase();
        if (!seen.has(k)) { seen.add(k); names.push(m[1]); }
      }
      if (names.length > 0) units.push(names);
    }
  }
  return units;
}
function wishReceiptLine(line) {
  wkLap('wishReceiptLine');
  if (line == null) return false;
  const t = String(line).replace(/^[ *\-#>]+/, '');
  return /^(FLEET NAMES|NAMES:|SKILLS:|SKILLS EDITED:|INHERITED|FILES LANDED:)/i.test(t);
}
function wishStem(name) {
  wkLap('wishStem');
  const b = path.basename(String(name));
  const i = b.lastIndexOf('.');
  return i > 0 ? b.slice(0, i) : b;
}
// Get-WkSiblingChangedPaths: the two D:\ sibling repos, present only with a .git folder. On Linux both are absent.
function wishSiblingPaths(root, since) {
  wkLap('wishSiblingPaths');
  const out = [];
  try {
    if (!since || !root) return out;
    for (const s of ['D:\\GitHub\\wkappbot-kih', 'D:\\GitHub\\WKAppBot']) {
      if (s.toLowerCase() === String(root).toLowerCase()) continue;
      if (!fs.existsSync(path.join(s, '.git'))) continue;
      const g = gitRun(['-C', s, '-c', 'core.quotepath=false', 'log', '--format=', '--name-only', '--diff-filter=ACMR', '--since=' + since]);
      if (g) for (const p of g.out.split(/\r?\n/)) if (p.trim()) out.push(p);
    }
  } catch (_) { return []; }
  return out;
}
// Remove-WkSandboxOnlyWishNames: a name whose only tracked files live under .tmp/ is not open work.
function wishSandboxOnly(repoRoot, names) {
  wkLap('wishSandboxOnly');
  const list = names.filter(Boolean);
  if (!repoRoot || !fs.existsSync(repoRoot) || list.length === 0) return list;
  try {
    const args = ['-C', repoRoot, '-c', 'core.quotepath=false', 'ls-files', '--'];
    for (const n of list) { const leaf = path.basename(n); args.push('*/' + leaf, leaf); }
    const g = gitRun(args);
    if (!g || g.status > 1) return list;
    const paths = g.out.split(/\r?\n/).filter((p) => p);
    const sandbox = new Set();
    for (const n of list) {
      const leaf = path.basename(n).toLowerCase();
      const mine = paths.filter((p) => path.basename(p).toLowerCase() === leaf);
      if (mine.length === 0) continue;
      const outside = mine.filter((p) => !/(^|\/)\.tmp\//.test(p.replace(/\\/g, '/')));
      if (outside.length === 0) sandbox.add(leaf);
    }
    return list.filter((n) => !sandbox.has(path.basename(n).toLowerCase()));
  } catch (_) { return list; }
}
// Remove-WkWiredWishNames: one git grep per repository for the stems; a name with a real caller elsewhere is wired.
function wishWiredFilter(repoRoot, names) {
  wkLap('wishWiredFilter');
  const list = names.filter(Boolean);
  if (!repoRoot || !fs.existsSync(repoRoot) || list.length === 0) return list;
  try {
    const roots = [repoRoot];
    for (const sib of ['D:\\GitHub\\personal-docs', 'D:\\GitHub\\wkappbot-kih', 'D:\\GitHub\\WKAppBot']) {
      if (sib.toLowerCase() === String(repoRoot).toLowerCase()) continue;
      if (!fs.existsSync(path.join(sib, '.git'))) continue;
      roots.push(sib);
    }
    const wired = new Set();
    let anyAnswered = false;
    for (const r of roots) {
      const args = ['-C', r, '-c', 'core.quotepath=false', 'grep', '-I', '-o', '-w', '-F'];
      for (const n of list) args.push('-e', wishStem(n));
      args.push('--', '*.py', '*.ps1', '*.sh', '*.cmd', '*.yml', '*.cs', ':!*.md', ':!.tmp/*', ':!*-proto*', ':!*-probe*', ':!*.bak*');
      const g = cachedGrep(args, gitRun);
      if (!g || g.status > 1) continue;
      anyAnswered = true;
      for (const h of g.out.split(/\r?\n/)) {
        const i = h.lastIndexOf(':');
        if (i < 1) continue;
        const file = wishStem(h.substring(0, i)).toLowerCase();
        const sl = h.substring(i + 1).toLowerCase();
        if (file === sl || file === sl + '_selftest' || file === sl + '-selftest') continue;
        wired.add(sl);
      }
    }
    if (!anyAnswered) return list;
    const open = list.filter((n) => !wired.has(wishStem(n).toLowerCase()));
    return wishSandboxOnly(repoRoot, open);
  } catch (_) { return list; }
}
// Penalty: abandoned -proto files (created this session, named by no touched basename) in <root>/.tmp.
function wishPenalty(root, sessStart, touched) {
  wkLap('wishPenalty');
  let n = 0;
  try {
    const tmp = path.join(root, '.tmp');
    if (!fs.existsSync(tmp)) return 0;
    for (const base of fs.readdirSync(tmp)) {
      if (!/-proto\./.test(base)) continue;
      let st;
      try { st = fs.statSync(path.join(tmp, base)); } catch (_) { continue; }
      if (!st.isFile()) continue;
      if (sessStart && st.birthtime < sessStart) continue;
      if (/\.bak-|-unmarked|-syntax-err/.test(base)) continue;
      const subject = base.replace(/-(?:wired-)?proto\..*$/, '');
      if (!subject.trim()) continue;
      const sl = subject.toLowerCase();
      let hit = false;
      for (const t of touched) if (t.startsWith(sl)) { hit = true; break; }
      if (!hit) n++;
    }
  } catch (_) { /* fail open: the count so far */ }
  return n;
}
// Get-WkWishScoreFromCommits. Scores from the commit log and the letter's paragraph units, never from prose.
function wishScore(repoRoot, tp, env, moduleRoot) {
  wkLap('wishScore');
  const res = { granted: null, penalty: null, total: null, ungranted: [] };
  try {
    const e = env || process.env;
    if (str(e.WKROOT_SESSION_ID)) return res;
    const sessId = str(e.CLAUDE_CODE_SESSION_ID);
    if (sessId && moduleRoot && fs.existsSync(path.join(path.dirname(moduleRoot), '.tmp', 'wkroot-sessions', sessId + '.json'))) return res;
    const root = str(repoRoot).trim() ? str(repoRoot) : process.cwd();
    let sessStart = null;
    if (tp && fs.existsSync(tp)) sessStart = fs.statSync(tp).birthtime;
    const letter = path.join(root, 'HANDOFF.md');
    if (!fs.existsSync(letter)) return res;
    const raw = fs.readFileSync(letter, 'utf8');
    const lines = raw.split(/\r?\n/).filter((l) => !/^\s*\|/.test(l) && !wishReceiptLine(l));
    const units = wishUnits(lines);
    res.total = units.length;
    const wishes = [];
    const wSeen = new Set();
    for (const u of units) for (const n of u) { const k = n.toLowerCase(); if (!wSeen.has(k)) { wSeen.add(k); wishes.push(n); } }
    const gitLines = (args) => { const g = gitRun(args); return g ? g.out.split(/\r?\n/).filter((l) => l.trim()) : []; };
    const C = ['-C', root, '-c', 'core.quotepath=false'];
    const prev = gitLines(C.concat(['log', '-1', '--format=%H', '--', 'HANDOFF.md']))[0] || '';
    if (!prev.trim()) return res;
    const sinceIso = sessStart ? sessStart.toISOString() : null;
    let changed = sinceIso
      ? gitLines(C.concat(['log', '--format=', '--name-only', '--diff-filter=ACMR', '--since=' + sinceIso]))
      : gitLines(C.concat(['log', '--format=', '--name-only', '--diff-filter=ACMR', prev + '..HEAD']));
    const since2 = sinceIso || (gitLines(C.concat(['log', '-1', '--format=%cI', prev]))[0] || '');
    changed = changed.concat(wishSiblingPaths(root, since2));
    const touched = new Set();
    for (const p of changed) {
      if (!p || !p.trim()) continue;
      touched.add(path.basename(p.trim().replace(/^"|"$/g, '')).toLowerCase());
    }
    let granted = 0;
    const ungranted = [];
    for (const w of wishes) {
      const wl = w.toLowerCase();
      let hit = touched.has(wl);
      if (!hit) {
        for (const t of touched) {
          if (t.length > wl.length && t.endsWith(wl)) {
            const bc = t[t.length - wl.length - 1];
            if (bc === '.' || bc === '-') { hit = true; break; }
          }
        }
      }
      if (hit) granted++; else ungranted.push(w);
    }
    res.granted = granted;
    const tracked = new Set();
    for (const p of gitLines(C.concat(['ls-files']))) tracked.add(path.basename(p.trim().replace(/^"|"$/g, '')).toLowerCase());
    let filtered = tracked.size > 0 ? ungranted.filter((n) => tracked.has(n.toLowerCase())) : ungranted.slice();
    if (moduleRoot && fs.existsSync(path.join(moduleRoot, 'wkharness-guards-stop-checks', 'Get-WkWishWiredFilter.ps1'))) {
      filtered = wishWiredFilter(root, filtered);
    }
    res.ungranted = filtered;
    res.penalty = wishPenalty(root, sessStart, touched);
    return res;
  } catch (_) {
    return res;
  }
}

function str(x) { wkLap('str'); return x == null ? '' : String(x); }

function block(reason) { wkLap('block'); return { decision: 'block', reason: reason }; }

function allow() { wkLap('allow'); return { decision: 'allow', reason: '' }; }

function pad2(n) { wkLap('pad2'); return n < 10 ? '0' + n : String(n); }

function round(x, places) {
  wkLap('round');
  const f = Math.pow(10, places);
  return Math.round(x * f) / f;
}

// Get-WkLetterSizeLadder: phase-4 size nudge. Nothing under 5 MB; rungs 5 / 7 / 12 by size; one marker
// file per session and rung, so a repeat returns ''. Markers live under os.tmpdir()/wkjs-wkletter-ladder
// (never the ps1 .tmp/wkletter-ladder folder), so a shadow run cannot consume the ps1 markers.
function ladderText(mb, sid, root, ladderDir) {
  wkLap('ladderText');
  try {
    if (!(mb >= 5)) return '';
    const rung = mb >= 12 ? 12 : (mb >= 7 ? 7 : 5);
    const dir = ladderDir || path.join(os.tmpdir(), 'wkjs-wkletter-ladder');
    try { fs.mkdirSync(dir, { recursive: true }); } catch (_) {}
    const marker = path.join(dir, sid + '-' + rung + 'mb.txt');
    if (fs.existsSync(marker)) return '';
    try { fs.writeFileSync(marker, new Date().toISOString(), 'utf8'); } catch (_) {}
    if (rung === 12) return 'WKLETTER 12MB: transcript past 12MB -- spokesman should relaunch a rookie (wkroot keep ' + sid + ' <reason>)';
    if (rung === 7) return 'WKLETTER 7MB: transcript at ' + mb + 'MB -- compaction imminent. Run: wkletter (then retry letter commit if ready)';
    return 'WKLETTER 5MB: transcript at ' + mb + 'MB -- consider running wkletter before descent';
  } catch (_) {
    return '';
  }
}

// Get-WkStopFrameVerdict seat block: true when this session is the owner-named spokesman
// (a '## Seat:' line in SPOKESMAN.md names its id, or it has commanded a cloud ROOT).
// The ps1 wraps the whole block in try/catch and returns ALLOW on any throw, so this returns true on throw.
function isSeat(root, sid, tp, env, cwd) {
  wkLap('isSeat');
  try {
    const rid = str(env.CLAUDE_CODE_REMOTE_SESSION_ID).replace(/^[a-z]+_/i, '');
    const projDir = str(env.CLAUDE_PROJECT_DIR) || cwd;
    const cands = [...new Set([path.join(path.dirname(root), 'SPOKESMAN.md'), path.join(projDir, 'SPOKESMAN.md')])];
    for (const md of cands) {
      if (!fs.existsSync(md)) continue;
      const seatLines = fs.readFileSync(md, 'utf8').split(/\r?\n/).filter((l) => /^## Seat:/i.test(l));
      if (rid && seatLines.some((l) => l.includes(rid))) return true;
      if (sid && seatLines.some((l) => l.includes(sid))) return true;
    }
    // AUTO SEAT: a session that called create_session to command a cloud ROOT is a spokesman from that call on.
    if (tp && fs.existsSync(tp) && fs.readFileSync(tp, 'utf8').includes('"name":"mcp__claude-code-remote__create_session"')) return true;
    return false;
  } catch (_) {
    return true;
  }
}

// Queued mail for a commanded root: only when a wkroot session record exists and the inbox module is present.
function mailText(root, sid, deps) {
  wkLap('mailText');
  // Get-WkStopFrameVerdict.ps1 line 47 builds this path; pwsh Join-Path on Linux resolves the same folder (measured 2026-11-06).
  const rec = path.join(path.dirname(root), '.tmp', 'wkroot-sessions', sid + '.json');
  if (!fs.existsSync(rec)) return '';
  if (!fs.existsSync(path.join(root, 'wkroot-inbox-live.ps1'))) return '';
  return str(deps.inboxContext(sid, path.dirname(root)));
}

// ---- PORTED: Get-WkRootLiveInboxContext (wkroot-inbox-live.ps1) with Peek-WkRootInbox (wkroot-send.ps1 line 211) ----
// Peek only: the inbox file is read, never moved. Announce-once: the SHA1 of the trimmed, deduplicated text is kept under
// os.tmpdir()/wkjs-inbox-delivered/<sid>.announced, so a new message changes the hash and a repeat returns ''.
// The audit copy goes to that same os.tmpdir() folder, never the ps1 .tmp/wkroot-inbox-delivered folder.
// The inbox file it READS keeps the ps1 path: <repo>/.tmp/wkroot-inbox/<sid>.txt.
function inboxPeek(inboxDir, sid) {
  wkLap('inboxPeek');
  let out = '';
  const names = [str(sid)];
  if (str(sid).length > 8) names.push(str(sid).substring(0, 8));
  for (const n of names) {
    try {
      const f = path.join(inboxDir, n + '.txt');
      if (fs.existsSync(f)) out += fs.readFileSync(f, 'utf8').replace(/^﻿/, '');
    } catch (_) { /* an unreadable file is skipped, as the ps1 Peek does */ }
  }
  return out;
}
function inboxContext(sid, repoRoot) {
  wkLap('inboxContext');
  try {
    if (!str(sid).trim()) return '';
    const repo = str(repoRoot).trim() ? str(repoRoot) : process.cwd();
    const inboxDir = path.join(repo, '.tmp', 'wkroot-inbox');
    const raw = inboxPeek(inboxDir, sid);
    if (!raw.trim()) return '';
    // Where-Object { $_.Trim() } then Select-Object -Unique: nonblank lines, first occurrence kept, CASE-SENSITIVE (measured on pwsh 2026-11-06).
    const seen = new Set();
    const lines = [];
    for (const l of raw.split(/\r?\n/)) {
      if (!l.trim() || seen.has(l)) continue;
      seen.add(l);
      lines.push(l);
    }
    const t = lines.join('\n');
    const hash = crypto.createHash('sha1').update(Buffer.from(t.trim(), 'utf8')).digest('hex').toUpperCase();
    const dir = path.join(os.tmpdir(), 'wkjs-inbox-delivered');
    fs.mkdirSync(dir, { recursive: true });
    const seenFile = path.join(dir, str(sid) + '.announced');
    if (fs.existsSync(seenFile) && fs.readFileSync(seenFile, 'utf8').trim() === hash) return '';
    fs.writeFileSync(seenFile, hash, 'utf8');
    fs.appendFileSync(path.join(dir, str(sid) + '.txt'), '[' + new Date().toISOString() + '] ' + t.trim() + '\n', 'utf8');
    let firstLine = lines[0].trim();
    if (firstLine.length > 80) firstLine = firstLine.substring(0, 77) + '...';
    return '[inbox] ' + lines.length + ' queued message(s) for you -- read ' + path.join(inboxDir, str(sid) + '.txt') + '; first: ' + firstLine;
  } catch (_) {
    return '';
  }
}

// ---- PORTED: Get-WkSpokesmanStopState.ps1 (spokesmanState) with Test-WkSpokesmanStateChanged ----
// Order, as the ps1: pending agents in the last 200 KB of the transcript -> QUIET; commanded roots (session records whose
// Spokesman is this id): none alive -> QUIET (MIN-WORKER); any alive root or queued inbox bytes -> QUIET; otherwise the
// SPOKESMAN STATE text, suppressed for 600 s by its marker. NOT PORTED: Get-WkAsyncPendingFromIndex (wkhippo index); the ps1
// falls back to this same tail scan when that index is absent. Markers go under os.tmpdir()/wkjs-spkstate, never the ps1 folder.
const SPK_TAIL_BYTES = 204800;
const SPK_MARKER_AGE_S = 600;

function spkPendingFromTail(tp) {
  wkLap('spkPendingFromTail');
  try {
    if (!fs.existsSync(tp)) return false;
    const len = fs.statSync(tp).size;
    const take = Math.min(SPK_TAIL_BYTES, len);
    const buf = Buffer.alloc(take);
    const fd = fs.openSync(tp, 'r');
    try { fs.readSync(fd, buf, 0, take, len - take); } finally { fs.closeSync(fd); }
    const text = buf.toString('utf8');
    const launched = [];
    if (/Async agent launched successfully/i.test(text)) {
      for (const m of text.matchAll(/agentId:\s*([\w-]+)/gi)) if (m[1]) launched.push(m[1]);
    }
    for (const m of text.matchAll(/Command running in background with ID:\s*([\w-]+)/gi)) if (m[1]) launched.push(m[1]);
    const finished = new Set();
    for (const m of text.matchAll(/<task-id>([^<]+?)<\/task-id>[\s\S]*?<status>(?:completed|failed|killed)<\/status>/gi)) if (m[1]) finished.add(m[1]);
    return launched.some((id) => !finished.has(id));
  } catch (_) { return false; }
}
function spkCommandedRoots(sessionsDir, sid) {
  wkLap('spkCommandedRoots');
  const out = [];
  try {
    if (!fs.existsSync(sessionsDir)) return out;
    for (const name of fs.readdirSync(sessionsDir)) {
      if (!/\.json$/i.test(name)) continue;
      let rec = null;
      try { rec = JSON.parse(fs.readFileSync(path.join(sessionsDir, name), 'utf8')); } catch (_) { continue; }
      if (rec && rec.Spokesman && String(rec.Spokesman).toLowerCase() === str(sid).toLowerCase()) {
        out.push({ record: rec, sid: name.replace(/\.json$/i, '') });
      }
    }
  } catch (_) { /* unreadable roots are skipped, as the ps1 does */ }
  return out;
}
function spkAlive(pid) {
  wkLap('spkAlive');
  const n = Number(pid);
  if (!(n > 0)) return false;
  try { process.kill(n, 0); return true; } catch (e) { return !!e && e.code === 'EPERM'; }
}
function spkInboxBytes(inboxDir, sid) {
  wkLap('spkInboxBytes');
  try {
    const f = path.join(inboxDir, sid + '.txt');
    return fs.existsSync(f) ? fs.statSync(f).size : 0;
  } catch (_) { return 0; }
}
function spkEscalationDone(repo) {
  wkLap('spkEscalationDone');
  try {
    if (!str(repo).trim()) return false;
    const f = path.join(repo, '.tmp', 'sonnet-root-escalation.md');
    if (!fs.existsSync(f)) return false;
    const ls = fs.readFileSync(f, 'utf8').split(/\r?\n/);
    while (ls.length && ls[ls.length - 1] === '') ls.pop();
    return ls.length > 0 && /^DESCENT DONE/i.test(ls[ls.length - 1].trim());
  } catch (_) { return false; }
}
function spkStateChanged(sid, text, markerDir) {
  wkLap('spkStateChanged');
  try {
    fs.mkdirSync(markerDir, { recursive: true });
    const hash = crypto.createHash('sha1').update(Buffer.from(str(text), 'utf8')).digest('hex').toUpperCase();
    const marker = path.join(markerDir, 'spk-' + sid + '.state');
    if (fs.existsSync(marker)) {
      try {
        const parts = fs.readFileSync(marker, 'utf8').split('\n');
        if (parts.length >= 2) {
          const age = (Date.now() - new Date(parts[1].trim()).getTime()) / 1000;
          if (parts[0].trim() === hash && age < SPK_MARKER_AGE_S) return false;
        }
      } catch (_) { /* an unreadable marker counts as changed */ }
    }
    fs.writeFileSync(marker, hash + '\n' + new Date().toISOString(), 'utf8');
    return true;
  } catch (_) { return true; }
}
function spokesmanState(sid, tp, opts) {
  wkLap('spokesmanState');
  const result = { mode: 'NORMAL', text: '' };
  try {
    const sessionsDir = str(opts && opts.sessions);
    if (!str(sid).trim() || !str(tp).trim() || !sessionsDir.trim()) return result;
    const inboxDir = path.join(path.dirname(sessionsDir), 'wkroot-inbox');
    if (spkPendingFromTail(tp)) { result.mode = 'QUIET'; return result; }
    const roots = spkCommandedRoots(sessionsDir, sid);
    if (roots.length === 0) return result;
    const alive = roots.map((r) => spkAlive(r.record.ChildPid));
    if (!alive.some(Boolean)) {
      result.mode = 'QUIET';
      result.text = 'MIN-WORKER-REQUIRED: You have commanded roots but none are alive. Create at least one worker before stopping.';
      return result;
    }
    roots.forEach((r, i) => { if (alive[i] || spkInboxBytes(inboxDir, r.sid) > 0) { result.mode = 'QUIET'; } });
    if (result.mode === 'QUIET') return result;
    const lines = ['SPOKESMAN STATE'];
    let allDescentDone = true;
    roots.forEach((r, i) => {
      const rec = r.record;
      const dead = !alive[i];
      let nextAction = 'NONE';
      if (dead) {
        if (!spkEscalationDone(rec.Repo)) { nextAction = 'RESUME'; allDescentDone = false; }
      } else {
        allDescentDone = false;
      }
      lines.push(r.sid.substring(0, 8) + ' ' + str(rec.Model) + ' ' + (dead ? 'DEAD' : 'ALIVE') + ' ' + spkInboxBytes(inboxDir, r.sid) + ' ' + nextAction);
    });
    if (allDescentDone) return result;
    const stateText = lines.join('\n');
    result.mode = spkStateChanged(sid, stateText, path.join(os.tmpdir(), 'wkjs-spkstate')) ? 'STATE' : 'QUIET';
    result.text = result.mode === 'STATE' ? stateText : '';
    return result;
  } catch (_) {
    return { mode: 'NORMAL', text: '' };
  }
}

// Get-WkPaceLine: three numbers, printed only. The stamp file is wkjs-stoppace-<sid>.txt under the marker dir.
function paceLine(sid, tp, opts) {
  wkLap('paceLine');
  try {
    const now = opts.now || new Date();
    const dir = opts.markerDir || os.tmpdir();
    let sinceLast = 'unmeasured';
    if (sid && dir && fs.existsSync(dir)) {
      const stamp = path.join(dir, 'wkjs-stoppace-' + sid + '.txt');
      if (fs.existsSync(stamp)) {
        const prev = new Date(fs.readFileSync(stamp, 'utf8').trim());
        if (!isNaN(prev.getTime())) sinceLast = round((now - prev) / 1000, 1) + 's';
      }
      try { fs.writeFileSync(stamp, now.toISOString(), 'utf8'); } catch (_) {}
    }
    let sinceStart = 'unmeasured';
    let sizeMb = 'unmeasured';
    if (tp && fs.existsSync(tp)) {
      const st = fs.statSync(tp);
      const el = now.getTime() - (st.birthtimeMs || st.ctimeMs);
      const hours = Math.trunc(el / 3600000);
      const mins = Math.floor(el / 60000) % 60;
      sinceStart = hours > 0 ? hours + 'h' + mins + 'm' : mins + 'm';
      sizeMb = round(st.size / 1048576, 2) + ' MB';
    }
    return NL + pad2(now.getHours()) + ':' + pad2(now.getMinutes()) + ' NOW' + NL +
      'PACE: ' + sinceLast + ' since last stop | ' + sinceStart + ' session | ' + sizeMb;
  } catch (_) {
    return '';
  }
}

// Get-WkWishStateText: the method text past 3 MB (and past 5 MB), then the WISHES lines. Git scoring is injected.
function wishStateText(a) {
  wkLap('wishStateText');
  const steps = NL + 'FOR EACH WISH, IN THIS ORDER:' + NL +
    '  1. CHECK  -- is it already done? grep its call site. If done, close it; no new work.' + NL +
    '  2. REPAIR -- a parallel sector builds the fix under .tmp with a self-test.' + NL +
    '  3. VERIFY -- ROOT re-runs that self-test itself.' + NL +
    '  4. WIRE   -- ROOT copies the verified proto onto canonical, runs wirecheck, commits, pushes.' + NL +
    '    wkappbot skill read proto-to-live-wiring' + NL +
    '    wkappbot skill read agent-brief-standard-template';
  // The ps1 sets $method = $steps UNCONDITIONALLY (Get-WkDescentPassState.ps1 line 377), so the method
  // block prints on every stop; only the DO NOT STOP and PAST OMEGA paragraphs are gated on size.
  let method = steps;
  let descentDone = false;
  if (a.mb > 3 && a.tp && a.descentDoneAvailable) {
    try { descentDone = !!a.deps.descentDone(a.tp, a.root, a.root); } catch (_) { descentDone = false; }
  }
  if (a.mb > 3 && !descentDone) {
    method = steps + NL + NL +
      'DO NOT STOP. DO NOT ASK ABOUT DESCENDING. The owner current work outranks this line. Dispatch the sectors NOW, then write the letter only between tool calls while they run.' + NL +
      '    wkappbot skill read claude-session-handoff';
    if (a.mb > 5) {
      method = method + NL + NL +
        'PAST OMEGA. Every descent step gets a MANIFEST row -- file, function, skill, quote -- including one you could not finish, which carries its blocker instead. A wish you DISPROVED is closed too: receipt it, then delete its paragraph. Finally leave your WISHES and REGRETS -- the rows tell a successor what is broken, only these tell them what to want.' + NL +
        '    wkappbot skill read descent-letter-atlas' + NL +
        '    wkappbot skill read senior-letter-constitution';
    }
  }
  try {
    const sc = a.deps.wishScore(a.root, a.tp, a.env, a.moduleRoot) || {};
    const f = (v) => (v == null ? '?' : String(v));
    const wishLines = [
      "WISHES -- the owner's instructions, left by your predecessor. Fulfil each one; wiring alone closes nothing." +
      (a.env.WKROOT_SESSION_ID ? ' YOU ARE A SPOKESMAN-COMMANDED ROUND (WKROOT_SESSION_ID is set): these wishes belong to the descent root, not to you -- finish your order file, append your status line, and stop. Do not write NEEDS OWNER about them.' : ''),
      '  ' + f(sc.total) + ' wishes named in HANDOFF.md | touched by a commit this session: ' + f(sc.granted) + ' | protos abandoned: ' + f(sc.penalty),
    ];
    let ung = (sc.ungranted || []).map(String).filter((n) => !/([-_]selftest|_assault)\.(py|ps1|sh)$/i.test(n));
    ung = a.deps.byDesign(ung, a.root);
    if (ung.length > 0) {
      wishLines.push('  STILL OPEN, IN LETTER ORDER, no live caller found (' + ung.length + ' total): ' + ung.slice(0, 8).join(', '));
      if (ung.length > 8) wishLines.push('  ...and ' + (ung.length - 8) + ' more named in HANDOFF.md');
    }
    return NL + wishLines.join(NL) + method;
  } catch (_) {
    return method;
  }
}

// ---- PORTED: wkroot-lease.ps1 Test-WkSpokesmanStop (spokesmanStop) with Get-WkProcMap / Get-WkProcChain ----
// A lease is live when its child and its spokesman both still exist with the recorded start time; the spokesman must be
// an ancestor of the hook and the child must not. Lease files are READ from <repo>/.tmp/wkroot-leases, as the ps1 reads them.
// POSIX (linux, darwin): parent, start and args from one `ps -o ppid=,lstart=,args= -p PID` per pid, walked lazily.
// Windows: one powershell.exe CIM query (Win32_Process: ProcessId, ParentProcessId, Name, CreationDate), as Get-WkProcMap.
// Returns true / false like the ps1, or null when no process walk is available or anything throws (frameVerdict reads
// null as no lease, so the frame fires as it does today). NOT CHANGED: stale lease files are left in place, where the ps1
// deletes them; a stale lease never grants, so the verdict is the same.
const LEASE_DEPTH = 64;

function psRun(argv) {
  wkLap('psRun');
  const r = spawnSync(argv[0], argv.slice(1), { encoding: 'utf8', timeout: 8000, windowsHide: true, maxBuffer: 4 * 1024 * 1024 });
  if (r.error || r.status !== 0) return null;
  return String(r.stdout || '');
}

function posixProc(pid) {
  wkLap('posixProc');
  const out = psRun(['ps', '-o', 'ppid=,lstart=,args=', '-p', String(pid)]);
  if (out === null) return null;
  const m = /^\s*(\d+)\s+([A-Za-z]{3}\s+[A-Za-z]{3}\s+\d{1,2}\s+[\d:]+\s+\d{4})\s*(.*)$/.exec(out.split(/\r?\n/)[0]);
  if (!m) return null;
  // args is the command line; it is the Name equivalent the ps1 record carries, and the verdict does not read it (as the ps1 does not).
  return { parent: parseInt(m[1], 10), start: m[2].replace(/\s+/g, ' '), args: m[3].trim() };
}

function winProcMap() {
  wkLap('winProcMap');
  const script = "Get-CimInstance Win32_Process -Property ProcessId,ParentProcessId,Name,CreationDate -ErrorAction Stop | " +
    "ForEach-Object { [pscustomobject]@{ P = [int]$_.ProcessId; R = [int]$_.ParentProcessId; N = [string]$_.Name; " +
    "S = $(if ($_.CreationDate) { $_.CreationDate.ToUniversalTime().ToString('o') } else { '' }) } } | ConvertTo-Json -Compress";
  const out = psRun(['powershell.exe', '-NoProfile', '-NonInteractive', '-Command', script]);
  if (out === null || !out.trim()) return null;
  const rows = JSON.parse(out);
  const map = new Map();
  for (const p of (Array.isArray(rows) ? rows : [rows])) {
    map.set(Number(p.P), { parent: Number(p.R), name: String(p.N || ''), start: String(p.S || ''), args: '' });
  }
  return map;
}

// One lookup per call: pid -> { parent, start, args } or null. Null when no process walk is available on this platform.
function makeProcLookup() {
  wkLap('makeProcLookup');
  if (process.platform === 'win32') {
    const map = winProcMap();
    return map ? (pid) => map.get(pid) || null : null;
  }
  if (process.platform !== 'linux' && process.platform !== 'darwin') return null;
  const cache = new Map();
  return (pid) => { if (!cache.has(pid)) cache.set(pid, posixProc(pid)); return cache.get(pid); };
}

// Get-WkProcChain: the pid, then each parent, until a pid is unknown, repeats, or the 64-entry depth is reached.
function procChain(startPid, lookup) {
  wkLap('procChain');
  const chain = [];
  const seen = new Set();
  let cur = startPid;
  while (cur > 0 && !seen.has(cur) && chain.length < LEASE_DEPTH) {
    const p = lookup(cur);
    if (!p) break;
    seen.add(cur);
    chain.push(cur);
    cur = p.parent;
  }
  return chain;
}

// Test-WkSpokesmanStop. leaseDir = the ps1 lease folder; selfPid defaults to this process, as the ps1 default is $PID.
function spokesmanStopLease(leaseDir, selfPid) {
  wkLap('spokesmanStopLease');
  try {
    const dir = str(leaseDir);
    if (!dir.trim() || !fs.existsSync(dir)) return false;
    const files = fs.readdirSync(dir).filter((n) => /^lease-.*\.json$/i.test(n));
    if (files.length === 0) return false;
    const lookup = makeProcLookup();
    if (!lookup) return null;
    const self = selfPid == null ? process.pid : Number(selfPid);
    const chain = procChain(self, lookup);
    if (chain.length === 0) return null;
    for (const n of files) {
      try {
        const l = JSON.parse(fs.readFileSync(path.join(dir, n), 'utf8'));
        const c = Number(l.ChildPid);
        const s = Number(l.SpokesmanPid);
        const cp = lookup(c);
        const sp = lookup(s);
        const alive = !!cp && cp.start === str(l.ChildStart) && !!sp && sp.start === str(l.SpokesmanStart);
        if (!alive) continue;
        if (chain.includes(s) && !chain.includes(c)) return true;
      } catch (_) {
        continue;
      }
    }
    return false;
  } catch (_) {
    return null;
  }
}

// Get-WkStopFrameVerdict. args = {transcriptPath, moduleRoot, stopHookActive}; opts = {cwd, env, now, markerDir, deps}.
function frameVerdict(args, opts) {
  wkLap('frameVerdict');
  try {
    const o = opts || {};
    const env = o.env || process.env;
    const cwd = o.cwd || process.cwd();
    const deps = Object.assign({}, DEFAULT_DEPS, o.deps || {});
    const tp = str(args && args.transcriptPath);
    if (!tp.trim() || !fs.existsSync(tp)) return allow();
    const root = str(args && args.moduleRoot);
    if (!root.trim()) return allow();
    if (!fs.existsSync(path.join(root, 'wkharness-guards-stop-checks', 'Get-WkDescentPassState.ps1'))) return allow();
    const sid = path.basename(tp, path.extname(tp));

    const mail = mailText(root, sid, deps);
    if (mail) return block(mail);

    const sp = deps.spokesmanState(sid, tp, { sessions: path.join(path.dirname(root), '.tmp', 'wkroot-sessions') }) || {};
    if (sp.mode === 'QUIET') return allow();
    if (sp.mode === 'STATE') return block(str(sp.text));

    if (deps.stopConsecutive(tp, sid, root)) return allow();
    if (fs.existsSync(path.join(root, 'wkroot-lease.ps1')) &&
        deps.spokesmanStop(path.join(path.dirname(root), '.tmp', 'wkroot-leases'))) return allow();
    if (isSeat(root, sid, tp, env, cwd)) return allow();

    const ddAvail = fs.existsSync(path.join(root, 'wkharness-guards-stop-checks', 'Test-WkStopDescentDoneInSession.ps1'));
    if (ddAvail && deps.descentDone(tp, root, cwd)) return allow();

    const mb = round(fs.statSync(tp).size / 1048576, 2);
    const ladder = str(deps.ladderText(mb, sid, root, o.ladderDir));
    const pace = paceLine(sid, tp, { markerDir: o.markerDir || deps.markerDir, now: o.now });
    const wish = wishStateText({ root: cwd, moduleRoot: root, mb: mb, tp: tp, env: env, deps: deps, descentDoneAvailable: ddAvail });
    let frame = (pace + wish).trimStart();
    if (ladder.trim()) frame = (ladder + NL + frame).trimStart();
    if (!frame.trim()) return allow();
    return block(frame);
  } catch (_) {
    return allow();
  }
}

// Get-WkStopAllFailures: every paragraph-level lint failure of one reply. Lint engine runs as a child (8 s cap).
// opts = {moduleRoot (the tools dir holding wkharness-claude-stop), shell, deps: {runLint}}.
function allFailures(replyText, transcriptPath, sessionId, opts) {
  wkLap('allFailures');
  let draft = '';
  try {
    const o = opts || {};
    const deps = Object.assign({}, DEFAULT_DEPS, o.deps || {});
    if (!str(replyText).trim() || !o.moduleRoot) return '';
    const lintMod = path.join(o.moduleRoot, 'wkharness-claude-stop', 'Invoke-WkStopLint.ps1');
    if (!fs.existsSync(lintMod)) return '';
    draft = path.join(os.tmpdir(), 'wkjs-allfail-' + crypto.randomBytes(8).toString('hex') + '.txt');
    fs.writeFileSync(draft, str(replyText), 'utf8');
    const q = (s) => "'" + str(s).replace(/'/g, "''") + "'";
    const cmd = '[Console]::OutputEncoding = [System.Text.Encoding]::UTF8; . ' + q(lintMod) +
      '; Invoke-WkStopLint -DraftFile ' + q(draft) + ' -TranscriptPath ' + q(transcriptPath) +
      ' -SessionId ' + q(sessionId) + ' | ForEach-Object { $_ }';
    const enc = Buffer.from(cmd, 'utf16le').toString('base64');
    let stdout = null;
    if (deps.runLint) {
      stdout = deps.runLint(enc);
    } else {
      const shell = o.shell || (process.platform === 'win32' ? 'powershell.exe' : 'pwsh');
      const r = spawnSync(shell, ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-EncodedCommand', enc],
        { encoding: 'utf8', timeout: 8000, windowsHide: true, maxBuffer: 16 * 1024 * 1024 });
      if (r.error) return '';
      stdout = r.stdout;
    }
    if (stdout == null) return '';
    const fail = String(stdout).split(/\r?\n/).filter((l) => /^(paragraph \d+ |whole reply )/i.test(l));
    if (fail.length === 0) return '';
    let joined = fail.join(NL);
    if (joined.length > CAP_CHARS) joined = joined.substring(0, CAP_CHARS) + ' ...(cut at ' + CAP_CHARS + ' chars)';
    return joined;
  } catch (_) {
    return '';
  } finally {
    if (draft) { try { fs.unlinkSync(draft); } catch (_) {} }
  }
}

// Stop-hook check entry. Returns null (allow) or { deny: text }. SubagentStop is always allowed.
function check(ctx) {
  wkLap('check');
  try {
    const input = (ctx && ctx.input) || {};
    if (input.hook_event_name === 'SubagentStop' || input.agent_id) return null;
    const v = frameVerdict(
      { transcriptPath: input.transcript_path, moduleRoot: path.join(ctx.repoRoot, 'tools'), stopHookActive: !!input.stop_hook_active },
      { cwd: ctx.cwd, env: ctx.env || process.env, deps: ctx.deps });
    return v.decision === 'block' ? { deny: v.reason } : null;
  } catch (_) {
    return null;
  }
}

module.exports = {
  name: 'stop-frame', event: 'stop', tag: 'stop-frame', order: 20,
  check, frameVerdict, allFailures, paceLine, wishStateText, isSeat, DEFAULT_DEPS,
};
