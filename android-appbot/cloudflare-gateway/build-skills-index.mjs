// Build the read-only public skill catalog/fallback from ../../skills.
import { readdirSync, readFileSync, writeFileSync } from "node:fs";
const root = new URL("../../skills/", import.meta.url);
const out = [];
const validSegment = s => /^[A-Za-z0-9._ -]{1,120}$/.test(s) && s === s.trim() && s !== "." && s !== "..";
for (const app of readdirSync(root, { withFileTypes: true }).filter(d => d.isDirectory()).map(d => d.name).sort()) {
  if (!validSegment(app)) continue;
  const folder = new URL(app + "/", root);
  for (const f of readdirSync(folder, { withFileTypes: true }).filter(f => f.isFile() && f.name.endsWith(".skill.json")).map(f => f.name).sort()) {
    const id = f.slice(0, -".skill.json".length);
    if (!validSegment(id)) continue;
    try {
      const skill = JSON.parse(readFileSync(new URL(f, folder), "utf8").replace(/^\uFEFF/, ""));
      if (!skill || Array.isArray(skill) || typeof skill !== "object") throw new Error("skill is not an object");
      const truncate = (text, length) => typeof text === "string" ? text.slice(0, length) : "";
      out.push([app, id, truncate(skill.title, 160), truncate(skill.desc, 800),
        Array.isArray(skill.tags) ? skill.tags.filter(t => typeof t === "string").slice(0, 24) : []]);
    } catch {
      // Keep the skill addressable and let read show a useful format error.
      console.warn("Unable to index skill metadata: " + app + "/" + id);
      out.push([app, id]);
    }
  }
}
writeFileSync(new URL("./src/skills-index.json", import.meta.url), JSON.stringify(out));
console.log("skills-index.json: " + out.length + " skills");
