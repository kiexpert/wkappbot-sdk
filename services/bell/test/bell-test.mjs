import assert from "node:assert/strict";
import { Mailbox, Directory, callTool, TOOLS, parseToken, newPairing, RETENTION_MS, LEASE_MS, MAX_PENDING } from "../src/core.js";

class FakeStorage {
  constructor() { this.m = new Map(); }
  async get(k) { return this.m.get(k); }
  async put(k, v) { this.m.set(k, structuredClone(v)); }
  async delete(k) { this.m.delete(k); }
  async list({ prefix }) { return new Map([...this.m].filter(([k]) => k.startsWith(prefix)).sort(([a], [b]) => (a < b ? -1 : 1))); }
}
let count = 0;
async function test(name, fn) { await fn(); count++; console.log("PASS " + name); }
const T0 = 1_800_000_000_000;
const CT = n => "Zm9vYmFy" + n; // base64url-style ciphertext stand-in

// A world of pairings: id -> Mailbox, each with its token secret, all registered in one owner's Directory.
async function world(labels) {
  const boxes = new Map(), who = {}, dir = new Directory(new FakeStorage());
  for (const label of labels) {
    const p = newPairing();
    const b = new Mailbox(new FakeStorage());
    await b.init(label, p.secret, T0);
    await dir.register(p.pairingId, label, T0);
    boxes.set(p.pairingId, b);
    who[label] = { id: p.pairingId, secret: p.secret, me: { pairingId: p.pairingId } };
  }
  const box = id => boxes.get(id) ?? new Mailbox(new FakeStorage()); // an unknown id gets an empty mailbox (no meta)
  const call = (from, name, args, now = T0) => callTool(name, args, from.me, box, now, dir);
  const listen = (who2, now = T0, args = {}) => call(who2, "notify_receive", args, now); // the first receive registers the session as ready
  return { who, box, dir, call, listen };
}
const parse = r => r.body;

