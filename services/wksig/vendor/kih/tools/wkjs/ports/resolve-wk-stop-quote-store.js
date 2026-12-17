'use strict';
// resolve-wk-stop-quote-store.js -- node port of tools/wkharness-claude-stop/Resolve-WkStopQuoteStore.ps1.
// PROTO (not wired). The ps1 defines one function, Resolve-WkStopQuoteStore. It is dot-sourced by
// tools/wkharness.ps1 line 151 and called there at line 158; also called by
// tools/wkharness-claude-stop/Invoke-WkStopLint.ps1 line 213 and Test-WkStopGates.ps1 line 505.
// PORTED: Dir = RepoRoot/.tmp/wkharness; SessionId = the given value when non-empty, else the
//   transcript base name (last extension cut, like [IO.Path]::GetFileNameWithoutExtension) when it
//   matches ^[A-Za-z0-9-]{8,}$; CachePath = Dir/wkstop-keepuse-SessionId.json.
// NOT PORTED: the _wkPerf checkpoint call. wkLap below plays its role, as in the port-1 example.
// PATH SEPARATORS: path.join follows the host OS. The selftest compares on the host it runs on
//   (Linux, pwsh 7.4.6), so Windows separators are not covered by it.
// FAIL DIRECTION: no try/catch in the ps1, so none here. A missing RepoRoot throws in this port,
//   as the Mandatory parameter does in the ps1.
// Selftest: resolve-wk-stop-quote-store.selftest.js (same folder).

let wkLap = function () {};
try { const c = require('../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const path = require('path');

const SESSION_RE = /^[A-Za-z0-9-]{8,}$/;

// Same result as [IO.Path]::GetFileNameWithoutExtension: path.basename honours the host separators
// (Windows: both backslash and slash; Linux: slash only), then the last extension is cut.
function fileNameWithoutExtension(p) {
  wkLap('resolve-wk-stop-quote-store: fileNameWithoutExtension');
  const name = path.basename(String(p));
  const dot = name.lastIndexOf('.');
  return dot >= 0 ? name.slice(0, dot) : name;
}

function resolveWkStopQuoteStore(opts) {
  wkLap('resolve-wk-stop-quote-store: resolveWkStopQuoteStore');
  const o = opts || {};
  if (o.repoRoot === undefined || o.repoRoot === null) {
    throw new TypeError('RepoRoot is mandatory');
  }
  const dir = path.join(String(o.repoRoot), '.tmp', 'wkharness');
  let sid = (o.sessionId === undefined || o.sessionId === null) ? '' : String(o.sessionId);
  const transcript = (o.transcriptPath === undefined || o.transcriptPath === null) ? '' : String(o.transcriptPath);
  if (!sid && transcript) {
    const base = fileNameWithoutExtension(transcript);
    if (SESSION_RE.test(base)) sid = base;
  }
  const cache = path.join(dir, 'wkstop-keepuse-' + sid + '.json');
  return { Dir: dir, SessionId: sid, CachePath: cache };
}

module.exports = {
  resolveWkStopQuoteStore,
  fileNameWithoutExtension,
};
