// budget-core: the tool-output budget as one pure function (no fs, no process, no clock, no TextEncoder: it runs inside the QuickJS core).
// ONE source: android-appbot/scripts/sync-harness-core.py embeds it in the signed JS core, so a core OTA updates the output stage without an APK release.
//   budget({ text, budget, keep }) -> { text, truncated, bytes, dropped }
// text is one tool result text. `budget` (UTF-8 bytes, default 6000, clamped 200..4000000) is what the KEPT content may use; the dropped marker is on top
// of it (at most MARKER_ALLOWANCE bytes). `keep` is a list of terms (case-insensitive): parts containing a term are kept first.
// JSON text stays JSON: long strings are shortened, long arrays/objects lose their lowest-value items, each cut marked in place. Anything else is
// cut into parts (lines, long lines at , ; } ] or every 160 chars): the first part, the last part and keep-term parts win, the rest by position.
export const BUDGET_CORE_VERSION = "budget-1";
export const DEFAULT_BUDGET = 6000;
export const MARKER_ALLOWANCE = 240;

function bytesOf(s) {
  let n = 0;
  for (let i = 0; i < s.length; i++) {
    const c = s.charCodeAt(i);
    if (c < 0x80) n += 1;
    else if (c < 0x800) n += 2;
    else if (c >= 0xd800 && c <= 0xdbff) { n += 4; i++; }
    else n += 3;
  }
  return n;
}
// the longest prefix of s that fits in max bytes, never splitting a code point
function headBytes(s, max) {
  let n = 0, out = "";
  for (const ch of s) {
    const b = bytesOf(ch);
    if (n + b > max) break;
    n += b; out += ch;
  }
  return out;
}
function clampBudget(b) {
  const n = typeof b === "number" && isFinite(b) ? Math.floor(b) : DEFAULT_BUDGET;
  return Math.min(4000000, Math.max(200, n));
}
function normKeep(keep) {
  const list = typeof keep === "string" ? [keep] : Array.isArray(keep) ? keep : [];
  return list.filter(k => typeof k === "string" && k.length > 0).map(k => k.toLowerCase()).slice(0, 32);
}
function hits(s, terms) {
  if (!terms.length) return false;
  const l = s.toLowerCase();
  return terms.some(t => l.indexOf(t) >= 0);
}

// A value small enough to be part of an item's identity or contract (ids, flags, counts, short names): a cut never drops these from a kept item.
function isSmallScalar(v) {
  return v === null || typeof v === "boolean" || typeof v === "number" || (typeof v === "string" && bytesOf(v) <= 48);
}

// lim = { str: max bytes of one string, arr: max items of one array, obj: max NON-small keys of one object (Infinity = keep all) }
function shrink(v, lim, terms, stat) {
  if (typeof v === "string") {
    if (bytesOf(v) <= lim.str) return v;
    stat.strings++;
    const low = v.toLowerCase();
    let at = -1;
    for (const t of terms) { const i = low.indexOf(t); if (i >= 0 && (at < 0 || i < at)) at = i; }
    if (at > lim.str / 2) {
      const start = Math.max(0, at - Math.floor(lim.str / 4));
      const piece = headBytes(v.slice(start), lim.str);
      return "…[" + start + " chars]" + piece + "…[+" + (v.length - start - piece.length) + "]";
    }
    const piece = headBytes(v, lim.str);
    return piece + "…[+" + (v.length - piece.length) + "]";
  }
  if (Array.isArray(v)) {
    const chosen = new Set();
    if (v.length > lim.arr) {
      v.forEach((x, i) => { if (chosen.size < lim.arr && hits(JSON.stringify(x), terms)) chosen.add(i); });
      for (let i = 0; i < v.length && chosen.size < lim.arr; i++) chosen.add(i);
    }
    const out = [];
    let gap = 0;
    v.forEach((x, i) => {
      if (v.length <= lim.arr || chosen.has(i)) {
        if (gap) { out.push("…[" + gap + " items dropped]"); stat.items += gap; gap = 0; }
        out.push(shrink(x, lim, terms, stat));
      } else gap++;
    });
    if (gap) { out.push("…[" + gap + " items dropped]"); stat.items += gap; }
    return out;
  }
  if (v && typeof v === "object") {
    const keys = Object.keys(v);
    const chosen = new Set(keys.filter(k => isSmallScalar(v[k])));
    let room = lim.obj;
    keys.forEach(k => { if (!chosen.has(k) && room > 0 && hits(k + JSON.stringify(v[k]), terms)) { chosen.add(k); room--; } });
    keys.forEach(k => { if (!chosen.has(k) && room > 0) { chosen.add(k); room--; } });
    const out = {};
    let dropped = 0;
    keys.forEach(k => {
      if (chosen.has(k)) out[k] = shrink(v[k], lim, terms, stat);
      else dropped++;
    });
    if (dropped) { out["_dropped_keys"] = dropped; stat.items += dropped; }
    return out;
  }
  return v;
}

