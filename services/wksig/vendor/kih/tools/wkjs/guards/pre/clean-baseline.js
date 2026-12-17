'use strict';
// .tmp/port9/clean-baseline.js -- PROTO port of the clean-baseline delegation gate, round 3.
// Sources:
//   emitter   tools/wkharness-guards-agent.ps1:375-423 (model detection :382-400, dirty pipeline :407, narrowing :417, refusal :420)
//   exempt    tools/wkharness-guards-cleanbaseline.ps1:18-95 (Test-WkCleanBaselinePathExempt)
//   dirty     tools/wkharness-guards-cleanbaseline.ps1:97-113 (Get-WkCleanBaselineDirtyLines)
//   narrow    tools/wkharness-guards-cleanbaseline.ps1:121-189 (IsConfigRule, RelevantDirty), :191-214 (BriefDeclaredFiles),
//             :221-288 (BriefText), :290-331 (NarrowedBlock)
//   own       tools/Get-WkCleanBaselineOwnPaths.ps1:20-125 (transcript Edit/Write/NotebookEdit paths, errored ids dropped)
//
// Round 3 adds to round 2: the dispatch-relevance narrowing and the own-paths filter read from the transcript
// when ctx.ownPaths is not supplied.
//
// FAIL-OPEN: any error, including a non-git directory, allows the call.
// NOTE on wkLap: every named function opens with wkLap as its first executable line.

const fs = require('fs');
const os = require('os');
const path = require('path');
const crypto = require('crypto');
const { execFileSync } = require('child_process');

let wkLap;
try { ({ wkLap } = require('../../contract')); }
catch (_a) {
  try { ({ wkLap } = require(path.join(__dirname, '..', '..', 'contract'))); }
  catch (_b) {
    try { ({ wkLap } = require(path.resolve(__dirname, '..', '..', 'tools', 'wkjs', 'contract'))); }
    catch (_c) { wkLap = () => {}; }
  }
}

