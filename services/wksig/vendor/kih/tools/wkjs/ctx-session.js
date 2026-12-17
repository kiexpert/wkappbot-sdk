'use strict';
// .tmp/s1201c/ctx-session-proto.js -- PROTO, not canonical. Pure producer of the six session booleans that shadow
// guard modules read from ctx but that buildCtx never supplies (census 1201c: write-path, shell-cluster-a).
//
// SOURCES (read 2026-12-01):
//   cheap-tier regex   tools/wkharness-common-session.ps1:143 Test-WkIsCheapAgentSession -> haiku|flash|codex-mini|gpt-mini
//   paid tier          spec: sonnet or opus. The ps1 comment at session.ps1:131 names opus/sonnet/gpt/gemini-pro as PRO.
//   isBg               spec: tool_input.run_in_background. Read as boolean true or the string 'true'.
//   wkappbotOnPath     spec: PATH scan for an existing wkappbot file (wkappbot, .cmd or .exe).
//   studyLockBrokenFlag  write-path.js:187 reads this as a BOOLEAN (integrityFlag), so this producer emits a boolean.
//                        Default location is HOME/.claude/wkharness/study-lock-broken.flag (write-path.js:188).
//                        NOTE: the header at write-path.js:35-37 still calls it a path override; the code does not.
//   session model      hook payloads carry no model, so the model comes from resolveSessionModel of
//                        tools/wkjs/guards/pre/interpreter-write-freeze.js, injected as the resolve argument.
//
// Every function takes env and fsLike as arguments (no real files, no process.env reads) so a selftest needs no disk.
// The model resolver is injectable; the default one reads the session transcript through resolveSessionModel.
// Fail-open: any error yields false (or the empty string for a model).

const path = require('path');

let wkLap;
try {
  ({ wkLap } = require(path.join(__dirname, 'contract')));
} catch (e1) {
  wkLap = function noopLap() {};
}
if (typeof wkLap !== 'function') wkLap = function noopLap() {};

const CHEAP_RE = /haiku|flash|codex-mini|gpt-mini/i;
const SONNET_RE = /sonnet/i;
const PAID_RE = /sonnet|opus/i;
const FLAG_REL = ['.claude', 'wkharness', 'study-lock-broken.flag'];
const WKAPPBOT_NAMES = ['wkappbot', 'wkappbot.cmd', 'wkappbot.exe'];

function defaultResolve(input) {
  wkLap('ctx-session: defaultResolve');
  try {
    const m = require(path.join(__dirname, 'guards', 'pre', 'interpreter-write-freeze'));
    return m.resolveSessionModel(input);
  } catch (e) {
    return '';
  }
}

function modelOf(input, resolve) {
  wkLap('ctx-session: modelOf');
  try {
    const fn = typeof resolve === 'function' ? resolve : defaultResolve;
    return String(fn(input) || '').toLowerCase();
  } catch (e) {
    return '';
  }
}

function isHaikuSession(input, resolve) {
  wkLap('ctx-session: isHaikuSession');
  try {
    return CHEAP_RE.test(modelOf(input, resolve));
  } catch (e) {
    return false;
  }
}

function isSonnetSession(input, resolve) {
  wkLap('ctx-session: isSonnetSession');
  try {
    return SONNET_RE.test(modelOf(input, resolve));
  } catch (e) {
    return false;
  }
}

function isPaidTier(input, resolve) {
  wkLap('ctx-session: isPaidTier');
  try {
    return PAID_RE.test(modelOf(input, resolve));
  } catch (e) {
    return false;
  }
}

function isBg(input) {
  wkLap('ctx-session: isBg');
  try {
    const ti = input && typeof input.tool_input === 'object' ? input.tool_input : null;
    if (!ti) return false;
    return ti.run_in_background === true || ti.run_in_background === 'true';
  } catch (e) {
    return false;
  }
}

function pathDirs(env) {
  wkLap('ctx-session: pathDirs');
  try {
    const raw = env && typeof env.PATH === 'string' ? env.PATH : '';
    const windowsStyle = raw.indexOf(';') >= 0 || /^[A-Za-z]:[\\/]/.test(raw);
    const sep = windowsStyle ? ';' : ':';
    return raw.split(sep).map((s) => s.trim()).filter(Boolean);
  } catch (e) {
    return [];
  }
}

function wkappbotOnPath(env, fsLike) {
  wkLap('ctx-session: wkappbotOnPath');
  try {
    if (!fsLike || typeof fsLike.existsSync !== 'function') return false;
    const dirs = pathDirs(env);
    for (const dir of dirs) {
      for (const name of WKAPPBOT_NAMES) {
        if (fsLike.existsSync(path.join(dir, name)) === true) return true;
      }
    }
    return false;
  } catch (e) {
    return false;
  }
}

function studyLockBrokenFlag(env, fsLike) {
  wkLap('ctx-session: studyLockBrokenFlag');
  try {
    if (!fsLike || typeof fsLike.existsSync !== 'function') return false;
    const home = env && (env.HOME || env.USERPROFILE);
    if (!home) return false;
    return fsLike.existsSync(path.join(home, ...FLAG_REL)) === true;
  } catch (e) {
    return false;
  }
}

function sessionCtx(input, env, fsLike, resolve) {
  wkLap('ctx-session: sessionCtx');
  const inp = input && typeof input === 'object' ? input : {};
  const envObj = env && typeof env === 'object' ? env : {};
  return {
    isHaikuSession: isHaikuSession(inp, resolve),
    isSonnetSession: isSonnetSession(inp, resolve),
    isBg: isBg(inp),
    isPaidTier: isPaidTier(inp, resolve),
    wkappbotOnPath: wkappbotOnPath(envObj, fsLike),
    studyLockBrokenFlag: studyLockBrokenFlag(envObj, fsLike),
  };
}

module.exports = {
  sessionCtx,
  isHaikuSession,
  isSonnetSession,
  isBg,
  isPaidTier,
  wkappbotOnPath,
  studyLockBrokenFlag,
  modelOf,
  pathDirs,
  defaultResolve,
};