// Cut order: shorten long strings and drop trailing array items first; only when that is not enough drop the big (non-small) keys of objects.
function jsonBudget(parsed, limit, terms, total) {
  const lim = { str: 4000, arr: 400, obj: Infinity };
  for (let round = 0; round < 24; round++) {
    const stat = { strings: 0, items: 0 };
    const shrunk = shrink(parsed, lim, terms, stat);
    const bare = JSON.stringify(shrunk);
    if (bytesOf(bare) <= limit) {
      const note = { cut: { strings: stat.strings, items: stat.items, from: total, limit: limit }, hint: "pass budget=<bytes> or keep=[terms] for more" };
      if (Array.isArray(shrunk)) shrunk.push(note); else shrunk["_budget"] = note;
      return { text: JSON.stringify(shrunk), truncated: true, dropped: { strings: stat.strings, items: stat.items } };
    }
    lim.str = Math.max(8, lim.str >> 1);
    lim.arr = Math.max(1, lim.arr >> 1);
    if (round >= 8) lim.obj = lim.obj === Infinity ? 64 : Math.max(0, lim.obj >> 1);
  }
  return null;
}

function partsOf(text) {
  const out = [];
  for (const line of text.split("\n")) {
    const withNl = line + "\n";
    if (line.length <= 160) { out.push(withNl); continue; }
    let cur = "";
    for (const ch of withNl) {
      cur += ch;
      if (cur.length >= 160 || (cur.length >= 60 && ",;}]".indexOf(ch) >= 0)) { out.push(cur); cur = ""; }
    }
    if (cur) out.push(cur);
  }
  return out;
}

function textBudget(text, limit, terms, total) {
  const parts = partsOf(text);
  const size = parts.map(bytesOf);
  const GAP = "⋯\n", GAPB = bytesOf(GAP);
  const order = parts.map((p, i) => i).sort((a, b) => score(b) - score(a) || a - b);
  function score(i) {
    return (hits(parts[i], terms) ? 1e6 : 0) + (i === 0 ? 5e5 : 0) + (i === parts.length - 1 ? 1e5 : 0) + 1000 / (1 + i);
  }
  let room = limit, keptSet = null, outText = "";
  for (let attempt = 0; attempt < 8; attempt++) {
    keptSet = new Set();
    let used = 0;
    for (const i of order) { if (used + size[i] <= room) { keptSet.add(i); used += size[i]; } }
    outText = ""; let gaps = 0, prev = -1;
    for (let i = 0; i < parts.length; i++) {
      if (!keptSet.has(i)) continue;
      if (i !== prev + 1 && (prev >= 0 || i > 0)) { outText += GAP; gaps++; }
      outText += parts[i]; prev = i;
    }
    if (prev !== parts.length - 1) { outText += GAP; gaps++; }
    const over = bytesOf(outText) - limit;
    if (over <= 0) break;
    room -= over + GAPB;
    if (room < 0) { room = 0; }
  }
  if (bytesOf(outText) > limit) outText = headBytes(outText, limit);
  const droppedParts = parts.length - keptSet.size;
  const droppedBytes = total - bytesOf(outText.split(GAP).join(""));
  const footer = "[budget: kept " + keptSet.size + " of " + parts.length + " parts, dropped " + Math.max(0, droppedBytes) + " bytes; pass budget=<bytes> or keep=[terms] for more]";
  return { text: outText + footer, truncated: true, dropped: { parts: droppedParts, bytes: Math.max(0, droppedBytes) } };
}

export function budget({ text, budget: b, keep }) {
  const s = typeof text === "string" ? text : String(text);
  const limit = clampBudget(b);
  const terms = normKeep(keep);
  const total = bytesOf(s);
  if (total <= limit) return { text: s, truncated: false, bytes: total, dropped: null };
  let parsed;
  try { parsed = JSON.parse(s); } catch (e) { parsed = undefined; }
  if (parsed !== null && typeof parsed === "object") {
    const r = jsonBudget(parsed, limit, terms, total);
    if (r) return { text: r.text, truncated: true, bytes: bytesOf(r.text), dropped: r.dropped };
  }
  const r = textBudget(s, limit, terms, total);
  return { text: r.text, truncated: true, bytes: bytesOf(r.text), dropped: r.dropped };
}
