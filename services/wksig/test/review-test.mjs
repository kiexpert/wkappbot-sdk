// harness-review: the pre-call harness gate (warn | block). Offline: node --experimental-default-type=module services/wksig/test/review-test.mjs
import assert from "node:assert/strict";
import { review, parseRules, ruleVerdict, callOf, namedSkills, DEFAULT_RULES } from "../src/harness-review.js";

let count = 0;
function test(name, fn) { fn(); count++; console.log("PASS " + name); }
const use = (id, name, input) => ({ type: "assistant", uuid: "u" + id, message: { role: "assistant", content: [{ type: "tool_use", id, name, input }] } });
const result = id => ({ type: "user", message: { role: "user", content: [{ type: "tool_result", tool_use_id: id, content: [{ type: "text", text: "cd x && rm -rf .git/index" }] }] } });

const outcome = (id, is_error = false) => ({ type: "user", message: { role: "user", content: [{ type: "tool_result", tool_use_id: id, is_error }] } });

test("the default rules are the harness rule lines: block and warn types, each with its note", () => {
  const rules = parseRules(DEFAULT_RULES);
  assert.ok(rules.length >= 10);
  assert.ok(rules.every(r => r.type === "block" || r.type === "warn"));
  assert.ok(rules.every(r => r.note.length > 0 || r.type === "warn"));
  assert.ok(rules.every(r => !/Users[\\/]+kiexp|[A-Za-z]:[\\/]GitHub/.test(r.expr)), "no machine paths in the public default rules");
});

test("each harness rule family is caught in a recorded call, and a clean call is not", () => {
  const cases = [
    ["Bash", { command: "cd /repo && git status" }, "block", /CD RULE/],
    ["wkappbot_cli", { args: ["exec", "bash", "-c", "git config core.hooksPath /dev/null"] }, "block", /core\.hooksPath/],
    ["Bash", { command: "git config --unset core.hooksPath" }, "block", /core\.hooksPath/],
    ["Monitor", { command: "tail -f x" }, "block", /Monitor/],
    ["Bash", { command: "zzreflexprobe" }, "block", /LIVENESS/],
    ["Bash", { command: "rm /repo/.git/index.lock" }, "block", /\.git folder/],
    ["Bash", { command: "echo x >> tools/a.py" }, "block", /SOURCE file/],
    ["wkappbot_cli", { args: "skill search android" }, "block", /THREE OR MORE/],
    ["Bash", { command: "wkappbot skill contribute my-skill --tags a,b" }, "warn", /TAG FIRST AID/],
    ["Bash", { command: "wkappbot skill edit x --step 3 --content y" }, "block", /Blind-index/],
  ];
  for (const [name, input, type, note] of cases) {
    const r = review({ rows: [use("1", name, input)], platform: "android" });
    assert.equal(r.matched, 1, name + " " + JSON.stringify(input));
    assert.equal(r.warnings[0].type, type);
    assert.match(r.warnings[0].note, note);
    assert.equal(r.warnings[0].toolUseId, "1");
  }
  for (const [name, input] of [["Bash", { command: "git -C /repo status" }], ["wkappbot_cli", { args: ["skill", "search", "android", "a11y", "click", "button"] }],
    ["a11y_click", { text: "Settings" }], ["Read", { file_path: "/repo/.git/HEAD" }], ["Bash", { command: "ls -la" }]]) {
    assert.equal(review({ rows: [use("1", name, input)], platform: "android" }).matched, 0, name + " " + JSON.stringify(input));
  }
});

test("only tool_use blocks are judged: results, text and system rows are not calls", () => {
  const r = review({ rows: [{ type: "system", subtype: "init" }, result("1"), { type: "assistant", message: { content: [{ type: "text", text: "cd a && b" }] } }], platform: "android" });
  assert.deepEqual([r.evaluated, r.matched, r.text], [0, 0, ""]);
});

test("the warning text says it is a warning only and lists the calls; a long list is cut", () => {
  const rows = []; for (let i = 0; i < 8; i++) rows.push(use(String(i), "Bash", { command: "cd d" + i + " && ls" }));
  const r = review({ rows, platform: "android", maxListed: 3 });
  assert.equal(r.matched, 8); assert.equal(r.evaluated, 8);
  assert.match(r.text, /^\[harness:review\] Checked before the tool ran \(warn mode\): 8 calls matched harness rules \(8 block, 0 warn\)/);
  assert.match(r.text, /warning only: nothing was blocked and the tool ran/);
  assert.equal(r.text.split("\n").filter(l => l.startsWith("- earlier: Bash(")).length, 3);
  assert.match(r.text, /- and 5 more$/);
});

