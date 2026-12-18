// harness-review judge: the full kih judge (vendored byte-identical) and the generated regex fallback. Offline:
//   node --experimental-default-type=module services/wksig/test/review-judge-test.mjs
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { review, parseRules, JUDGE } from "../src/harness-review.js";
import { GENERATED_RULES, GENERATED_FROM } from "../src/harness-rules.gen.js";
import { reviewNode, loadJudge, VENDOR_DIR } from "../src/harness-review-node.js";

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, "../../..");
const PINNED_KIH_SHA = "f8f788571b54ffd2f44c9942cb053a3051fd069f";
let count = 0;
async function test(name, fn) { await fn(); count++; console.log("PASS " + name); }
const sha256 = b => crypto.createHash("sha256").update(b).digest("hex");
const use = (id, name, input) => ({ type: "assistant", message: { role: "assistant", content: [{ type: "tool_use", id, name, input }] } });
const sh = (id, command) => use(id, "Bash", { command });

// a seat that has paid the on-load studies, in the AppBot transcript shape
const repoRoot = fs.mkdtempSync(path.join(os.tmpdir(), "wksig-judge-"));
for (const f of ["REFLEX.md", "CLAUDE.md"]) fs.copyFileSync(path.join(VENDOR_DIR, f), path.join(repoRoot, f));
fs.writeFileSync(path.join(repoRoot, "HANDOFF.md"), "# handoff\n");
const STUDY = [use("r0", "Read", { file_path: path.join(repoRoot, "HANDOFF.md") })].concat(
  ["on-load", "foundation-is-roots-charge-not-a-chore", "sonnet-reflection", "hippocampus-living-memory", "proto-to-live-wiring", "agent-brief-standard-template"].map((s, k) => sh("s" + k, "wkappbot skill read " + s)),
  [sh("h1", "wkhippo reflex --remote --since 3d"), sh("m1", "cat ~/.claude/CLAUDE.md"), sh("m2", "wkappbot file read " + path.join(repoRoot, "CLAUDE.md") + " --offset 0 --limit 40")]);
const sid = crypto.randomUUID();
const base = { repoRoot, sid };

await test("the vendored judge is byte-identical to the pinned kih sha (manifest sha256 per file)", () => {
  const m = JSON.parse(fs.readFileSync(path.join(VENDOR_DIR, "MANIFEST.json"), "utf8"));
  assert.equal(m.kihSha, PINNED_KIH_SHA);
  const names = Object.keys(m.files);
  assert.ok(names.length > 200);
  for (const n of names) assert.equal(sha256(fs.readFileSync(path.join(VENDOR_DIR, n))), m.files[n], n);
  const r = spawnSync("python3", [path.join(root, "android-appbot/scripts/vendor-kih.py"), "--check"], { encoding: "utf8" });
  assert.equal(r.status, 0, r.stdout);
});

await test("the fallback rule table equals a fresh extraction from the vendored kih rule files, and the sync is clean", () => {
  assert.equal(GENERATED_FROM, PINNED_KIH_SHA);
  const fresh = [];
  for (const f of ["REFLEX.md", "global-REFLEX.md", "CLAUDE.md", "global-CLAUDE.md"]) for (const r of parseRules(fs.readFileSync(path.join(VENDOR_DIR, f), "utf8"))) if (r.type === "block" || r.type === "warn") fresh.push(r.type + " " + r.expr);
  const got = parseRules(GENERATED_RULES).map(r => r.type + " " + r.expr);
  assert.ok(got.length > 10);
  assert.deepEqual(got, fresh);
  const r = spawnSync("python3", [path.join(root, "android-appbot/scripts/sync-harness-core.py"), "--check"], { encoding: "utf8" });
  assert.equal(r.status, 0, "sync-harness-core.py --check: core.js or the generated table is out of sync");
});

