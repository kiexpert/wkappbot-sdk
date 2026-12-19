// harness-trail: the core judges the caller's hippo-format trajectory before the tool runs and measures closed turns.
// Offline: node --experimental-default-type=module services/wksig/test/trail-test.mjs
import assert from "node:assert/strict";
import fs from "node:fs";
import vm from "node:vm";
import { gate, HARNESS_TRAIL_VERSION } from "../src/harness-trail.js";
import { review, HARNESS_REVIEW_VERSION } from "../src/harness-review.js";

let count = 0;
function test(name, fn) { fn(); count++; console.log("PASS " + name); }
let clock = 0;
const ts = () => "2026-12-14T10:00:" + String(clock++).padStart(2, "0") + ".000Z";
const user = text => ({ type: "user", uuid: "q" + clock, timestamp: ts(), message: { role: "user", content: text } });
const say = text => ({ type: "assistant", uuid: "s" + clock, timestamp: ts(), message: { role: "assistant", content: [{ type: "text", text }] } });
const use = (id, name, input, extra) => ({ type: "assistant", uuid: "c" + id, timestamp: ts(), message: { role: "assistant", content: [Object.assign({ type: "tool_use", id, name, input }, extra || {})] } });
const res = (id, isError, text = "ok") => ({ type: "user", uuid: "r" + id, timestamp: ts(), message: { role: "user", content: [{ type: "tool_result", tool_use_id: id, content: [{ type: "text", text }], is_error: !!isError }] } });

// A fake host: streams of rows (append-only, as hippo files grow), a cursor = rows already read, one state slot. It never writes a record.
function fakeIo(streams) {
  const io = { state: null, reads: [], failOn: "" };
  io.streams = () => { if (io.failOn === "streams") throw new Error("x"); return Object.keys(streams); };
  io.read = (s, cursor) => { io.reads.push([s, cursor]); const from = cursor || 0; return { rows: streams[s].slice(from), cursor: streams[s].length }; };
  io.stateGet = () => io.state ? JSON.parse(JSON.stringify(io.state)) : null;
  io.statePut = st => { io.state = JSON.parse(JSON.stringify(st)); };
  return io;
}
const cur = (id, name, input, stream, extra) => Object.assign({ stream: stream || "appbot", id, name, input, recorded: true }, extra || {});

test("only rows after the saved cursor are judged, and the incoming call is judged first", () => {
  const s = { hippo: [use("toolu_1", "Bash", { command: "cd a && b" })] };
  const io = fakeIo(s);
  let r = gate(io, { current: cur("1", "a11y_tree", {}), mode: "warn" }, review);
  assert.equal(r.evaluated, 2); assert.equal(r.matched, 1); assert.equal(r.block, false);
  assert.match(r.text, /^\[harness:review\] \(judge: regex-fallback\) Checked before the tool ran \(warn mode\)/);
  r = gate(io, { current: cur("2", "a11y_tree", {}), mode: "warn" }, review);
  assert.equal(r.evaluated, 1); assert.equal(r.matched, 0); assert.equal(r.text, "");
  assert.deepEqual(io.reads.map(x => x[1]), [null, 1]);
});

test("the core keeps no record: io has no write but its own judge state", () => {
  const io = fakeIo({ hippo: [user("hi"), say("ok")] });
  gate(io, { current: cur("1", "a11y_tree", {}) }, review);
  assert.deepEqual(Object.keys(io.state).sort(), ["cursors", "debt", "dropped", "gated", "seen", "turn", "v"]);
  assert.ok(!/"hi"|"ok"/.test(JSON.stringify(io.state)), "no user or assistant text kept in the judge state");
});

test("the judged incoming call's own recorded row is skipped once; the same call in a pulled transcript is skipped by its Claude id", () => {
  const s = { appbot: [], hippo: [] };
  const io = fakeIo(s);
  gate(io, { current: cur("7", "Bash", { command: "cd a && b" }, "appbot", { claudeToolUseId: "toolu_7" }), mode: "warn" }, review);
  s.appbot.push(use("7", "Bash", { command: "cd a && b" }), res("7"));
  s.hippo.push(use("toolu_7", "Bash", { command: "cd a && b" }));
  const r = gate(io, { current: cur("8", "a11y_tree", {}), mode: "warn" }, review);
  assert.equal(r.evaluated, 1); assert.equal(r.matched, 0);
});

test("two streams make one trajectory in time order, deduped by Claude tool_use id", () => {
  const a = use("1", "Monitor", {}, { claudeToolUseId: "toolu_x" }), b = use("toolu_x", "Monitor", {}), c = use("toolu_y", "Bash", { command: "cd q && w" });
  const io = fakeIo({ appbot: [a], hippo: [b, c] });
  const r = gate(io, { current: null, mode: "warn" }, review);
  assert.equal(r.evaluated, 2); assert.deepEqual(r.warnings.map(w => w.tool), ["Monitor", "Bash"]);
  assert.deepEqual(r.sources, { appbot: 1, hippo: 2 });
});

