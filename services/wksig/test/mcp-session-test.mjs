// MCP session ids at the gateway: minted only at an authenticated initialize, verified against owner + pairing BEFORE gate / logging / tools,
// one indistinguishable not-found answer, fail closed on storage failure, no silent fallback to a fresh session, explicit legacy no-header behaviour.
import assert from "node:assert/strict";
import worker, { OwnerBell } from "../src/index.js";
import { seal } from "../src/bell-envelope.js";

class FakeStorage {
  constructor() { this.m = new Map(); this.failPrefix = null; }
  guard(k) { if (this.failPrefix && String(k).startsWith(this.failPrefix)) throw new Error("storage down"); }
  async get(k) { this.guard(k); return structuredClone(this.m.get(k)); }
  async put(k, v) { this.guard(k); this.m.set(k, structuredClone(v)); }
  async delete(k) { this.m.delete(k); }
  async list({ prefix }) { return new Map([...this.m].filter(([k]) => k.startsWith(prefix)).sort(([a], [b]) => (a < b ? -1 : 1)).map(([k, v]) => [k, structuredClone(v)])); }
  async setAlarm(at) { this.alarmAt = at; }
  async getAlarm() { return this.alarmAt ?? null; }
  transaction(fn) { return fn(this); }
}
let count = 0;
async function test(name, fn) { await fn(); count++; console.log("PASS " + name); }
const ADMIN = "admin-key-for-test", owners = new Map();
const env = { BELL_ADMIN_KEY: ADMIN, OWNER: { idFromName: n => n, get: n => ({ fetch: (u, init) => { if (!owners.has(n)) owners.set(n, new OwnerBell({ storage: new FakeStorage() }, {})); return owners.get(n).fetch(new Request(u, init)); } }) } };
const call = (path, init = {}) => worker.fetch(new Request("https://x" + path, init), env);
const admin = body => call("/v1/admin/pairings", { method: "POST", headers: { "x-bell-admin": ADMIN }, body: JSON.stringify(body) }).then(r => r.json());
const H = t => ({ authorization: "Bearer " + t });
const rpc = (token, method, params, sid, extra = {}) => call("/mcp", { method: "POST", headers: { ...(token ? H(token) : {}), ...(sid !== undefined ? { "mcp-session-id": sid } : {}) }, body: JSON.stringify({ jsonrpc: "2.0", id: 7, method, params, ...extra }) });
const init = async token => (await rpc(token, "initialize", { protocolVersion: "x", clientInfo: { name: "c" } }));
const store = ownerId => owners.get(ownerId).ctx.storage;
const KEY = Uint8Array.from({ length: 32 }, (_, i) => i);
const env1 = (to, from, n) => seal({ key: KEY, toId: to, fromId: from, kind: "message", text: "t" + n, nonce: Uint8Array.from({ length: 12 }, (_, i) => n + i) });
const sessionsOf = async t => (await (await call("/v1/sessions", { headers: H(t) })).json()).sessions;
const answer = async r => ({ status: r.status, body: await r.text() });

const A = await admin({ label: "alice" }), B = await admin({ ownerId: A.ownerId, label: "bob" }), D = await admin({ ownerId: A.ownerId, label: "dave" });
// a tool call that has a visible side effect: A sends a message to D; an inbox of D with an item proves the tool ran
const sendToD = async (sid, n) => rpc(A.token, "tools/call", { name: "notify_send", arguments: { recipientId: D.pairingId, text: await env1(D.pairingId, A.pairingId, n), requestId: "req" + n } }, sid);
const inboxOfD = async () => (await (await call("/v1/inbox", { headers: H(D.token) })).json()).items.length;

