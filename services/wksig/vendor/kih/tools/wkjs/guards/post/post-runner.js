'use strict';
// tools/wkjs/guards/post/post-runner.js -- the RUNNER of the post twins (owner order 2026-12-13, spokesman 1213, open item 1).
// The twins in this folder DECIDE: most take (payload, ctx) and return {context, stderr, actions}, autosplit-cs takes
// decide(input, fs) and returns spawn arms. The hub calls guard.check(hubCtx) and cannot read those shapes. This module
//   1. builds the seams a twin asks for (readText, readBytes, appendLine, writeAtomic, nowIso, fileExists, suggestList,
//      complianceState, inbox peek and announced reader, ...) from the hub ctx,
//   2. normalizes every result shape into {context[], stderr[], actions[], deny},
//   3. hands the actions to post-actions.js run() -- ONLY when the row counts (ctx.counted); a shadow row evaluates and
//      prints nothing and writes nothing,
//   4. for inbox-suggest also turns announceRecord() into the setMark and appendLine actions of inbox-actions.js.
// A registry row opts in with "adapter": "post-twin"; hub.js loadGuards then wraps the module with wrapGuard().
// Fail-open: any throw inside a twin or a seam drops only that twin (the hub verdict is allow).
// Seams that are NOT provided (the twin then stays silent for that duty, never wrong): nudges3 lockDetail (N1, the ps1 reads
// the aggregated skill-lock rules) and pendingToolFirstUse (N3, the ps1 state helper also deletes the pending file).

let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const fs = require('fs');
const os = require('os');
const path = require('path');
const cp = require('child_process');
const A = require('./post-actions');
const IA = require('./inbox-actions');

const NEWLINE = process.platform === 'win32' ? '\r\n' : '\n';
const SPAWN_TIMEOUT_MS = 4000;

function homeOf(env) {
  wkLap('post-runner: homeOf');
  return String(env.USERPROFILE || env.HOME || os.homedir() || '');
}

function tempOf(env) {
  wkLap('post-runner: tempOf');
  return String(env.TEMP || env.TMP || env.TMPDIR || os.tmpdir());
}

function readTextSafe(p) {
  wkLap('post-runner: readTextSafe');
  try { return fs.readFileSync(p, 'utf8'); } catch (_) { return ''; }
}

// The effect environment post-actions.run() expects. Every touched path is still judged by its allowlist.
function makeExecEnv(roots, vars) {
  wkLap('post-runner: makeExecEnv');
  return {
    fs: {
      appendFile: (p, s) => fs.appendFileSync(p, s),
      writeFile: (p, s) => fs.writeFileSync(p, s),
      rename: (a, b) => fs.renameSync(a, b),
      mkdirp: (d) => fs.mkdirSync(d, { recursive: true }),
      stat: (p) => fs.statSync(p),
      readFile: (p) => fs.readFileSync(p),
    },
    spawnDetached: (c, a, o) => spawnDetached(c, a, Object.assign({}, o, { env: vars })),
    now: () => Date.now(),
    vars: vars,
    roots: roots,
  };
}

// The launch lines of autosplit-cs are Windows tools. Off Windows only the ps1 splitter can run, through pwsh; cmd.exe arms are
// skipped (the ps1 host would fail the same launch silently). Never throws.
function spawnDetached(cmd, args, opts) {
  wkLap('post-runner: spawnDetached');
  try {
    let c = String(cmd);
    if (process.platform !== 'win32') {
      if (c === 'powershell') c = 'pwsh';
      else if (c === 'cmd.exe') return false;
    }
    const logFd = opts && opts.logPath ? fs.openSync(opts.logPath, 'a') : 'ignore';
    const child = cp.spawn(c, args, { detached: true, stdio: ['ignore', logFd, logFd], windowsHide: true, env: (opts && opts.env) || process.env });
    child.on('error', () => {});
    child.unref();
    if (typeof logFd === 'number') { try { fs.closeSync(logFd); } catch (_) {} }
    return true;
  } catch (_) { return false; }
}

function onPath(name, env) {
  wkLap('post-runner: onPath');
  const dirs = String(env.PATH || env.Path || '').split(path.delimiter).filter(Boolean);
  for (const d of dirs) { try { if (fs.existsSync(path.join(d, name))) return true; } catch (_) {} }
  return false;
}

function lineCountOf(p) {
  wkLap('post-runner: lineCountOf');
  try { const t = fs.readFileSync(p, 'utf8'); return t === '' ? 0 : t.split(/\r?\n/).length - (/\r?\n$/.test(t) ? 1 : 0); } catch (_) { return -1; }
}

