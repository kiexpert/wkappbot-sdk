// Joins the per-leg tables into one markdown table (step summary and log). Exit 1 on any RED or a missing leg.
const fs = require("fs"), path = require("path");
const [dir, ...legs] = process.argv.slice(2);
const rows = new Map(), seen = [], reds = [];
for (const leg of legs) {
  const f = path.join(dir, "company-table-" + leg, "table.txt");
  if (!fs.existsSync(f)) { reds.push(leg + ": no table (the leg did not finish)"); continue; }
  seen.push(leg);
  for (const line of fs.readFileSync(f, "utf8").split(/\r?\n/).filter(Boolean)) {
    const [name, rc, secs, state, detail] = line.split("|");
    if (!rows.has(name)) rows.set(name, {});
    rows.get(name)[leg] = state + " rc=" + rc + " " + secs + "s" + (state === "OK" ? "" : " " + detail);
    if (state === "RED") reds.push(leg + ": " + name + " rc=" + rc + " " + detail);
  }
}
const out = ["### company install, " + (process.env.RELEASE_TAG || ""), "", "| check | " + seen.join(" | ") + " |", "|---|" + seen.map(() => "---|").join("")];
for (const [name, cells] of rows) out.push("| " + name + " | " + seen.map((l) => cells[l] || "-").join(" | ") + " |");
out.push("", reds.length ? "RED:\n" + reds.map((r) => "- " + r).join("\n") : "No red row.");
const text = out.join("\n") + "\n";
process.stdout.write(text);
if (process.env.GITHUB_STEP_SUMMARY) fs.appendFileSync(process.env.GITHUB_STEP_SUMMARY, text);
process.exit(reds.length || seen.length !== legs.length ? 1 : 0);
