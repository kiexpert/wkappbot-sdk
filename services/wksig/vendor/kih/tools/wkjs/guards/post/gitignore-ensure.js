'use strict';
// PROTO (not wired) - JS twin of the B3 duty in tools/wkharness-claude-post.ps1 lines 17-31 (".tmp/ GITIGNORE ENSURE").
// Event: post. When the cwd holds a .git entry (ps1 line 24), it makes sure .gitignore has a line that is ".tmp/",
// ".tmp" or "*.tmp" (ps1 line 27 regex tests). If none is there, it appends the block that ps1 line 28 writes:
//   "\n# harness scratch (auto-added on harness init)\n.tmp/" followed by one newline, as Add-Content does.
// Idempotent: the second call finds the line and changes nothing.
// Parity 1214: the two line tests ignore case, as -notmatch does; the closing newline is [Environment]::NewLine (CRLF on
// Windows, ps-shim eolOf) while the `n inside the block stays LF, as the ps1 string has it; the gate is the
// wkharness_SELFTEST env (ps-shim selfTestOn; ctx.harnessSelfTest still wins in tests), because the hub ctx never sets the flag.
// Left as is: the cwd comes from ctx.cwd, where the ps1 reads $env:PWD, else Get-Location (the hook's own folder). Under
// git bash on Windows $env:PWD is a /d/... path; whether Test-Path finds .git there needs a Windows run to settle.
// Fail-open: any throw returns allow.

const fs = require('fs');
const path = require('path');
const ps = require('./ps-shim.js');

let wkLap = function () {};
try {
  const c = require('../../contract.js');
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) { /* no-op mark */ }

const TAG = 'gitignore-ensure';
const BLOCK = '\n# harness scratch (auto-added on harness init)\n.tmp/'; // ps1 line 28, Add-Content -Value
const HAS_TMP_LINE = /^\s*\.tmp\/?\s*$/im; // ps1 line 27, first test
const HAS_STAR_TMP_LINE = /^\s*\*\.tmp\s*$/im; // ps1 line 27, second test

// ps1 line 24: the repo gate. A cwd with a .git entry (a folder or a worktree file) counts as a repo.
function isRepo(cwd) {
  wkLap('gitignore-ensure: isRepo');
  return fs.existsSync(path.join(cwd, '.git'));
}

// ps1 lines 25-27: true when the text already carries the line in either spelling.
function hasTmpLine(text) {
  wkLap('gitignore-ensure: hasTmpLine');
  return HAS_TMP_LINE.test(text) || HAS_STAR_TMP_LINE.test(text);
}

// ps1 lines 21-30 as one function. Returns allow, with changed true when the block was appended.
function check(ctx) {
  wkLap('gitignore-ensure: check');
  try {
    if (!ctx || ps.selfTestOn(ctx)) return { verdict: 'allow', changed: false };
    const cwd = String(ctx.cwd || process.cwd());
    if (!isRepo(cwd)) return { verdict: 'allow', changed: false };
    const file = path.join(cwd, '.gitignore');
    const text = fs.existsSync(file) ? fs.readFileSync(file, 'utf8') : '';
    if (hasTmpLine(text)) return { verdict: 'allow', changed: false };
    fs.appendFileSync(file, BLOCK + ps.eolOf(ctx), 'utf8'); // creates the file when it is missing, as Add-Content does
    return { verdict: 'allow', changed: true };
  } catch (_) {
    return { verdict: 'allow', changed: false };
  }
}

module.exports = {
  name: TAG,
  event: 'post',
  tag: TAG,
  order: null, // ROOT assigns the order when wiring
  check,
  _internals: { isRepo, hasTmpLine, BLOCK },
};
