'use strict';
// JS port of Get-WkCommitterModel (tools/wkharness-agent-name.ps1 lines 439-772) as the post hook calls it: no
// -SessionId, no -StartPid (ps1 post line 104). The post hook's active-session twin needs the model, the subagent
// test and the newest claude pid; this module gives all three from ONE process snapshot (a Map pid -> process).
//
// Resolution order, as the ps1:
//   0. CODEX_THREAD_ID set -> Resolve-WkCodexThreadModel. NOT PORTED: returns notPorted (the twin writes nothing).
//   1. bare acting model (Get-WkActingModelBare, ps1 lines 363-437): the cwd-matched transcript written within 180 s of
//      the start of claude's direct child; claude-shaped results only (ps1 line 528).
//   -  prewarm cache: Read-WkPrewarmCache is not loaded in the post hook, so the ps1 skips it (ps1 lines 535-547). Skipped.
//   2. process walk over the snapshot (ps1 lines 559-614): the first AI host in the chain; a family --model flag wins.
//   2b. time-join (ps1 lines 616-637): claude and codex ported (codex reads its rollout day folders, codexRolloutModel); gemini and agy resolvers are NOT PORTED (notPorted).
//   2c. family default: gemini -> gemini-pro, codex -> codex-mini; agy NOT PORTED (ps1 lines 641-645).
//   3. active-session file (Get-WkActiveSessionModel, ps1 lines 37-69), 8 hour window.
//   4. newest cwd transcript written after the host start, last line only (ps1 lines 656-707); skipped when the walk was cut.
//   5a/5b. agy process or a fresh gemini log when no claude host was seen: NOT PORTED (notPorted).
//   then ROOT. Any throw -> UNKNOWN (ps1 outer catch).
// Every name the ps1 compares with -eq / -ne / -match compares here without case, as PowerShell does.
// Seams (opts): env, homeDir (ps1 $env:USERPROFILE), cwd (ps1 Get-Location), pid (ps1 $PID), procMap, now, fs.

const fs = require('fs');
const os = require('os');
const path = require('path');
const { spawnSync } = require('child_process');

let wkLap = function () {};
try {
  const c = require('../../contract.js');
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) { /* no-op mark */ }

const NOT_PORTED = 'NOT-PORTED';
const CLAUDE_SHAPED = /^(claude|opus|sonnet|haiku)/i; // ps1 lines 520, 526
const AGENT_WRAPPER = /\bAgent\.(?:cmd|ps1)\b/i; // ps1 line 595

// model-detect/<family>.ps1 host tests and --model parses, in the ps1 family order (agent-name-preload.ps1 lines 19-25).
const FAMILIES = [
  { n: 'agy',
    host: (name, cmd) => /^agy(?:\.exe)?$/i.test(name) || /(?:[\\/])agy(?:\.exe)?\b/i.test(cmd),
    arg: (cmd) => { if (!String(cmd).trim()) return null; const m = /(?:--model|-m)[=\s]+([A-Za-z0-9._()\- ]+?)(?:\s+--|$|\s+-[a-z])/i.exec(cmd); return m ? m[1].trim() : null; } },
  { n: 'gemini',
    host: (name, cmd) => /^(gemini|wkgemini|gemini-cli)(?:\.exe)?$/i.test(name) || /\bgemini(?:-cli)?\b/i.test(cmd),
    arg: (cmd) => flagArg(cmd) },
  { n: 'codex',
    host: (name, cmd) => /^codex/i.test(name) || /\bcodex\s+(?:exec|resume|apply|fork)\b/i.test(cmd),
    arg: (cmd) => flagArg(cmd) },
  { n: 'claude',
    host: (name) => /^claude(?:\.exe(?:\.old\.\d+)?)?$/i.test(name),
    arg: (cmd) => flagArg(cmd) },
];

// claude.ps1 / codex.ps1 / gemini.ps1: (?i)(?:--model|-m)[=\s]+([A-Za-z0-9._()\-]+)
function flagArg(cmd) {
  wkLap('committer-model: flagArg');
  if (!String(cmd || '').trim()) return null;
  const m = /(?:--model|-m)[=\s]+([A-Za-z0-9._()\-]+)/i.exec(cmd);
  return m ? m[1] : null;
}

