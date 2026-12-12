// The app gate: the Worker asks the owner's app (scope gate.answer, stream open) to judge a tool call, waits at most GATE_BUDGET_MS, falls back to its own decide().
import assert from "node:assert/strict";
import worker, { OwnerBell, GATE_BUDGET_MS } from "../src/index.js";
import { argsSha256 } from "../src/session-log.js";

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
const ADMIN = "admin-key-for-test", owners = new Map();
const env = { BELL_ADMIN_KEY: ADMIN, OWNER: { idFromName: n => n, get: n => ({ fetch: (u, init) => { if (!owners.has(n)) owners.set(n, new OwnerBell({ storage: new FakeStorage() }, { GATE_BUDGET_MS: BUDGET })); return owners.get(n).fetch(new Request(u, init)); } }) } };
let BUDGET = undefined; // undefined -> the real 1500 ms
const call = (path, init = {}) => worker.fetch(new Request("https://x" + path, init), env);
const admin = body => call("/v1/admin/pairings", { method: "POST", headers: { "x-bell-admin": ADMIN }, body: JSON.stringify(body) }).then(r => r.json());
const H = t => ({ authorization: "Bearer " + t });
const rpc = (token, name, args, id = 11) => call("/mcp", { method: "POST", headers: H(token), body: JSON.stringify({ jsonrpc: "2.0", id, method: "tools/call", params: { name, arguments: args } }) }).then(r => r.json());
const lines = async r => (await r.text()).split("\n").filter(Boolean).map(l => JSON.parse(l));

// A fake app: subscribes its pairing's stream on the owner's bell, records gate frames, answers with `answer(frame)` (or stays silent).
function fakeApp(ownerId, app, answer) {
  const frames = [];
  const sink = { write: str => { const m = /^event: gate\ndata: (.*)\n\n$/s.exec(str); if (m) { const f = JSON.parse(m[1]); frames.push(f); const a = answer?.(f); if (a) setTimeout(() => call("/v1/gate/response", { method: "POST", headers: H(app.token), body: JSON.stringify({ requestId: f.requestId, ...a }) }), a.delayMs ?? 0); } }, close: () => {} };
  owners.get(ownerId).hub.subscribe(app.pairingId, sink);
  return frames;
}
async function world(label = "a") {
  const claude = await admin({ label: "claude" });
  const app = await admin({ ownerId: claude.ownerId, label: "app", scopes: ["gate.answer", "sessions.read"] });
  const initSid = (await call("/mcp", { method: "POST", headers: H(claude.token), body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "initialize", params: { protocolVersion: "x", clientInfo: { name: "c-" + label } } }) })).headers.get("mcp-session-id");
  return { claude, app, sid: initSid };
}
const verdictRows = async (w, who = w.claude) => (await lines(await call(`/v1/sessions/${who.pairingId}~${w.sid}.jsonl`, { headers: H(w.app.token).authorization ? H(w.app.token) : H(who.token) }))).filter(r => r.subtype === "harness_verdict");

