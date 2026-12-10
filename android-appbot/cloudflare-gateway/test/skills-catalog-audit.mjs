// Exercise the gateway against every checked-in public skill, without a phone or network.
import assert from "node:assert/strict";
import { readFile, readdir } from "node:fs/promises";
import { fileURLToPath } from "node:url";
import { join } from "node:path";
import { readSkill, searchSkills, skillTree } from "../src/skills.js";

const root = fileURLToPath(new URL("../../../skills/", import.meta.url));
const files = new Map();
for (const dir of await readdir(root, {withFileTypes:true})) {
  if (!dir.isDirectory()) continue;
  for (const file of await readdir(join(root,dir.name), {withFileTypes:true})) {
    if (file.isFile() && file.name.endsWith(".skill.json")) {
      files.set(`skills/${dir.name}/${file.name}`, join(root,dir.name,file.name));
    }
  }
}
assert.ok(files.size > 0);
globalThis.fetch = async url => {
  const path = new URL(url).pathname;
  if (new URL(url).hostname === "api.github.com") {
    return Response.json({tree:[...files.keys()].map(path => ({path,type:"blob"}))});
  }
  const key = decodeURIComponent(path.split("/main/")[1] ?? "");
  if (!files.has(key)) return new Response("", {status:404});
  return new Response(await readFile(files.get(key), "utf8"));
};
const entries = await skillTree({});
assert.equal(entries.length, files.size, "No public catalog entry may disappear");
for (const {app,id} of entries) {
  const read = await readSkill({}, `${app}/${id}`);
  assert.ok(read.startsWith(`# ${id} (${app})\n`), `Wrong body for ${app}/${id}`);
}
const sample = await searchSkills({}, "wkedit");
assert.ok(sample.some(s => s.id === "wkedit"));
console.log(`Read and verified all ${entries.length} public skill bodies`);