// Model string that counts as PRO (exempt from the gate). ps1 wkharness-guards-agent.ps1:387, -notmatch is case-insensitive.
const PRO_RE = /opus|^gpt$|gpt-5|gpt5|o3|o4|-pro|agy-gpt|agy.*pro|gemini.*pro/i;
// Delegation launcher word, ps1 wkharness-guards-agent.ps1:395 (segment-level, quote-stripped model read follows).
const LAUNCH_RE = /^\s*&?\s*["']?(?:[\w./\\:-]*[\\/])?(?:Agent(?:\.cmd|\.ps1)?|wk(?:codex|claude|gemini|gpt|opus|sonnet|haiku|groq|cerbras)|codex|claude|gemini|agy)["']?(?=\s|$)/i;
// Git-state shape of the sha256-keyed data dir, cleanbaseline.ps1:~70 (the ps1 hashes the lowercased segment).
const STATE_DIR_SHA_PREFIX = '5f779ffca110d28d';
// Source-extension token, cleanbaseline.ps1:204 (Get-WkBriefDeclaredFiles).
const SRC_EXT_RE = /\.?[\w][\w./\\-]*\.(?:ps1|psm1|psd1|cs|csproj|py|sh|cmd|bat|ts|tsx|js|jsx|go|rs|java|rb|php|sql|md|json|toml|txt)\b/gi;

function quoteStrip(s) {
  wkLap('clean-baseline: quoteStrip');
  return String(s).replace(/'[^']*'/g, '').replace(/"[^"]*"/g, '');
}

// Test-WkCleanBaselinePathExempt, cleanbaseline.ps1:18-95. Input is one repo-relative path.
function isExempt(rawPath) {
  wkLap('clean-baseline: isExempt');
  if (!rawPath || !String(rawPath).trim()) return false;
  const p = String(rawPath).trim().replace(/^"|"$/g, '').replace(/\\/g, '/').toLowerCase();
  if (/(^|\/)skills\//.test(p)) return true;               // skill stores, incl. nested HQ cache
  if (/(^|\/)memory\//.test(p)) return true;               // memory notes
  if (/(^|\/)\.gitignore$/.test(p)) return true;           // repo hygiene
  if (/(^|\/)claude\.md$/.test(p)) return true;            // root-authored harness rules
  if (/(^|\/)handoff\.md$/.test(p)) return true;           // root-authored descent letter
  const st = /(^|\/)([^/]+)\/.*_state\.json$/.exec(p);     // daemon runtime state, keyed by dir sha prefix
  if (st) {
    const sha = crypto.createHash('sha256').update(Buffer.from(st[2], 'utf8')).digest('hex');
    if (sha.startsWith(STATE_DIR_SHA_PREFIX)) return true;
  }
  if (/(^|\/)suggestions(_history)?\.jsonl$/.test(p)) return true;  // suggest ledger, tool-written
  if (/(^|\/)\.tmp\//.test(p)) return true;                // .tmp is never committed
  return false;
}

// git helper: returns stdout string, throws on any non-zero exit (callers catch and fail open).
function git(cwd, args) {
  wkLap('clean-baseline: git');
  return execFileSync('git', args, { cwd, encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] });
}

// Get-WkCleanBaselineOwnPaths, Get-WkCleanBaselineOwnPaths.ps1:20-125. Session-authored paths from the newest
// top-level transcript of this repo's slug. Edit/Write/NotebookEdit file_path only, errored tool calls dropped.
// Returns lowercase, forward-slash, repo-relative paths. Any error returns [] (fail-open).
function ownPathsFromTranscript(repoRoot) {
  wkLap('clean-baseline: ownPathsFromTranscript');
  try {
    const root = String(repoRoot).replace(/\\/g, '/').replace(/\/$/, '');
    const slugDir = path.join(os.homedir(), '.claude', 'projects', root.replace(/[^A-Za-z0-9]/g, '-'));
    const files = fs.readdirSync(slugDir).filter((f) => f.endsWith('.jsonl'))
      .map((f) => ({ f: path.join(slugDir, f), t: fs.statSync(path.join(slugDir, f)).mtimeMs }))
      .sort((a, b) => b.t - a.t);
    if (!files.length) return [];
    const errored = new Set();
    const candidates = new Map();
    const relOf = (raw) => {
      let p = String(raw).replace(/\\/g, '/');
      if (/^([a-zA-Z]:)?\//.test(p)) {
        if (p.startsWith(root + '/')) p = p.slice(root.length + 1);
        else if (p.startsWith(root)) p = p.slice(root.length).replace(/^\//, '');
        else return null;
      }
      return p.toLowerCase();
    };
    for (const line of fs.readFileSync(files[0].f, 'utf8').split('\n')) {
      if (!line.trim()) continue;
      let entry;
      try { entry = JSON.parse(line); } catch (_) { continue; }
      const content = entry && entry.message && Array.isArray(entry.message.content) ? entry.message.content : [];
      for (const c of content) {
        if (c.type === 'tool_result' && c.is_error && c.tool_use_id) errored.add(String(c.tool_use_id));
        else if (c.type === 'tool_use' && ['Edit', 'Write', 'NotebookEdit'].includes(c.name) && c.input && c.input.file_path) {
          const rel = relOf(c.input.file_path);
          if (rel && c.id) candidates.set(String(c.id), rel);
        }
      }
    }
    const own = new Set();
    for (const [id, rel] of candidates) if (!errored.has(id)) own.add(rel);
    return [...own].sort();
  } catch (_) {
    return [];
  }
}

// Get-WkCleanBaselineDirtyLines over the ps1 pipeline at cleanbaseline.ps1 / emitter :407.
// Returns porcelain-shaped lines " <letter> <path>" (ps1 format '{0,2} {1}').
// Own-paths filter (cleanbaseline.ps1:100,108): ctx.ownPaths when supplied, else read from the transcript.
function dirtyLines(ctx) {
  wkLap('clean-baseline: dirtyLines');
  const cwd = ctx.repoRoot || ctx.cwd;
  const raw = git(cwd, ['diff-index', '--name-status', 'HEAD']);
  const ownList = Array.isArray(ctx.ownPaths) ? ctx.ownPaths : ownPathsFromTranscript(cwd);
  const own = new Set(ownList.map((x) => String(x).replace(/\\/g, '/').toLowerCase()));
  const out = [];
  for (const rawLine of raw.split(/\r?\n/)) {
    if (!rawLine) continue;
    const parts = rawLine.split('\t');
    if (parts.length < 2) continue;
    const letter = parts[0].charAt(0);
    const file = parts[parts.length - 1];
    const line = ' ' + letter + ' ' + file;                         // ps1: '{0,2} {1}' -f letter, path
    if (/^ *\S+ history\//.test(line)) continue;                    // history/ is archive-hook output
    let equalsUpstream = false;                                     // ps1: git diff --quiet '@{u}' -- path
    try { git(cwd, ['diff', '--quiet', '@{u}', '--', file]); equalsUpstream = true; } catch (_) { equalsUpstream = false; }
    if (equalsUpstream) continue;
    const norm = file.replace(/\\/g, '/').toLowerCase();
    if (isExempt(file) || own.has(norm)) continue;                  // Get-WkCleanBaselineDirtyLines exemption filter
    out.push(line);
  }
  return out;
}

// Brief text the narrowing reads, cleanbaseline.ps1:221-288 (Get-WkCleanBaselineBriefText).
// Order: prompt field, then --file body (<=256 KiB), then heredoc body, then a quoted argument of 20+ chars.
// Anything unreadable returns '' so the narrowing keeps the full block.
function briefTextFor(ctx) {
  wkLap('clean-baseline: briefTextFor');
  try {
    const ti = ctx.toolInput || {};
    if (ti.prompt) return String(ti.prompt);
    const cmd = String(ctx.command || '');
    if (!cmd.trim()) return '';
    const fm = /--file[=\s]+"?([^"\s]+)"?/i.exec(cmd);
    if (fm) {
      try {
        const p = path.resolve(ctx.cwd || ctx.repoRoot || '.', fm[1]);
        const st = fs.statSync(p);
        if (st.isFile() && st.size <= 262144) return fs.readFileSync(p, 'utf8');
      } catch (_) { /* unreadable: no brief */ }
      return '';
    }
    const idx = cmd.indexOf('<<');
    if (idx >= 0) {
      const body = cmd.slice(idx + 2);
      const nl = body.indexOf('\n');
      return nl >= 0 ? body.slice(nl + 1) : '';
    }
    const dq = /"([^"]{20,})"/.exec(cmd);
    if (dq) return dq[1];
    const sq = /'([^']{20,})'/.exec(cmd);
    if (sq) return sq[1];
    return '';
  } catch (_) {
    return '';
  }
}

