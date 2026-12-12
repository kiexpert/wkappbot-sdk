import assert from "node:assert/strict";
import fs from "node:fs";
import worker, { OwnerBell } from "../src/index.js";
import { SessionStore } from "../src/bell-session.js";
import { replay, ROW_KEYS } from "../src/session-log.js";

class FakeStorage {
  constructor() { this.m = new Map(); }
  async get(k) { return structuredClone(this.m.get(k)); }
  async put(k, v) { this.m.set(k, structuredClone(v)); }
  async delete(k) { this.m.delete(k); }
  async list({ prefix }) { return new Map([...this.m].filter(([k]) => k.startsWith(prefix)).sort(([a], [b]) => (a < b ? -1 : 1)).map(([k, v]) => [k, structuredClone(v)])); }
  async setAlarm() {}
}
let count = 0;
async function test(name, fn) { await fn(); count++; console.log("PASS " + name); }
const FIX = JSON.parse(fs.readFileSync(new URL("../../../docs/guide/session-jsonl-fixture.json", import.meta.url)));
const ADMIN = "admin-key-for-test";
const owners = new Map();
const env = { BELL_ADMIN_KEY: ADMIN, OWNER: { idFromName: n => n, get: n => ({ fetch: (u, init) => { if (!owners.has(n)) owners.set(n, new OwnerBell({ storage: new FakeStorage() }, {})); return owners.get(n).fetch(new Request(u, init)); } }) } };
const call = (path, init = {}) => worker.fetch(new Request("https://x" + path, init), env);
const admin = body => call("/v1/admin/pairings", { method: "POST", headers: { "x-bell-admin": ADMIN }, body: JSON.stringify(body) }).then(r => r.json());
const H = t => ({ authorization: "Bearer " + t });
const rpc = (token, method, params, sid) => call("/mcp", { method: "POST", headers: { ...H(token), ...(sid ? { "mcp-session-id": sid } : {}) }, body: JSON.stringify({ jsonrpc: "2.0", id: 7, method, params }) });
const lines = async r => (await r.text()).split("\n").filter(Boolean).map(l => JSON.parse(l));

await test("fixture: the shared schema replays the script into exactly the pinned rows", () => {
  const i = FIX.wksig.inputs;
  const rows = replay(FIX.script, { ...i, ts: FIX.ts, uuidOf: n => `00000000-0000-4000-8000-${String(n).padStart(12, "0")}` });
  assert.deepEqual(rows, FIX.wksig.expected);
  for (const r of rows) for (const k of ROW_KEYS) assert.ok(k in r, k);
  assert.ok(!JSON.stringify(rows).includes("FAKE-FAKE-TEST-ONLY") && !JSON.stringify(rows).includes("fake-password-for-the-fixture"));
});

const a1 = await admin({ label: "claude" }), a2 = await admin({ ownerId: undefined, label: "claude" }); // two different owners
const dot = await admin({ ownerId: a1.ownerId, label: "dot" });
const boss = await admin({ ownerId: a1.ownerId, label: "boss", scopes: ["sessions.read"] });

