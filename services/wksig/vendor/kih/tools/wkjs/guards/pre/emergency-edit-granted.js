'use strict';
// tools/wkjs/guards/pre/emergency-edit-granted.js -- "did the emergency-edit door grant THIS exact path?"
// Reads the same ledger the door writes (.tmp/wk-emergency-edit-allow.txt under the harness root, newest TAIL entries)
// and applies the same tests the door applies: root only, harness path (tools/ or .githooks/), leaf on the list.
// Used by agent-evidence.js harnessBlockCheck so the out-of-folder edit block never refuses a repair the door granted.
// FAIL DIRECTION: any throw or missing ledger answers false, so the out-of-folder block stays in force.
const fs = require('fs');
const path = require('path');
const C = require('../../contract');
const door = require('./emergency-edit');

const { wkLap } = C;

function harnessRoot(ctx) {
  wkLap('emergency-edit-granted: harnessRoot');
  const reg = path.join(__dirname, '..', '..', 'registry.json');
  return fs.existsSync(reg) ? path.resolve(__dirname, '..', '..', '..', '..') : C.findRepoRoot(ctx.cwd);
}

// The lite door's key (tools/wkharness-lite-door.sh wk_door_key): backslash runs become one /, a drive prefix
// (D:/ or /d/) is dropped, so the D:\a\x Claude sends on Windows matches the /d/a/x Git Bash granted.
function liteKey(p) {
  wkLap('emergency-edit-granted: liteKey');
  let k = String(p || '').trim().replace(/\\+/g, '/');
  if (/^[A-Za-z]:\//.test(k)) k = k.slice(2);
  else if (/^\/[A-Za-z]\//.test(k)) k = k.slice(2);
  return process.platform === 'win32' ? k.toLowerCase() : k;
}

// The lite floor writes its own ledger, <harness>/.tmp/hook-lite/door.grants (one RAW path per line). A grant the
// floor printed must also pass this block (SDK QA run 48746342544 win-x64). Parity tests inject caseState.liteGrants.
function liteGranted(ctx, root, filePath) {
  wkLap('emergency-edit-granted: liteGranted');
  const cs = ctx && ctx.caseState;
  let lines;
  if (ctx && ctx.parity && cs) lines = Array.isArray(cs.liteGrants) ? cs.liteGrants : [];
  else {
    const f = path.join(root, '.tmp', 'hook-lite', 'door.grants');
    if (!fs.existsSync(f)) return false;
    lines = fs.readFileSync(f, 'utf8').split(/\r?\n/);
  }
  const want = liteKey(filePath);
  return lines.some((l) => l.trim() && liteKey(l) === want);
}

// ctx: the guard ctx (isSubagent, cwd, parity, caseState). filePath: the edit target.
function isGrantedPath(ctx, filePath) {
  wkLap('emergency-edit-granted: isGrantedPath');
  try {
    if (!filePath || (ctx && ctx.isSubagent)) return false;
    const x = door._internal;
    const root = harnessRoot(ctx || {});
    if (!root) return false;
    if (x.isHarnessPath(String(filePath), path.join(root, 'tools')) && liteGranted(ctx || {}, root, filePath)) return true;
    const lines = x.listLines(ctx || {}, root);
    if (lines === null) return false;
    const entries = x.readEntries(lines, x.TAIL);
    if (!entries.length) return false;
    const target = String(filePath);
    if (!x.isHarnessPath(target, path.join(root, 'tools'))) return false;
    return x.allowsByList('', target, entries, [target]);
  } catch (e) {
    return false;
  }
}

module.exports = { isGrantedPath };
