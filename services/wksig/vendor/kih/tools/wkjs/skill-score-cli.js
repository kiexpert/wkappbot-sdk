#!/usr/bin/env node
'use strict';
// skill-score-cli.js -- ONE process, MANY ids: prints one JSON line per skill id with its struct and base score.
// Usage: node skill-score-cli.js --roots ROOT1;ROOT2 ID1 ID2 ...
//   stdout: {"id":"<id>","struct":N,"base":N} per id, in argument order. An absent skill prints struct -1 and base -1,
//           the same values Get-WkSkillStructScore / Get-WkSkillBaseScore return for it.
//   exit 0 on success. On ANY error (no roots, no ids, an exception) it prints nothing to stdout and exits 1.
// Caller contract: the ps1 seam (Sync-WkStallResetOnSkillScore) runs this once per hook and falls back to its own
// scoring on any non-zero exit, timeout or unparsable line.
const path = require('path');

let wkLap = function () {};
try {
  const c = require('./contract');
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) {}

function parseArgs(argv) {
  wkLap('skill-score-cli: parseArgs');
  const roots = [];
  const ids = [];
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--roots') {
      const v = argv[++i];
      if (v === undefined) return null;
      for (const r of String(v).split(';')) if (r.trim()) roots.push(path.resolve(r.trim()));
    } else if (a.startsWith('--')) {
      return null;
    } else if (a.trim()) {
      ids.push(a.trim());
    }
  }
  if (roots.length === 0 || ids.length === 0) return null;
  return { roots, ids };
}

function scoreLines(args) {
  wkLap('skill-score-cli: scoreLines');
  // Loaded lazily so a broken module surfaces as the exit-1 path, not a crash before argument checks.
  const cache = require('./guards/common/skill-score-cache');
  const opts = { roots: args.roots };
  return args.ids.map((id) => {
    const struct = cache.structScore(id, opts);
    const base = cache.baseScore(id, opts);
    return JSON.stringify({ id, struct, base });
  });
}

function main(argv) {
  wkLap('skill-score-cli: main');
  try {
    const args = parseArgs(argv);
    if (!args) return 1;
    const lines = scoreLines(args);
    process.stdout.write(lines.join('\n') + '\n');
    return 0;
  } catch (_) {
    return 1;
  }
}

if (require.main === module) {
  process.exitCode = main(process.argv.slice(2));
}

module.exports = { main, parseArgs };