// Get-WkBriefDeclaredFiles, cleanbaseline.ps1:201-214. Lowercase, forward-slash, >=4 chars, sorted.
function declaredFilesFrom(brief) {
  wkLap('clean-baseline: declaredFilesFrom');
  const found = new Set();
  for (const m of String(brief || '').matchAll(SRC_EXT_RE)) {
    const norm = m[0].trim().replace(/^"|"$/g, '').replace(/\\/g, '/').toLowerCase();
    if (norm.length >= 4) found.add(norm);
  }
  return [...found].sort();
}

// Test-WkCleanBaselineIsConfigRule, cleanbaseline.ps1:121-133. Rule definition files are always relevant.
function isConfigRule(normPath) {
  wkLap('clean-baseline: isConfigRule');
  if (!normPath) return false;
  return /(^|\/)(claude|agents|gemini|handoff)\.md$/.test(normPath)
    || /(^|\/)\.claude\/(settings|config)\.json$/.test(normPath)
    || /(^|\/)\.gemini\/(settings\.json|config\/config\.json|config\/hooks\.json|antigravity-cli\/settings\.json)$/.test(normPath)
    || /(^|\/)\.codex\/(config\.toml|settings\.json)$/.test(normPath)
    || /(^|\/)\.agents\/(hooks|settings)\.json$/.test(normPath);
}

// Get-WkCleanBaselineRelevantDirty, cleanbaseline.ps1:135-189. Keeps a dirty file when it is declared (a),
// basename-declared (a'), config-class (d), named by a declared file's content (b FORWARD), or whose content
// names a declared basename (c REVERSE). Empty declared list keeps everything (fail-safe).
function relevantDirty(declared, dirtyFiles, repoRoot) {
  wkLap('clean-baseline: relevantDirty');
  if (!declared.length) return dirtyFiles.slice();
  const norm = (p) => String(p).trim().replace(/^"|"$/g, '').replace(/\\/g, '/').toLowerCase();
  const leaf = (p) => norm(p).split('/').pop();
  const declNorm = declared.map(norm);
  const declLeaves = declNorm.map(leaf).filter((l) => l.length >= 4);
  const readSafe = (rel) => {
    try { return fs.readFileSync(path.resolve(repoRoot, rel), 'utf8').toLowerCase(); } catch (_) { return null; }
  };
  const out = [];
  for (const dirty of dirtyFiles) {
    if (!dirty) continue;
    const dNorm = norm(dirty);
    if (declNorm.includes(dNorm) || isConfigRule(dNorm)) { out.push(dirty); continue; }
    const dLeaf = leaf(dirty);
    if (dLeaf.length >= 4 && declLeaves.includes(dLeaf)) { out.push(dirty); continue; }
    let matched = false;
    if (dLeaf.length >= 4) {                                                   // (b) FORWARD
      for (const df of declared) {
        const c = readSafe(df);
        if (c !== null && c.includes(dLeaf)) { matched = true; break; }
      }
    }
    if (!matched && declLeaves.length > 0) {                                   // (c) REVERSE
      const c = readSafe(dirty);
      if (c !== null && declLeaves.some((dl) => c.includes(dl))) matched = true;
    }
    if (matched) out.push(dirty);
  }
  return out;
}