// The fs seam of autosplit-cs decide().
function makeAutosplitFs(env) {
  wkLap('post-runner: makeAutosplitFs');
  return {
    exists: (p) => { try { return fs.existsSync(p); } catch (_) { return false; } },
    lineCount: lineCountOf,
    statMtime: (p) => { try { return fs.statSync(p).mtimeMs; } catch (_) { return undefined; } },
    listDir: (d) => { try { return fs.readdirSync(d); } catch (_) { return []; } },
    onPath: (n) => onPath(n, env),
    tmpDir: () => tempOf(env),
    now: () => Date.now(),
  };
}

// The seams one twin may read, from the hub ctx. counted false: writeAtomic is a no-op, so a shadow row never writes.
function makeSeams(hubCtx, opts) {
  wkLap('post-runner: makeSeams');
  const o = opts || {};
  const env = o.env || process.env;
  const repoRoot = String(hubCtx.repoRoot || '');
  const home = homeOf(env);
  const tempDir = tempOf(env);
  const roots = { repoRoot: repoRoot, home: home, tempDir: tempDir };
  const execEnv = makeExecEnv(roots, env);
  const counted = hubCtx.counted === true;
  const inboxDir = path.join(repoRoot, '.tmp', 'wkroot-inbox');
  const deliveredDir = IA.deliveredDirOf(inboxDir);
  const seams = {
    env: env,
    home: home,
    tempDir: tempDir,
    cwd: String(hubCtx.cwd || ''),
    repoRoot: repoRoot,
    sid: String(hubCtx.sid || ''),
    now: () => new Date(),
    nowIso: () => new Date().toISOString(),
    readText: readTextSafe,
    readBytes: (p) => { try { return fs.readFileSync(p); } catch (_) { return null; } },
    fileExists: (p) => { try { return fs.existsSync(p); } catch (_) { return false; } },
    // error-trap calls appendLine itself AND returns the same record as an appendRecord action: the action is what is performed.
    appendLine: () => {},
    writeAtomic: counted ? A.makeWriteAtomic(execEnv) : () => {},
    newline: NEWLINE,
    inboxDir: inboxDir,
    peekInbox: (sid) => {
      let out = '';
      const names = [String(sid)].concat(sid && String(sid).length > 8 ? [String(sid).slice(0, 8)] : []);
      for (const n of names) out += readTextSafe(path.join(inboxDir, n + '.txt'));
      return out;
    },
    readAnnounced: (sid) => readTextSafe(path.join(deliveredDir, sid + '.announced')),
    suggestList: () => {
      const r = cp.spawnSync(env.WK_APPBOT_BIN || 'wkappbot', ['suggest', 'list'], { encoding: 'utf8', timeout: SPAWN_TIMEOUT_MS });
      return r && typeof r.stdout === 'string' ? r.stdout : '';
    },
    enforcePath: path.join(repoRoot, 'tools', 'wkharness-guards-onload-enforce.ps1'),
    complianceState: () => require('../pre/on-load/compliance').complianceState(hubCtx),
    // N1 (nudges3): the study-lock detail for an edited file, read through the real rules module; [] on any failure (N1 stays silent).
    lockDetail: (fp) => {
      try {
        const gm = path.join(home, '.claude', 'CLAUDE.md');
        return require('./nudges3').makeLockDetail(require('../pre/study-lock/rules'), { repoRoot: repoRoot, globalClaudeMd: fs.existsSync(gm) ? gm : '' })(fp);
      } catch (_) { return []; }
    },
  };
  return { seams: seams, execEnv: execEnv, roots: roots };
}

function asLines(v) {
  wkLap('post-runner: asLines');
  if (v === undefined || v === null) return [];
  if (Array.isArray(v)) return v.map((x) => String(x)).filter((x) => x !== '');
  const s = String(v);
  return s === '' ? [] : [s];
}

// Every shape a twin returns -> {context, stderr, actions, deny}. A string is one context line; an array is context lines;
// {verdict:'deny'|deny:text} keeps the refusal text for the hub.
function normalizeTwinResult(r) {
  wkLap('post-runner: normalizeTwinResult');
  const out = { context: [], stderr: [], actions: [], deny: '' };
  if (r === null || r === undefined || r === false) return out;
  if (typeof r === 'string' || Array.isArray(r)) { out.context = asLines(r); return out; }
  if (typeof r !== 'object') return out;
  out.context = asLines(r.context);
  out.stderr = asLines(r.stderr);
  out.actions = Array.isArray(r.actions) ? r.actions.slice() : [];
  if (typeof r.verdict === 'string' && r.verdict.toLowerCase() === 'deny') out.deny = String(r.text || r.reason || '');
  else if (r.deny !== undefined && r.deny !== false) out.deny = String(r.deny);
  return out;
}

