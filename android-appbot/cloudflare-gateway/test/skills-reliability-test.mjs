import assert from "node:assert/strict";
import { copyFile, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import { skillsHttp, resetSkillCache, skillTree, searchSkills, parseSkillJson } from "../src/skills.js";

const defs = {
  "skills/alpha/shared.skill.json": { id: "shared", title: "Alpha", steps: ["literal\uFEFFcharacter"] },
  "skills/beta/shared.skill.json": { id: "shared", title: "Beta", desc: "선택 설정", steps: ["expected step"] },
  "skills/alpha/spaced skill.skill.json": { id: "spaced skill", title: "Legacy skill" },
  "skills/beta/malformed.skill.json": { id: "malformed", steps: "not an array" },
};
let treeMode = "normal", rawCalls = 0, treeCalls = 0;
globalThis.fetch = async (url) => {
  if (String(url).startsWith("https://api.github.com/")) {
    treeCalls++;
    if (treeMode === "network") throw new TypeError("network disconnected");
    if (treeMode === "http") return new Response("unavailable", {status: 503});
    if (treeMode === "json") return new Response("not json");
    const paths = treeMode === "truncated" ? [] : Object.keys(defs);
    return Response.json({ truncated: treeMode === "truncated", tree: paths.map(path => ({path,type:"blob"})) });
  }
  rawCalls++;
  const encoded = String(url).split("/main/")[1];
  const key = encoded && decodeURIComponent(encoded);
  return key in defs ? Response.json(defs[key]) : new Response("", {status: 404});
};
const call = async (args) => (await (await skillsHttp(new Request("https://fixture.invalid/skills/mcp", {
  method: "POST",
  body: JSON.stringify({jsonrpc:"2.0",id:1,method:"tools/call",params:{name:"wkappbot_cli",arguments:{args}}}),
}), {})).json()).result;

let tests = 0, failures = 0;
async function test(name, fn) {
  try { await fn(); tests++; console.log("PASS " + name); }
  catch (e) { failures++; console.error("FAIL " + name + ": " + e.message); }
}
await test("require qualification for a duplicate; read exact qualified skill", async () => {
  const before = rawCalls;
  const ambiguous = await call(["skill", "read", "shared"]);
  assert.equal(ambiguous.isError, true);
  assert.match(ambiguous.content[0].text, /alpha\/shared.*beta\/shared/s);
  assert.equal(rawCalls, before);
  const qualified = await call(["skill", "show", "BETA/shared"]);
  assert.equal(qualified.isError, false);
  assert.match(qualified.content[0].text, /# shared \(beta\)[\s\S]*expected step/);
});
await test("search exposes selectors for ambiguous IDs and list allows case-insensitive app", async () => {
  const s = await call(["skill", "find", "shared"]);
  assert.equal(s.isError, false);
  assert.match(s.content[0].text, /alpha\/shared/);
  assert.match(s.content[0].text, /beta\/shared/);
  const l = await call(["skill", "ls", "ALPHA"]);
  assert.equal(l.content[0].text, "shared\nspaced skill");
});
await test("legacy filenames with spaces round-trip through CLI quoting", async () => {
  const ret = await call('skill read "alpha/spaced skill"');
  assert.equal(ret.isError, false);
  assert.match(ret.content[0].text, /^# spaced skill/);
});
await test("invalid command arguments give errors rather than silently succeeding", async () => {
  for (const args of [["skill","read"], ["skill","read","shared","extra"], ["skill","list","alpha","extra"], ["skill","search","  "]]) {
    const ret = await call(args); assert.equal(ret.isError, true, JSON.stringify(args));
  }
});
await test("read keeps interior text intact and gives a clear error for malformed skill objects", async () => {
  const ret = await call(["skill", "read", "beta/malformed"]);
  assert.equal(ret.isError, true);
  assert.match(ret.content[0].text, /invalid skill format/i);
  assert.equal(parseSkillJson("\uFEFF" + JSON.stringify(defs["skills/alpha/shared.skill.json"])).steps[0], "literal\uFEFFcharacter");
});
await test("listing survives a transport, HTTP, parse, or truncated-tree failure from a cold cache", async () => {
  for (const failure of ["network", "http", "json", "truncated"]) {
    resetSkillCache(); treeMode = failure;
    const ret = await call(["skill","list"]);
    assert.equal(ret.isError, false, failure);
    assert.match(ret.content[0].text, /^[1-9]\d* public skills/);
  }
});
await test("an expired good catalog survives upstream errors; retry is throttled", async () => {
  resetSkillCache(); treeMode = "normal";
  const live = await skillTree({}, 1);
  assert.equal(live.length, 4);
  treeMode = "truncated";
  assert.deepEqual(await skillTree({}, 600002), live);
  const before = treeCalls;
  assert.deepEqual(await skillTree({}, 600003), live);
  assert.equal(treeCalls, before);
  treeMode = "normal"; resetSkillCache();
});
await test("metadata and Korean search preserves the right result", async () => {
  const hits = await searchSkills({}, "선택 설정");
  assert.equal(hits.length, 1);
  assert.equal(hits[0].app, "beta");
});
await test("full metadata search finds a target beyond the previous 16 candidates without raw fetches", async () => {
  const dir = await mkdtemp(join(tmpdir(), "wkappbot-skills-qa-"));
  const prior = globalThis.fetch;
  let raw = 0;
  try {
    await copyFile(new URL("../src/skills.js", import.meta.url), join(dir, "skills.mjs"));
    const index = [
      ...Array.from({length: 32}, (_, i) => ["a", "short-" + i, "unrelated", "", []]),
      ["a", "much-longer-unrelated-id-which-was-outside-the-old-window", "연결 확인", "", ["스위치"]],
    ];
    await writeFile(join(dir, "skills-index.json"), JSON.stringify(index));
    const mod = await import(pathToFileURL(join(dir, "skills.mjs")).href);
    globalThis.fetch = async (url) => {
      if (String(url).startsWith("https://api.github.com")) {
        return Response.json({tree: index.map(([app, id]) => ({type:"blob",path:`skills/${app}/${id}.skill.json`}))});
      }
      raw++;
      throw new Error("fixture should not request raw metadata");
    };
    const hits = await mod.searchSkills({}, "연결 스위치");
    assert.equal(hits.length, 1);
    assert.equal(hits[0].title, "연결 확인");
    assert.equal(raw, 0);
  } finally {
    globalThis.fetch = prior;
    await rm(dir, {recursive:true,force:true});
  }
});
console.log(`${tests} passed; ${failures} failed`);
if (failures) process.exitCode = 1;