// ConvertTo-WkVersionStrippedModel (ps1 lines 71-88).
function versionStrip(model) {
  wkLap('committer-model: versionStrip');
  if (model === null || model === undefined) return model;
  let s = String(model);
  if (!s.trim() || ['ROOT', 'UNKNOWN'].includes(s.toUpperCase())) return s;
  let suffix = '';
  if (/\s*\(ROOT\)\s*$/i.test(s)) { suffix = ' (ROOT)'; s = s.replace(/\s*\(ROOT\)\s*$/i, ''); }
  const kept = s.split('-').filter((p) => p !== '' && !/^\d+(?:\.\d+)*$/.test(p) && !/^\d{6,}$/.test(p));
  const base = kept.join('-');
  if (!base.trim()) return s + suffix;
  return base + suffix;
}

// ConvertFrom-Json property lookup ignores case.
function ciGet(o, key) {
  wkLap('committer-model: ciGet');
  if (!o || typeof o !== 'object') return undefined;
  if (Object.prototype.hasOwnProperty.call(o, key)) return o[key];
  const low = key.toLowerCase();
  for (const k of Object.keys(o)) if (k.toLowerCase() === low) return o[k];
  return undefined;
}
function truthy(v) {
  wkLap('committer-model: truthy');
  return !(v === null || v === undefined || v === false || v === '' || v === 0);
}

// One transcript line -> message.model, else model, else null (ps1 lines 263, 425, 701).
function lineModel(ln) {
  wkLap('committer-model: lineModel');
  let j;
  try { j = JSON.parse(ln); } catch (_) { return null; }
  const msg = ciGet(j, 'message');
  const mm = ciGet(msg, 'model');
  if (truthy(mm)) return String(mm);
  const m = ciGet(j, 'model');
  return truthy(m) ? String(m) : null;
}

function stripBom(s) {
  wkLap('committer-model: stripBom');
  return s.charCodeAt(0) === 0xfeff ? s.slice(1) : s;
}

// Get-Content line split: CRLF, LF or CR. A BOM goes.
function readLines(fsx, file) {
  wkLap('committer-model: readLines');
  try { return stripBom(fsx.readFileSync(file, 'utf8')).split(/\r\n|\n|\r/).filter((l, i, a) => !(i === a.length - 1 && l === '')); } catch (_) { return []; }
}
function firstNonEmpty(lines) {
  wkLap('committer-model: firstNonEmpty');
  for (const l of lines) if (l.trim() !== '') return l; return null;
}

// Get-WkActingModelTailLines (ps1 lines 328-361): seek-from-end windows of 128 KB, 512 KB, 2 MB, 8 MB.
function tailLines(fsx, file, count) {
  wkLap('committer-model: tailLines');
  try {
    if (!fsx.existsSync(file)) return [];
    let kb = 128;
    for (;;) {
      const fd = fsx.openSync(file, 'r');
      let buf;
      let reachedStart;
      try {
        const size = fsx.fstatSync(fd).size;
        const n = Math.min(kb * 1024, size);
        reachedStart = n >= size;
        buf = Buffer.alloc(n);
        fsx.readSync(fd, buf, 0, n, size - n);
      } finally { fsx.closeSync(fd); }
      let lines = buf.toString('utf8').replace(/\r/g, '').split('\n');
      if (!reachedStart && lines.length > 0) lines = lines.slice(1);
      if (lines.length > 0 && lines[lines.length - 1] === '') lines = lines.slice(0, -1);
      if (reachedStart || lines.length >= count || kb >= 8192) return lines.length <= count ? lines : lines.slice(lines.length - count);
      kb *= 4;
    }
  } catch (_) { return []; }
}

// Get-ChildItem -Filter '*.jsonl' [-Recurse] -File.
function listJsonl(fsx, dir, recurse) {
  wkLap('committer-model: listJsonl');
  const out = [];
  const walk = (d) => {
    let ents;
    try { ents = fsx.readdirSync(d, { withFileTypes: true }); } catch (_) { return; }
    for (const e of ents) {
      const p = path.join(d, e.name);
      if (e.isDirectory()) { if (recurse) walk(p); continue; }
      if (e.isFile() && /\.jsonl$/i.test(e.name)) {
        try { const st = fsx.statSync(p); out.push({ file: p, mtime: st.mtimeMs, ctime: st.birthtimeMs || st.ctimeMs }); } catch (_) { /* gone */ }
      }
    }
  };
  walk(dir);
  return out;
}

