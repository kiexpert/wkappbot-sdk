'use strict';
// tools/wkjs/guards/pre/emergency9/scratch.js -- the per-case scratch directory a parity run of emergency9 acts in, so
// the E3 sandbox rename, the E3 delete-backup copy and the E19 lock removal run for real on BOTH sides (JS here, the
// ps1 in oracle/emergency9.ps1) and never on the repo itself. One schema, read by both sides:
//   state.e9fs = {files: {"rel/path": "text"}, lockAgeSec: N (writes .git/index.lock aged N seconds),
//                 gitProcStartsAgoSec: [N, ...] (the git processes Get-Process would list, started N seconds ago)}
// A case without state.e9fs runs in an EMPTY scratch directory, as the oracle has always done.
const fs = require('fs');
const path = require('path');
const { wkLap } = require('../../../contract');

function scratchDir(repoRoot, side, caseId) {
  wkLap('emergency9-scratch: scratchDir');
  const safe = String(caseId || 'case').replace(/[^\w.-]/g, '_');
  return path.join(repoRoot, '.tmp', 'wkjs-port', 'emergency9', side, safe);
}

// Rebuilds the scratch for one case and returns the fx the effects take.
function buildScratch(repoRoot, caseId, state, now) {
  wkLap('emergency9-scratch: buildScratch');
  const dir = scratchDir(repoRoot, 'js', caseId);
  fs.rmSync(dir, { recursive: true, force: true });
  fs.mkdirSync(dir, { recursive: true });
  const e9 = (state && state.e9fs) || {};
  for (const [rel, text] of Object.entries(e9.files || {})) {
    const p = path.join(dir, rel);
    fs.mkdirSync(path.dirname(p), { recursive: true });
    fs.writeFileSync(p, String(text), 'utf8');
  }
  if (typeof e9.lockAgeSec === 'number') {
    const p = path.join(dir, '.git', 'index.lock');
    fs.mkdirSync(path.dirname(p), { recursive: true });
    fs.writeFileSync(p, '', 'utf8');
    const t = new Date(now.getTime() - e9.lockAgeSec * 1000);
    fs.utimesSync(p, t, t);
  }
  const starts = (e9.gitProcStartsAgoSec || []).map((s) => new Date(now.getTime() - Number(s) * 1000));
  return { base: dir, act: true, now, gitProcStarts: starts };
}

module.exports = { scratchDir, buildScratch };