await test("two pairings: A to B and B to A, receive, ack, status", async () => {
  const { who: { A, B }, call } = await world(["A", "B"]);
  const s1 = parse(await call(A, "notify_send", { recipientId: B.id, text: CT(1), requestId: "r1" }));
  assert.equal(s1.state, "queued"); assert.equal(s1.wake, "paired_offline");
  const s2 = parse(await call(B, "notify_send", { recipientId: A.id, text: CT(2), requestId: "r1" }));
  assert.equal(s2.state, "queued");
  const got = parse(await call(B, "notify_receive", {}));
  assert.equal(got.messages.length, 1); assert.equal(got.messages[0].text, CT(1)); assert.equal(got.messages[0].from, "A");
  assert.equal(parse(await call(A, "notify_status", { messageId: s1.messageId })).state, "queued");
  assert.equal(parse(await call(B, "notify_ack", { messageId: s1.messageId })).state, "delivered");
  assert.equal(parse(await call(B, "notify_ack", { messageId: s1.messageId })).state, "delivered"); // idempotent
  assert.equal(parse(await call(A, "notify_status", { messageId: s1.messageId })).state, "delivered");
  assert.equal(parse(await call(B, "notify_receive", {})).messages.length, 0);
  assert.equal(parse(await call(A, "notify_receive", {})).messages[0].text, CT(2));
});
await test("registration by the call itself: a fresh token's first notify_receive makes it ready to a second pairing; the lease lapses to paired_offline", async () => {
  const { who: { A, B }, call, listen } = await world(["A", "B"]);
  let r = parse(await call(A, "notify_recipients", {}));
  assert.deepEqual(r.recipients.map(x => [x.name, x.state]), [["B", "paired_offline"]]); // known but never listened
  const first = parse(await listen(B, T0 + 1000));
  assert.equal(first.registered, true);
  r = parse(await call(A, "notify_recipients", {}, T0 + 2000));
  assert.deepEqual(r.recipients.map(x => [x.recipientId, x.name, x.state, x.canReceive, x.wake]), [[B.id, "B", "ready", true, "poll"]]);
  r = parse(await call(A, "notify_recipients", {}, T0 + 1000 + LEASE_MS - 1));
  assert.equal(r.recipients[0].state, "ready"); // still inside the lease
  r = parse(await call(A, "notify_recipients", {}, T0 + 1000 + LEASE_MS + 1));
  assert.equal(r.recipients[0].state, "paired_offline"); assert.equal(r.recipients[0].wake, "paired_offline");
  parse(await listen(B, T0 + 100_000)); // every call renews the lease
  assert.equal(parse(await call(A, "notify_recipients", {}, T0 + 101_000)).recipients[0].state, "ready");
  assert.equal(parse(await call(B, "notify_recipients", {}, T0 + 101_000)).recipients[0].state, "paired_offline"); // A never listened; and B does not list itself
});
await test("wake hint: an optional wake argument is recorded and shown as its kind, bad values are refused", async () => {
  const { who: { A, B }, call, listen } = await world(["A", "B"]);
  await listen(B, T0, { wake: "https://github.com/example/wake/pull/7" });
  let r = parse(await call(A, "notify_recipients", {}, T0 + 1)).recipients[0];
  assert.equal(r.wake, "pr_comment");
  assert.equal(parse(await call(A, "notify_send", { recipientId: B.id, text: CT(1), requestId: "w1" }, T0 + 2)).wake, "pr_comment");
  await listen(B, T0 + 3, { wake: "https://bell.example/sse/b" });
  assert.equal(parse(await call(A, "notify_recipients", {}, T0 + 4)).recipients[0].wake, "sse");
  await listen(B, T0 + 5); // no wake argument keeps the recorded one
  assert.equal(parse(await call(A, "notify_recipients", {}, T0 + 6)).recipients[0].wake, "sse");
  const bad = await listen(B, T0 + 7, { wake: "has spaces and {braces}" });
  assert.equal(bad.body.error, "invalid_arguments");
});
await test("isolation: no cross fetch, ack or status; an unknown id looks the same for every sender", async () => {
  const { who: { A, B, C }, call } = await world(["A", "B", "C"]);
  const s = parse(await call(A, "notify_send", { recipientId: B.id, text: CT(1), requestId: "x" }));
  const unknown = await call(C, "notify_send", { recipientId: "0".repeat(32), text: CT(1), requestId: "x" });
  assert.equal(unknown.body.error, "unknown_recipient");
  assert.equal(parse(await call(C, "notify_receive", {})).messages.length, 0);          // C sees none of B's mail
  assert.equal((await call(C, "notify_ack", { messageId: s.messageId })).body.error, "not_found");
  assert.equal((await call(C, "notify_status", { messageId: s.messageId })).body.error, "not_found");
  assert.equal((await call(B, "notify_status", { messageId: s.messageId })).body.error, "not_found"); // the recipient is not the sender
  assert.equal(parse(await call(B, "notify_receive", {})).messages.length, 1);
  assert.equal((await call(A, "notify_send", { recipientId: A.id, text: CT(1), requestId: "self" })).body.error, "invalid_arguments");
});
await test("retry safety: same requestId and text returns the same message, a different text is request_id_reused", async () => {
  const { who: { A, B }, call } = await world(["A", "B"]);
  const a = parse(await call(A, "notify_send", { recipientId: B.id, text: CT(1), requestId: "same" }));
  const b = parse(await call(A, "notify_send", { recipientId: B.id, text: CT(1), requestId: "same" }));
  assert.equal(a.messageId, b.messageId); assert.equal(b.duplicate, true);
  assert.equal((await call(A, "notify_send", { recipientId: B.id, text: CT(2), requestId: "same" })).body.error, "request_id_reused");
  assert.equal(parse(await call(B, "notify_receive", {})).messages.length, 1);
});
await test("plaintext and oversized bodies are refused; only ciphertext-charset text passes", async () => {
  const { who: { A, B }, call } = await world(["A", "B"]);
  assert.equal((await call(A, "notify_send", { recipientId: B.id, text: "hello world", requestId: "p1" })).body.error, "not_ciphertext");
  assert.equal((await call(A, "notify_send", { recipientId: B.id, text: '{"a":1}', requestId: "p2" })).body.error, "not_ciphertext");
  assert.equal((await call(A, "notify_send", { recipientId: B.id, text: "A".repeat(16385), requestId: "p3" })).body.error, "message_too_large");
  assert.equal((await call(A, "notify_send", { recipientId: B.id, text: "A".repeat(16384), requestId: "p4" })).isError, undefined);
  assert.equal((await call(A, "notify_send", { recipientId: B.id, text: CT(1), requestId: "bad id" })).body.error, "invalid_arguments");
});
await test("retention: a message older than 24 h is gone, the pending cap and the send rate limit hold", async () => {
  const { who: { A, B }, call } = await world(["A", "B"]);
  const s = parse(await call(A, "notify_send", { recipientId: B.id, text: CT(1), requestId: "old" }));
  assert.equal(parse(await call(B, "notify_receive", {}, T0 + RETENTION_MS - 1)).messages.length, 1);
  assert.equal(parse(await call(B, "notify_receive", {}, T0 + RETENTION_MS + 1)).messages.length, 0);
  assert.equal((await call(A, "notify_status", { messageId: s.messageId }, T0 + RETENTION_MS + 1)).body.error, "not_found");
  let full = null;
  for (let i = 0; i < MAX_PENDING + 1; i++) {
    const now = T0 + RETENTION_MS + 10 + i * 61_000; // one minute apart: the rate limit does not interfere
    const r = await call(A, "notify_send", { recipientId: B.id, text: CT(i), requestId: "q" + i }, now);
    if (r.isError) full = r.body.error;
  }
  assert.equal(full, "recipient_full");
  let limited = null;
  for (let i = 0; i < 40; i++) { const r = await call(A, "notify_send", { recipientId: B.id, text: CT(i), requestId: "z" + i }, T0 + 10 * RETENTION_MS); if (r.isError) { limited = r.body.error; break; } }
  assert.ok(limited === "rate_limited" || limited === "recipient_full");
});
await test("revoking a pairing removes it from the directory; tokens parse strictly and compare by hash", async () => {
  const { who: { A, B }, box, dir, call } = await world(["A", "B"]);
  await dir.remove(B.id);
  assert.equal((await call(A, "notify_send", { recipientId: B.id, text: CT(1), requestId: "r" })).body.error, "unknown_recipient");
  assert.deepEqual(parse(await call(A, "notify_recipients", {})).recipients, []);
  assert.equal(await box(B.id).authenticate(B.secret), true);
  assert.equal(await box(B.id).authenticate(B.secret + "x"), false);
  assert.equal(parseToken(`Bearer ${B.id}.${B.secret}`).pairingId, B.id);
  assert.equal(parseToken("Bearer nope"), null);
  assert.equal(parseToken(`Bearer ${B.id}`), null);
});
await test("ring: wksig-shaped frames, ETag is the newest seq, acked frames drop out", async () => {
  const { who: { A, B }, box, call } = await world(["A", "B"]);
  const a = parse(await call(A, "notify_send", { recipientId: B.id, text: CT(1), requestId: "1" }));
  await call(A, "notify_send", { recipientId: B.id, text: CT(2), requestId: "2" });
  const r = await box(B.id).ring(T0);
  assert.equal(r.ring.t, "ring"); assert.deepEqual(r.ring.frames.map(f => f.seq), [1, 2]); assert.equal(r.etag, '"2"');
  assert.deepEqual(Object.keys(r.ring.frames[0]).sort(), ["d", "from", "seq"]);
  await call(B, "notify_ack", { messageId: a.messageId });
  assert.deepEqual((await box(B.id).ring(T0)).ring.frames.map(f => f.seq), [2]);
});
await test("tools/list names exactly the five tools", async () => {
  assert.deepEqual(TOOLS.map(t => t.name), ["notify_recipients", "notify_send", "notify_receive", "notify_ack", "notify_status"]);
});
console.log(`RESULT ${count}/${count} bell-test`);
