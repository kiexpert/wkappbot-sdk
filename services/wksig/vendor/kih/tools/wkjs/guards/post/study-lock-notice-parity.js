'use strict';
// tools/wkjs/guards/post/study-lock-notice-parity.js -- six payloads through the LIVE ps1 post hook (tools/wkharness-claude-post.ps1)
// and through the JS guard (study-lock-notice-guard.js), study-lock text compared line by line. Spokesman 1211 order: PR 3 of 3.
// ISOLATED SKILL STORE (spokesman 1211, option b): no seat's live skill store can move the result. Each side gets its own throwaway repo built by
// the same code, and each repo holds the SAME skills/ folder: copies of the named skills and their core/howto/ref siblings, with one fixed mtime.
// The ps1 side runs the hook through a tools/ symlink inside its repo, so Get-WkSkillStoreRoots takes the repo (not the real checkout) as its
// script repo; WKAPPBOT_HQ points at an empty folder and WKAPPBOT_SDK_ROOT / WKAPPBOT_SKILL_REPOS are cleared for BOTH sides. The roots and
// the file each side resolved per skill are printed as INFO lines, and a failing payload names them in its reason.
// The one write (the auto-registered wksplit rule in REFLEX.md) cannot leak from one side to the other; the paths are normalised before comparing.
// Both sides read the same session transcript fixture: the ps1 takes the hook-given transcript_path when its file name is the session id
// (wkharness-common-nudge.ps1 line 249).
// Needs pwsh. Without pwsh it prints SKIP and exits 0 (no RESULT line, so it never counts as green).
// Run: node tools/wkjs/guards/post/study-lock-notice-parity.js   (last line RESULT n/n)
const fs = require('fs');
const os = require('os');
const path = require('path');
const cp = require('child_process');
const { buildCtx, wkLap } = require('../../contract');
const guard = require('./study-lock-notice-guard');
const skillRoots = require('../common/skill-roots');

const TOOLS = path.resolve(__dirname, '..', '..', '..');
const REAL_REPO = path.resolve(TOOLS, '..');
const PWSH = process.env.PWSH || 'pwsh';
const SID = 'parity-sess-1';
const REAL_PATH = process.env.PATH || '';
const NAMED = ['harness-stop-guard', 'proto-to-live-wiring', 'verify-tool-or-guard-synthetic-live-static-howto'];

let pass = 0;
let fail = 0;
function check(name, ok, why) {
  wkLap('notice-parity: check');
  if (ok) { console.log(name + ': PASS'); pass++; } else { console.log(name + ': FAIL ' + (why || '')); fail++; }
}

// The named skills plus the core, howto and ref of each: a score reads those siblings, so the store holds all that exist.
function storeIds() {
  wkLap('notice-parity: storeIds');
  const ids = [];
  for (const id of NAMED) {
    const core = id.replace(/-(?:howto|ref)(?:-t\d+)?$/, '');
    for (const x of [id, core, core + '-howto', core + '-ref']) if (!ids.includes(x)) ids.push(x);
  }
  return ids;
}

function buildStore(dir, stamp) {
  wkLap('notice-parity: buildStore');
  const missing = [];
  for (const id of storeIds()) {
    const hit = skillRoots.resolveSkillFile(id, { cwdRepo: REAL_REPO });
    if (!hit) { missing.push(id); continue; }
    const destDir = path.join(dir, 'skills', path.basename(path.dirname(hit.file)));
    fs.mkdirSync(destDir, { recursive: true });
    const dest = path.join(destDir, id + '.skill.json');
    fs.copyFileSync(hit.file, dest);
    fs.utimesSync(dest, stamp, stamp);
  }
  return missing;
}

function buildRepo(dir, stamp, withTools) {
  wkLap('notice-parity: buildRepo');
  fs.mkdirSync(dir, { recursive: true });
  cp.spawnSync('git', ['-C', dir, 'init', '-q']);
  if (withTools) fs.symlinkSync(TOOLS, path.join(dir, 'tools'), 'junction');
  buildStore(dir, stamp);
  fs.writeFileSync(path.join(dir, 'CLAUDE.md'), [
    '## harness:skill (?i)[/\\\\]zz1\\.py$',
    '# a prose note under the heading',
    'wkappbot skill read harness-stop-guard  # Usage: first note',
    'wkappbot skill read proto-to-live-wiring',
    'wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: third note',
    ''
  ].join('\n'));
  fs.writeFileSync(path.join(dir, 'zz1.py'), 'print(1)\nprint(2)\n');
  fs.writeFileSync(path.join(dir, 'zz2.py'), 'print(3)\n');
  fs.writeFileSync(path.join(dir, 'notes.md'), '# notes\n');
  const big = [];
  for (let i = 1; i <= 402; i++) big.push('# line ' + i);
  fs.writeFileSync(path.join(dir, 'zz3.ps1'), big.join('\n') + '\n');
}