function exists(fsx, p) {
  wkLap('committer-model: exists');
  try { return fsx.existsSync(p); } catch (_) { return false; }
}
const norm = (s) => String(s).replace(/\\/g, '/');
const same = (a, b) => String(a).toLowerCase() === String(b).toLowerCase();
// ps1 '-replace [/\\:], - -replace ^-|-$' : one leading and one trailing dash go.
function slugOne(cwd) {
  wkLap('committer-model: slugOne');
  return String(cwd).replace(/[\/\\:]/g, '-').replace(/^-|-$/g, '');
}
// ps1 '.Replace(...).Trim(-)' (Get-WkActingModelBare, ps1 line 374): every leading and trailing dash goes.
function slugTrim(cwd) {
  wkLap('committer-model: slugTrim');
  return String(cwd).replace(/[\/\\:]/g, '-').replace(/^-+|-+$/g, '');
}
function projectsDir(home) {
  wkLap('committer-model: projectsDir');
  return path.join(home, '.claude', 'projects');
}

// Get-WkActingModelBare (ps1 lines 363-437).
function actingModelBare(o) {
  wkLap('committer-model: actingModelBare');
  try {
    const curNorm = norm(o.cwd);
    const proj = path.join(projectsDir(o.home), slugTrim(o.cwd));
    if (!exists(o.fs, proj)) return null;
    let anchor = null;
    if (o.procMap) {
      let cur = o.pid;
      let prevStart = null;
      for (let i = 0; i < 20; i++) {
        const p = o.procMap.get(cur);
        if (!p) break;
        if (/^claude/i.test(String(p.name || ''))) { if (prevStart) anchor = prevStart.getTime(); break; }
        prevStart = p.start;
        const pp = Number(p.parent);
        if (!(pp > 0) || pp === cur) break;
        cur = pp;
      }
    }
    if (!anchor) anchor = o.now.getTime();
    const cands = listJsonl(o.fs, proj, true)
      .map((c) => ({ ...c, gap: Math.abs(c.mtime - anchor) / 1000 }))
      .filter((c) => c.gap <= 180)
      .sort((a, b) => a.gap - b.gap);
    for (const c of cands) {
      let fcwd = '';
      const head = firstNonEmpty(readLines(o.fs, c.file).slice(0, 6));
      if (head) { try { const v = ciGet(JSON.parse(head), 'cwd'); fcwd = norm(v === null || v === undefined ? '' : v); } catch (_) { fcwd = ''; } }
      if (fcwd && !same(fcwd, curNorm)) continue;
      let model = null;
      for (const ln of tailLines(o.fs, c.file, 120)) {
        if (ln.trim() === '') continue;
        const m = lineModel(ln);
        if (m) model = m;
      }
      if (model) return model;
    }
    return null;
  } catch (_) { return null; }
}

// Get-WkModelFromSessionTail without -SessionId (ps1 lines 226-326, the time-join half).
function sessionTailJoin(o, dir, hostStart, windowSec) {
  wkLap('committer-model: sessionTailJoin');
  try {
    if (!hostStart || !exists(o.fs, dir)) return null;
    const cands = listJsonl(o.fs, dir, true)
      .map((c) => ({ ...c, gap: Math.abs(c.ctime - hostStart.getTime()) / 1000 }))
      .filter((c) => c.gap <= windowSec)
      .sort((a, b) => a.gap - b.gap);
    if (cands.length === 0) return null;
    const curNorm = norm(o.cwd);
    let pick = null;
    for (const c of cands) {
      const first = firstNonEmpty(readLines(o.fs, c.file));
      if (!first) continue;
      try { const v = ciGet(JSON.parse(first), 'cwd'); if (truthy(v) && same(norm(v), curNorm)) { pick = c; break; } } catch (_) { /* next */ }
    }
    if (!pick) pick = cands[0];
    let last = null;
    for (const ln of readLines(o.fs, pick.file)) {
      if (ln.trim() === '') continue;
      const m = lineModel(ln);
      if (m) last = m;
    }
    return last;
  } catch (_) { return null; }
}