test("block mode: a refusal names guard skills and every call stays refused until each is read and liked, across gate calls", () => {
  const s = { hippo: [] };
  const io = fakeIo(s);
  let r = gate(io, { current: cur("1", "Bash", { command: "cd a && b" }), mode: "block" }, review);
  assert.equal(r.block, true); assert.match(r.text, /harness-guard-exemption-ladder-spec/);
  r = gate(io, { current: cur("2", "a11y_tap", {}), mode: "block" }, review);
  assert.equal(r.block, true); assert.match(r.text, /Owed: harness-guard-exemption-ladder-spec \(not read, not liked\)/);
  r = gate(io, { current: cur("3", "Bash", { command: "wkappbot skill read harness-guard-exemption-ladder-spec" }), mode: "block" }, review);
  assert.equal(r.block, false);
  r = gate(io, { current: cur("4", "Bash", { command: "wkappbot skill edit harness-guard-exemption-ladder-spec --like 'x' --why 'a b c d e f'" }), mode: "block" }, review);
  assert.equal(r.block, false); assert.equal(r.debt, null);
  assert.equal(gate(io, { current: cur("5", "a11y_tap", {}), mode: "block" }, review).block, false);
});

test("warn mode never refuses and leaves a saved debt as it is", () => {
  const io = fakeIo({ hippo: [] });
  gate(io, { current: cur("1", "Monitor", {}), mode: "block" }, review);
  const owed = io.state.debt;
  const r = gate(io, { current: cur("2", "Bash", { command: "cd a && b" }) }, review);
  assert.equal(r.mode, "warn"); assert.equal(r.block, false); assert.deepEqual(io.state.debt, owed);
});

test("measure: a well-planned turn scores 100 with no stop finding; a careless turn is reported, warn only", () => {
  const s = { hippo: [
    user("fix the build"),
    say("I'll fix the failing build. Plan:\n1. read the log\n2. patch the file"),
    use("toolu_a", "Bash", { command: "wkappbot skill search fix-the-build=fix-the-failing-build=fix-the-failing-build-now=fix-build" }),
    res("toolu_a"),
    use("toolu_b", "Bash", { command: "make" }), res("toolu_b"),
    say("The build passes now."),
    user("now ship it"),
    use("toolu_c", "Bash", { command: "make release" }), res("toolu_c", true),
    say("Should I retry the release?"),
    user("yes"),
  ] };
  const io = fakeIo(s);
  const r = gate(io, { current: cur("9", "a11y_tree", {}) }, review);
  assert.equal(r.block, false);
  const [good, bad] = r.measure.turns;
  assert.deepEqual([good.plan.score, good.stops], [100, []]);
  assert.equal(bad.plan.score, 0);
  assert.deepEqual(bad.stops, ["ended right after a failed tool call without retrying", "ended on a question to the user"]);
  assert.match(r.text, /^\[harness:measure\] Warning only, nothing was refused: 2 turns closed since the last check, 1 below the bar/);
  assert.match(r.text, /intent-lock planning 0\/100 \(no intent stated before acting, no plan before acting, no intent-lock skill search\); stop: ended right after a failed tool call/);
  assert.ok(io.state.turn && io.state.turn.calls === 1, "the open turn carries the incoming call into the next gate call");
});

test("a turn split across gate calls is measured once, when the next person's message closes it", () => {
  const s = { hippo: [user("do x"), say("Plan: first check, then edit.")] };
  const io = fakeIo(s);
  assert.deepEqual(gate(io, { current: cur("1", "a11y_tree", {}) }, review).measure.turns, []);
  s.hippo.push(say("Done: x is edited."), user("thanks"));
  const t = gate(io, { current: null }, review).measure.turns;
  assert.equal(t.length, 1); assert.equal(t[0].plan.score, 70); assert.deepEqual(t[0].stops, []);
});

test("harness-injected and meta user rows do not close a turn", () => {
  const s = { hippo: [user("go"), say("working on it, step one"), { type: "user", isMeta: true, message: { role: "user", content: "x" } }, user("<system-reminder>r</system-reminder>")] };
  assert.deepEqual(gate(fakeIo(s), { current: null }, review).measure.turns, []);
});

test("any io failure fails open: null answer, nothing refused, state unchanged", () => {
  const io = fakeIo({ hippo: [] });
  io.failOn = "streams";
  assert.equal(gate(io, { current: cur("1", "Bash", { command: "cd a && b" }), mode: "block" }, review), null);
  assert.equal(io.state, null);
});