function payloads(repo, transcript) {
  wkLap('notice-parity: payloads');
  const base = { session_id: SID, transcript_path: transcript, cwd: repo, hook_event_name: 'PostToolUse' };
  const z1 = path.join(repo, 'zz1.py');
  return [
    ['P1-READ-LOCKED-SOURCE', Object.assign({ tool_name: 'Read', tool_input: { file_path: z1 } }, base), true],
    ['P2-READ-UNGUARDED-SOURCE', Object.assign({ tool_name: 'Read', tool_input: { file_path: path.join(repo, 'zz2.py') } }, base), true],
    ['P3-READ-MARKDOWN-IS-SILENT', Object.assign({ tool_name: 'Read', tool_input: { file_path: path.join(repo, 'notes.md') } }, base), false],
    ['P4-GREP-WITH-PATH', Object.assign({ tool_name: 'Grep', tool_input: { pattern: 'print', path: z1 } }, base), true],
    ['P5-SHELL-FILE-READ', Object.assign({ tool_name: 'Bash', tool_input: { command: 'wkappbot file read ' + z1 + ' --offset 1' } }, base), true],
    ['P6-READ-OVER-400-LINES', Object.assign({ tool_name: 'Read', tool_input: { file_path: path.join(repo, 'zz3.ps1') } }, base), true]
  ];
}

// The ps1 post hook prints other notices (the on-load reminder of a fresh session) before the study-lock block; the port covers only the block,
// which starts at the first study-lock header or UNGUARDED banner line.
function studyLockPart(text) {
  wkLap('notice-parity: studyLockPart');
  const a = text.indexOf('[study-lock] read first');
  const b = text.indexOf('==================== !!  UNGUARDED SOURCE');
  const cands = [a, b].filter((n) => n >= 0);
  return cands.length ? text.slice(Math.min.apply(null, cands)) : '';
}

// One environment for both sides: an empty HQ, no sdk or skill-repo roots (the repo skills/ folder is the whole store).
function isolatedEnv(tmp) {
  wkLap('notice-parity: isolatedEnv');
  const env = Object.assign({}, process.env, { TEMP: tmp, TMP: tmp, TMPDIR: tmp, WKAPPBOT_HQ: path.join(tmp, 'hq'), PATH: REAL_PATH });
  delete env.WKAPPBOT_SDK_ROOT;
  delete env.WKAPPBOT_SKILL_REPOS;
  return env;
}

