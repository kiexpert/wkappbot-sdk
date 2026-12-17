'use strict';
// cd-noise.js -- port of the cd-noise-guard emitter in tools/wkharness-guards-shell-cluster-1.ps1 (lines 122-131).
// Refuses a Bash or PowerShell command that begins (or follows an open parenthesis) with cd / Set-Location / sl
// aimed at the current working directory: a no-op that wastes a command slot. Fail-open on any error.
// Source of truth for the refusal text and the match rule: the ps1 line numbers above.
const path = require('path');

let wkLap = function () {};
try {
  ({ wkLap } = require('../../contract'));
} catch (_) {
  try {
    ({ wkLap } = require(path.join(__dirname, '..', '..', 'contract')));
  } catch (_e) {
    wkLap = function () {};
  }
}

const REFUSAL =
  '[cd-noise-guard] cd to current dir is a no-op; remove the cd prefix. -> wkappbot skill read harness-cd-noise-guard';

// ps1: '(?i)(?:^|\()\s*(?:cd|Set-Location|sl)\s+[''"]?([^''"](?:[^''"\s&;|\)]*))'
const CD_RE = /(?:^|\()\s*(?:cd|Set-Location|sl)\s+['"]?([^'"](?:[^'"\s&;|)]*))/i;

function cwdOf(ctx) {
  wkLap('cd-noise: cwdOf');
  let raw = String((ctx && ctx.cwd) || process.env.PWD || process.cwd() || '');
  // ps1: /x/... (git-bash style) becomes X:/...
  const drive = /^\/([a-zA-Z])\/(.*)/.exec(raw);
  if (drive) raw = drive[1].toUpperCase() + ':/' + drive[2];
  return raw.replace(/[\/\\]+$/, '').replace(/\\/g, '/');
}

function targetOf(command) {
  wkLap('cd-noise: targetOf');
  const m = CD_RE.exec(String(command || ''));
  if (!m) return null;
  // ps1: TrimEnd('/\').Replace('\','/').Trim("'`"")
  return m[1].replace(/[\/\\]+$/, '').replace(/\\/g, '/').replace(/^['"`]+|['"`]+$/g, '');
}

function refusalFor(ctx) {
  wkLap('cd-noise: refusalFor');
  const target = targetOf((ctx || {}).command);
  if (target === null) return '';
  const cwd = cwdOf(ctx);
  return target.toLowerCase() === cwd.toLowerCase() ? REFUSAL : '';
}

module.exports = {
  name: 'cd-noise',
  event: 'pre',
  tag: 'cd-noise',
  order: 28.7,
  check(ctx) {
    wkLap('cd-noise: check');
    try {
      const text = refusalFor(ctx);
      if (text) return { verdict: 'deny', text };
      return { verdict: 'allow' };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
  refusalFor,
  REFUSAL,
};
