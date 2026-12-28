// Regenerates src/skills-index.json (offline fallback for the skill tree) from ../../skills.
import { readdirSync, writeFileSync } from "node:fs";
const root = new URL("../../skills/", import.meta.url);
const out = [];
for (const app of readdirSync(root, { withFileTypes: true }).filter(d => d.isDirectory()).map(d => d.name).sort())
  for (const f of readdirSync(new URL(app + "/", root)).filter(f => f.endsWith(".skill.json")).sort())
    out.push([app, f.slice(0, -".skill.json".length)]);
writeFileSync(new URL("./src/skills-index.json", import.meta.url), JSON.stringify(out));
console.log("skills-index.json: " + out.length + " skills");