function runPs1(input, repo, tmp) {
  wkLap('notice-parity: runPs1');
  const ps1 = path.join(repo, 'tools', 'wkharness-claude-post.ps1');
  const r = cp.spawnSync(PWSH, ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', ps1], { input: JSON.stringify(input), env: isolatedEnv(tmp), cwd: repo, encoding: 'utf8', timeout: 120000 });
  const out = String(r.stdout || '');
  for (const line of out.split('\n')) {
    if (!line.startsWith('{')) continue;
    try {
      const j = JSON.parse(line);
      if (j && j.hookSpecificOutput && typeof j.hookSpecificOutput.additionalContext === 'string') return studyLockPart(j.hookSpecificOutput.additionalContext);
    } catch { /* not json */ }
  }
  return '';
}

function runJs(input, tmp) {
  wkLap('notice-parity: runJs');
  const env = isolatedEnv(tmp);
  process.env.TEMP = process.env.TMP = process.env.TMPDIR = tmp;
  process.env.WKAPPBOT_HQ = env.WKAPPBOT_HQ;
  delete process.env.WKAPPBOT_SDK_ROOT;
  delete process.env.WKAPPBOT_SKILL_REPOS;
  // No wkappbot binary on the PATH of this call: the JS resolver would add the HQ beside it, and the ps1 skips that lookup once WKAPPBOT_HQ is set.
  const emptyBin = path.join(tmp, 'emptybin');
  fs.mkdirSync(emptyBin, { recursive: true });
  process.env.PATH = emptyBin;
  try {
    const ctx = buildCtx('post', input, {});
    return guard.noticeLines(ctx).join('\n');
  } finally {
    process.env.PATH = REAL_PATH;
  }
}

function norm(text, repo) {
  wkLap('notice-parity: norm');
  return String(text).split(repo).join('<R>').trim();
}

// What each side resolved: the store roots in order and, per skill, the first file. Returns {roots:[...], files:{id:path}} with the repo path as <R>.
function ps1Resolved(repo, tmp) {
  wkLap('notice-parity: ps1Resolved');
  const ids = storeIds().map((i) => "'" + i + "'").join(',');
  const cmd = ". '" + repo + "/tools/Get-WkSkillStoreRoots.ps1'; $r = @(Get-WkSkillStoreRoots); 'ROOTS ' + ($r -join '|'); foreach ($id in @(" + ids + ")) { $f = ''; foreach ($x in $r) { $h = Get-ChildItem -LiteralPath $x -Filter ($id + '.skill.json') -Recurse -Depth 2 -ErrorAction SilentlyContinue | Select-Object -First 1; if ($h) { $f = $h.FullName; break } }; 'FILE ' + $id + ' ' + $f }";
  const r = cp.spawnSync(PWSH, ['-NoProfile', '-NonInteractive', '-Command', cmd], { env: isolatedEnv(tmp), cwd: repo, encoding: 'utf8', timeout: 120000 });
  const res = { roots: [], files: {} };
  for (const line of String(r.stdout || '').split('\n')) {
    const t = line.trim();
    if (t.startsWith('ROOTS ')) res.roots = t.slice(6).split('|').filter(Boolean).map((x) => norm(x, repo));
    else if (t.startsWith('FILE ')) { const m = t.slice(5).split(' '); res.files[m[0]] = norm(m.slice(1).join(' '), repo); }
  }
  return res;
}

function jsResolved(repo, tmp) {
  wkLap('notice-parity: jsResolved');
  process.env.WKAPPBOT_HQ = path.join(tmp, 'hq');
  delete process.env.WKAPPBOT_SDK_ROOT;
  delete process.env.WKAPPBOT_SKILL_REPOS;
  const emptyBin = path.join(tmp, 'emptybin');
  fs.mkdirSync(emptyBin, { recursive: true });
  process.env.PATH = emptyBin;
  try {
    const res = { roots: guard.storeRootDirs(repo).map((x) => norm(x, repo)), files: {} };
    for (const id of storeIds()) {
      const hit = skillRoots.resolveSkillFile(id, { cwdRepo: repo });
      res.files[id] = hit ? norm(hit.file, repo) : '';
    }
    return res;
  } finally {
    process.env.PATH = REAL_PATH;
  }
}

const probe = cp.spawnSync(PWSH, ['-NoProfile', '-Command', '1'], { encoding: 'utf8' });
if (probe.error || probe.status !== 0) {
  console.log('SKIP: no pwsh (' + PWSH + '); the six-payload parity needs the live ps1 hook');
  process.exit(0);
}
const base = fs.mkdtempSync(path.join(process.env.WK_PARITY_ROOT || '/tmp', 'wk-notice-parity-'));
try {
  const tmp = path.join(base, 'tmp');
  fs.mkdirSync(tmp, { recursive: true });
  const transcript = path.join(base, SID + '.jsonl');
  const tu = (cmd) => JSON.stringify({ type: 'assistant', message: { content: [{ type: 'tool_use', name: 'Bash', input: { command: cmd } }] } });
  fs.writeFileSync(transcript, [tu('wkappbot skill read harness-stop-guard'), tu('wkappbot skill read proto-to-live-wiring')].join('\n') + '\n');
  const stamp = new Date();
  const repoPs = path.join(base, 'ps1', 'repo');
  const repoJs = path.join(base, 'js', 'repo');
  buildRepo(repoPs, stamp, true);
  buildRepo(repoJs, stamp, false);
  const rp = ps1Resolved(repoPs, tmp);
  const rj = jsResolved(repoJs, tmp);
  const rootsEqual = JSON.stringify(rp.roots) === JSON.stringify(rj.roots);
  console.log('INFO ps1 roots: ' + rp.roots.join(' | '));
  console.log('INFO js  roots: ' + rj.roots.join(' | '));
  let filesEqual = true;
  for (const id of storeIds()) {
    const same = (rp.files[id] || '') === (rj.files[id] || '');
    if (!same) filesEqual = false;
    console.log('INFO file ' + id + ' ps1=' + (rp.files[id] || '-') + ' js=' + (rj.files[id] || '-') + (same ? '' : '  DIFF'));
  }
  const cause = (rootsEqual ? '' : ' CAUSE: store roots differ') + (filesEqual ? '' : ' CAUSE: resolved skill files differ');
  const psIn = payloads(repoPs, transcript);
  const jsIn = payloads(repoJs, transcript);
  for (let i = 0; i < psIn.length; i++) {
    const name = psIn[i][0];
    const want = psIn[i][2];
    const a = norm(runPs1(psIn[i][1], repoPs, tmp), repoPs);
    const b = norm(runJs(jsIn[i][1], tmp), repoJs);
    check(name, a === b && (want ? a.length > 0 : a.length === 0), 'ps1=' + JSON.stringify(a).slice(0, 400) + ' js=' + JSON.stringify(b).slice(0, 400) + cause);
  }
  const mdPs = fs.existsSync(path.join(repoPs, 'REFLEX.md')) ? fs.readFileSync(path.join(repoPs, 'REFLEX.md'), 'utf8') : '';
  const mdJs = fs.existsSync(path.join(repoJs, 'REFLEX.md')) ? fs.readFileSync(path.join(repoJs, 'REFLEX.md'), 'utf8') : '';
  check('P6-APPENDED-REFLEX-RULE-IS-BYTE-EQUAL', mdPs.length > 0 && mdPs === mdJs, 'ps1=' + JSON.stringify(mdPs).slice(0, 300) + ' js=' + JSON.stringify(mdJs).slice(0, 300));
} finally {
  fs.rmSync(base, { recursive: true, force: true });
}
console.log('RESULT ' + pass + '/' + (pass + fail));
process.exit(fail > 0 ? 1 : 0);