// Codex time-join (model-detect/codex.ps1 Find-WkCodexRolloutNear + Get-WkCodexRolloutModel). A Codex rollout is
// ~/.codex/sessions/YYYY/MM/DD/rollout-YYYY-MM-DDTHH-MM-SS-<thread-id>.jsonl in LOCAL-time day folders, session_meta
// first (payload.cwd), the model on turn_context lines at payload.model. sessionTailJoin above walked the whole tree,
// checked a top-level cwd and read message.model / model over every line, so for Codex it scanned everything and found
// nothing. This reads the host-start day folder and its two neighbours, one head line per candidate, and seek-from-end
// windows of the picked file.
const ROLLOUT_NAME = /^rollout-(\d{4})-(\d{2})-(\d{2})T(\d{2})-(\d{2})-(\d{2})-.+\.jsonl$/i;
function codexDayDir(root, d) {
  wkLap('committer-model: codexDayDir');
  const pad = (n) => String(n).padStart(2, '0');
  return path.join(root, String(d.getFullYear()), pad(d.getMonth() + 1), pad(d.getDate()));
}
function codexTurnModel(fsx, file, cwdNorm) {
  wkLap('committer-model: codexTurnModel');
  try {
    const fd = fsx.openSync(file, 'r');
    try {
      const size = fsx.fstatSync(fd).size;
      for (const win of [256 * 1024, 2 * 1024 * 1024, 16 * 1024 * 1024]) {
        const n = Math.min(win, size);
        const buf = Buffer.alloc(n);
        fsx.readSync(fd, buf, 0, n, size - n);
        const lines = buf.toString('utf8').split(/\r?\n/);
        const first = n < size ? 1 : 0;
        for (let i = lines.length - 1; i >= first; i--) {
          const ln = lines[i];
          if (!/"type"\s*:\s*"turn_context"/.test(ln)) continue;
          let j;
          try { j = JSON.parse(ln); } catch (_) { continue; }
          const pl = ciGet(j, 'payload') || {};
          const tc = ciGet(pl, 'cwd');
          if (cwdNorm && truthy(tc) && !same(norm(tc).replace(/\/+$/, ''), cwdNorm)) continue;
          const m = ciGet(pl, 'model');
          if (truthy(m)) return String(m);
        }
        if (n >= size) break;
      }
    } finally { fsx.closeSync(fd); }
  } catch (_) { /* fail-open */ }
  return null;
}
function codexRolloutModel(o, hostStart, windowSec) {
  wkLap('committer-model: codexRolloutModel');
  try {
    const root = path.join(o.home, '.codex', 'sessions');
    if (!hostStart || !exists(o.fs, root)) return null;
    const day = 24 * 3600 * 1000;
    const cands = [];
    for (const off of [0, -day, day]) {
      const dir = codexDayDir(root, new Date(hostStart.getTime() + off));
      let names;
      try { names = o.fs.readdirSync(dir); } catch (_) { continue; }
      for (const nm of names) {
        const m = ROLLOUT_NAME.exec(nm);
        if (!m) continue;
        const ts = new Date(+m[1], +m[2] - 1, +m[3], +m[4], +m[5], +m[6]).getTime();
        const gap = Math.abs(ts - hostStart.getTime()) / 1000;
        if (gap <= windowSec) cands.push({ file: path.join(dir, nm), gap });
      }
    }
    if (cands.length === 0) return null;
    cands.sort((a, b) => a.gap - b.gap);
    const curNorm = norm(o.cwd).replace(/\/+$/, '');
    let pick = cands[0];
    for (const c of cands) {
      const head = tailHead(o.fs, c.file);
      let hc = '';
      try { const j = JSON.parse(head); const v = ciGet(ciGet(j, 'payload') || {}, 'cwd'); hc = truthy(v) ? norm(v).replace(/\/+$/, '') : ''; } catch (_) { hc = ''; }
      if (hc && same(hc, curNorm)) { pick = c; break; }
    }
    return codexTurnModel(o.fs, pick.file, curNorm);
  } catch (_) { return null; }
}
// The first line only: session_meta can be long (it carries the instructions), so read up to 1 MB and cut at the newline.
function tailHead(fsx, file) {
  wkLap('committer-model: tailHead');
  try {
    const fd = fsx.openSync(file, 'r');
    try {
      const buf = Buffer.alloc(Math.min(1024 * 1024, fsx.fstatSync(fd).size));
      fsx.readSync(fd, buf, 0, buf.length, 0);
      const s = stripBom(buf.toString('utf8'));
      const at = s.search(/\r?\n/);
      return at >= 0 ? s.slice(0, at) : s;
    } finally { fsx.closeSync(fd); }
  } catch (_) { return ''; }
}

