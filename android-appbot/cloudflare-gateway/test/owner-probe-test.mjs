// The owner CI probe answers which step failed (stage + a bounded message), never a bare 502, and never a secret.
import assert from "node:assert/strict";
import gateway from "../src/index.js";

const BASE = "https://wkappbot-mcp.kiexpert.workers.dev";
const SECRET = "ghp_" + "s".repeat(36);
const stub = { fetch: async uri => {
  const p = new URL(String(uri.url || uri)).pathname;
  if (p === "/status") return Response.json({ online: true });
  if (p === "/vault-key") return new Response("c".repeat(64));
  throw new Error("unexpected DO path " + p);
} };
const env = { DEVICE_KEY: "a".repeat(64), AUTH_GITHUB_TOKEN: SECRET, DEVICE: { idFromName: n => n, get: () => stub } };
const hex = b => [...new Uint8Array(b)].map(x => x.toString(16).padStart(2, "0")).join("");
async function probe(secret = SECRET) {
  const stamp = String(Date.now());
  const key = await crypto.subtle.importKey("raw", new TextEncoder().encode(secret), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  const sig = hex(await crypto.subtle.sign("HMAC", key, new TextEncoder().encode("owner-probe:v1:" + stamp)));
  return gateway.fetch(new Request(BASE + "/owner-probe", { method: "POST", headers: { "x-appbot-time": stamp, "x-appbot-signature": sig } }), env);
}
let ok = 0, total = 0;
async function test(name, fn) { total++; await fn(); ok++; console.log("PASS " + name); }
const real = globalThis.fetch;

await test("a vault listing failure is a 502 that names the stage and the HTTP status, with no secret in the body", async () => {
  globalThis.fetch = async () => new Response("denied", { status: 500 });
  const r = await probe(); const text = await r.text();
  assert.equal(r.status, 502);
  const j = JSON.parse(text);
  assert.equal(j.ok, false); assert.equal(j.stage, "refresh"); assert.equal(j.error, "Private vault listing: HTTP 500");
  assert.ok(!text.includes(SECRET) && !text.includes("ccc"), "no secret or vault key in the body");
});
await test("an empty vault is a 503 no_managed_session, not a bare 502", async () => {
  globalThis.fetch = async () => new Response("[]", { status: 200, headers: { "content-type": "application/json" } });
  const r = await probe();
  assert.equal(r.status, 503); assert.equal((await r.json()).stage, "no_managed_session");
});
await test("a wrong signature is still refused before anything else", async () => {
  const r = await probe("x".repeat(40));
  assert.equal(r.status, 401); assert.equal(r.headers.get("x-appbot-auth-stage"), "signature-mismatch");
});
globalThis.fetch = real;
console.log("GATEWAY OWNER-PROBE RESULT " + ok + "/" + total);
assert.equal(ok, total);
