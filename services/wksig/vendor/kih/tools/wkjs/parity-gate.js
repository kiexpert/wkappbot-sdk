#!/usr/bin/env node
'use strict';
// parity-gate.js -- PARITY release ratchet: counts registry rows by mode and ps1 refusal tags missing from the JS guards.
// Run: node parity-gate.js <repo root> ; env PARITY_MAX_MISSING / PARITY_MAX_SHADOW lower the committed baseline (RED proof).
const fs = require('fs');
const path = require('path');
const PARITY_MAX_MISSING = Number(process.env.PARITY_MAX_MISSING || 33);  // 39 -> 33 (2026-12-04, 1204e, measured on main); earlier 37 -> 39 (2026-11-26, O10): the two new ps1 stop modules Test-WkStopOpenTodoStatus (I0, PR 435) and the pulse history reader (PR 433) carry guard tags with no js twin yet; porting them is the debt-verdict node twin round
const PARITY_MAX_SHADOW = Number(process.env.PARITY_MAX_SHADOW || 60);  // 5 -> 60 (2026-12-01, 1201c): the ps1-only guard port batches land in shadow first; the enforce flip lowers this back to 5
console.log(`PARITY_MAX_MISSING=${PARITY_MAX_MISSING} PARITY_MAX_SHADOW=${PARITY_MAX_SHADOW}`);
const ROOT = path.resolve(process.argv[2] || path.join(__dirname, '..', '..'));
let wkLap = function () {};
try { ({ wkLap } = require(path.join(ROOT, 'tools', 'wkjs', 'contract'))); } catch (_) { wkLap = function () {}; }
const TAG_RE = /\[([a-z0-9][a-z0-9:_-]{2,40})\]/g;
const LINE_RE = /BLOCK|refus/;
function readRegistry() {
  wkLap('parity-gate: readRegistry');
  return JSON.parse(fs.readFileSync(path.join(ROOT, 'tools', 'wkjs', 'registry.json'), 'utf8'));
}
function countRows(registry) {
  wkLap('parity-gate: countRows');
  const c = { total: 0, js: 0, shadow: 0, off: 0 };
  for (const ev of Object.keys(registry.events || {})) for (const row of registry.events[ev]) {
    c.total += 1;
    if (row.mode === 'js') c.js += 1; else if (row.mode === 'shadow') c.shadow += 1; else if (row.mode === 'off') c.off += 1;
  }
  return c;
}
function walk(dir, pred, out) {
  wkLap('parity-gate: walk');
  if (!fs.existsSync(dir)) return out;
  for (const ent of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, ent.name);
    if (ent.isDirectory()) walk(full, pred, out); else if (ent.isFile() && pred(ent.name)) out.push(full);
  }
  return out;
}
function ps1Files() {
  wkLap('parity-gate: ps1Files');
  const tools = path.join(ROOT, 'tools');
  const files = [];
  for (const name of fs.readdirSync(tools)) if (/^wkharness.*\.ps1$/.test(name)) files.push(path.join(tools, name));
  const stopDir = path.join(tools, 'wkharness-claude-stop');
  if (fs.existsSync(stopDir)) for (const name of fs.readdirSync(stopDir)) if (name.endsWith('.ps1')) files.push(path.join(stopDir, name));
  for (const name of fs.readdirSync(tools)) {
    const full = path.join(tools, name);
    if (name.startsWith('wkharness-common-') && fs.statSync(full).isDirectory()) walk(full, (n) => n.endsWith('.ps1'), files);
  }
  return files;
}
function jsFiles() {
  wkLap('parity-gate: jsFiles');
  return walk(path.join(ROOT, 'tools', 'wkjs', 'guards'), (n) => n.endsWith('.js'), []);
}
function tagsIn(files, lineFilter) {
  wkLap('parity-gate: tagsIn');
  const set = new Set();
  for (const file of files) for (const line of fs.readFileSync(file, 'utf8').split(/\r?\n/)) {
    if (lineFilter && !LINE_RE.test(line)) continue;
    TAG_RE.lastIndex = 0;
    let m; while ((m = TAG_RE.exec(line)) !== null) set.add(m[1]);
  }
  return set;
}
function countTags() {
  wkLap('parity-gate: countTags');
  const ps1 = tagsIn(ps1Files(), true);
  const js = tagsIn(jsFiles(), true);
  let missing = 0; for (const t of ps1) if (!js.has(t)) missing += 1;
  return { ps1: ps1.size, js: js.size, missing };
}
function main() {
  wkLap('parity-gate: main');
  const rows = countRows(readRegistry());
  console.log(`ROWS total=${rows.total} js=${rows.js} shadow=${rows.shadow} off=${rows.off}`);
  const tags = countTags();
  console.log(`TAGS ps1=${tags.ps1} js=${tags.js} missing=${tags.missing}`);
  let passed = 0; let failed = false;
  if (tags.missing > PARITY_MAX_MISSING) { console.log(`FAIL PARITY: missing ${tags.missing} > ${PARITY_MAX_MISSING}`); failed = true; } else passed += 1;
  if (rows.shadow > PARITY_MAX_SHADOW) { console.log(`FAIL PARITY: shadow ${rows.shadow} > ${PARITY_MAX_SHADOW}`); failed = true; } else passed += 1;
  if (failed) { console.log(`RESULT ${passed}/2`); process.exit(1); }
  console.log('PASS PARITY'); console.log('RESULT 2/2'); process.exit(0);
}
main();