await test("a session id is minted only at an authenticated initialize, server-side and fresh each time", async () => {
  assert.equal((await init(null)).status, 401); // no token: no id
  assert.equal((await rpc(null, "tools/call", { name: "notify_recipients", arguments: {} }, "0".repeat(32))).status, 401);
  const a = await init(A.token), b = await init(A.token);
  const ia = a.headers.get("mcp-session-id"), ib = b.headers.get("mcp-session-id");
  assert.match(ia, /^[0-9a-f]{32}$/); assert.match(ib, /^[0-9a-f]{32}$/); assert.notEqual(ia, ib);
  // an initialize that carries a client-chosen id ignores it and mints its own
  const c = await rpc(A.token, "initialize", { protocolVersion: "x", clientInfo: { name: "c" } }, "f".repeat(32));
  assert.notEqual(c.headers.get("mcp-session-id"), "f".repeat(32));
});
await test("a valid id works and the calls are recorded under exactly that id", async () => {
  const sid = (await init(A.token)).headers.get("mcp-session-id");
  const r = await (await rpc(A.token, "tools/call", { name: "notify_recipients", arguments: {} }, sid)).json();
  assert.equal(r.result.isError, false);
  assert.ok((await sessionsOf(A.token)).some(s => s.sessionId === sid && s.rows >= 3));
});
await test("a forged id, a malformed id, another pairing's id and an expired id get ONE indistinguishable not-found, and nothing runs, is logged or falls back", async () => {
  const sidA = (await init(A.token)).headers.get("mcp-session-id"), sidB = (await init(B.token)).headers.get("mcp-session-id");
  const expired = (await init(A.token)).headers.get("mcp-session-id");
  const rec = await store(A.ownerId).get("ms:" + expired); rec.exp = Date.now() - 1; await store(A.ownerId).put("ms:" + expired, rec);
  const before = JSON.stringify((await sessionsOf(A.token)).map(s => [s.sessionId, s.rows]));
  const forged = "a1".repeat(16);
  const cases = { forged, malformed: "../../etc/passwd", upper: sidA.toUpperCase(), empty: "", crossPairing: sidB, expired, longer: sidA + "00" };
  const answers = {};
  for (const [name, sid] of Object.entries(cases)) {
    const r = await sendToD(sid, 100 + Object.keys(answers).length); answers[name] = await answer(r);
  }
  for (const [name, a] of Object.entries(answers)) { assert.equal(a.status, 404, name + " " + a.body); assert.equal(a.body, answers.forged.body, name + " is distinguishable"); }
  assert.match(answers.forged.body, /session not found/);
  assert.equal(await inboxOfD(), 0, "no tool ran");
  assert.equal(JSON.stringify((await sessionsOf(A.token)).map(s => [s.sessionId, s.rows])), before, "nothing was logged and no session was created (no fallback to a fresh or legacy session)");
  // and the legitimate holder is unaffected by the refused attempts
  assert.equal((await (await rpc(A.token, "tools/call", { name: "notify_recipients", arguments: {} }, sidA)).json()).result.isError, false);
  assert.equal((await (await rpc(B.token, "tools/call", { name: "notify_recipients", arguments: {} }, sidB)).json()).result.isError, false);
});
await test("a storage failure refuses the call (fail closed): no tool runs, nothing is logged, and a failing mint gives no id", async () => {
  const sid = (await init(A.token)).headers.get("mcp-session-id");
  const st = store(A.ownerId); st.failPrefix = "ms:";
  const r = await sendToD(sid, 200); assert.equal(r.status, 503); assert.match(await r.text(), /unavailable/);
  assert.equal(await inboxOfD(), 0, "the tool did not run");
  const i = await init(A.token); assert.equal(i.status, 503); assert.equal(i.headers.get("mcp-session-id"), null);
  st.failPrefix = null;
  assert.equal((await sendToD(sid, 201)).status, 200); assert.equal(await inboxOfD(), 1); // recovered: the same id works again
});
await test("the legacy no-header behaviour is kept, explicitly: tools work and are recorded under the fixed session id 'legacy' of the pairing", async () => {
  const r = await (await rpc(B.token, "tools/call", { name: "notify_recipients", arguments: {} })).json();
  assert.equal(r.result.isError, false);
  const mine = await sessionsOf(B.token); assert.ok(mine.some(s => s.sessionId === "legacy"), JSON.stringify(mine.map(s => s.sessionId)));
  assert.ok(!(await sessionsOf(A.token)).some(s => s.sessionId === "legacy" && s.pairingId === B.pairingId));
});
await test("live ids per pairing are capped: the oldest are dropped and then refused", async () => {
  const first = (await init(D.token)).headers.get("mcp-session-id");
  for (let i = 0; i < 32; i++) await init(D.token);
  assert.equal((await rpc(D.token, "tools/call", { name: "notify_recipients", arguments: {} }, first)).status, 404);
});
await test("a fresh MCP tool call survives pruning the previous page", async () => {
  const sid = (await init(A.token)).headers.get("mcp-session-id");
  const st = store(A.ownerId);
  const idx = await st.get("sidx");
  const page = idx.find(row => row.pid === A.pairingId && row.sid === sid);
  assert.ok(page);
  page.at = Date.now() - 100 * 24 * 3600_000;
  await st.put("sidx", idx);
  const r = await rpc(A.token, "tools/call", { name: "notify_recipients", arguments: {} }, sid);
  assert.equal(r.status, 200);
  assert.ok((await sessionsOf(A.token)).find(row => row.sessionId === sid));
  const kept = await st.list({ prefix: `sp:${A.pairingId}:${sid}:` });
  assert.equal([...kept.values()].flatMap(body => body.trim().split("\n")).length, 2);
});
console.log(`RESULT ${count}/${count} mcp-session-test`);
