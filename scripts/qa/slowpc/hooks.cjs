// prints one line per wired hook: event, exec or string form, the last file name of the command
const h = JSON.parse(require("fs").readFileSync(process.argv[2], "utf8")).hooks || {};
for (const e in h) for (const m of h[e]) for (const c of m.hooks || []) console.log("CASE hook " + e + " " + (Array.isArray(c.args) ? "exec " : "string ") + [c.command, ...(c.args || [])].join(" ").replace(/\S*[\\/]/g, "").slice(0, 80));
