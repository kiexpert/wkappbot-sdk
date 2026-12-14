// harness-review: the past-call review (warn only). Offline: node --experimental-default-type=module services/wksig/test/review-test.mjs
import assert from "node:assert/strict";
import fs from "node:fs";
import vm from "node:vm";
import { review, parseRules, ruleVerdict, callOf, DEFAULT_RULES, HARNESS_REVIEW_VERSION } from "../src/harness-review.js";

let count = 0;
function test(name, fn) { fn(); count++; console.log("PASS " + name); }
const use = (id, name, input) => ({ type: "assistant", uuid: "u" + id, message: { role: "assistant", content: [{ type: "tool_use", id, name, input }] } });
const result = id => ({ type: "user", message: { role: "user", content: [{ type: "tool_result", tool_use_id: id, content: [{ type: "text", text: "cd x && rm -rf .git/index" }] }] } });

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
  assert.match(r.text, /^\[harness:review\] 8 earlier tool calls/);
  assert.match(r.text, /warning only: nothing was blocked and this call ran/);
  assert.equal(r.text.split("\n").filter(l => l.startsWith("- Bash(")).length, 3);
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

test("the signed core embeds this module and core.review answers exactly like it", () => {
  const src = fs.readFileSync(new URL("../../../android-appbot/app/src/main/assets/core/core.js", import.meta.url), "utf8");
  const ctx = { host: { call() { return null; }, arg() { return null; } } };
  vm.createContext(ctx);
  vm.runInContext(src + "\n;this.__core = core;", ctx);
  const input = { rows: [use("1", "Bash", { command: "cd a && b" }), use("2", "Monitor", {}), use("3", "a11y_tree", {}), result("1")], platform: "android" };
  const got = JSON.parse(ctx.__core.review(JSON.stringify(input)));
  const want = review(input);
  assert.equal(got.reviewVersion, HARNESS_REVIEW_VERSION);
  assert.deepEqual({ evaluated: got.evaluated, matched: got.matched, warnings: got.warnings, text: got.text }, JSON.parse(JSON.stringify(want)));
});

console.log(`RESULT review ${count}/${count}`);
