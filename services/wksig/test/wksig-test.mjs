import assert from "node:assert/strict";
import { ChannelCore, RING_SIZE, FRAME_LIMIT, IDLE_MS } from "../src/core.js";
import worker, { Channel } from "../src/index.js";

class FakeStorage {
  constructor() { this.m = new Map(); }
  async get(k) { return this.m.get(k); }
  async put(k, v) { this.m.set(k, structuredClone(v)); }
  async delete(k) { this.m.delete(k); }
  async deleteAll() { this.m.clear(); }
  async list({ prefix }) { return new Map([...this.m].filter(([k]) => k.startsWith(prefix))); }
}
let count = 0;
async function test(name, fn) { await fn(); count++; console.log("PASS " + name); }
let t = 1_800_000_000_000;
const CT = (n) => "Zm9vYmFy" + n; // base64url-style ciphertext stand-in

await test("two peers exchange a frame in under 300 ms", async () => {
  const s = new FakeStorage(), core = new ChannelCore(s);
  assert.deepEqual((await core.join("alice001", 0, t)).ring, []);
  await core.join("bobbob02", 1, t);
  const t0 = performance.now();
  const r = await core.frame("alice001", CT(1), t);
  const delivered = JSON.stringify({ t: "f", ...r.envelope }); // what the DO pushes to bob
  const ms = performance.now() - t0;
  assert.equal(JSON.parse(delivered).d, CT(1));
  assert.ok(ms < 300, "took " + ms);
});
await test("late joiner receives the ring (last 64 per peer, ordered)", async () => {
  const s = new FakeStorage(), core = new ChannelCore(s);
  for (let i = 0; i < 100; i++) { t += 1000; assert.ok((await core.frame("alice001", CT(i), t)).envelope); } // 1 s apart: under the rate limit
  t += 1000; await core.frame("bobbob02", CT("b"), t);
  const late = await core.join("carol003", 2, t);
  const alice = late.ring.filter(f => f.from === "alice001");
  assert.equal(alice.length, RING_SIZE);
  assert.equal(alice.at(-1).d, CT(99));
  assert.equal(late.ring.length, RING_SIZE + 1);
  assert.ok(late.ring.every((f, i, a) => i === 0 || a[i - 1].seq < f.seq));
});
await test("flood is refused (per peer and per channel)", async () => {
  const s = new FakeStorage(), core = new ChannelCore(s);
  let refused = 0, ok = 0;
  for (let i = 0; i < 100; i++) { const r = await core.frame("alice001", CT(i), t); r.error ? refused++ : ok++; }
  assert.equal(ok, FRAME_LIMIT.limit); assert.equal(refused, 100 - FRAME_LIMIT.limit);
  const s2 = new FakeStorage(), c2 = new ChannelCore(s2); let chRefused = 0;
  for (let p = 0; p < 8; p++) for (let i = 0; i < 30; i++) { const r = await c2.frame("peer000" + p, CT(i), t); if (r.error === "channel_rate_limited") chRefused++; }
  assert.ok(chRefused > 0);
  assert.equal((await core.frame("alice001", CT(1), t + FRAME_LIMIT.windowMs + 1)).error, undefined); // recovers next window
});
await test("storage holds ciphertext only; plaintext refused", async () => {
  const s = new FakeStorage(), core = new ChannelCore(s);
  assert.equal((await core.frame("alice001", '{"msg":"hello world"}', t)).error, "not_ciphertext");
  assert.equal((await core.frame("alice001", "hello world", t)).error, "not_ciphertext");
  await core.frame("alice001", CT(7), t);
  const dump = JSON.stringify([...s.m]);
  assert.ok(!dump.includes("hello"));
  for (const [k, v] of s.m) if (k.startsWith("ring:")) for (const f of v) assert.match(f.d, /^[A-Za-z0-9_\-+/=.]+$/);
});
await test("idle channel expires after 24 h and wipes storage", async () => {
  const s = new FakeStorage(), core = new ChannelCore(s);
  await core.frame("alice001", CT(1), t);
  assert.equal((await core.expire(t + IDLE_MS - 1)).expired, false);
  assert.equal((await core.expire(t + IDLE_MS)).expired, true);
  assert.equal(s.m.size, 0);
});
await test("limits: peers cap, bad ids, oversize frame", async () => {
  const core = new ChannelCore(new FakeStorage());
  assert.equal((await core.join("alice001", 8, t)).error, "channel_full");
  assert.equal((await core.join("A!", 0, t)).error, "bad_peer");
  assert.equal((await core.frame("alice001", "A".repeat(16385), t)).error, "frame_too_large");
});
await test("worker routing: health, bad channel/peer, per-IP limit", async () => {
  const hits = new Map();
  const env = {
    LIMITER: { idFromName: n => n, get: n => ({ fetch: async () => { const c = (hits.get(n) || 0) + 1; hits.set(n, c); return Response.json({ ok: c <= 30 }); } }) },
    CHANNEL: { idFromName: n => n, get: () => ({ fetch: async () => new Response("routed") }) }
  };
  const call = (p, ip = "1.1.1.1") => worker.fetch(new Request("https://w" + p, { headers: { "cf-connecting-ip": ip } }), env);
  assert.deepEqual(await (await call("/health")).json(), { wksig: true });
  const mailboxHealth = await call("/health/open-mailbox");
  assert.equal(mailboxHealth.headers.get("cache-control"), "no-store");
  assert.deepEqual(await mailboxHealth.json(), { openMailbox: 1, revision: null });
  env.WKSIG_RELEASE_SHA = "b".repeat(40);
  assert.deepEqual(await (await call("/health/open-mailbox")).json(), { openMailbox: 1, revision: env.WKSIG_RELEASE_SHA });
  assert.equal((await call("/c/zzz?peer=alice001")).status, 404);
  const ch = "a".repeat(32);
  assert.equal((await call(`/c/${ch}?peer=A!`)).status, 400);
  assert.equal(await (await call(`/c/${ch}?peer=alice001`)).text(), "routed");
  let last; for (let i = 0; i < 40; i++) last = await call(`/c/${ch}?peer=alice001`);
  assert.equal(last.status, 429);
  assert.equal((await call(`/c/${ch}?peer=alice001`, "2.2.2.2")).status, 200);
});
console.log("RESULT wksig selftest: ALL PASS " + count + " checks (frame<300ms, late joiner ring, flood refused, ciphertext-only storage, 24h expiry)");
