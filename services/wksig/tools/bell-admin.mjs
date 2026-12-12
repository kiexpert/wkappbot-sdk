// Bell admin helper. The admin key is derived from the Cloudflare secret, so no new secret has to be stored:
//   BELL_ADMIN_KEY = hex(HMAC-SHA256(key = CLOUDFLARE_API_TOKEN, message = "wksig-bell-admin-v1"))
// usage:  CLOUDFLARE_API_TOKEN=... node bell-admin.mjs fingerprint
//         CLOUDFLARE_API_TOKEN=... node bell-admin.mjs mint --label dot [--owner <16 hex>] [--base https://wksig.kiexpert.workers.dev]
//         CLOUDFLARE_API_TOKEN=... node bell-admin.mjs target --owner <16 hex> --id claude-pr --kind pr_comment --ref owner/repo#9
// `mint` prints the new pairing token ONCE, to stdout: hand it to its AI by a non-git path; never write it into a PR, commit or log.
import { createHmac, createHash } from "node:crypto";

export const deriveAdminKey = token => createHmac("sha256", token).update("wksig-bell-admin-v1").digest("hex");
export const fingerprint = key => createHash("sha256").update(key).digest("hex").slice(0, 8);

if (process.argv[1] && import.meta.url === new URL(process.argv[1], "file://").href) {
  const [cmd, ...rest] = process.argv.slice(2);
  const opt = n => { const i = rest.indexOf("--" + n); return i >= 0 ? rest[i + 1] : undefined; };
  const key = process.env.BELL_ADMIN_KEY || (process.env.CLOUDFLARE_API_TOKEN ? deriveAdminKey(process.env.CLOUDFLARE_API_TOKEN) : "");
  if (!key) { console.error("set BELL_ADMIN_KEY or CLOUDFLARE_API_TOKEN"); process.exit(2); }
  const base = (opt("base") || "https://wksig.kiexpert.workers.dev").replace(/\/$/, "");
  const post = async (path, body) => { const r = await fetch(base + path, { method: "POST", headers: { "x-bell-admin": key, "content-type": "application/json" }, body: JSON.stringify(body) }); return { status: r.status, body: await r.json().catch(() => ({})) }; };
  if (cmd === "fingerprint") console.log("admin key sha256 prefix", fingerprint(key));
  else if (cmd === "mint") { const r = await post("/v1/admin/pairings", { label: opt("label"), ownerId: opt("owner") }); console.log(JSON.stringify(r.body)); process.exit(r.status === 201 ? 0 : 1); }
  else if (cmd === "target") { const r = await post("/v1/admin/targets", { ownerId: opt("owner"), id: opt("id"), kind: opt("kind"), ref: opt("ref") }); console.log(r.status, JSON.stringify(r.body)); process.exit(r.status === 200 ? 0 : 1); }
  else { console.error("commands: fingerprint | mint | target"); process.exit(2); }
}