// Get-WkActiveSessionModel (ps1 lines 37-69).
function activeSessionModel(o) {
  wkLap('committer-model: activeSessionModel');
  try {
    const file = path.join(o.home, '.claude', 'wkharness', 'active-session-' + slugOne(o.cwd) + '.json');
    if (!exists(o.fs, file)) return null;
    const j = JSON.parse(stripBom(o.fs.readFileSync(file, 'utf8')));
    const model = ciGet(j, 'model');
    const jcwd = ciGet(j, 'cwd');
    if (!(truthy(model) && truthy(jcwd))) return null;
    if (!same(norm(jcwd), norm(o.cwd))) return null;
    const tsRaw = ciGet(j, 'ts');
    let age = null;
    if (truthy(tsRaw)) { const t = Date.parse(String(tsRaw)); if (!Number.isNaN(t)) age = (o.now.getTime() - t) / 1000; }
    if (age === null) age = (o.now.getTime() - o.fs.statSync(file).mtimeMs) / 1000;
    if (age > 28800) return null;
    return model;
  } catch (_) { return null; }
}

// ps1 lines 656-707: newest cwd transcript written at or after the host start; its last non-empty line.
function newestTranscriptModel(o, hostStart) {
  wkLap('committer-model: newestTranscriptModel');
  try {
    const dir = path.join(projectsDir(o.home), slugOne(o.cwd));
    if (!exists(o.fs, dir)) return null;
    const start = hostStart ? hostStart.getTime() : -Infinity;
    const newest = listJsonl(o.fs, dir, true).filter((c) => c.mtime >= start).sort((a, b) => b.mtime - a.mtime)[0];
    if (!newest) return null;
    const lines = readLines(o.fs, newest.file).filter((l) => l.trim() !== '');
    if (lines.length === 0) return null;
    return lineModel(lines[lines.length - 1]);
  } catch (_) { return null; }
}

// Get-WkCommitterModel as the post hook calls it. Returns { model, notPorted, reason }.
function resolve(opts) {
  wkLap('committer-model: resolve');
  const o = {
    env: (opts && opts.env) || process.env,
    home: String((opts && opts.homeDir) || os.homedir()),
    cwd: String((opts && opts.cwd) || process.cwd()),
    pid: Number((opts && opts.pid) || process.pid),
    procMap: opts && opts.procMap instanceof Map ? opts.procMap : new Map(),
    now: opts && opts.now instanceof Date ? opts.now : new Date(),
    fs: (opts && opts.fs) || fs,
  };
  const out = (model, reason) => ({ model, notPorted: model === NOT_PORTED, reason });
  try {
    if (truthy(String(o.env.CODEX_THREAD_ID || '').trim())) return out(NOT_PORTED, 'codex-thread');
    const bare = actingModelBare(o);
    if (bare && CLAUDE_SHAPED.test(bare)) return out(versionStrip(bare), 'bare');

    let aiFamily = null;
    let aiHostStart = null;
    let sawClaudeHost = false;
    let walkCut = false;
    const visited = new Set();
    let cur = o.pid;
    while (cur > 0 && !visited.has(cur)) {
      visited.add(cur);
      const p = o.procMap.get(cur);
      if (!p) { walkCut = true; break; }
      const cmd = String(p.cmd || '');
      const name = String(p.name || '');
      let found = false;
      if (!AGENT_WRAPPER.test(cmd)) {
        for (const fd of FAMILIES) {
          if (!fd.host(name, cmd)) continue;
          if (fd.n === 'claude') sawClaudeHost = true;
          const raw = fd.arg(cmd);
          if (raw) return out(versionStrip(raw), 'flag-' + fd.n);
          if (!aiFamily) { aiFamily = fd.n; aiHostStart = p.start || null; }
          found = true;
          break;
        }
      }
      if (found) break;
      const parent = Number(p.parent);
      if (!(parent > 0) || parent === cur) break;
      cur = parent;
    }

    if (aiFamily && aiHostStart) {
      if (aiFamily === 'gemini' || aiFamily === 'agy') return out(NOT_PORTED, 'timejoin-' + aiFamily);
      const tj = aiFamily === 'claude'
        ? sessionTailJoin(o, path.join(projectsDir(o.home), slugOne(o.cwd)), aiHostStart, 1800)
        : codexRolloutModel(o, aiHostStart, 1800);
      if (tj) return out(versionStrip(tj), 'timejoin-' + aiFamily);
    }
    if (aiFamily === 'agy') return out(NOT_PORTED, 'default-agy'); // ps1 line 642: Resolve-WkAgyModel
    if (aiFamily === 'gemini') return out('gemini-pro', 'default-gemini'); // ps1 line 643
    if (aiFamily === 'codex') return out('codex-mini', 'default-codex'); // ps1 line 644

    const sm = activeSessionModel(o);
    if (sm) return out(versionStrip(sm), 'active-session');

    if (!walkCut) {
      const nm = newestTranscriptModel(o, aiHostStart);
      if (nm) return out(versionStrip(nm), 'newest-transcript');
    }

    if (!sawClaudeHost) {
      for (const p of o.procMap.values()) if (/^agy(?:\.exe)?$/i.test(String(p.name || ''))) return out(NOT_PORTED, 'agy-alive');
      if (!walkCut) {
        try {
          const log = path.join(o.home, '.gemini', 'tmp', path.basename(o.cwd.replace(/[\\/]+$/, '')), 'logs.json');
          if (exists(o.fs, log) && (o.now.getTime() - o.fs.statSync(log).mtimeMs) / 60000 < 5) return out(NOT_PORTED, 'gemini-log');
        } catch (_) { /* fail-open */ }
      }
    }
    return out('ROOT', 'root');
  } catch (_) {
    return out('UNKNOWN', 'throw');
  }
}

