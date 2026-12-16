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
const res = (id, isError) => ({ type: "user", uuid: "r" + id, timestamp: ts(), message: { role: "user", content: [{ type: "tool_result", tool_use_id: id, content: [{ type: "text", text: "ok" }], is_error: isError }] } });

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
  assert.match(r.text, /^\[harness:review\] Checked before the tool ran \(warn mode\)/);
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
  s.appbot = [res("3", false)];
  r = gate(io, { current: cur("4", "Bash", { command: "wkappbot skill edit harness-guard-exemption-ladder-spec --like 'x' --why 'a b c d e f'" }), mode: "block" }, review);
  assert.equal(r.block, false);
  s.appbot.push(res("4", false));
  assert.equal(gate(io, { current: null, mode: "block" }, review).debt, null);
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
  delete got.reviewVersion;
  assert.deepEqual(got, JSON.parse(JSON.stringify(want)));
  assert.equal(got.block, true);
  // a failing host op inside the core fails open: an empty answer
  ctx.host.call = () => JSON.stringify({ text: "no", isError: true });
  assert.equal(ctx.__core.review(JSON.stringify(input)), "{}");
});

const study = "harness-guard-exemption-ladder-spec";
const reading = "wkappbot skill read " + study;
const liking = "wkappbot skill edit " + study + " --like 'x' --why 'a b c d e f'";
const noWork = id => cur(id, "a11y_tap", {});
const pastViolation = () => use("toolu_late", "Bash", { command: "cd /fixture && printf QA" });
const attempt = (id, command, stream = "appbot") => cur(id, "Bash", { command }, stream);
const blocking = (io, current) => gate(io, { current, mode: "block" }, review);

test("a late past violation stops the next side effect; replay of the same call does not mint it twice", () => {
  const s = { appbot: [], imported: [] }, io = fakeIo(s);
  let ran = 0;
  function dispatch(id) { if (!blocking(io, noWork(id)).block) ran++; }
  dispatch("safe-before");
  s.imported.push(pastViolation());
  dispatch("late-block");
  assert.equal(ran, 1);
  s.appbot.push(use("localcopy", "Bash", { command: "cd /fixture && printf QA" }, { claudeToolUseId: "toolu_late" }));
  const duplicate = blocking(io, noWork("duplicate"));
  assert.equal(duplicate.block, true);
  assert.equal(duplicate.matched, 0);
  assert.equal(duplicate.debt.messages.length, 1);
});

test("missing, malformed, failed and foreign-stream results do not pay; explicit success survives restart", () => {
  const s = { appbot: [pastViolation()], unrelated: [] }, io = fakeIo(s);
  assert.equal(blocking(io, noWork("protected")).block, true);
  assert.equal(blocking(io, attempt("r1", reading)).block, false);
  s.appbot.push(res("r1"));                       // missing boolean, not proof
  s.unrelated.push(res("r1", false));             // same RPC id, other source
  assert.equal(blocking(io, noWork("still")).debt.skills[0].read, false);
  s.appbot.push({ ...res("r1", true), uuid: "r1-confirmed-fail" });                 // a real failure
  assert.equal(blocking(io, noWork("failed")).debt.skills[0].read, false);
  assert.equal(blocking(io, attempt("r2", reading)).block, false);
  const restarted = fakeIo(s);
  restarted.state = JSON.parse(JSON.stringify(io.state));
  s.appbot.push(res("r2", false));
  const read = blocking(restarted, noWork("read-only"));
  assert.equal(read.debt.skills[0].read, true);
  assert.equal(read.block, true);
  assert.equal(blocking(restarted, attempt("l2", liking)).block, false);
  s.appbot.push(res("l2", true));                 // e.g. public catalog is read-only
  assert.equal(blocking(restarted, noWork("like-failed")).debt.skills[0].liked, false);
  assert.equal(blocking(restarted, attempt("l3", liking)).block, false);
  s.appbot.push(res("l3", false));
  assert.equal(blocking(restarted, noWork("after")).block, false);
});

test("mixed duplicate and new calls do not re-judge the duplicate", () => {
  const p = pastViolation(), s = { a: [p], b: [] }, io = fakeIo(s);
  assert.equal(blocking(io, noWork("first")).matched, 1);
  const q = use("toolu_new", "Monitor", {});
  q.message.content.unshift(p.message.content[0]);
  s.b.push(q);
  const r = blocking(io, noWork("second"));
  assert.equal(r.matched, 1);
  assert.match(r.text, /Monitor/);
});

test("remediation state is bounded during a flood of unanswered calls", () => {
  const io = fakeIo({ appbot: [pastViolation()] });
  assert.equal(blocking(io, noWork("init")).block, true);
  for (let n = 0; n < 1100; n++) assert.equal(blocking(io, attempt("f" + n, reading)).block, false);
  assert.equal(io.state.debt.pending.length, 64);
  assert.equal(io.state.debt.pending[0].id, "f1036");
  assert.equal(io.state.debt.skills[0].read, false);
});

test("a separate session never inherits another session's debt or payment", () => {
  const owner = fakeIo({ appbot: [pastViolation()] }), peer = fakeIo({ appbot: [] });
  assert.equal(blocking(owner, noWork("same-id")).block, true);
  assert.equal(blocking(peer, noWork("same-id")).block, false);
  assert.equal(blocking(owner, noWork("again")).block, true);
});

test("native Codex cmd and AppBot argv both settle only the exact recorded --like", () => {
  const s = { appbot: [pastViolation()] }, io = fakeIo(s);
  assert.equal(blocking(io, noWork("arm")).block, true);
  assert.equal(blocking(io, cur("nr", "functions.exec_command", { cmd: reading })).block, false);
  s.appbot.push(res("nr", false));
  assert.equal(blocking(io, noWork("read-confirmed")).debt.skills[0].read, true);
  const prose = cur("prose", "wkappbot_cli", { args: ["skill","edit",study,"--why","quoted --like words"] });
  assert.equal(blocking(io, prose).block, false);
  s.appbot.push(res("prose", false));
  assert.equal(blocking(io, noWork("prose-not-like")).debt.skills[0].liked, false);
  const chain = cur("chain", "functions.exec_command", { cmd: liking + " && printf unrelated" });
  assert.equal(blocking(io, chain).block, true);
  const native = cur("nl", "functions.shell_command", { command: liking });
  assert.equal(blocking(io, native).block, false);
  s.appbot.push(res("nl", true));
  assert.equal(blocking(io, noWork("native-failed")).block, true);
  const argv = cur("al", "wkappbot_cli", { args: ["skill","edit",study,"--like","a fragment with spaces","--why","a reason"] });
  assert.equal(blocking(io, argv).block, false);
  s.appbot.push(res("al", false));
  assert.equal(blocking(io, noWork("argv-confirmed")).block, false);
});

console.log(`RESULT trail ${count}/${count}`);