await test("two pairings and two clientInfo values give two session files, rows chain, secrets redacted", async () => {
  const i1 = await rpc(a1.token, "initialize", { protocolVersion: "2025-03-26", clientInfo: { name: "claude-ai", version: "1.0", authorization: "Bearer SECRETVALUE-1234567890" } });
  const sid1 = i1.headers.get("mcp-session-id"); assert.ok(sid1);
  const i2 = await rpc(dot.token, "initialize", { protocolVersion: "2025-03-26", clientInfo: { name: "dot-cli", version: "9" } });
  const sid2 = i2.headers.get("mcp-session-id"); assert.ok(sid2 && sid2 !== sid1);
  await rpc(a1.token, "tools/call", { name: "notify_recipients", arguments: {} }, sid1);
  await rpc(dot.token, "tools/call", { name: "notify_receive", arguments: { password: "hunter2-hunter2" } }, sid2);
  const own = await (await call("/v1/sessions", { headers: H(a1.token) })).json();
  assert.equal(own.sessions.length, 1); assert.equal(own.sessions[0].caller.name, "claude-ai"); assert.ok(own.retention.days === 7);
  const f1 = await lines(await call(`/v1/sessions/${own.sessions[0].id}.jsonl`, { headers: H(a1.token) }));
  assert.deepEqual(f1.map(r => r.type), ["system", "assistant", "user"]);
  assert.equal(f1[1].parentUuid, f1[0].uuid); assert.equal(f1[2].parentUuid, f1[1].uuid);
  assert.equal(f1[1].message.content[0].name, "notify_recipients"); assert.equal(f1[2].message.content[0].tool_use_id, "7");
  assert.equal(f1[0].cwd, `wksig://${a1.ownerId}/claude`); assert.equal(f1[0].caller.pairingId, a1.pairingId);
  assert.ok(!JSON.stringify(f1).includes("SECRETVALUE") && /sha256:[0-9a-f]{12}/.test(JSON.stringify(f1[0])));
  const f2 = await (await call(`/v1/sessions/${(await (await call("/v1/sessions", { headers: H(dot.token) })).json()).sessions[0].id}.jsonl`, { headers: H(dot.token) })).text();
  assert.ok(!f2.includes("hunter2") && f2.includes("sha256:")); // the password key was redacted
});
await test("a plain pairing reads only its own sessions; sessions.read reads the owner's; admin by owner", async () => {
  assert.equal((await (await call("/v1/sessions", { headers: H(dot.token) })).json()).sessions.length, 1);
  const all = await (await call("/v1/sessions", { headers: H(boss.token) })).json();
  assert.equal(all.sessions.length, 2);
  const mine = (await (await call("/v1/sessions", { headers: H(a1.token) })).json()).sessions[0].id;
  assert.equal((await call(`/v1/sessions/${mine}.jsonl`, { headers: H(dot.token) })).status, 404);   // another pairing's file
  assert.equal((await call(`/v1/sessions/${mine}.jsonl`, { headers: H(boss.token) })).status, 200);  // with the scope
  assert.equal((await call(`/v1/admin/sessions?ownerId=${a1.ownerId}`, { headers: { "x-bell-admin": ADMIN } })).status, 200);
  assert.equal((await call(`/v1/admin/sessions?ownerId=${a1.ownerId}`, { headers: { "x-bell-admin": "no" } })).status, 401);
  assert.equal((await call("/v1/sessions")).status, 401);
});
await test("one owner can never read another owner's sessions, even holding the other's ids", async () => {
  const other = await admin({ label: "claude" }); // a new owner
  assert.notEqual(other.ownerId, a1.ownerId);
  const sid = (await rpc(other.token, "initialize", { protocolVersion: "x", clientInfo: { name: "x" } })).headers.get("mcp-session-id");
  const mine = (await (await call("/v1/sessions", { headers: H(a1.token) })).json()).sessions[0].id;
  assert.equal((await call(`/v1/sessions/${mine}.jsonl`, { headers: H(other.token) })).status, 404);
  const theirs = (await (await call("/v1/sessions", { headers: H(other.token) })).json()).sessions;
  assert.equal(theirs.length, 1); assert.ok(!JSON.stringify(theirs).includes(a1.pairingId));
  const boss2 = await admin({ ownerId: other.ownerId, label: "boss", scopes: ["sessions.read"] });
  assert.ok(!JSON.stringify(await (await call("/v1/sessions", { headers: H(boss2.token) })).json()).includes(a1.pairingId));
  assert.equal((await call(`/v1/sessions/${mine}.jsonl`, { headers: H(boss2.token) })).status, 404);
  assert.equal((await call(`/v1/sessions/..%2F${mine}.jsonl`, { headers: H(other.token) })).status, 404);
});
await test("ciphertext message.d stays ciphertext in the log and the server never decrypts", async () => {
  const d = "AWMNzSlmxDNmoKGio6SlpqeoqaqrnToIRDGnZ51Y";
  const sid = (await rpc(a1.token, "initialize", { protocolVersion: "x", clientInfo: { name: "c2" } })).headers.get("mcp-session-id");
  await rpc(a1.token, "tools/call", { name: "notify_send", arguments: { recipientId: dot.pairingId, text: d, requestId: "r1" } }, sid);
  const t = await (await call(`/v1/sessions/${a1.pairingId}~${sid}.jsonl`, { headers: H(a1.token) })).text();
  assert.ok(t.includes(d));
});
await test("retention: pages older than 7 days and the oldest pages over the byte cap are dropped", async () => {
  const st = new FakeStorage(); let n = 0; const s = new SessionStore(st, { pageBytes: 600, maxBytes: 3000, uuid: () => "u" + ++n });
  const me = { ownerId: "0123456789abcdef", pairingId: "a".repeat(32) };
  const day = 86400000, T = 1_800_000_000_000;
  await s.record({ me, label: "x", kind: "init", protocolVersion: "1", clientInfo: { name: "n" } }, T);
  for (let i = 0; i < 60; i++) await s.record({ me, label: "x", header: undefined, kind: "text", role: "user", text: "row " + i + " " + "x".repeat(80) }, T + i);
  let total = 0; for (const [, v] of await st.list({ prefix: "sp:" })) total += new TextEncoder().encode(v).length;
  assert.ok(total <= 3000 + 700, "bytes " + total);                                  // cap holds (one page of slack)
  const t0 = await s.read(`${me.pairingId}~${(await s.list({}))[0].sessionId}`, {});
  assert.ok(t0.includes("row 59") && !t0.includes("row 0 "));                         // oldest dropped first
  await s.record({ me, label: "x", kind: "text", role: "user", text: "late" }, T + 8 * day);
  const left = await s.read(`${me.pairingId}~${(await s.list({}))[0].sessionId}`, {});
  assert.ok(left.includes("late") && !left.includes("row 59"));                       // 7-day age cap
});
await test("recording failure never fails the MCP call", async () => {
  const bad = { ...env, OWNER: { idFromName: n => n, get: () => ({ fetch: async (u, init) => { const b = JSON.parse(init.body); if (b.op === "slog") throw new Error("boom"); return owners.get(a1.ownerId).fetch(new Request(u, init)); } }) } };
  const r = await worker.fetch(new Request("https://x/mcp", { method: "POST", headers: H(a1.token), body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/call", params: { name: "notify_recipients", arguments: {} } }) }), bad);
  assert.equal(r.status, 200); assert.equal((await r.json()).result.isError, false);
});
console.log(`RESULT ${count}/${count} session-test`);