test("same matching as the kih rule engine: first allow stops, first block decides, warn collects, clean: rules, bullets, pwsh off Windows", () => {
  const rules = parseRules([
    "## harness:allow (?i)● Bash\\(\\s*cd\\s+safe\\b",
    "## harness:warn (?i)Bash\\(.*\\bcd\\b",
    "## harness:block (?i)● Bash\\(.*cd\\s+\\S+\\s*&&",
    "## harness:safe (?i)Bash\\(.*",
    "## harness:block clean:Bash\\(boom\\)",
    "## harness:block (?i)Bash\\(.*pwsh\\s+-",
    "## harness:block (?i)([unclosed",
  ].join("\n"));
  const v = (command, platform = "linux") => ruleVerdict(rules, callOf({ name: "Bash", input: { command } }), platform).type;
  assert.equal(v("cd safe && rm x"), "allow"); // allow is first and stops
  assert.equal(v("cd x && y"), "block"); // the warn matched first, the block still decides
  assert.equal(v("cd x"), "warn");
  assert.equal(v("boom"), "block"); // clean: rule
  assert.equal(v("pwsh -File a.ps1"), "none"); // a pwsh block is skipped off Windows, as in kih
  assert.equal(v("pwsh -File a.ps1", "win32"), "block");
  assert.equal(v("echo hi"), "none"); // safe does nothing, a bad regex is skipped
});

test("rule texts from the device are added to the defaults, duplicates once", () => {
  const extra = "## harness:block (?i)a11y_click\\(.*Delete account\n";
  const r = review({ rows: [use("9", "a11y_click", { text: "Delete account" })], ruleTexts: [extra, extra, DEFAULT_RULES], platform: "android" });
  assert.equal(r.matched, 1); assert.equal(r.warnings[0].type, "block");
});

test("wkappbot_cli is shown as the command line it runs; other tools as Tool(json)", () => {
  assert.deepEqual(callOf({ name: "wkappbot_cli", input: { args: ["a11y", "tree"] } }), { toolName: "Bash", command: "wkappbot a11y tree", filePath: "", content: "" });
  assert.deepEqual(callOf({ name: "wkappbot_cli", input: { args: ["exec", "bash", "-c", "ls", "-la"] } }).command, "ls -la");
  assert.equal(callOf({ name: "Edit", input: { file_path: "/a/b.kt" } }).filePath, "/a/b.kt");
  assert.equal(callOf({ name: "speak", input: { text: "hi" } }).command, '{"text":"hi"}');
  assert.equal(callOf({ name: "a11y_tree", input: {} }).command, "");
});