// The delivered-folder bookkeeping of the live inbox duty: find the session whose message was announced and turn
// announceRecord() into actions. Runs only after check() returned a line for that session.
function inboxActions(mod, payload, seams) {
  wkLap('post-runner: inboxActions');
  const I = mod._internals || {};
  if (typeof I.sessionCandidates !== 'function' || typeof I.announceRecord !== 'function') return [];
  for (const sid of I.sessionCandidates(payload, seams.env)) {
    const raw = String(seams.peekInbox(sid) || '');
    if (!raw.trim()) continue;
    if (typeof I.liveInboxFor === 'function' && !I.liveInboxFor(sid, seams)) continue;
    const rec = I.announceRecord(sid, raw, seams.nowIso(), seams.newline);
    return IA.toActions(rec, seams.inboxDir).actions;
  }
  return [];
}

// Runs one twin module for one hub ctx. Returns {context, stderr, actions, deny, executed}.
function runTwin(mod, hubCtx, opts) {
  wkLap('post-runner: runTwin');
  const built = makeSeams(hubCtx, opts);
  const payload = hubCtx.input || {};
  let res;
  try {
    if (typeof mod.decide === 'function') {
      const input = Object.assign({ repoRoot: built.roots.repoRoot }, payload);
      const fsSeam = makeAutosplitFs(built.seams.env);
      const arms = mod.decide(input, fsSeam);
      // notesOf (autosplit-cs): the ps1 stderr notices. Printed only for a counted row, since a shadow row prints nothing.
      const notes = hubCtx.counted === true && typeof mod.notesOf === 'function' ? mod.notesOf(input, fsSeam) : [];
      // contextOf (autosplit-cs): the ps1 additionalContext line ([harness:cs-analyze]), the same channel as a check() twin's context.
      const ctxLines = typeof mod.contextOf === 'function' ? mod.contextOf(input, fsSeam) : [];
      res = { context: asLines(ctxLines), stderr: asLines(notes), actions: Array.isArray(arms) ? arms : [], deny: '' };
    } else {
      res = normalizeTwinResult(mod.check(payload, built.seams));
    }
    if (mod.name === 'inbox-suggest' && res.context.length) res.actions = res.actions.concat(inboxActions(mod, payload, built.seams));
  } catch (_) {
    res = { context: [], stderr: [], actions: [], deny: '' };
  }
  res.executed = null;
  if (hubCtx.counted === true && res.actions.length) {
    try { res.executed = A.run(res.actions, built.execEnv); } catch (_) { res.executed = null; }
  }
  return res;
}

// The hub guard of a twin module: check(hubCtx) -> {verdict, text}. Context lines join with ' | ' as the ps1 post does.
function wrapGuard(mod, opts) {
  wkLap('post-runner: wrapGuard');
  return {
    name: mod.name,
    tag: mod.tag || mod.name,
    order: mod.order,
    check(ctx) {
      wkLap('post-runner: wrapGuard.check');
      const r = runTwin(mod, ctx, opts);
      if (r.deny) return { verdict: 'deny', text: r.deny };
      const se = r.stderr.join('\n');
      if (r.context.length) return { verdict: 'context', text: r.context.join(' | '), stderr: se };
      return { verdict: 'allow', text: '', stderr: se };
    },
  };
}

// The hub guard of a ctx twin (check(hubCtx) -> {verdict, text, context?, stderr?}): the 19 post twins that write their own files and
// return the ps1 notice block as text (stderr) and the additionalContext as context. A shadow row is not evaluated at all, so it never
// writes; a counted row runs the twin and maps its result onto the hub shapes. Fail-open.
function wrapCtxGuard(mod) {
  wkLap('post-runner: wrapCtxGuard');
  return {
    name: mod.name,
    tag: mod.tag || mod.name,
    order: mod.order,
    check(ctx) {
      wkLap('post-runner: wrapCtxGuard.check');
      if (!ctx || ctx.counted !== true) return { verdict: 'allow', text: '' };
      let r;
      try { r = mod.check(ctx); } catch (_) { return { verdict: 'allow', text: '' }; }
      return Promise.resolve(r).then(mapCtxResult, () => ({ verdict: 'allow', text: '' }));
    },
  };
}

function mapCtxResult(r) {
  wkLap('post-runner: mapCtxResult');
  if (!r || typeof r !== 'object') return { verdict: 'allow', text: '' };
  if (r.verdict === 'deny' || r.verdict === 'context') return r;
  const stderr = typeof r.stderr === 'string' ? r.stderr : (typeof r.text === 'string' ? r.text : ''); // an explicit stderr (even empty) wins over text
  if (typeof r.context === 'string' && r.context) return { verdict: 'context', text: r.context, stderr: stderr };
  return { verdict: 'allow', text: '', stderr: stderr };
}

module.exports = {
  name: 'post-runner',
  wrapCtxGuard,
  mapCtxResult,
  runTwin,
  wrapGuard,
  makeSeams,
  normalizeTwinResult,
  _internals: { inboxActions, makeAutosplitFs, makeExecEnv, spawnDetached, lineCountOf, onPath },
};
