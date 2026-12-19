'use strict';
// tools/wkjs/guards/pre/branch-protect.js -- refuses deleting a git branch that the repo's important md files name.
// Owner question 2026-11-12 (ROOT recommended, spokesman relayed, nobody objected): branches named in HANDOFF.md,
// CLAUDE.md or SPOKESMAN.md must not be deleted by a sector or root. main and master are always protected.
// Covers `git [-C x] branch -d|-D|--delete NAME...`, `git push REMOTE --delete NAME...` and `git push REMOTE :NAME`
// (Bash and PowerShell tool calls). Refusal verdict shape: {verdict:"deny", text} as askonly.js returns it.
// Fails open: any error, missing md file or unparseable command allows the call.
// Name matching is a WHOLE TOKEN: the name must sit between start or a boundary (whitespace, backtick, quote,
// parenthesis, comma) and end or a boundary, so kih-root2-pyfix-old is not matched by a listed kih-root2-pyfix.
// Harsh-test fixes 2026-11-30 (kih seat 1130b): a git.exe spelling, a git call inside ( ) or $( ) or backticks, and a
// non-ASCII branch name listed in an md file were all allowed before.

const fs = require('fs');
const path = require('path');
const { wkLap } = require('../../contract');

const MD_FILES = ['HANDOFF.md', 'CLAUDE.md', 'SPOKESMAN.md'];
const ALWAYS_PROTECTED = new Set(['main', 'master']);
const REF_NAME = /^[\p{L}\p{N}._\/-]+$/u;
const GIT_BIN = /^(?:[\w:.\\\/-]*[\\/])?git(?:\.exe)?$/i;
const SEGMENT_SPLIT = /&&|\|\||;|\||\n|\$\(|\(|\)|`(?=\s*(?:[\w:.\\\/-]*[\\/])?git(?:\.exe)?\b)/;

// mtime cache: one read per md file per change, so the check adds no measurable time.
const mdCache = new Map();

function readMd(file) {
  wkLap('branch-protect: readMd');
  try {
    const st = fs.statSync(file);
    const hit = mdCache.get(file);
    if (hit && hit.mtimeMs === st.mtimeMs && hit.size === st.size) return hit.text;
    const text = fs.readFileSync(file, 'utf8');
    mdCache.set(file, { mtimeMs: st.mtimeMs, size: st.size, text });
    return text;
  } catch (e) {
    return null;
  }
}

// Whole-token match: start or a boundary before, end or a boundary after. A sentence-ending . ; or : counts as a
// boundary only when whitespace or end of line follows it.
function namedIn(text, name) {
  wkLap('branch-protect: namedIn');
  const esc = name.replace(/[.*+?^${}()|[\]\\\/]/g, '\\$&');
  const re = new RegExp('(?<![^\\s`\'"(),])' + esc + '(?=$|[\\s`\'"(),]|[.;:](?=\\s|$))', 'm');
  return re.test(text);
}

// Returns the branch names a shell command deletes, from every git segment of a chained command.
function deletedBranches(command) {
  wkLap('branch-protect: deletedBranches');
  const names = [];
  const segments = command.split(SEGMENT_SPLIT);
  for (const seg of segments) {
    const t = seg.trim().split(/\s+/).map((x) => x.replace(/^["'`]+|["'`]+$/g, '')).filter((x) => x.length > 0);
    let i = 0;
    while (i < t.length && /^\w+=/.test(t[i])) i++;
    if (i >= t.length || !GIT_BIN.test(t[i])) continue;
    i++;
    while (i < t.length && t[i].startsWith('-')) i += (t[i] === '-C' || t[i] === '-c') ? 2 : 1;
    const sub = t[i];
    const rest = t.slice(i + 1);
    const plain = rest.filter((x) => !x.startsWith('-'));
    if (sub === 'branch') {
      if (rest.some((x) => x === '-d' || x === '-D' || x === '--delete')) names.push(...plain);
    } else if (sub === 'push') {
      const del = rest.some((x) => x === '--delete' || x === '-d');
      const refs = plain.slice(1);
      for (const r of refs) {
        if (r.startsWith(':')) { if (r.length > 1) names.push(r.slice(1)); }
        else if (del) names.push(r);
      }
    }
  }
  return names.filter((n) => REF_NAME.test(n));
}

module.exports = {
  name: 'branch-protect',
  event: 'pre',
  tag: 'branch-protect',
  order: 4.5,
  check(ctx) {
    wkLap('branch-protect: check');
    try {
      if (!/^(bash|powershell)$/i.test(String((ctx && ctx.toolName) || ''))) return { verdict: 'allow' };
      const ti = (ctx && ctx.toolInput) || {};
      const command = typeof ti.command === 'string' ? ti.command : '';
      if (!command) return { verdict: 'allow' };
      const names = deletedBranches(command);
      if (names.length === 0) return { verdict: 'allow' };
      for (const name of names) {
        if (ALWAYS_PROTECTED.has(name)) {
          return { verdict: 'deny', text: '[branch-protect] BLOCKED: branch ' + name + ' is a protected default branch. Ask the spokesman, who asks the owner. Never route around this.' };
        }
      }
      const root = process.env.CLAUDE_PROJECT_DIR || (ctx && ctx.cwd) || process.cwd();
      for (const name of names) {
        for (const file of MD_FILES) {
          const text = readMd(path.join(root, file));
          if (text && namedIn(text, name)) {
            return { verdict: 'deny', text: '[branch-protect] BLOCKED: branch ' + name + ' is named in ' + file + '. Ask the spokesman, who asks the owner, or remove the name from the md first. Never route around this.' };
          }
        }
      }
      return { verdict: 'allow' };
    } catch (e) {
      return { verdict: 'allow' };
    }
  },
};