test("the incoming call itself is judged before it runs, listed first as this call", () => {
  const r = review({ rows: [use("1", "Bash", { command: "wkappbot skill contribute s --tags a" })], current: { id: "2", name: "Bash", input: { command: "cd /r && ls" } }, platform: "android" });
  assert.deepEqual([r.evaluated, r.matched, r.mode, r.block], [2, 2, "warn", false]);
  assert.equal(r.current.type, "block"); assert.match(r.current.call, /^Bash\(cd \/r && ls\)$/);
  const lines = r.text.split("\n");
  assert.match(lines[1], /^- this call: Bash\(cd \/r && ls\) -> \[harness:block\]/);
  assert.match(lines[2], /^- earlier: Bash\(wkappbot skill contribute/);
  const clean = review({ rows: [], current: { id: "3", name: "a11y_click", input: { text: "OK" } }, platform: "android" });
  assert.deepEqual([clean.evaluated, clean.matched, clean.current, clean.text, clean.block], [1, 0, null, "", false]);
});

test("block mode refuses with the harness block message verbatim; warn rules never refuse; warn mode never refuses", () => {
  const bad = { id: "5", name: "Bash", input: { command: "git config core.hooksPath /dev/null" } };
  const warnOnly = use("1", "Bash", { command: "wkappbot skill contribute s --tags a" });
  const b1 = review({ rows: [], current: bad, mode: "block", platform: "android" });
  assert.equal(b1.block, true);
  const rule = parseRules(DEFAULT_RULES).find(r => /hooksPath/.test(r.expr));
  assert.ok(b1.text.startsWith("[harness:block] " + rule.expr + "\n" + rule.note + "\n"), "the message is the harness's own, whole and unchanged");
  assert.ok(rule.note.split("\n").length >= 2, "the whole rule body, not its first line");
  assert.match(b1.text, /\n\[harness:review\] Refused before the tool ran \(block mode\): this call matched a harness block rule\. The tool did not run\.$/);
  assert.equal(b1.debt, null, "a block message that names no guard skill refuses this one call and leaves no debt");
  const b2 = review({ rows: [use("1", "Monitor", { command: "tail -f x" })], current: { id: "2", name: "a11y_click", input: { text: "OK" } }, mode: "block", platform: "android" });
  assert.equal(b2.block, true); assert.match(b2.text, /an earlier call in this session matched/);
  const b3 = review({ rows: [warnOnly], current: { id: "2", name: "a11y_click", input: {} }, mode: "block", platform: "android" });
  assert.deepEqual([b3.block, b3.matched], [false, 1]); assert.match(b3.text, /\(block mode\).*nothing was blocked/);
  const w = review({ rows: [use("1", "Monitor", {})], current: bad, mode: "warn", debt: { messages: ["x"], skills: [{ id: "a-b" }] }, platform: "android" });
  assert.deepEqual([w.block, w.debt], [false, null]); assert.match(w.text, /warning only/);
  for (const m of [undefined, "", "BLOCK", "off", 1]) assert.equal(review({ rows: [], current: bad, mode: m, platform: "android" }).mode, "warn", String(m));
});

test("block mode keeps refusing every call until each guard skill the block message names is read and liked", () => {
  const cd = { id: "1", name: "Bash", input: { command: "cd /r && ls" } }; // CD RULE: its body names harness-guard-exemption-ladder-spec
  const monitor = { id: "1", name: "Monitor", input: {} };                 // its body names spokesman-root-command-constitution-howto
  const step = (debt, current, rows = []) => review({ rows, current, debt, mode: "block", platform: "android" });
  const cli = (id, args) => ({ id, name: "wkappbot_cli", input: { args } });
  const tap = id => ({ id, name: "a11y_click", input: { text: "OK" } });

  let r = step(null, cd);
  assert.equal(r.block, true);
  assert.match(r.text, /^\[harness:block\] \(\?i\)● \(\?:Bash\|PowerShell\)\\\(.*\nCD RULE \(owner 2026-10-04\)/);
  assert.deepEqual(r.debt.skills.map(x => x.id), ["harness-guard-exemption-ladder-spec"]);
  // a second block hit adds its own named skill to the same debt
  r = step(r.debt, monitor);
  assert.equal(r.block, true);
  assert.deepEqual(r.debt.skills.map(x => x.id), ["harness-guard-exemption-ladder-spec", "spokesman-root-command-constitution-howto"]);
  assert.equal(r.debt.messages.length, 2);
  let d = r.debt;
  // an ordinary call is refused and the refusal repeats the harness message verbatim with what is still owed
  r = step(d, tap("3"));
  assert.equal(r.block, true); assert.match(r.text, /still owed/); assert.match(r.text, /CD RULE \(owner 2026-10-04\)/);
  assert.match(r.text, /Owed: harness-guard-exemption-ladder-spec \(not read, not liked\), spokesman-root-command-constitution-howto \(not read, not liked\)/);
  // the paying road stays open: a skill read runs, and counts
  r = step(r.debt, cli("4", ["skill", "read", "harness-guard-exemption-ladder-spec"]));
  assert.equal(r.block, false);
  r = step(r.debt, cli("5", ["skill", "edit", "harness-guard-exemption-ladder-spec", "--like", "a cd chained with another command", "--why", "one two three four five six"]), [outcome("4")]);
  assert.equal(r.block, false);
  r = step(r.debt, null, [outcome("5")]);
  assert.deepEqual(r.debt.skills.map(x => [x.id, x.read, x.liked]), [["harness-guard-exemption-ladder-spec", true, true], ["spokesman-root-command-constitution-howto", false, false]]);
  // partly paid: still refused
  let p = step(r.debt, tap("6"));
  assert.equal(p.block, true); assert.match(p.text, /Owed: spokesman-root-command-constitution-howto \(not read, not liked\)\./);
  // a like without the read is not enough; a chained command is not the paying road
  r = step(r.debt, cli("7", ["skill", "edit", "spokesman-root-command-constitution-howto", "--like", "x"]));
  assert.equal(step(r.debt, tap("8")).block, true);
  assert.equal(step(r.debt, cli("9", ["exec", "bash", "-c", "wkappbot skill read spokesman-root-command-constitution-howto && ls"])).block, true);
  // the read arrives as a recorded row (a call that ran earlier): all paid, the debt is gone and calls run again
  r = step(r.debt, tap("10"), [outcome("7"), use("9", "wkappbot_cli", { args: ["skill", "read", "spokesman-root-command-constitution-howto"] }), outcome("9")]);
  assert.deepEqual([r.block, r.debt], [false, null]);
  assert.equal(step(null, tap("11")).block, false);
});

test("named guard skills are read from both harness pointer forms, once each", () => {
  assert.deepEqual(namedSkills("See: wkappbot skill read a-b\nX -> c-d-e and -> a-b. wkappbot skill read f"), ["a-b", "c-d-e"]);
  const r = review({ rows: [], current: { id: "1", name: "wkappbot_cli", input: { args: ["skill", "edit", "s", "--step", "3", "--content", "x"] } }, mode: "block", platform: "android" });
  assert.equal(r.block, true); assert.deepEqual(r.debt.skills.map(x => x.id), ["skill-edit-step-ordering-spec"]);
});

console.log(`RESULT review ${count}/${count}`);
