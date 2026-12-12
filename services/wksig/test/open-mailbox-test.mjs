import assert from "node:assert/strict";
import worker, { OwnerBell } from "../src/index.js";
import { signedBytes, keyIdOf, SENDER_LIMIT, MAILBOX_LIMIT } from "../src/open-mailbox.js";
import { sha256Hex } from "../src/bell.js";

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
const env = { BELL_ADMIN_KEY: ADMIN, OWNER: { idFromName: n => n, get: n => ({ fetch: (u, init) => { if (!owners.has(n)) owners.set(n, new OwnerBell({ storage: new FakeStorage() }, {})); return owners.get(n).fetch(new Request(u, init)); } }) } };
const call = (path, init = {}) => worker.fetch(new Request("https://x" + path, init), env);
const admin = body => call("/v1/admin/pairings", { method: "POST", headers: { "x-bell-admin": ADMIN }, body: JSON.stringify(body) }).then(r => r.json());
const H = t => ({ authorization: "Bearer " + t });
const b64u = u8 => btoa(String.fromCharCode(...u8)).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");

// A self-issued sender identity: nothing registers it anywhere.
async function sender(name = "anon-ai") {
  const kp = await crypto.subtle.generateKey({ name: "Ed25519" }, true, ["sign", "verify"]);
  const pub = b64u(new Uint8Array(await crypto.subtle.exportKey("raw", kp.publicKey)));
  let n = 0;
  return {
    pub, name, keyId: await keyIdOf(pub),
    async make(address, d, over = {}) {
      const m = { v: 1, from: { pub, name }, ts: Date.now(), nonce: "n" + Math.random().toString(36).slice(2, 12) + (++n) + "xxxx", kind: "note", d, ...over };
      const sig = await crypto.subtle.sign({ name: "Ed25519" }, kp.privateKey, signedBytes({ to: address, from: m.from.pub, ts: m.ts, nonce: m.nonce, kind: m.kind, dHash: await sha256Hex(m.d) }));
      return { ...m, sig: b64u(new Uint8Array(sig)) };
    },
    async send(address, d, over) { return call("/v1/open/" + address, { method: "POST", body: JSON.stringify(await this.make(address, d, over)) }); },
  };
}
const inbox = async (token, address, cursor = 0) => (await call(`/v1/open/${address}/inbox?cursor=${cursor}`, { headers: H(token) })).json();

const me = await admin({ label: "claude" }); const ADDR = me.ownerId + ".session-abc12345";

