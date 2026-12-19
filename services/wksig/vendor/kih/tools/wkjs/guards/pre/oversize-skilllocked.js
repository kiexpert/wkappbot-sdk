'use strict';
// tools/wkjs/guards/pre/oversize-skilllocked.js -- JavaScript port of Test-WkOversizeSkillLockedDirectEditBlock
// (tools/wkharness-guards-oversize-skilllocked-block.ps1:50-151, called at tools/wkharness.ps1:1156-1161).
// Same decision order as the ps1, first match wins, every error path ALLOWS (the ps1 fails open):
//   1. a subagent is never blocked (ps1 reads agent_id only: ctx.isSubagent)
//   2. only the Edit and Write tools
//   3. the file exists
//   4. an EXPLICIT skill-lock rule names it (a harness:skill glob or regex in the file's repo CLAUDE.md or REFLEX.md,
//      or the global ones: Test-WkHasExplicitStudyLock -> rules.aggregate().hasExplicit)
//   5. Test-WkOversizeDirectEditWarn: a source file of more than 400 lines with NO recent artifact trail, where an
//      artifact is a TOP-LEVEL file of the repo .tmp (else the file's own folder .tmp) whose name holds the file base
//      name plus proto or probe, written within the last 90 minutes
// Parity: ctx.parity with ctx.caseState.fixture builds a throwaway repo (see buildFixture) so JS and the ps1 oracle read
// the same files; the global CLAUDE.md is excluded there, as in the oracle.
const fs = require('fs');
const os = require('os');
const path = require('path');
const { wkLap } = require('../../contract');
const rules = require('./study-lock/rules');

const LIMIT = 400;
const WINDOW_MIN = 90;
const WARN_SOURCE_RE = /\.(ps1|psm1|cs|py|ts|tsx|js|jsx|go|rs|java|rb|php|sh)$/i;

// Get-WkFileRepoRoot: nearest ancestor holding a .git entry (file or folder), at most 40 levels.
function repoRootOf(file) {
  wkLap('oversize-skilllocked: repoRootOf');
  let dir = path.dirname(path.resolve(file));
  for (let i = 0; i < 40; i++) {
    if (fs.existsSync(path.join(dir, '.git'))) return dir;
    const parent = path.dirname(dir);
    if (!parent || parent === dir) break;
    dir = parent;
  }
  return null;
}

// @(Get-Content -LiteralPath $f).Count: one entry per line, a final newline adds none.
function lineCountOf(file) {
  wkLap('oversize-skilllocked: lineCountOf');
  const text = fs.readFileSync(file, 'utf8');
  if (text.length === 0) return 0;
  const parts = text.split(/\r\n|\n|\r/);
  if (parts[parts.length - 1] === '') parts.pop();
  return parts.length;
}

