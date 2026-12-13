// Open-mailbox lockout (DoS) cases, driven on the OpenMailbox class with a controlled clock.
// Before the fix, 64 junk tags from strangers filled the table for good and every new tag, the owner's included, got 429.
import assert from "node:assert/strict";
import { OpenMailbox, signedBytes, MAX_MAILBOXES, RETENTION_MS } from "../src/open-mailbox.js";
import { sha256Hex } from "../src/bell.js";

class FakeStorage {
  constructor() { this.m = new Map(); }
  transaction(fn) {
    const job = (this.queue ?? Promise.resolve()).then(() => fn(this));
    this.queue = job.catch(() => {});
    return job;
  }
  async get(k) { return structuredClone(this.m.get(k)); }
  async put(k, v) { this.m.set(k, structuredClone(v)); }
  async delete(k) { this.m.delete(k); }
  async list({ prefix }) { return new Map([...this.m].filter(([k]) => k.startsWith(prefix)).sort(([a], [b]) => (a < b ? -1 : 1)).map(([k, v]) => [k, structuredClone(v)])); }
}
const b64u = u8 => btoa(String.fromCharCode(...u8)).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
const OWNER = "0123456789abcdef";
const addr = t => `${OWNER}.${t}`;
let nonceN = 0;
async function sender() {
  const kp = await crypto.subtle.generateKey({ name: "Ed25519" }, true, ["sign", "verify"]);
  const pub = b64u(new Uint8Array(await crypto.subtle.exportKey("raw", kp.publicKey)));
  return async (address, now) => {
    const m = { v: 1, from: { pub }, ts: now, nonce: "nonce-" + String(++nonceN).padStart(8, "0"), kind: "note", d: "x" };
    const sig = await crypto.subtle.sign({ name: "Ed25519" }, kp.privateKey, signedBytes({ to: address, from: pub, ts: m.ts, nonce: m.nonce, kind: m.kind, dHash: await sha256Hex(m.d) }));
    return { ...m, sig: b64u(new Uint8Array(sig)) };
  };
}
// fills the table with junk tags, each from a fresh key and a fresh minute so no rate limit hides the cap
async function fill(mb, t0, n = MAX_MAILBOXES) {
  for (let i = 0; i < n; i++) {
    const s = await sender(), now = t0 + i * 61_000;
    const r = await mb.deliver(addr("junk-" + String(i).padStart(4, "0")), await s(addr("junk-" + String(i).padStart(4, "0")), now), now);
    assert.equal(r.status, 202, `junk ${i}: ${JSON.stringify(r.body)}`);
  }
  return t0 + n * 61_000;
}
let count = 0, failed = 0;
async function test(name, fn) { try { await fn(); count++; console.log("PASS " + name); } catch (e) { failed++; console.log("FAIL " + name + " -- " + e.message); } }

await test("a full table of stranger boxes evicts the least recently used one for a new tag", async () => {
  const mb = new OpenMailbox(new FakeStorage()); const t = await fill(mb, 1_000_000_000_000);
  const s = await sender(); const r = await mb.deliver(addr("fresh-tag-01"), await s(addr("fresh-tag-01"), t), t);
  assert.equal(r.status, 202, JSON.stringify(r.body));
  const tags = Object.keys((await mb.mailboxes()).body.mailboxes.reduce((o, b) => (o[b.tag] = 1, o), {}));
  assert.equal(tags.length, MAX_MAILBOXES); assert.ok(!tags.includes("junk-0000"), "oldest junk box must be the one evicted");
});
await test("the owner can always reserve a mailbox by reading it, even when strangers filled the table", async () => {
  const mb = new OpenMailbox(new FakeStorage()); const t = await fill(mb, 1_000_000_000_000);
  const r = await mb.inbox(addr("owner-session-1"), 0, 50, t); assert.equal(r.status, 200);
  const s = await sender(); const d = await mb.deliver(addr("owner-session-1"), await s(addr("owner-session-1"), t + 1000), t + 1000);
  assert.equal(d.status, 202, JSON.stringify(d.body));
  assert.equal((await mb.inbox(addr("owner-session-1"), 0, 50, t + 2000)).body.items.length, 1);
});
await test("a claimed mailbox is never evicted by stranger churn", async () => {
  const mb = new OpenMailbox(new FakeStorage()); const t0 = 1_000_000_000_000;
  await mb.inbox(addr("owner-session-2"), 0, 50, t0);
  let t = await fill(mb, t0 + 1000, MAX_MAILBOXES - 1);
  for (let i = 0; i < 100; i++) { const s = await sender(); t += 61_000; await mb.deliver(addr("churn-" + String(i).padStart(4, "0")), await s(addr("churn-" + String(i).padStart(4, "0")), t), t); }
  assert.ok((await mb.mailboxes()).body.mailboxes.some(b => b.tag === "owner-session-2"), "claimed box must survive");
});
await test("when every box is claimed and fresh a new stranger tag is refused, never an eviction", async () => {
  const mb = new OpenMailbox(new FakeStorage()); const t0 = 1_000_000_000_000;
  for (let i = 0; i < MAX_MAILBOXES; i++) await mb.inbox(addr("claimed-" + String(i).padStart(4, "0")), 0, 50, t0 + i);
  const s = await sender(); const r = await mb.deliver(addr("stranger-tag"), await s(addr("stranger-tag"), t0 + 5000), t0 + 5000);
  assert.equal(r.status, 429); assert.equal(r.body.error, "too_many_mailboxes");
});
await test("boxes idle past RETENTION_MS are evicted first, claimed or not", async () => {
  const mb = new OpenMailbox(new FakeStorage()); const t0 = 1_000_000_000_000;
  for (let i = 0; i < MAX_MAILBOXES; i++) await mb.inbox(addr("old-claim-" + String(i).padStart(4, "0")), 0, 50, t0);
  const t = t0 + RETENTION_MS + 60_000, s = await sender();
  const r = await mb.deliver(addr("after-a-day"), await s(addr("after-a-day"), t), t);
  assert.equal(r.status, 202, JSON.stringify(r.body));
  assert.equal((await mb.mailboxes()).body.mailboxes.length, 1);
});
await test("new mailboxes per owner are rate limited whoever sends", async () => {
  const mb = new OpenMailbox(new FakeStorage()); const t = 1_000_000_000_000; const codes = [];
  for (let i = 0; i < 40; i++) { const s = await sender(); codes.push((await mb.deliver(addr("burst-" + String(i).padStart(4, "0")), await s(addr("burst-" + String(i).padStart(4, "0")), t), t)).status); }
  assert.equal(codes.filter(c => c === 202).length, 30); assert.ok(codes.slice(30).every(c => c === 429));
});
console.log(`RESULT ${count}/${count + failed} open-mailbox-dos-test`);
if (failed) process.exit(1);
