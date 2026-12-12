import assert from "node:assert/strict";
import { Owner } from "../src/bell.js";

class Counting {
  constructor() { this.m = new Map(); this.gets = 0; this.lists = 0; this.puts = 0; }
  async get(k) { this.gets++; return structuredClone(this.m.get(k)); }
  async put(k, v) { this.puts++; this.m.set(k, structuredClone(v)); }
  async delete(k) { this.m.delete(k); }
  async list({ prefix }) { this.lists++; return new Map([...this.m].filter(([k]) => k.startsWith(prefix)).map(([k, v]) => [k, structuredClone(v)])); }
  async setAlarm() {}
  reset() { this.gets = this.lists = this.puts = 0; }
}
let count = 0;
async function test(name, fn) { await fn(); count++; console.log("PASS " + name); }
const T0 = 1_800_000_000_000, H = n => n.toString(16).padStart(64, "0");

await test("registration is O(1): 512 client-held pairings, no p: scan after the first, flat storage ops per registration", async () => {
  const st = new Counting(), o = new Owner(st, { setAlarm: async () => {} });
  let worst = 0, scans = 0;
  for (let i = 0; i < 512; i++) {
    st.reset();
    const r = await o.createPairing("ai-" + i, T0, H(i + 1));
    assert.ok(r.pairingId && r.existing !== true);
    worst = Math.max(worst, st.gets + st.puts); if (i > 0) scans += st.lists;
  }
  console.log(`  512 registrations: worst ${worst} storage ops per registration, ${scans} list scans after the first`);
  assert.equal(scans, 0); assert.ok(worst <= 8, "ops " + worst);
});
await test("semantics are unchanged: idempotent, label_taken, a revoked label is free again, a generated-secret pairing owns its label", async () => {
  const st = new Counting(), o = new Owner(st, { setAlarm: async () => {} });
  const a = await o.createPairing("claude", T0, H(1));
  assert.deepEqual(await o.createPairing("claude", T0, H(1)), { pairingId: a.pairingId, secret: null, existing: true });
  assert.equal((await o.createPairing("claude", T0, H(2))).error, "label_taken");
  await o.revoke(a.pairingId, T0);
  const b = await o.createPairing("claude", T0, H(2)); assert.ok(b.pairingId && b.pairingId !== a.pairingId);
  const g = await o.createPairing("gen", T0); assert.ok(g.secret);
  assert.equal((await o.createPairing("gen", T0, H(3))).error, "label_taken");
});
await test("pairings created before the index existed are found once by the backfill, then never scanned again", async () => {
  const st = new Counting();
  for (let i = 0; i < 20; i++) await st.put("p:" + String(i).padStart(32, "0"), { pairingId: String(i).padStart(32, "0"), label: "old-" + i, tokenHash: H(i + 1), revoked: false, scopes: [] });
  const o = new Owner(st, { setAlarm: async () => {} });
  assert.equal((await o.createPairing("old-5", T0, H(6))).existing, true);
  assert.equal((await o.createPairing("old-5", T0, H(99))).error, "label_taken");
  st.reset(); await o.createPairing("fresh", T0, H(77)); assert.equal(st.lists, 0);
});
console.log(`RESULT ${count}/${count} label-index-test`);