function escapeRe(s) {
  wkLap('oversize-skilllocked: escapeRe');
  return String(s).replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

// Test-WkOversizeDirectEditWarn(...).Warn
function oversizeWarn(file) {
  wkLap('oversize-skilllocked: oversizeWarn');
  if (!fs.existsSync(file)) return false;
  if (!WARN_SOURCE_RE.test(file)) return false;
  if (lineCountOf(file) <= LIMIT) return false;
  const root = repoRootOf(file);
  let tmpDir = root ? path.join(root, '.tmp') : null;
  if (!tmpDir || !fs.existsSync(tmpDir)) {
    tmpDir = path.join(path.dirname(path.resolve(file)), '.tmp');
    if (!fs.existsSync(tmpDir)) return true;
  }
  const base = path.basename(file).replace(/\.[^.]*$/, '');
  const cutoff = Date.now() - WINDOW_MIN * 60 * 1000;
  const baseRe = new RegExp(escapeRe(base), 'i');
  const kindRe = /proto|probe|haiku-probe/i;
  for (const ent of fs.readdirSync(tmpDir, { withFileTypes: true })) {
    if (!ent.isFile()) continue;
    if (!baseRe.test(ent.name) || !kindRe.test(ent.name)) continue;
    let mtime = 0;
    try { mtime = fs.statSync(path.join(tmpDir, ent.name)).mtimeMs; } catch { continue; }
    if (mtime >= cutoff) return false;
  }
  return true;
}

// Parity fixture: a throwaway repo under the case file path, built from state.fixture, identical to the ps1 oracle's.
//   fixture: {lines, rule (bool), tmp (bool, default true), artifact: null | {suffix, ageMin}}
// The case file path is <anything>/repo/<rel>; the repo root is the part up to and including /repo.
function buildFixture(filePath, fx) {
  wkLap('oversize-skilllocked: buildFixture');
  const norm = String(filePath).replace(/\\/g, '/');
  const at = norm.indexOf('/repo/');
  if (at < 0) return;
  const root = norm.slice(0, at + 5);
  fs.rmSync(root, { recursive: true, force: true });
  fs.mkdirSync(path.join(root, '.git'), { recursive: true });
  fs.mkdirSync(path.dirname(norm), { recursive: true });
  if (fx.rule) fs.writeFileSync(path.join(root, fx.ruleFile || 'REFLEX.md'), '## harness:skill **/big.ps1\nwkappbot skill read proto-to-live-wiring\n');
  const body = [];
  for (let i = 1; i <= Number(fx.lines || 0); i++) body.push('# line ' + i);
  fs.writeFileSync(norm, body.join('\n') + (body.length ? '\n' : ''));
  if (fx.tmp !== false) {
    fs.mkdirSync(path.join(root, '.tmp'), { recursive: true });
    if (fx.artifact) {
      const art = path.join(root, '.tmp', 'big-' + fx.artifact.suffix + '.ps1');
      fs.writeFileSync(art, 'x\n');
      const t = new Date(Date.now() - Number(fx.artifact.ageMin || 0) * 60000);
      fs.utimesSync(art, t, t);
    }
  }
}

function decide(ctx) {
  wkLap('oversize-skilllocked: decide');
  if (ctx.isSubagent) return false;
  const tool = String(ctx.toolName || '');
  if (tool !== 'Edit' && tool !== 'Write') return false;
  const file = String(ctx.filePath || '');
  if (!file) return false;
  const st = ctx.parity ? (ctx.caseState || {}) : null;
  if (st && st.fixture) buildFixture(file, st.fixture);
  if (!fs.existsSync(file)) return false;
  // A file the emergency-edit door granted is editable: the door's promise holds here too (SDK run 48787418742, DOOR check FAIL on every leg).
  // Same ledger the door writes; any throw leaves the refusal in force.
  try { if (require('./emergency-edit-granted.js').isGrantedPath(ctx, file)) return false; } catch (e) { /* refusal stays */ }
  const root = repoRootOf(file) || ctx.repoRoot;
  const agg = rules.aggregate({
    target: file,
    repoRoot: root,
    scores: new Map(),
    includeGlobal: !ctx.parity,
    globalClaudeMd: path.join(os.homedir(), '.claude', 'CLAUDE.md'),
  });
  if (!agg.hasExplicit) return false;
  return oversizeWarn(file);
}

module.exports = {
  name: 'oversize-skilllocked',
  event: 'pre',
  tag: 'oversize-skilllocked',
  order: 32,
  check(ctx) {
    wkLap('oversize-skilllocked: check');
    try {
      if (!decide(ctx)) return { verdict: 'allow' };
      return {
        verdict: 'deny',
        text: 'This file is skill-locked and over 400 lines with no recent proto or self-test artifact trail. You must delegate an extract-function plus wired-proto plus self-test to a cheap model per proto-to-live-wiring before editing it directly. The trail it accepts: a top-level file of the repo .tmp whose name holds this file base name plus proto or probe (e.g. .tmp/BASE-proto.js), written within the last 90 minutes. Then retry your edit. See: wkappbot skill read proto-to-live-wiring',
      };
    } catch (e) {
      return { verdict: 'allow' };
    }
  },
};