await test("the pure path says it is the regex fallback in every verdict", () => {
  const r = review({ rows: [], current: { id: "c", name: "Bash", input: { command: "cd /tmp && ls" } }, mode: "block", platform: "android" });
  assert.equal(JUDGE, "regex-fallback");
  assert.equal(r.judge, "regex-fallback");
  assert.equal(r.block, true);
  assert.match(r.text, /judge: regex-fallback/);
  const clean = review({ rows: [], current: { id: "d", name: "Bash", input: { command: "ls /tmp" } }, mode: "block", platform: "android" });
  assert.equal(clean.judge, "regex-fallback");
  assert.equal(clean.block, false);
});

await test("the full judge loads from the vendor tree and a clean call after study is allowed", async () => {
  assert.ok(loadJudge(), "vendored trajectory.js must load");
  const r = await reviewNode({ ...base, rows: STUDY, offset: STUDY.length, current: { id: "c1", name: "Bash", input: { command: "ls /tmp" } } });
  assert.equal(r.judge, "full");
  assert.equal(r.block, false, r.text);
  assert.equal(r.phase, "clean");
});

await test("full judge, only the CURRENT call violates: refused with the Claude pre-hook text, phase current-call", async () => {
  const r = await reviewNode({ ...base, rows: STUDY, offset: STUDY.length, current: { id: "c2", name: "Bash", input: { command: "cd /tmp && ls" } } });
  assert.equal(r.judge, "full");
  assert.equal(r.block, true);
  assert.equal(r.phase, "current-call");
  assert.match(r.text, /CD-RULE/);
});

await test("full judge, only an EARLIER row violates: the clean current call is refused as forced-like debt naming the guard skill, offset advanced", async () => {
  const rows = STUDY.concat([sh("bad1", "cd /tmp && ls")]);
  const r = await reviewNode({ ...base, rows, offset: STUDY.length, current: { id: "c3", name: "Bash", input: { command: "ls /tmp" } } });
  assert.equal(r.judge, "full");
  assert.equal(r.block, true);
  assert.equal(r.phase, "batch-debt");
  assert.equal(r.violations.length, 1);
  assert.match(r.text, /named-skill-debt/);
  assert.ok(r.nextOffset >= rows.length);
});

await test("skill-read checkpoint: debt before the skill text, clean passes, paid by a like passes", async () => {
  const bad = STUDY.concat([sh("bad2", "cd /tmp && ls")]);
  const d = await reviewNode({ ...base, rows: bad, offset: STUDY.length, skillId: "wkedit" });
  assert.equal(d.judge, "full");
  assert.equal(d.block, true);
  assert.equal(d.phase, "skill-debt");
  assert.ok(d.named, "the debt names a guard skill");
  const clean = await reviewNode({ ...base, rows: STUDY, offset: 0, skillId: "wkedit" });
  assert.equal(clean.block, false);
  assert.equal(clean.phase, "clean");
  assert.equal(clean.nextOffset, STUDY.length);
  const paid = bad.concat([sh("pr", "wkappbot skill read " + d.named), sh("pl", "wkappbot skill edit " + d.named + ' --like "fragment" --why "six new words for the debt"')]);
  const p = await reviewNode({ ...base, rows: paid, offset: d.nextOffset, skillId: "wkedit" });
  assert.equal(p.block, false, p.text);
});

await test("without the vendored judge the result is the regex fallback and says so, never full", async () => {
  const r = await reviewNode({ ...base, rows: STUDY, offset: STUDY.length, mode: "block", current: { id: "c4", name: "Bash", input: { command: "cd /tmp && ls" } } }, { vendorDir: path.join(os.tmpdir(), "no-such-vendor-dir") });
  assert.equal(r.judge, "regex-fallback");
  assert.equal(r.block, true); // block mode on the regex fallback still refuses the chained cd, and never claims to be the full judge
});

console.log(`RESULT review-judge ${count}/${count}`);

// The same CI job also checks the compiled core's host/trail and post-state contract.
await import("./trail-test.mjs");
