import assert from "node:assert/strict";
import { mkdtempSync, statSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
const dir = mkdtempSync(join(tmpdir(), "bridge-"));
process.env.APPBOT_TOKEN_FILE = join(dir, "t.json");
const { forward, saveToken, loadToken } = await import("./wkappbot-mcp-bridge.mjs");
const calls = [];
globalThis.fetch = async (u, i) => {
  u = String(u); calls.push([u.replace(/^https:\/\/[^/]+/, ""), i.headers?.authorization || ""]);
  if (u.endsWith("/token")) return Response.json({ access_token: "new", refresh_token: "r2" });
  if (new URL(u).pathname === "/mcp") return i.headers.authorization === "Bearer new" ? new Response('data: {"jsonrpc":"2.0","id":1,"result":{"ok":1}}\n\n') : new Response("", { status: 401 });
  return Response.json({ jsonrpc: "2.0", id: 1, result: { public: true } });
};
const req = '{"jsonrpc":"2.0","id":1,"method":"tools/list"}';
let st = {};
assert.match(await forward(req, st), /"public":true/); // no token -> public skills
assert.equal(calls.at(-1)[0], "/skills/mcp");
saveToken({ access_token: "old", refresh_token: "r1", client_id: "appbot_x" });
assert.equal(statSync(process.env.APPBOT_TOKEN_FILE).mode & 0o777, 0o600);
st = {};
assert.match(await forward(req, st), /"ok":1/); // 401 -> refresh -> retry
assert.equal(loadToken().access_token, "new");
assert.equal(await forward('{"jsonrpc":"2.0","method":"notifications/initialized"}', st), null);
// seat mode: signed mint, token stored, no refresh token involved
process.env.APPBOT_SEAT_ID = "seat-one"; process.env.APPBOT_SEAT_KEY = "k".repeat(40);
const real = globalThis.fetch; let mintHeaders;
globalThis.fetch = async (u, i) => {
  if (String(u).endsWith("/seat/token")) { mintHeaders = i.headers; return Response.json({ access_token: "new", expires_in: 3600 }); }
  return real(u, i);
};
saveToken({ access_token: "gone", seat: true, expires_at: Date.now() - 1000 });
st = {};
assert.match(await forward(req, st), /"ok":1/);
assert.match(mintHeaders["x-appbot-signature"], /^[0-9a-f]{64}$/);
assert.equal(loadToken().seat, true);
console.log("PASS bridge selftest (public fallback, 401 refresh+retry, 0600 token file, SSE unwrap)");