// ps1 post lines 118-120: the first ancestor whose command line carries a --model flag; a non-claude one is a subagent.
const SUBAGENT_FLAG = /(?:(?:^|\s)--model(?=[\s=])|(?:^|\s)-m(?:odel)?\b)[\s=]+[A-Za-z0-9]/i;
function isSubagent(procMap, startPid) {
  wkLap('committer-model: isSubagent');
  const seen = new Set();
  let cur = Number(startPid);
  while (cur > 0 && !seen.has(cur)) {
    seen.add(cur);
    const p = procMap.get(cur);
    if (!p) break;
    if (SUBAGENT_FLAG.test(String(p.cmd || ''))) return !/^claude/i.test(String(p.name || ''));
    const parent = Number(p.parent);
    if (!(parent > 0) || parent === cur) break;
    cur = parent;
  }
  return false;
}

// ps1 post line 138: Get-Process -Name claude, newest StartTime first. 0 when none.
function newestClaudePid(procMap) {
  wkLap('committer-model: newestClaudePid');
  let best = null;
  for (const [pid, p] of procMap) {
    if (!/^claude\.exe$/i.test(String(p.name || '')) && !/^claude$/i.test(String(p.name || ''))) continue;
    const t = p.start ? p.start.getTime() : -Infinity;
    if (!best || t > best.t) best = { pid, t };
  }
  return best ? Number(best.pid) : 0;
}

// One Win32_Process snapshot (ps1 Get-WkAgentProcMap CIM fallback, lines 205-212): pid -> { parent, name, cmd, start }.
// null when the query fails; the caller then walks an empty map, as the ps1 does after its catch.
function winProcMap() {
  wkLap('committer-model: winProcMap');
  try {
    const script = "Get-CimInstance Win32_Process -Property ProcessId,ParentProcessId,Name,CommandLine,CreationDate -ErrorAction Stop | " +
      "ForEach-Object { [pscustomobject]@{ P = [int]$_.ProcessId; R = [int]$_.ParentProcessId; N = [string]$_.Name; C = [string]$_.CommandLine; " +
      "S = $(if ($_.CreationDate) { $_.CreationDate.ToUniversalTime().ToString('o') } else { '' }) } } | ConvertTo-Json -Compress";
    const r = spawnSync('powershell.exe', ['-NoProfile', '-NonInteractive', '-Command', script], { encoding: 'utf8', timeout: 8000, windowsHide: true, maxBuffer: 16 * 1024 * 1024 });
    if (r.error || r.status !== 0 || !String(r.stdout || '').trim()) return null;
    const rows = JSON.parse(r.stdout);
    const map = new Map();
    for (const p of (Array.isArray(rows) ? rows : [rows])) {
      const t = p.S ? new Date(p.S) : null;
      map.set(Number(p.P), { parent: Number(p.R), name: String(p.N || ''), cmd: String(p.C || ''), start: t && !Number.isNaN(t.getTime()) ? t : null });
    }
    return map;
  } catch (_) { return null; }
}

module.exports = { resolve, isSubagent, newestClaudePid, winProcMap, versionStrip, NOT_PORTED, _internals: { slugOne, slugTrim, tailLines, lineModel, actingModelBare, sessionTailJoin, codexRolloutModel, activeSessionModel, newestTranscriptModel, FAMILIES, flagArg } };