test("the signed core embeds this module and core.review answers exactly like gate() through the trail host ops", () => {
  const src = fs.readFileSync(new URL("../../../android-appbot/app/src/main/assets/core/core.js", import.meta.url), "utf8");
  const rows = [user("go"), use("toolu_1", "Bash", { command: "cd a && b" }), use("toolu_2", "Monitor", {}), say("Should I go on?"), user("ok")];
  const hostIo = fakeIo({ hippo: rows.slice() });
  const ctx = { host: { arg() { return null; }, call(op, json) {
    const a = JSON.parse(json);
    const ok = v => JSON.stringify({ text: v === undefined ? "" : JSON.stringify(v), isError: false });
    if (op === "trail.streams") return ok(hostIo.streams());
    if (op === "trail.read") return ok(hostIo.read(a.stream, a.cursor, a.maxBytes));
    if (op === "trail.state.get") return ok(hostIo.stateGet());
    if (op === "trail.state.put") { hostIo.statePut(a.state); return ok(); }
    return JSON.stringify({ text: "unknown op", isError: true });
  } } };
  vm.createContext(ctx);
  vm.runInContext(src + "\n;this.__core = core;", ctx);
  const input = { mode: "block", current: cur("9", "a11y_tap", {}), platform: "android", now: "2026-12-14T11:00:00.000Z" };
  const got = JSON.parse(ctx.__core.review(JSON.stringify(input)));
  const want = gate(fakeIo({ hippo: rows.slice() }), input, review);
  assert.equal(got.reviewVersion, HARNESS_REVIEW_VERSION + "+" + HARNESS_TRAIL_VERSION);
  assert.equal(got.judge, "regex-fallback");
  delete got.reviewVersion;
  assert.deepEqual(got, JSON.parse(JSON.stringify(want)));
  assert.equal(got.block, true);
  // a failing host op inside the core fails open: an empty answer
  ctx.host.call = () => JSON.stringify({ text: "no", isError: true });
  assert.equal(ctx.__core.review(JSON.stringify(input)), "{}");
});

test("post review persists known earlier violation once and next call enforcement is session-local", () => {
  const history = { appbot: [use("late", "Bash", { command: "cd a && b" }), res("late", false)] };
  const a = fakeIo(history);
  const b = fakeIo({ appbot: [] });
  const post = gate(a, { mode: "block", current: null, platform: "android" }, review);
  assert.equal(post.warnings.length, 1);
  assert.ok(post.debt.skills.length > 0, "existing policy creates recovery debt");
  assert.equal(gate(a, { mode: "block", current: null, platform: "android" }, review), null);
  const incoming = { mode: "block", current: cur("next", "a11y_tree", {}), platform: "android" };
  assert.equal(gate(a, incoming, review).block, true);
  assert.equal(gate(b, incoming, review).block, false);
});

test("a normal tool error gets recorded but does not create a sanction", () => {
  const rows = { appbot: [] }, io = fakeIo(rows);
  const input = { mode: "block", platform: "android" };
  assert.equal(gate(io, { ...input, current: cur("one", "a11y_tree", {}) }, review).block, false);
  rows.appbot.push(use("one", "a11y_tree", {}), res("one", true));
  const post = gate(io, input, review);
  assert.equal(post.matched, 0);
  assert.equal(post.debt, null);
  assert.equal(gate(io, { ...input, current: cur("two", "a11y_tree", {}) }, review).block, false);
});


test("missed post check: next precheck consumes queued history once and isolates block debt", () => {
  const aRows = { appbot: [] }, bRows = { appbot: [] };
  const a = fakeIo(aRows), b = fakeIo(bRows);
  const mode = "block", platform = "android";
  const ruleTexts = ["## harness:block ^Bash\\(qa-deferred-probe\\)$\n-> fixture-study"];
  const next = (id, io, pickedMode = mode) => gate(io, {
    mode: pickedMode, platform, ruleTexts,
    current: cur(id, "saf_write", { path: "appbot/precheck-fixture.txt" })
  }, review);
  assert.equal(next("prime-a", a).block, false);
  assert.equal(next("prime-b", b).block, false);
  aRows.appbot.push(use("deferred", "Bash", { command: "qa-deferred-probe" }), res("deferred"));
  bRows.appbot.push(use("ordinary-error", "saf_read", {}), res("ordinary-error", true, "not_implemented"));
  const caught = next("next-a", a);
  assert.equal(caught.block, true);
  assert.deepEqual(caught.warnings.map(w => [w.toolUseId, w.current]), [["deferred", false]]);
  assert.deepEqual(a.state.cursors, { appbot: 2 });
  assert.equal(next("next-b", b).block, false);
  assert.equal(b.state.debt, null);
  const again = next("again-a", a);
  assert.equal(again.block, true, "record cursor advances but policy debt is retained");
  assert.equal(again.warnings.length, 0, "same historical record is not evaluated twice");
  aRows.appbot.push(use("not-implemented", "FixtureUnsupported", {}), res("not-implemented", true, "not_implemented"));
  assert.equal(next("still-owed-a", a).block, true, "ordinary tool error does not clear existing debt");
  const advisory = fakeIo(aRows);
  assert.equal(next("warn-a", advisory, "warn").block, false);
  assert.equal(advisory.state.debt, null);
});

console.log(`RESULT trail ${count}/${count}`);
