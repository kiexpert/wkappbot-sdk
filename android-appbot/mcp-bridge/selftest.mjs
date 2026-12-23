import assert from "node:assert/strict";
import { mkdtempSync, statSync, writeFileSync, rmSync } from "node:fs";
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
// The real stdio bridge is separate from the hosted ChatGPT client. This mock
// phone simulates its strict session owner/read behavior; no network or owner
// credentials are used, and the interrupted call must not be automatically replayed.
delete process.env.APPBOT_SEAT_ID; delete process.env.APPBOT_SEAT_KEY;
const trace = [], live = new Map();
let issue = 0, validBearer = "fixture-a", malformedInit = null, renewFails = false;
const rpc = (method, id = 20, params = {}) => JSON.stringify({ jsonrpc: "2.0", id, method, params });
const init = rpc("initialize", 1, { protocolVersion: "2025-03-26", capabilities: {}, clientInfo: { name: "fixture", version: "1" } });
const tool = (...args) => rpc("tools/call", 2, { name: "wkappbot_cli", arguments: { args } });
const read = tool("skill", "read", "on-load"), status = tool("apk-update", "status");
const notice = '{"jsonrpc":"2.0","method":"notifications/initialized"}';
globalThis.fetch = async (url, options) => {
  const path = new URL(url).pathname;
  if (path === "/token") {
    if (renewFails) return new Response("", { status: 401 });
    validBearer = "fixture-b";
    return Response.json({ access_token: validBearer, refresh_token: "fixture-r2" });
  }
  const body = JSON.parse(options.body);
  const auth = options.headers.authorization;
  const sid = options.headers["mcp-session-id"];
  trace.push({ path, method: body.method, auth, sid, args: body.params?.arguments?.args });
  const answer = (result, headers = {}) => Response.json({ jsonrpc: "2.0", id: body.id, result }, { headers });
  if (path === "/skills/mcp") return answer({ protocolVersion: "2025-03-26", public: true },
    { "Mcp-Session-Id": "9".repeat(32) }); // must not be trusted
  if (auth !== "Bearer " + validBearer) return new Response("", { status: 401 });
  if (body.method === "initialize") {
    assert.equal(sid, undefined, "initialize must not carry an old id");
    const fresh = String(++issue).padStart(32, "0");
    live.set(fresh, { auth, read: false });
    if (malformedInit === "wrong-id") return Response.json({ jsonrpc: "2.0", id: "wrong-id", result: {} },
      { headers: { "Mcp-Session-Id": fresh } });
    if (malformedInit === "bad-header") return answer({ protocolVersion: "2025-03-26" }, { "Mcp-Session-Id": "not-issued" });
    return answer({ protocolVersion: "2025-03-26" }, { "Mcp-Session-Id": fresh });
  }
  const seat = live.get(sid);
  if (!seat || seat.auth !== auth) return new Response("", { status: 404 });
  if (body.method === "notifications/initialized") return new Response(null, { status: 202 });
  if (body.params.arguments.args[0] === "skill") {
    seat.read = true;
    // Ordinary reply must not retarget future calls.
    return answer({ read: true }, { "Mcp-Session-Id": "8".repeat(32) });
  }
  return answer({ status: seat.read ? "REACHED" : "REFUSED[skills-lock]" });
};
saveToken({ access_token: validBearer, refresh_token: "fixture-r1", client_id: "fixture-client" });
st = {};
assert.match(await forward(init, st), /protocolVersion/);
const sid1 = st.session;
assert.match(sid1, /^[0-9a-f]{32}$/);
assert.equal(await forward(notice, st), null);
assert.match(await forward(read, st), /"read":true/);
assert.equal(st.session, sid1, "ordinary response header must not replace authenticated initialize id");
assert.match(await forward(status, st), /REACHED/);
assert.equal(trace.at(-1).sid, sid1);

// Losing the transport session must require a fresh read, never reuse the old receipt.
live.delete(sid1);
let before = trace.length;
assert.match(await forward(status, st), /previous tool was not replayed/);
assert.equal(trace.length, before + 1, "404 must not replay the interrupted tool");
assert.equal(st.session, null);
assert.match(await forward(status, st), /REFUSED\[skills-lock\]/);
const sid2 = st.session;
assert.notEqual(sid1, sid2);
assert.deepEqual(trace.slice(-3).map(t => t.method), ["initialize", "notifications/initialized", "tools/call"]);
assert.equal(trace.at(-1).sid, sid2);
assert.match(await forward(read, st), /"read":true/);
assert.match(await forward(status, st), /REACHED/);

// A 401 triggers OAuth refresh, but must not forward the old id with a new bearer.
validBearer = "fixture-expired";
before = trace.length;
assert.match(await forward(status, st), /previous tool was not replayed/);
assert.equal(trace.length, before + 1);
assert.equal(st.session, null);
assert.equal(loadToken().access_token, "fixture-b");
assert.match(await forward(read, st), /"read":true/);
const sid3 = st.session;
assert.notEqual(sid2, sid3);
assert.ok(trace.slice(before + 1).every(t => t.sid !== sid2));
assert.match(await forward(status, st), /REACHED/);

// A client's own fresh initialize must never send its previous session id.
assert.match(await forward(init, st), /protocolVersion/);
assert.notEqual(st.session, sid3);
assert.equal(trace.at(-1).sid, undefined);
for (malformedInit of ["wrong-id", "bad-header"]) {
  assert.match(await forward(init, st), /no verified session id/);
  assert.equal(st.session, null);
}
malformedInit = null;

// Public bootstrap headers cannot establish a phone session; later authentication
// must establish its own fresh session before the client's next explicit request.
rmSync(process.env.APPBOT_TOKEN_FILE);
st = {};
assert.match(await forward(init, st), /"public":true/);
assert.equal(st.session, null);
saveToken({ access_token: validBearer, refresh_token: "fixture-r2", client_id: "fixture-client" });
assert.match(await forward(read, st), /"read":true/);
assert.match(await forward(status, st), /REACHED/);
assert.notEqual(st.session, "9".repeat(32));
assert.ok(trace.every(t => t.path !== "/mcp" || t.sid !== "8".repeat(32) && t.sid !== "9".repeat(32)));
// An expired bearer whose renewal fails can still use public skills, but no
// session-bound tool is automatically replayed or credited as read.
renewFails = true;
validBearer = "fixture-expired-again";
before = trace.length;
assert.match(await forward(status, st), /previous tool was not replayed/);
assert.equal(trace.length, before + 1);
assert.equal(st.session, null);
assert.match(await forward(read, st), /"public":true/);
assert.equal(trace.at(-1).path, "/skills/mcp");
assert.equal(trace.at(-1).sid, undefined);
assert.equal(st.session, null);
console.log("PASS bridge session lifecycle (same session, spurious header, 404, 401 rotation, fresh read, malformed init, public transition/fallback)");