await test("no app online: the Worker decides alone, without waiting (verdictSource=worker, no row for an allow)", async () => {
  const w = await world();
  const t0 = Date.now(); const r = await rpc(w.claude.token, "notify_recipients", {}); const ms = Date.now() - t0;
  assert.equal(r.result.isError, false); assert.ok(ms < 400, "ms " + ms);
  assert.equal((await verdictRows(w)).length, 0);
});
await test("the app answers block: the call is refused with the app's text and never runs; both verdicts and the decider are in the row", async () => {
  const w = await world("b"); const frames = fakeApp(w.claude.ownerId, w.app, () => ({ verdict: "block", text: "app guard: not now", skill: "app-skill" }));
  const r = await rpc(w.claude.token, "notify_recipients", { password: "pw-pw-pw-pw", q: 1 });
  assert.equal(r.result.isError, true); assert.equal(r.result.content[0].text, "app guard: not now");
  const f = frames[0]; assert.equal(f.type, "gate_request"); assert.equal(f.tool, "notify_recipients"); assert.equal(f.toolUseId, "11");
  assert.equal(f.argsSha256, argsSha256({ password: "pw-pw-pw-pw", q: 1 })); assert.ok(!JSON.stringify(f).includes("pw-pw-pw-pw"), "args are redacted in the frame");
  assert.equal(f.caller.label, "claude"); assert.ok(Array.isArray(f.recentRows));
  const [v] = await verdictRows(w);
  assert.equal(v.verdict, "block"); assert.equal(v.verdictSource, "app"); assert.equal(v.workerVerdict, "allow"); assert.equal(v.appVerdict, "block"); assert.equal(v.skill, "app-skill");
});
await test("the app is silent: the Worker's own verdict decides after the budget, which is measured and printed", async () => {
  const w = await world("c"); const frames = fakeApp(w.claude.ownerId, w.app, () => null);
  const t0 = Date.now(); const blocked = await rpc(w.claude.token, "notify_recipients", { __harness_test_block: true }); const ms = Date.now() - t0;
  console.log(`  gate budget ${GATE_BUDGET_MS} ms; silent app: the Worker decided after ${ms} ms`);
  assert.equal(frames.length, 1); assert.equal(blocked.result.isError, true); assert.match(blocked.result.content[0].text, /harness-core test rule/);
  assert.ok(ms >= GATE_BUDGET_MS - 50 && ms < GATE_BUDGET_MS + 500, "ms " + ms);
  const t1 = Date.now(); const ok = await rpc(w.claude.token, "notify_recipients", {}, 12); const ms2 = Date.now() - t1;
  assert.equal(ok.result.isError, false); assert.ok(ms2 < GATE_BUDGET_MS + 500, "ms2 " + ms2);
  const rows = await verdictRows(w); const b = rows.find(r => r.toolUseId === "11");
  assert.equal(b.verdictSource, "worker-fallback"); assert.equal(b.workerVerdict, "block"); assert.equal(b.appVerdict, "none");
});
await test("the app answers allow in time but the Worker stub blocks: the app wins (it answered in time)", async () => {
  const w = await world("d"); fakeApp(w.claude.ownerId, w.app, () => ({ verdict: "allow", text: "", skill: null }));
  const r = await rpc(w.claude.token, "notify_recipients", { __harness_test_block: true });
  assert.equal(r.result.isError, false);
  const [v] = await verdictRows(w); assert.equal(v.verdictSource, "app"); assert.equal(v.workerVerdict, "block"); assert.equal(v.appVerdict, "allow");
});
await test("a late app answer (after the budget) loses: the Worker verdict stands and the late reply is refused", async () => {
  BUDGET = 150; const w = await world("e");
  fakeApp(w.claude.ownerId, w.app, () => ({ verdict: "allow", text: "", skill: null, delayMs: 400 }));
  const r = await rpc(w.claude.token, "notify_recipients", { __harness_test_block: true });
  assert.equal(r.result.isError, true); assert.match(r.result.content[0].text, /harness-core test rule/);
  await new Promise(res => setTimeout(res, 500));
  const [v] = await verdictRows(w); assert.equal(v.verdictSource, "worker-fallback"); BUDGET = undefined;
});
await test("a gate_response from a different owner's pairing, or from a pairing without gate.answer, is ignored", async () => {
  BUDGET = 300; const w = await world("f");
  const stranger = await admin({ label: "claude" }); const strangerApp = await admin({ ownerId: stranger.ownerId, label: "app", scopes: ["gate.answer"] });
  const plain = await admin({ ownerId: w.claude.ownerId, label: "plain" });
  const statuses = [];
  fakeApp(w.claude.ownerId, w.app, f => {
    // answer the request id from impostors first: the real app stays silent
    Promise.all([strangerApp, plain].map(p => call("/v1/gate/response", { method: "POST", headers: H(p.token), body: JSON.stringify({ requestId: f.requestId, verdict: "allow", text: "", skill: null }) }).then(r => statuses.push(r.status))));
    return null;
  });
  const r = await rpc(w.claude.token, "notify_recipients", { __harness_test_block: true });
  assert.equal(r.result.isError, true, "the impostors' allow did not decide"); assert.deepEqual(statuses.sort(), [404, 404]);
  assert.equal((await call("/v1/gate/response", { method: "POST", headers: H(w.app.token), body: JSON.stringify({ requestId: "nope", verdict: "allow" }) })).status, 404);
  assert.equal((await call("/v1/gate/response", { method: "POST", body: "{}" })).status, 401);
  BUDGET = undefined;
});
await test("a pairing without gate.answer is never asked; the caller itself is never asked about its own calls", async () => {
  const w = await world("g"); const plain = await admin({ ownerId: w.claude.ownerId, label: "plain2" });
  const got = []; owners.get(w.claude.ownerId).hub.subscribe(plain.pairingId, { write: s => { if (s.includes("event: gate")) got.push(s); }, close() {} });
  const own = []; owners.get(w.claude.ownerId).hub.subscribe(w.app.pairingId, { write: s => { if (s.includes("event: gate")) own.push(s); }, close() {} });
  const t0 = Date.now(); await rpc(w.app.token, "notify_recipients", {}); // the app's own call: no self-gating
  assert.equal(got.length, 0); assert.equal(own.length, 0); assert.ok(Date.now() - t0 < 400);
  await rpc(w.claude.token, "notify_recipients", {}, 13); // gate.answer holder IS asked (silent here)
  assert.equal(own.length, 1); assert.equal(got.length, 0);
});
console.log(`RESULT ${count}/${count} gate-app-test`);