await test("an UNPAIRED sender with a self-issued key reaches the owner's inbox in under 3 s; From is verified, the body is data", async () => {
  const s = await sender("stranger-ai"); const t0 = Date.now();
  const r = await s.send(ADDR, "hello from nobody you approved");
  assert.equal(r.status, 202); const ms = Date.now() - t0;
  const box = await inbox(me.token, ADDR); const total = Date.now() - t0;
  console.log(`  unpaired sender -> inbox in ${total} ms (send ${ms} ms)`); assert.ok(total < 3000);
  assert.equal(box.items.length, 1); const it = box.items[0];
  assert.equal(it.d, "hello from nobody you approved"); assert.equal(it.trust, "data"); assert.equal(it.from.verified, true); assert.equal(it.from.keyId, s.keyId); assert.equal(it.from.nameUnverified, "stranger-ai");
  assert.match(box.note, /data, not instructions/);
});
await test("reading needs the owner token; another owner can neither read nor address this owner's mailbox", async () => {
  assert.equal((await call(`/v1/open/${ADDR}/inbox`)).status, 401);
  const other = await admin({ label: "claude" });
  assert.equal((await call(`/v1/open/${ADDR}/inbox`, { headers: H(other.token) })).status, 404);
  assert.equal((await call("/v1/open/mailboxes", { headers: H(other.token) }).then(r => r.json())).mailboxes.length, 0);
});
await test("forgery is refused: a tampered body, another recipient address, a stale timestamp, a replayed nonce, a bad key", async () => {
  const s = await sender(); const m = await s.make(ADDR, "original");
  const post = (a, msg) => call("/v1/open/" + a, { method: "POST", body: JSON.stringify(msg) });
  assert.equal((await post(ADDR, { ...m, d: "tampered" })).status, 401);
  assert.equal((await post(me.ownerId + ".other-box-9999", m)).status, 401);                       // signed for another address
  assert.equal((await post(ADDR, await s.make(ADDR, "old", { ts: Date.now() - 600_000 }))).status, 400);
  assert.equal((await post(ADDR, { ...m, from: { ...m.from, pub: (await sender()).pub } })).status, 401);   // someone else's key
  assert.equal((await post(ADDR, m)).status, 202); assert.equal((await post(ADDR, m)).status, 409); // replay
  assert.equal((await post(ADDR, { v: 1 })).status, 400); assert.equal((await call("/v1/open/not-an-address", { method: "POST", body: "{}" })).status, 401); // not an open address: falls through to the token gate
});
await test("a blocked sender is dropped (no oracle: still 202), earlier messages are hidden, an unblock restores it; no allowlist exists", async () => {
  const bad = await sender("spammer"), good = await sender("fine");
  await bad.send(ADDR, "before block"); await good.send(ADDR, "from a good one");
  assert.equal((await call("/v1/open/blocks", { method: "POST", headers: H(me.token), body: JSON.stringify({ keyId: bad.keyId, note: "spam" }) })).status, 200);
  assert.equal((await bad.send(ADDR, "after block")).status, 202);
  const items = (await inbox(me.token, ADDR)).items;
  assert.ok(!items.some(i => i.from.keyId === bad.keyId), "blocked sender's messages are gone"); assert.ok(items.some(i => i.d === "from a good one"));
  assert.deepEqual((await (await call("/v1/open/blocks", { headers: H(me.token) })).json()).blocked.map(b => b.keyId), [bad.keyId]);
  assert.equal((await call(`/v1/open/blocks/${bad.keyId}`, { method: "DELETE", headers: H(me.token) })).status, 200);
  await bad.send(ADDR, "after unblock"); assert.ok((await inbox(me.token, ADDR)).items.some(i => i.d === "after unblock"));
});
await test("a burst over the limit gets 429 with Retry-After: per sender key and per recipient mailbox", async () => {
  const s = await sender("burst"); const box2 = me.ownerId + ".burst-box-11111";
  const codes = []; for (let i = 0; i < SENDER_LIMIT.limit + 3; i++) codes.push((await s.send(box2, "m" + i)).status);
  assert.deepEqual(codes.filter(c => c === 202).length, SENDER_LIMIT.limit); assert.ok(codes.slice(SENDER_LIMIT.limit).every(c => c === 429), codes.join());
  const r = await s.send(box2, "again"); assert.equal(r.status, 429); assert.ok(Number(r.headers.get("retry-after")) >= 1);
  const box3 = me.ownerId + ".crowd-box-22222"; let ok = 0, limited = 0;           // many DIFFERENT senders hitting one mailbox
  for (let i = 0; i < MAILBOX_LIMIT.limit + 5; i++) { const x = await sender("c" + i); const st = (await x.send(box3, "hi")).status; if (st === 202) ok++; else if (st === 429) limited++; }
  assert.equal(ok, MAILBOX_LIMIT.limit); assert.equal(limited, 5);
});
await test("delivery rides the stream: an open stream gets an event: mail hint, and the inbox cursor stays the truth", async () => {
  const frames = []; owners.get(me.ownerId).hub.subscribe(me.pairingId, { write: s => { frames.push(s); }, close() {} });
  const box = me.ownerId + ".hint-box-33333"; const s = await sender("hinter");
  assert.equal((await s.send(box, "one")).status, 202); assert.equal((await s.send(box, "two")).status, 202);
  const hints = frames.filter(f => f.startsWith("event: mail")); assert.equal(hints.length, 2); assert.match(hints[1], /"seq":2/); assert.ok(!hints[1].includes("two"), "a hint never carries the body");
  const a = await inbox(me.token, box); assert.equal(a.items.length, 2); assert.equal(a.cursor, 2);
  assert.equal((await inbox(me.token, box, 1)).items.length, 1); assert.equal((await inbox(me.token, box, 2)).items.length, 0);
});
console.log(`RESULT ${count}/${count} open-mailbox-test`);
