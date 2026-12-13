import assert from "node:assert/strict";
import { Owner, ACK_DEADLINE_MS, LEASE_MS, RETENTION_MS, MAX_PENDING } from "../src/bell.js";
import worker, { OwnerBell } from "../src/index.js";
import { TOOLS } from "../src/bell-http.js";
import { StreamHub, hintFrame, KEEPALIVE_FRAME, CONNECT_LIMIT, MAX_STREAMS_PER_PAIRING, STREAM_HEADERS } from "../src/bell-stream.js";
import { seal, open, keyId, hexOf, b64uEncode, b64uDecode, aad, parseEnvelope } from "../src/bell-envelope.js";

class FakeStorage {
  constructor() { this.m = new Map(); this.alarm = null; }
  async get(k) { return structuredClone(this.m.get(k)); }
  async put(k, v) { this.m.set(k, structuredClone(v)); }
  async delete(k) { this.m.delete(k); }
  async list({ prefix }) { return new Map([...this.m].filter(([k]) => k.startsWith(prefix)).sort(([a], [b]) => (a < b ? -1 : 1)).map(([k, v]) => [k, structuredClone(v)])); }
  async setAlarm(ms) { this.alarm = ms; }
  async getAlarm() { return this.alarm; }
  transaction(fn) { return fn(this); }
}
let count = 0;
async function test(name, fn) { await fn(); count++; console.log("PASS " + name); }
const T0 = 1_800_000_000_000;
const KEY = Uint8Array.from({ length: 32 }, (_, i) => i); // TEST ONLY
const ENVELOPES = [];
for (let n = 0; n < 100; n++) ENVELOPES.push(await seal({ key: KEY, toId: "1".repeat(32), fromId: "2".repeat(32), kind: "message", text: "t" + n, nonce: Uint8Array.from({ length: 12 }, (_, i) => (n * 7 + i) & 255) }));
const CT = n => ENVELOPES[n % ENVELOPES.length]; // REAL version 1 envelopes (the server checks their shape, never decrypts)
const ev = (to, requestId, d = CT(1), extra = {}) => ({ version: 1, requestId, to: { pairingId: to }, kind: "task.completed", message: { d }, ...extra });

// A world: one owner, N pairings. `adapters` record every wake / fallback / dismiss call.
async function world(labels, adapterOpts = {}) {
  const st = new FakeStorage(), log = { wake: [], fallback: [], dismiss: [] };
  const adapters = {
    wake: async (kind, e, r, key) => { log.wake.push(key); if (adapterOpts.wakeFails) throw new Error("down"); return { receiptId: "pr-comment-" + log.wake.length }; },
    fallback: async (e, r, key) => { log.fallback.push(key); return { receiptId: "mail-1" }; },
    dismiss: async (e, r, key) => { log.dismiss.push(key); },
  };
  const owner = new Owner(st, { adapters, setAlarm: ms => st.setAlarm(ms) });
  const who = {};
  await owner.registerTarget("claude-pr", "pr_comment", "example-org/wake-repo#9");
  await owner.registerTarget("phone-sse", "sse", null);
  for (const label of labels) { const p = await owner.createPairing(label, T0); who[label] = { ...p, me: { pairingId: p.pairingId } }; }
  return { st, log, owner, who, again: () => new Owner(st, { adapters, setAlarm: ms => st.setAlarm(ms) }) };
}

