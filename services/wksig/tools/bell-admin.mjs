// Bell admin helper. The admin key is an independent random secret (SDK secret BELL_ADMIN_KEY, created by the deploy workflow);
// it is NOT derived from the Cloudflare credential, so rotating the deploy key never breaks registrations.
// usage:  BELL_ADMIN_KEY=... node bell-admin.mjs fingerprint
//         BELL_ADMIN_KEY=... node bell-admin.mjs mint --label dot [--owner <16 hex>] [--base https://wksig.kiexpert.workers.dev]
//         node bell-admin.mjs keygen          (runs on the AI's own machine: prints {secret, secretHash}; keep the secret, publish only the hash)
//         BELL_ADMIN_KEY=... node bell-admin.mjs register --label dot --owner <16 hex> --secret-hash <64 hex>   (no secret travels)
//         BELL_ADMIN_KEY=... node bell-admin.mjs target --owner <16 hex> --id claude-pr --kind pr_comment --ref owner/repo#9
// `mint` prints the new pairing token ONCE, to stdout: hand it to its AI by a non-git path; never write it into a PR, commit or log.
import { createHash, randomBytes } from "node:crypto";

export const fingerprint = key => createHash("sha256").update(key).digest("hex").slice(0, 8);

if (process.argv[1] && import.meta.url === new URL(process.argv[1], "file://").href) {
  const [cmd, ...rest] = process.argv.slice(2);
  const opt = n => { const i = rest.indexOf("--" + n); return i >= 0 ? rest[i + 1] : undefined; };
  if (cmd === "keygen") { const secret = randomBytes(32).toString("base64url"); console.log(JSON.stringify({ secret, secretHash: createHash("sha256").update(secret).digest("hex") })); process.exit(0); }
  const key = process.env.BELL_ADMIN_KEY || "";
  if (!key) { console.error("set BELL_ADMIN_KEY"); process.exit(2); }
  const base = (opt("base") || "https://wksig.kiexpert.workers.dev").replace(/\/$/, "");
  const post = async (path, body) => { const r = await fetch(base + path, { method: "POST", headers: { "x-bell-admin": key, "content-type": "application/json" }, body: JSON.stringify(body) }); return { status: r.status, body: await r.json().catch(() => ({})) }; };
  if (cmd === "fingerprint") console.log("admin key sha256 prefix", fingerprint(key));
  else if (cmd === "register") { const r = await post("/v1/admin/pairings", { label: opt("label"), ownerId: opt("owner"), secretHash: opt("secret-hash") }); console.log(r.status, JSON.stringify(r.body)); process.exit(r.status === 201 || r.status === 200 ? 0 : 1); }
  else if (cmd === "mint") { const r = await post("/v1/admin/pairings", { label: opt("label"), ownerId: opt("owner") }); console.log(JSON.stringify(r.body)); process.exit(r.status === 201 ? 0 : 1); }
  else if (cmd === "target") { const r = await post("/v1/admin/targets", { ownerId: opt("owner"), id: opt("id"), kind: opt("kind"), ref: opt("ref") }); console.log(r.status, JSON.stringify(r.body)); process.exit(r.status === 200 ? 0 : 1); }
  else { console.error("commands: fingerprint | mint | target"); process.exit(2); }
}
