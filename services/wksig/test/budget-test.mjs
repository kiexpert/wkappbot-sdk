// budget-core: offline tests (node services/wksig/test/budget-test.mjs).
import assert from "node:assert/strict";
import { budget, DEFAULT_BUDGET, MARKER_ALLOWANCE } from "../src/budget-core.js";

const bytes = s => Buffer.byteLength(s, "utf8");
let n = 0;
function t(name, fn) { fn(); n++; console.log("ok -", name); }

t("small text passes through untouched", () => {
  const r = budget({ text: "hello" });
  assert.equal(r.text, "hello"); assert.equal(r.truncated, false);
});

t("default budget is 6000 and a big JSON array stays valid JSON within budget + marker", () => {
  const nodes = Array.from({ length: 1500 }, (_, i) => ({ id: "n" + i, text: "node number " + i, bounds: [0, i, 100, i + 10] }));
  const text = JSON.stringify(nodes);
  const r = budget({ text });
  assert.ok(r.truncated);
  const parsed = JSON.parse(r.text);
  assert.ok(Array.isArray(parsed));
  assert.ok(bytes(r.text) <= DEFAULT_BUDGET + MARKER_ALLOWANCE, "size " + bytes(r.text));
  assert.ok(r.text.includes("items dropped"));
});

t("budget 1000 with a keep term: the kept node survives, the rest is marked", () => {
  const nodes = Array.from({ length: 1500 }, (_, i) => ({ id: "n" + i, text: i === 1234 ? "Skip Ad button" : "node number " + i }));
  const r = budget({ text: JSON.stringify(nodes), budget: 1000, keep: ["skip ad"] });
  assert.ok(bytes(r.text) <= 1000 + MARKER_ALLOWANCE, "size " + bytes(r.text));
  assert.ok(r.text.includes("Skip Ad button"), "keep term lost");
  assert.ok(r.text.includes("dropped"));
  JSON.parse(r.text);
});

t("JSON object with one huge string: the string is shortened with a count, the keep window is shown", () => {
  const body = "lorem ipsum ".repeat(5000) + "NEEDLE-TERM" + " dolor".repeat(5000);
  const r = budget({ text: JSON.stringify({ ok: true, path: "x.txt", text: body }), budget: 1000, keep: "needle-term" });
  assert.ok(bytes(r.text) <= 1000 + MARKER_ALLOWANCE, "size " + bytes(r.text));
  const o = JSON.parse(r.text);
  assert.equal(o.ok, true); assert.equal(o.path, "x.txt");
  assert.ok(o.text.includes("NEEDLE-TERM"));
  assert.ok(o._budget && o._budget.cut.strings >= 1);
});

t("plain text: first and last parts and keep-term parts win; gaps and a footer mark the cut", () => {
  const lines = Array.from({ length: 800 }, (_, i) => "line " + i + (i === 400 ? " IMPORTANT" : ""));
  const r = budget({ text: lines.join("\n"), budget: 1000, keep: ["important"] });
  assert.ok(bytes(r.text) <= 1000 + MARKER_ALLOWANCE, "size " + bytes(r.text));
  assert.ok(r.text.startsWith("line 0\n"));
  assert.ok(r.text.includes("line 400 IMPORTANT"));
  assert.ok(r.text.includes("line 799"));
  assert.ok(r.text.includes("⋯") && r.text.includes("[budget: kept"));
});

t("Korean and emoji are cut on code points, never inside a character", () => {
  const text = "가나다라마바사 😀 abc\n".repeat(900);
  const r = budget({ text, budget: 500 });
  assert.ok(bytes(r.text) <= 500 + MARKER_ALLOWANCE);
  assert.ok(!r.text.includes("�"));
  assert.ok(!/[\ud800-\udbff](?![\udc00-\udfff])/.test(r.text), "lone surrogate");
  const j = budget({ text: JSON.stringify({ t: "가😀".repeat(3000) }), budget: 400 });
  JSON.parse(j.text);
  assert.ok(!/[\ud800-\udbff](?![\udc00-\udfff])/.test(j.text), "lone surrogate in json");
});

t("a single enormous line without newlines is still cut to budget", () => {
  const r = budget({ text: "x".repeat(200000), budget: 1000 });
  assert.ok(bytes(r.text) <= 1000 + MARKER_ALLOWANCE, "size " + bytes(r.text));
  assert.ok(r.text.includes("[budget:"));
});

t("budget is clamped: tiny values act as 200, nonsense falls back to the default", () => {
  const r = budget({ text: "y".repeat(5000), budget: 3 });
  assert.ok(bytes(r.text) <= 200 + MARKER_ALLOWANCE);
  const d = budget({ text: "y".repeat(20000), budget: "many" });
  assert.ok(bytes(d.text) <= DEFAULT_BUDGET + MARKER_ALLOWANCE);
});

t("exactly at the budget is not truncated", () => {
  const s = "z".repeat(1000);
  assert.equal(budget({ text: s, budget: 1000 }).truncated, false);
});

t("a cut never drops the identity/contract keys of a kept item (structureOnly, focused, displayId, windowId, type...)", () => {
  const windows = Array.from({ length: 40 }, (_, i) => ({
    packageName: "com.example." + i, displayId: 0, windowId: 100 + i, type: "application", active: false, focused: false,
    structureOnly: true, treeAvailable: true, bounds: [0, 0, 1080, 2400],
    summary: { nodes: Array.from({ length: 30 }, (_, j) => ({ j, label: "node label " + j })) }, note: "x".repeat(900),
  }));
  const r = budget({ text: JSON.stringify({ windows, displayIds: [0] }), budget: 1500 });
  assert.ok(bytes(r.text) <= 1500 + MARKER_ALLOWANCE, "size " + bytes(r.text));
  const o = JSON.parse(r.text);
  const kept = o.windows.filter(w => typeof w === "object");
  assert.ok(kept.length >= 1);
  for (const w of kept) {
    for (const k of ["packageName", "displayId", "windowId", "type", "active", "focused", "structureOnly", "treeAvailable"]) assert.ok(k in w, "kept item lost " + k + ": " + JSON.stringify(w).slice(0, 200));
    assert.equal(w.structureOnly, true);
  }
});

t("one object with many keys keeps all small scalars and shortens the big ones", () => {
  const obj = { ok: true, path: "p", size: 123456, offset: 0, nextOffset: 99, big: "y".repeat(50000), list: Array.from({ length: 500 }, (_, i) => "item" + i) };
  const r = budget({ text: JSON.stringify(obj), budget: 800 });
  assert.ok(bytes(r.text) <= 800 + MARKER_ALLOWANCE, "size " + bytes(r.text));
  const o = JSON.parse(r.text);
  assert.equal(o.ok, true); assert.equal(o.size, 123456); assert.equal(o.nextOffset, 99); assert.equal(o.path, "p");
});

console.log(`budget-test: ${n} passed`);