await test("send returns 202 only after the event, its route state and the alarm are stored", async () => {
  const { st, owner, who: { A, B } } = await world(["A", "B"]);
  await owner.inbox(B.me, { wake: "claude-pr" }, T0);
  st.alarm = null;
  const r = await owner.send(A.me, ev(B.pairingId, "r1"), T0 + 1);
  assert.equal(r.status, 202);
  const e = await st.get("e:" + r.body.eventId);
  assert.equal(e.state, "accepted"); assert.equal(e.wake.state, "pending"); assert.equal(e.wake.nextAttemptAt, T0 + 1);
  assert.equal(st.alarm, T0 + 2); // armed (earliest nextAttemptAt, at least now+1) before the 202 came back
});
await test("stage 1: duplicate requestId, conflicting reuse, ACK idempotence, cross-read refused", async () => {
  const { owner, who: { A, B, C } } = await world(["A", "B", "C"]);
  const a = await owner.send(A.me, ev(B.pairingId, "same"), T0);
  const b = await owner.send(A.me, ev(B.pairingId, "same"), T0 + 1);
  assert.equal(b.status, 202); assert.equal(b.body.eventId, a.body.eventId); assert.equal(b.body.duplicate, true);
  assert.equal((await owner.send(A.me, ev(C.pairingId, "same"), T0 + 2)).status, 409);               // same requestId, other recipient
  assert.equal((await owner.send(A.me, ev(B.pairingId, "same", CT(2)), T0 + 3)).body.error, "request_id_conflict"); // other body
  assert.equal((await owner.send(C.me, ev(B.pairingId, "same"), T0 + 4)).status, 202);               // another sender may reuse the id
  const inbox = await owner.inbox(B.me, {}, T0 + 5);
  assert.equal(inbox.body.items.length, 2); assert.equal(inbox.body.items[0].d, CT(1));
  assert.equal((await owner.ack(B.me, a.body.eventId, T0 + 6)).body.state, "acked");
  const again = await owner.ack(B.me, a.body.eventId, T0 + 7);
  assert.equal(again.body.state, "acked"); assert.equal(again.body.ackedAt, T0 + 6); // idempotent: the first ACK time stays
  assert.equal((await owner.ack(C.me, a.body.eventId, T0 + 8)).status, 404);          // a non-recipient cannot ACK
  assert.equal((await owner.ack(A.me, a.body.eventId, T0 + 8)).status, 404);          // nor can the sender
  assert.equal((await owner.getEvent(C.me, a.body.eventId, T0)).status, 404);          // nor read its routes
  assert.equal((await owner.getEvent(B.me, a.body.eventId, T0)).status, 404);          // the recipient is not the sender
  assert.equal((await owner.inbox(C.me, {}, T0 + 9)).body.items.length, 0);            // C's inbox holds none of B's events
});
await test("the sender comes from the token: from, ownerId, url and command fields in the body change nothing", async () => {
  const { owner, who: { A, B, C } } = await world(["A", "B", "C"]);
  const r = await owner.send(A.me, ev(B.pairingId, "spoof", CT(1), { from: C.pairingId, ownerId: "deadbeefdeadbeef", url: "https://evil.example/x", command: "rm -rf /" }), T0);
  assert.equal(r.status, 202);
  const item = (await owner.inbox(B.me, {}, T0 + 1)).body.items[0];
  assert.equal(item.from, "A");
  const st = await owner.getEvent(A.me, r.body.eventId, T0); assert.equal(st.status, 200);
  assert.equal((await owner.getEvent(C.me, r.body.eventId, T0)).status, 404);
});
await test("listing the inbox is not an ACK; three separate evidence records: wake, receive, ack", async () => {
  const { owner, who: { A, B } } = await world(["A", "B"]);
  await owner.inbox(B.me, { wake: "claude-pr" }, T0);
  const s = await owner.send(A.me, ev(B.pairingId, "e1"), T0 + 10);
  await owner.alarm(T0 + 10);                                           // the wake attempt runs
  let st = (await owner.getEvent(A.me, s.body.eventId, T0)).body;
  assert.equal(st.state, "attempted"); assert.ok(st.evidence.wake.receiptId); assert.equal(st.evidence.receive, null); assert.equal(st.evidence.ack, null);
  await owner.inbox(B.me, {}, T0 + 20);
  st = (await owner.getEvent(A.me, s.body.eventId, T0)).body;
  assert.equal(st.evidence.receive.at, T0 + 20); assert.equal(st.evidence.ack, null); assert.equal(st.state, "attempted"); // fetched, still not ACKed
  await owner.ack(B.me, s.body.eventId, T0 + 30);
  st = (await owner.getEvent(A.me, s.body.eventId, T0)).body;
  assert.equal(st.evidence.ack.at, T0 + 30); assert.equal(st.state, "acked");
});
await test("registration by the call itself: the first inbox call makes a pairing ready, the lease lapses to paired_offline, registered stays true", async () => {
  const { owner, who: { A, B } } = await world(["A", "B"]);
  let r = (await owner.recipients(A.me, T0)).body.recipients[0];
  assert.deepEqual([r.name, r.registered, r.receivable, r.state], ["B", true, false, "paired_offline"]);
  await owner.inbox(B.me, { wake: "phone-sse" }, T0 + 1000);
  r = (await owner.recipients(A.me, T0 + 2000)).body.recipients[0];
  assert.deepEqual([r.receivable, r.state, r.wake], [true, "ready", "sse"]);
  assert.equal((await owner.recipients(A.me, T0 + 1000 + LEASE_MS - 1)).body.recipients[0].state, "ready");
  r = (await owner.recipients(A.me, T0 + 1000 + LEASE_MS + 1)).body.recipients[0];
  assert.deepEqual([r.registered, r.receivable, r.state, r.wake], [true, false, "paired_offline", "paired_offline"]);
  assert.equal((await owner.inbox(B.me, { wake: "has spaces {x}" }, T0)).status, 400);
  const url = await owner.inbox(B.me, { wake: "https://evil.example/hook" }, T0); // a URL is never accepted: only a registered target id
  assert.equal(url.status, 400); assert.equal(url.body.error, "unknown_target");
  assert.equal((await owner.inbox(B.me, { wake: "not-registered" }, T0)).body.error, "unknown_target");
  assert.equal((await owner.registerTarget("bad id", "sse", null)).status, 400);
  assert.equal((await owner.registerTarget("t1", "pr_comment", "https://github.com/o/r/pull/9")).status, 400); // owner/repo#number only
});
await test("wake attempts are idempotent and bounded: a failing adapter backs off and ends failed; a Worker restart does not repeat an attempt", async () => {
  const { st, log, owner, again, who: { A, B } } = await world(["A", "B"], { wakeFails: true });
  await owner.inbox(B.me, { wake: "claude-pr" }, T0);
  const s = await owner.send(A.me, ev(B.pairingId, "w1"), T0 + 1);
  let t = T0 + 1;
  for (let i = 0; i < 8; i++) { const r = await again().alarm(t); if (r.nextAt === null || r.nextAt > T0 + 600_000) break; t = Math.max(t, r.nextAt); }
  const e = (await owner.getEvent(A.me, s.body.eventId, t)).body;
  assert.equal(e.routes.wake.state, "failed"); assert.equal(e.routes.wake.attempts.length, 5);
  assert.deepEqual([...new Set(log.wake)].length, log.wake.length); // every (eventId, channel, attempt) key was used once
  assert.equal(log.wake[0], `${s.body.eventId}:wake:1`);
});
await test("ACK cancels a queued wake and survives an in-flight wake failure without a retry", async () => {
  const { owner, log, who: { A, B } } = await world(["A", "B"]);
  await owner.inbox(B.me, { wake: "phone-sse" }, T0);
  const canceled = await owner.send(A.me, ev(B.pairingId, "ack-queued"), T0 + 1);
  await owner.ack(B.me, canceled.body.eventId, T0 + 2);
  const inflight = await owner.send(A.me, ev(B.pairingId, "ack-inflight"), T0 + 3);
  let entered, finish;
  const started = new Promise(resolve => { entered = resolve; });
  const held = new Promise(resolve => { finish = resolve; });
  owner.ad.wake = async (_kind, _e, _recipient, key) => {
    log.wake.push(key);
    entered();
    await held;
    throw new Error("fixture adapter failed");
  };
  const alarm = owner.alarm(T0 + 3);
  try {
    await started;
    assert.deepEqual(log.wake, [inflight.body.eventId + ":wake:1"]);
    assert.equal((await owner.ack(B.me, inflight.body.eventId, T0 + 4)).body.state, "acked");
  } finally {
    finish();
    await alarm;
  }
  for (const event of [canceled, inflight]) {
    const status = (await owner.getEvent(A.me, event.body.eventId, T0 + 5)).body;
    assert.equal(status.state, "acked");
    assert.equal(status.routes.wake.state, "cancelled");
    assert.equal(status.routes.wake.nextAttemptAt, null);
    assert.ok(status.evidence.ack);
  }
  await owner.alarm(T0 + 10_000);
  assert.equal(log.wake.length, 1);
});
await test("ACK deadline 2 min + 15 s: the fallback is sent once; a late ACK is recorded and sends a dismiss, not a failure", async () => {
  const { log, owner, who: { A, B } } = await world(["A", "B"]);
  const s = await owner.send(A.me, ev(B.pairingId, "f1"), T0);
  await owner.alarm(T0 + ACK_DEADLINE_MS - 1); assert.equal(log.fallback.length, 0);
  await owner.alarm(T0 + ACK_DEADLINE_MS);     assert.equal(log.fallback.length, 1);
  await owner.alarm(T0 + ACK_DEADLINE_MS + 5000); assert.equal(log.fallback.length, 1); // one human fallback only
  const ack = await owner.ack(B.me, s.body.eventId, T0 + ACK_DEADLINE_MS + 9000);
  assert.equal(ack.body.state, "acked"); assert.equal(ack.body.late, true); assert.equal(log.dismiss.length, 1);
  await owner.ack(B.me, s.body.eventId, T0 + ACK_DEADLINE_MS + 9500); assert.equal(log.dismiss.length, 1); // dismiss once
  const st = (await owner.getEvent(A.me, s.body.eventId, T0)).body;
  assert.ok(st.routes.fallback.sentAt); assert.equal(st.state, "acked");
  // an ACKed event never triggers the fallback
  const s2 = await owner.send(A.me, ev(B.pairingId, "f2"), T0 + 10_000);
  await owner.ack(B.me, s2.body.eventId, T0 + 11_000);
  await owner.alarm(T0 + 10_000 + ACK_DEADLINE_MS + 1); assert.equal(log.fallback.length, 1);
});
await test("offline and expiry: an unacked event expires, drops its body and keeps minimal metadata; expired events leave the inbox", async () => {
  const { st, owner, who: { A, B } } = await world(["A", "B"]);
  const s = await owner.send(A.me, ev(B.pairingId, "x1", CT(1), { expiresInSeconds: 60 }), T0);
  assert.equal((await owner.inbox(B.me, {}, T0 + 30_000)).body.items.length, 1);
  await owner.alarm(T0 + 61_000);
  const e = await st.get("e:" + s.body.eventId);
  assert.equal(e.state, "expired"); assert.equal(e.d, null); assert.equal(e.eventId, s.body.eventId); assert.equal(e.to, B.pairingId);
  assert.equal((await owner.inbox(B.me, {}, T0 + 62_000)).body.items.length, 0);
  assert.equal((await owner.getEvent(A.me, s.body.eventId, T0)).body.state, "expired");
  assert.equal((await owner.send(A.me, ev(B.pairingId, "x2", CT(1), { expiresInSeconds: 10 }), T0)).status, 400);
  await owner.alarm(T0 + 61_000 + RETENTION_MS + 1);
  assert.equal(await st.get("e:" + s.body.eventId), undefined); // minimal metadata is itself removed after retention
});
await test("Worker restart: a new Owner over the same storage keeps events, inbox, ACKs and the dedupe index", async () => {
  const { owner, again, who: { A, B } } = await world(["A", "B"]);
  const s = await owner.send(A.me, ev(B.pairingId, "p1"), T0);
  const o2 = again();
  assert.equal((await o2.send(A.me, ev(B.pairingId, "p1"), T0 + 1)).body.eventId, s.body.eventId);
  assert.equal((await o2.inbox(B.me, {}, T0 + 2)).body.items.length, 1);
  await o2.ack(B.me, s.body.eventId, T0 + 3);
  assert.equal((await again().getEvent(A.me, s.body.eventId, T0)).body.state, "acked");
});
await test("revoke: the credential dies, pending sends to and from the pairing are cancelled, the address stops resolving", async () => {
  const { owner, who: { A, B, C } } = await world(["A", "B", "C"]);
  const s = await owner.send(A.me, ev(B.pairingId, "v1"), T0);
  assert.equal(await owner.authenticate(B.pairingId, B.secret), true);
  const r = await owner.revoke(B.pairingId, T0 + 1);
  assert.equal(r.body.cancelled, 1);
  assert.equal(await owner.authenticate(B.pairingId, B.secret), false);
  assert.equal((await owner.getEvent(A.me, s.body.eventId, T0)).body.state, "cancelled");
  assert.equal((await owner.send(A.me, ev(B.pairingId, "v2"), T0 + 2)).status, 404);
  assert.deepEqual((await owner.recipients(A.me, T0)).body.recipients.map(x => x.name), ["C"]);
  assert.equal((await owner.ack(B.me, s.body.eventId, T0 + 3)).status, 410);
});
await test("limits: 30/min per sender and 60/min per recipient answer 429 with retryAfter; plaintext and oversize are refused; the pending cap holds", async () => {
  const { owner, who: { A, B, C, D } } = await world(["A", "B", "C", "D"]);
  let last = null;
  for (let i = 0; i < 31; i++) last = await owner.send(A.me, ev(i % 2 ? B.pairingId : C.pairingId, "s" + i), T0 + i);
  assert.equal(last.status, 429); assert.ok(last.body.retryAfter >= 1);
  assert.equal((await owner.send(A.me, ev(B.pairingId, "after"), T0 + 61_000)).status, 202); // the window moved on
  const { owner: o2, who: { E, F } } = await world(["E", "F", "G"]);
  assert.equal((await o2.send(E.me, ev(F.pairingId, "p1", "not cipher text"), T0)).body.error, "not_ciphertext");
  assert.equal((await o2.send(E.me, ev(F.pairingId, "p2", "A".repeat(16385)), T0)).status, 413);
  assert.equal((await o2.send(E.me, ev(F.pairingId, "p2b", "A".repeat(16384)), T0)).body.error, "envelope_invalid"); // right charset, not an envelope
  assert.equal((await o2.send(E.me, ev(F.pairingId, "p2c", b64uEncode(Uint8Array.from([2, ...new Array(60).fill(7)]))), T0)).body.error, "envelope_invalid"); // wrong version byte
  assert.equal((await o2.send(E.me, { ...ev(F.pairingId, "p3"), version: 2 }, T0)).status, 400);
  const { owner: o3, who: { H, I } } = await world(["H", "I"]);
  for (let i = 0; i < MAX_PENDING; i++) { // 20 sends per minute window: under both rate limits, so only the pending cap can stop the 65th
    const r = await o3.send(H.me, ev(I.pairingId, "c" + i), T0 + Math.floor(i / 20) * 61_000 + i);
    assert.equal(r.status, 202, "send " + i + " " + JSON.stringify(r.body));
  }
  const over = await o3.send(H.me, ev(I.pairingId, "c-over"), T0 + 5 * 61_000);
  assert.equal(over.status, 409); assert.equal(over.body.error, "recipient_full");
});
await test("HTTP and MCP: /v1 and the notify_* wrappers are one-to-one, errors carry no body text, health lists no secrets", async () => {
  const st = new FakeStorage(); const ctx = { storage: st };
  const bell = new OwnerBell(ctx, {});
  const env = { BELL_ADMIN_KEY: "admin-key-for-test", OWNER: { idFromName: n => n, get: () => ({ fetch: (u, init) => bell.fetch(new Request(u, init)) }) } };
  const call = (path, init = {}) => worker.fetch(new Request("https://x" + path, init), env);
  const admin = body => call("/v1/admin/pairings", { method: "POST", headers: { "x-bell-admin": "admin-key-for-test" }, body: JSON.stringify(body) }).then(r => r.json());
  assert.equal((await call("/v1/admin/pairings", { method: "POST", headers: { "x-bell-admin": "wrong" }, body: "{}" })).status, 401);
  const a = await admin({ label: "A" }); const b = await admin({ ownerId: a.ownerId, label: "B" });
  const h = t => ({ authorization: "Bearer " + t });
  assert.equal((await call("/v1/recipients")).status, 401);
  assert.equal((await call("/v1/recipients", { headers: h(a.token + "x") })).status, 401);
  const tg = await call("/v1/admin/targets", { method: "POST", headers: { "x-bell-admin": "admin-key-for-test" }, body: JSON.stringify({ ownerId: a.ownerId, id: "phone-sse", kind: "sse" }) });
  assert.equal(tg.status, 200);
  assert.equal((await call("/v1/inbox?wake=" + encodeURIComponent("https://example.org/sse/b"), { headers: h(b.token) })).status, 400); // a URL is never a wake target
  await call("/v1/inbox?wake=phone-sse", { headers: h(b.token) });
  const rec = await (await call("/v1/recipients", { headers: h(a.token) })).json();
  assert.equal(rec.recipients[0].state, "ready");
  const sent = await call("/v1/events", { method: "POST", headers: h(a.token), body: JSON.stringify(ev(b.pairingId, "h1")) });
  assert.equal(sent.status, 202); const { eventId } = await sent.json();
  // the same operations through MCP
  const mcp = (token, name, args) => call("/mcp", { method: "POST", headers: h(token), body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/call", params: { name, arguments: args } }) }).then(r => r.json()).then(j => ({ isError: j.result.isError, body: JSON.parse(j.result.content[0].text) }));
  const m1 = await mcp(a.token, "notify_send", { recipientId: b.pairingId, text: CT(1), requestId: "h1", kind: "task.completed" });
  assert.equal(m1.body.eventId, eventId); assert.equal(m1.body.duplicate, true);  // MCP send is the same operation as POST /v1/events
  const inbox = await mcp(b.token, "notify_receive", {}); assert.equal(inbox.body.items.length, 1);
  assert.deepEqual((await (await call("/v1/inbox", { headers: h(b.token) })).json()).items, inbox.body.items);
  assert.equal((await mcp(b.token, "notify_ack", { eventId })).body.state, "acked");
  assert.equal((await mcp(a.token, "notify_status", { eventId })).body.state, "acked");
  assert.equal((await mcp(b.token, "notify_status", { eventId })).isError, true);
  assert.equal((await mcp(a.token, "notify_nope", {})).body.error, "unknown_tool");
  const self = await mcp(a.token, "notify_send", { recipientId: a.pairingId, text: CT(2), requestId: "poll-self", route: "poll" });
  assert.equal(self.isError, false);
  assert.equal(self.body.wake, "poll");
  assert.ok(self.body.eventId);
  assert.equal((await mcp(a.token, "notify_send", { recipientId: a.pairingId, text: CT(2), requestId: "poll-self", route: "sse" })).body.error, "request_id_conflict");
  assert.deepEqual(TOOLS.map(t => t.name), ["notify_recipients", "notify_send", "notify_receive", "notify_ack", "notify_status"]);
  const err = await call("/v1/events", { method: "POST", headers: h(a.token), body: JSON.stringify(ev(b.pairingId, "h2", "plain text secret")) });
  assert.equal(err.status, 400); assert.ok(!(await err.text()).includes("plain text secret"));
  const health = await (await call("/health")).json(); assert.deepEqual(health, { wksig: true });
  const rl = await call("/v1/recipients", { headers: h(a.token) }); assert.equal(rl.status, 200);
});
await test("envelope v1: the published test vector decrypts, a misrouted event or a changed byte does not, Python-verified layout", async () => {
  const key = Uint8Array.from({ length: 32 }, (_, i) => i), nonce = Uint8Array.from({ length: 12 }, (_, i) => 0xa0 + i);
  const toId = "1".repeat(32), fromId = "2".repeat(32);
  const d = await seal({ key, nonce, toId, fromId, kind: "task.completed", title: "빌드 완료", text: "Build 569 passed" });
  assert.equal(d, "AWMNzSlmxDNmoKGio6SlpqeoqaqrnToIRDGnZ51YR2xqi5FTQlBAwJR5FM5OsCxS4wffVzvwNDKWw0ZzCGmlJLhoCfCcIzk7fITEls2bTMW1quWqzbTeNA");
  assert.equal(hexOf(await keyId(key)), "630dcd2966c43366");
  assert.deepEqual(await open({ key, d, toId, fromId, kind: "task.completed" }), { title: "빌드 완료", text: "Build 569 passed" });
  const e = parseEnvelope(d); assert.equal(e.version, 1); assert.equal(e.kid, "630dcd2966c43366"); assert.equal(hexOf(e.nonce), "a0a1a2a3a4a5a6a7a8a9aaab");
  await assert.rejects(open({ key, d, toId: "3".repeat(32), fromId, kind: "task.completed" }));        // delivered to another pairing
  await assert.rejects(open({ key, d, toId, fromId: "3".repeat(32), kind: "task.completed" }));        // from another sender
  await assert.rejects(open({ key, d, toId, fromId, kind: "other.kind" }));                            // under another kind
  await assert.rejects(open({ key: Uint8Array.from({ length: 32 }, (_, i) => 255 - i), d, toId, fromId, kind: "task.completed" })); // another pairing's key
  const bytes = b64uDecode(d); bytes[bytes.length - 1] ^= 1;
  await assert.rejects(open({ key, d: b64uEncode(bytes), toId, fromId, kind: "task.completed" }));    // one flipped bit in the tag
  assert.equal(new TextDecoder().decode(aad(toId, fromId, "task.completed")), "wksig-bell/1|to=" + toId + "|from=" + fromId + "|kind=task.completed");
});
await test("SSE hub: hints only, exact frame, no cross-exposure, keepalive, dead sinks dropped, connect and stream limits, revoke closes", async () => {
  const hub = new StreamHub(), got = { A: [], B: [] };
  const sink = who => ({ write: str => { got[who].push(str); }, close: () => { got[who].push("CLOSED"); } });
  const a1 = hub.subscribe("A".repeat(32), sink("A"), T0), b1 = hub.subscribe("B".repeat(32), sink("B"), T0);
  assert.ok(a1.ok && b1.ok);
  assert.equal(hub.publish("A".repeat(32), "e".repeat(24)), 1);
  assert.deepEqual(got.A, [": connected\n\n", hintFrame("e".repeat(24))]);
  assert.equal(hintFrame("abc"), 'event: bell\ndata: {"v":1,"type":"inbox_hint","eventId":"abc"}\n\n');
  assert.deepEqual(got.B, [": connected\n\n"]);                                    // B sees nothing of A's event
  assert.equal(hub.publish("C".repeat(32), "x"), 0);
  hub.keepalive(); assert.equal(got.A.at(-1), KEEPALIVE_FRAME); assert.equal(got.B.at(-1), KEEPALIVE_FRAME);
  assert.ok(!JSON.stringify(got).includes("seq") && !JSON.stringify(got).includes("count")); // no body, key, count or cursor in any frame
  const dead = { write: () => { throw new Error("gone"); }, close() {} };
  hub.subscribe("A".repeat(32), dead, T0 + 1); // the first write (": connected") throws: dropped at once
  assert.equal(hub.count("A".repeat(32)), 1);
  for (let i = 1; i < MAX_STREAMS_PER_PAIRING; i++) assert.ok(hub.subscribe("A".repeat(32), sink("A"), T0 + 2).ok);
  const over = hub.subscribe("A".repeat(32), sink("A"), T0 + 3);
  assert.deepEqual([over.ok, over.retryAfter], [false, 5]);                            // too many streams: 429 with Retry-After
  const hub2 = new StreamHub(); let last;
  for (let i = 0; i <= CONNECT_LIMIT.limit; i++) { last = hub2.subscribe("D".repeat(32), sink("B"), T0); last.ok && last.unsubscribe(); }
  assert.equal(last.ok, false); assert.ok(last.retryAfter >= 1);                       // connect rate limit
  hub.closeAll("B".repeat(32)); assert.equal(got.B.at(-1), "CLOSED"); assert.equal(hub.count("B".repeat(32)), 0);
});
await test("SSE over HTTP: auth from the Bearer only, event-stream headers, a hint per new event, no duplicate hint on a retry, reconnect corrects through the inbox, no cross-exposure", async () => {
  const st = new FakeStorage(); const bell = new OwnerBell({ storage: st }, {});
  const env = { BELL_ADMIN_KEY: "k", OWNER: { idFromName: n => n, get: () => ({ fetch: (u, init) => bell.fetch(new Request(u, init)) }) } };
  const call = (path, init = {}) => worker.fetch(new Request("https://x" + path, init), env);
  const mk = async (label, ownerId) => call("/v1/admin/pairings", { method: "POST", headers: { "x-bell-admin": "k" }, body: JSON.stringify({ label, ownerId }) }).then(r => r.json());
  const A = await mk("A"), B = await mk("B", A.ownerId), C = await mk("C", A.ownerId);
  const h = t => ({ authorization: "Bearer " + t });
  assert.equal((await call("/v1/stream?token=" + encodeURIComponent(B.token))).status, 401);     // a token in the URL is not accepted
  const reader = async (token, ac) => {
    const r = await call("/v1/stream", { headers: h(token), signal: ac.signal });
    assert.equal(r.status, 200); assert.equal(r.headers.get("content-type"), "text/event-stream"); assert.equal(r.headers.get("cache-control"), "no-store");
    const rd = r.body.getReader(), dec = new TextDecoder(); let buf = "", pending = null;
    return { read: async (ms = 250) => { // one outstanding read at a time, so no chunk is ever dropped
      const end = Date.now() + ms;
      while (Date.now() < end) {
        pending ||= rd.read().then(x => { pending = null; if (x.value) buf += dec.decode(x.value); return x; }, () => { pending = null; return { done: true }; });
        await Promise.race([pending, new Promise(r2 => setTimeout(r2, 40))]);
      }
      const out = buf; buf = ""; return out;
    } };
  };
  const acB = new AbortController(), acC = new AbortController();
  const sb = await reader(B.token, acB), sc = await reader(C.token, acC);
  assert.match(await sb.read(), /: connected/); await sc.read();
  const body = eventD => ({ version: 1, requestId: "sse1", to: { pairingId: B.pairingId }, kind: "task.completed", message: { d: eventD } });
  const d1 = await CT(1);
  const sent = await (await call("/v1/events", { method: "POST", headers: h(A.token), body: JSON.stringify(body(d1)) })).json();
  assert.equal(await sb.read(), hintFrame(sent.eventId));                       // B's stream: exactly one hint, eventId only
  assert.equal(await sc.read(), "");                                             // C's stream: nothing of B's event
  await call("/v1/events", { method: "POST", headers: h(A.token), body: JSON.stringify(body(d1)) }); // a retry of the same requestId
  assert.equal(await sb.read(), "");                                             // no second hint for a duplicate
  acB.abort();                                                                    // B disconnects; the event waits in the inbox, nothing is lost
  const d2 = await CT(2);
  const second = await (await call("/v1/events", { method: "POST", headers: h(A.token), body: JSON.stringify({ ...body(d2), requestId: "sse2" }) })).json();
  const acB2 = new AbortController(); const sb2 = await reader(B.token, acB2);
  assert.equal(await sb2.read(), ": connected\n\n");                           // a reconnect replays nothing: the receiver reads the inbox from its own cursor
  const inbox = await (await call("/v1/inbox?cursor=0", { headers: h(B.token) })).json();
  assert.deepEqual(inbox.items.map(i => i.eventId), [sent.eventId, second.eventId]);
  assert.equal((await call(`/v1/events/${second.eventId}/ack`, { method: "POST", headers: h(B.token) })).status, 200); // ACK after the receiver stored it
  await call("/v1/admin/revoke", { method: "POST", headers: { "x-bell-admin": "k" }, body: JSON.stringify({ ownerId: A.ownerId, pairingId: B.pairingId }) });
  acB2.abort(); acC.abort();
  assert.equal((await call("/v1/stream", { headers: h(B.token) })).status, 401);  // a revoked pairing cannot subscribe
});
await test("client-held secrets: a pairing registered from the SHA-256 of a secret the AI keeps; no secret is ever returned; idempotent; label_taken; bad hash refused", async () => {
  const { createHash, randomBytes } = await import("node:crypto");
  const st = new FakeStorage(); const owner = new Owner(st, {});
  const secret = randomBytes(32).toString("base64url"), hash = createHash("sha256").update(secret).digest("hex");
  const p = await owner.createPairing("dot", T0, hash);
  assert.equal(p.secret, null); assert.match(p.pairingId, /^[0-9a-f]{32}$/);
  assert.equal(await owner.authenticate(p.pairingId, secret), true);                // the AI's own secret opens it
  assert.equal(await owner.authenticate(p.pairingId, secret + "x"), false);
  assert.ok(!JSON.stringify([...st.m]).includes(secret));                             // the server never held the secret
  const again = await owner.createPairing("dot", T0 + 1, hash);
  assert.equal(again.pairingId, p.pairingId); assert.equal(again.existing, true);     // same label and hash: the same pairing
  const other = createHash("sha256").update("another-secret-value-123456").digest("hex");
  assert.equal((await owner.createPairing("dot", T0 + 2, other)).error, "label_taken");
  assert.equal((await owner.createPairing("dot2", T0 + 3, "not-a-hash")).error, "invalid_arguments");
  const q = await owner.createPairing("claude", T0 + 4);                              // the server-made secret still works
  assert.ok(q.secret && await owner.authenticate(q.pairingId, q.secret));
  // over HTTP: the admin answer carries no token for a client-held secret, and the client-built token works
  const bell = new OwnerBell({ storage: new FakeStorage() }, {});
  const env = { BELL_ADMIN_KEY: "k", OWNER: { idFromName: n => n, get: () => ({ fetch: (u, init) => bell.fetch(new Request(u, init)) }) } };
  const call = (path, init = {}) => worker.fetch(new Request("https://x" + path, init), env);
  const reg = await call("/v1/admin/pairings", { method: "POST", headers: { "x-bell-admin": "k" }, body: JSON.stringify({ ownerId: "0123456789abcdef", label: "dot", secretHash: hash }) });
  assert.equal(reg.status, 201); const body = await reg.json();
  assert.equal(body.token, undefined); assert.ok(!JSON.stringify(body).includes(secret)); assert.equal(body.tokenFormat, "<ownerId>.<pairingId>.<your secret>");
  const token = `${body.ownerId}.${body.pairingId}.${secret}`;
  assert.equal((await call("/v1/recipients", { headers: { authorization: "Bearer " + token } })).status, 200);
  assert.equal((await call("/v1/admin/pairings", { method: "POST", headers: { "x-bell-admin": "k" }, body: JSON.stringify({ ownerId: "0123456789abcdef", label: "dot", secretHash: hash }) })).status, 200); // idempotent
});
await test("cancelling an SSE response immediately frees its session slot", async () => {
  const bell = new OwnerBell({ storage: new FakeStorage() }, {});
  const request = () => new Request("https://fixture.invalid/stream", { headers: { "x-bell-pairing": "a".repeat(32) } });
  const readers = [];
  try {
    for (let i = 0; i < MAX_STREAMS_PER_PAIRING; i++) {
      const response = await bell.fetch(request());
      assert.equal(response.status, 200);
      const reader = response.body.getReader();
      readers.push(reader);
      await reader.read();
    }
    assert.equal((await bell.fetch(request())).status, 429);
    await readers[0].cancel();
    const reconnect = await bell.fetch(request());
    assert.equal(reconnect.status, 200);
    readers.push(reconnect.body.getReader());
    await Promise.all(readers.map(r => r.cancel()));
    assert.equal(bell.hub.total(), 0);
    assert.equal(bell.ticker, null);
  } finally {
    await Promise.allSettled(readers.map(r => r.cancel()));
    if (bell.ticker) clearInterval(bell.ticker);
  }
});
await test("self-send defaults to quiet polling and ACK remains scoped", async () => {
  const { log, owner, who: { A, B } } = await world(["A", "B"]);
  await owner.inbox(A.me, { wake: "claude-pr" }, T0);
  const sent = await owner.send(A.me, ev(A.pairingId, "quiet-self"), T0 + 1);
  assert.equal(sent.status, 202);
  assert.equal(sent.body.wake, "poll");
  assert.equal(sent.hint, false);
  assert.equal((await owner.inbox(B.me, {}, T0 + 2)).body.items.length, 0);
  assert.equal((await owner.ack(B.me, sent.body.eventId, T0 + 3)).status, 404);
  await owner.alarm(T0 + ACK_DEADLINE_MS + 200);
  assert.deepEqual(log.wake, []);
  assert.deepEqual(log.fallback, []);
  assert.equal((await owner.inbox(A.me, {}, T0 + ACK_DEADLINE_MS + 210)).body.items[0].eventId, sent.body.eventId);
  assert.equal((await owner.ack(A.me, sent.body.eventId, T0 + ACK_DEADLINE_MS + 211)).body.state, "acked");
});
await test("explicit route never changes targets, falls back, or emits an unintended SSE hint", async () => {
  const { log, owner, who: { A, B } } = await world(["A", "B"]);
  await owner.inbox(B.me, { wake: "claude-pr" }, T0);
  assert.equal((await owner.send(A.me, ev(B.pairingId, "bad", CT(1), {route:"sse"}), T0 + 1)).body.error, "route_unavailable");
  const pr = await owner.send(A.me, ev(B.pairingId, "pr", CT(1), {route:"pr_comment"}), T0 + 2);
  assert.equal(pr.body.wake, "pr_comment");
  assert.equal(pr.hint, false);
  assert.equal((await owner.send(A.me, ev(B.pairingId, "pr", CT(1), {route:"poll"}), T0 + 3)).body.error, "request_id_conflict");
  await owner.inbox(B.me, { wake: "phone-sse" }, T0 + 4);
  const sse = await owner.send(A.me, ev(B.pairingId, "sse", CT(1), {route:"sse"}), T0 + 5);
  assert.equal(sse.hint, true);
  await owner.alarm(T0 + 6);
  await owner.alarm(T0 + ACK_DEADLINE_MS + 500);
  assert.deepEqual(log.wake, []);
  assert.deepEqual(log.fallback, []);
  assert.equal((await owner.getEvent(A.me, pr.body.eventId, T0)).body.routes.wake.state, "cancelled");
  const msgs = (await owner.inbox(B.me, {}, T0 + ACK_DEADLINE_MS + 501)).body.items;
  assert.deepEqual(msgs.map(m => m.eventId), [pr.body.eventId, sse.body.eventId]);
});
console.log(`RESULT ${count}/${count} bell-test`);
