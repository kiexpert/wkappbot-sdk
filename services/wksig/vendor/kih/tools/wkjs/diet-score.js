'use strict';
// tools/wkjs/diet-score.js -- JS port of tools/wkharness-common-dietscore.ps1 (Get-WkDietScoreFromText,
// Get-WkDietScoreBreakdown, Get-WkDietScoreForRepo). Same constants, same bloat regexes, same rounding.
// Returns null on error (no-verdict), never a fabricated number. The live pre-hook context gather
// (contract.js producersCtx -> ctx-producers.dietCtx) feeds ctx.dietScore / claudeMdLines / dietBytes from it.
// One point is about 683 bytes (1024 / 1.5).
const fs = require('fs');
const path = require('path');
let wkLap = () => {};
try { const c = require('./contract'); if (typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (e) { /* standalone */ }

const LINE_BUDGET = 200, BYTE_BUDGET_KB = 12.0, PEN_PER_LINE = 0.12, PEN_PER_KB = 1.5, PEN_PER_BLOAT = 0.30;
const BYTES_PER_POINT = Math.round(1024 / PEN_PER_KB);
const isBloat = (l) => /^##\s*wksplit-400-lock/i.test(l) || /\(read on 20/i.test(l) || /\bauto:\s*\d+\s*lines/i.test(l);

// PowerShell [math]::Round is banker's rounding (half to even); JS Math.round is half-up.
function roundHalfEven(x) {
  wkLap('diet-score: roundHalfEven');
  const f= Math.floor(x), d = x - f;
  if (d < 0.5) return f;
  if (d > 0.5) return f + 1;
  return f % 2 === 0 ? f : f + 1;
}

function scoreFromText(text) {
  wkLap('diet-score: scoreFromText');
  try {
    if (text === null || text === undefined || text === '') return 100; // ps1 selftest contract: empty == 100
    const t = String(text);
    const lines = t.split('\n');
    const kb = Buffer.byteLength(t, 'utf8') / 1024.0;
    const linePen = Math.max(0, lines.length - LINE_BUDGET) * PEN_PER_LINE;
    const bytePen = Math.max(0.0, kb - BYTE_BUDGET_KB) * PEN_PER_KB;
    const bloatPen = lines.filter(isBloat).length * PEN_PER_BLOAT;
    const score = 100.0 - linePen - bytePen - bloatPen;
    return Math.trunc(Math.max(0, Math.min(100, roundHalfEven(score))));
  } catch (e) { return null; }
}

function breakdown(text) {
  wkLap('diet-score: breakdown');
  const out = { Score: null, Lines: 0, Bytes: 0, LinePenalty: 0, BytePenalty: 0, BloatPenalty: 0, BytesPerPoint: 0 };
  try {
    if (text === null || text === undefined || text === '') { out.Score = 100; return out; }
    const t = String(text);
    const lines = t.split('\n');
    const bytes = Buffer.byteLength(t, 'utf8');
    const r2 = (x) => Math.round(x * 100) / 100;
    out.Lines = lines.length; out.Bytes = bytes;
    out.LinePenalty = r2(Math.max(0, lines.length - LINE_BUDGET) * PEN_PER_LINE);
    out.BytePenalty = r2(Math.max(0.0, bytes / 1024.0 - BYTE_BUDGET_KB) * PEN_PER_KB);
    out.BloatPenalty = r2(lines.filter(isBloat).length * PEN_PER_BLOAT);
    out.BytesPerPoint = BYTES_PER_POINT;
    out.Score = scoreFromText(t);
  } catch (e) { /* keep defaults */ }
  return out;
}

// Cache by path + size + mtime so repeated in-process calls skip the re-read (a hook is a fresh process, but
// read+score of ~44 KB is about 1 ms anyway, far under the 1 s budget).
const cache = new Map();
function forRepo(repoRoot, fsLike) {
  wkLap('diet-score: forRepo');
  try {
    if (!repoRoot) return null;
    const f = fsLike || fs;
    const p = path.join(repoRoot, 'CLAUDE.md');
    const st = f.statSync(p);
    const key = `${st.size}:${st.mtimeMs}`;
    const hit = cache.get(p);
    if (hit && hit.key === key) return hit.val;
    const b = breakdown(f.readFileSync(p, 'utf8'));
    const val = b.Score === null ? null : { score: b.Score, lines: b.Lines, bytes: b.Bytes, bytesPerPoint: b.BytesPerPoint };
    cache.set(p, { key, val });
    return val;
  } catch (e) { return null; }
}

module.exports = { scoreFromText, breakdown, forRepo, BYTES_PER_POINT };