// Get-WkCleanBaselineNarrowedBlock, cleanbaseline.ps1:290-331. Porcelain lines in, relevant lines out.
// Returns the block unchanged on empty brief, no declared files, or any error (fail-safe).
function narrowBlock(lines, brief, repoRoot) {
  wkLap('clean-baseline: narrowBlock');
  try {
    if (!lines.length || !String(brief || '').trim()) return lines;
    const declared = declaredFilesFrom(brief);
    if (!declared.length) return lines;
    const pathOf = (ln) => {
      if (!ln || ln.length < 4) return null;
      let pp = ln.substring(3);
      if (/\s+->\s+/.test(pp)) pp = pp.split(/\s+->\s+/).pop();
      pp = pp.trim().replace(/^"|"$/g, '');
      return pp || null;
    };
    const dirtyPaths = lines.map(pathOf).filter((p) => p);
    if (!dirtyPaths.length) return lines;
    const keep = new Set(relevantDirty(declared, dirtyPaths, repoRoot));
    return lines.filter((ln) => { const pp = pathOf(ln); return pp !== null && keep.has(pp); });
  } catch (_) {
    return lines;
  }
}

// Refusal text, wkharness-guards-agent.ps1:420 (verbatim apart from the model and the dirty list).
function refusalText(model, lines) {
  wkLap('clean-baseline: refusalText');
  const dirty = lines.join('\n').trim();
  return "[clean-baseline] Commit (or stash) before delegating to non-pro '" + model + "'. A clean tree isolates the agent's work and keeps authorship clear (commit-msg auto-tags Model:). Uncommitted tracked changes (knowledge folders skills/|.claude|.codex|.agents/skills/|memory/ are exempt):\n" + dirty + "\nFix: commit your changes, then retry the delegation. -> wkappbot skill read harness-guard-escape-hatches";
}

// Model the emitter would dispatch to, emitter :382-400. '' means no delegation target was found.
function modelFor(ctx) {
  wkLap('clean-baseline: modelFor');
  const ti = ctx.toolInput || {};
  const tn = String(ctx.toolName || '');
  if (tn === 'Agent') return String(ti.model || '');
  if (!['Bash', 'PowerShell', 'shell_command'].includes(tn) || !ctx.command) return '';
  const cmd = String(ctx.command);
  for (const seg of cmd.split(/[;&|]/)) {
    if (!LAUNCH_RE.test(seg)) continue;
    const m = /--model[=\s]+([\w.-]+)/i.exec(quoteStrip(seg));
    if (m) return m[1];
  }
  const clean = quoteStrip(cmd);
  if (/(?:^|[;&|])\s*(?:[\w./\\-]+[\\/])?(?:wkcodex|codex)\b/i.test(clean)) return 'codex-mini';
  if (/(?:^|[;&|])\s*(?:[\w./\\-]+[\\/])?wkhaiku\b/i.test(clean)) return 'haiku';
  if (/(?:^|[;&|])\s*(?:[\w./\\-]+[\\/])?wksonnet\b/i.test(clean)) return 'sonnet';
  return '';
}

function check(ctx) {
  wkLap('clean-baseline: check');
  try {
    const model = modelFor(ctx);
    if (!model || PRO_RE.test(model)) return { verdict: 'allow' };
    let lines = dirtyLines(ctx);
    if (lines.length === 0) return { verdict: 'allow' };
    lines = narrowBlock(lines, briefTextFor(ctx), ctx.repoRoot || ctx.cwd);
    if (lines.length === 0) return { verdict: 'allow' };               // all dirt unrelated to this dispatch
    return { verdict: 'deny', text: refusalText(model, lines) };
  } catch (_) {
    return { verdict: 'allow' };                                     // fail-open: git error, not a repo, anything
  }
}

module.exports = {
  name: 'clean-baseline',
  event: 'pre',
  tag: 'clean-baseline',
  order: 4,
  check,
  // exported for the selftest only
  _internal: { isExempt, modelFor, refusalText, PRO_RE, briefTextFor, declaredFilesFrom, narrowBlock, relevantDirty, ownPathsFromTranscript },
};
