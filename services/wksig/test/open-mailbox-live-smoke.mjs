// Live proof of the open mailbox on the WkSig Worker (wrangler dev or the deployed Worker): an unpaired sender reaches an inbox in under 3 s,
// a blocked sender is dropped, a burst over the limit gets 429.
// usage: BELL_URL=http://127.0.0.1:8788 BELL_ADMIN_KEY=... node services/wksig/test/open-mailbox-live-smoke.mjs
import assert from "node:assert/strict";
import { signedBytes, keyIdOf, SENDER_LIMIT } from "../src/open-mailbox.js";
import { sha256Hex } from "../src/bell.js";
const BASE = (process.env.BELL_URL || "https://wksig.kiexpert.workers.dev").replace(/\/$/, "");
const ADMIN = process.env.BELL_ADMIN_KEY || "";
const b64u = u8 => btoa(String.fromCharCode(...u8)).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
const H = t => ({ authorization: "Bearer " + t, "content-type": "application/json" });
let n = 0; const ok = m => { n++; console.log("PASS " + m); };
for (let i = 0, waits = [1, 2, 4, 8, 15]; ; i++) { // a fresh deploy needs a moment before the Worker version that holds the admin secret serves
  const r = await fetch(BASE + "/v1/admin/revoke", { method: "POST", headers: { "x-bell-admin": ADMIN, "content-type": "application/json" }, body: JSON.stringify({ ownerId: "0".repeat(16), pairingId: "x" }) });
  if (r.status !== 401 || i >= waits.length) break; await new Promise(res => setTimeout(res, waits[i] * 1000));
}
const mk = async label => (await fetch(BASE + "/v1/admin/pairings", { method: "POST", headers: { "x-bell-admin": ADMIN, "content-type": "application/json" }, body: JSON.stringify({ label }) })).json();
async function sender(name) {
  const kp = await crypto.subtle.generateKey({ name: "Ed25519" }, true, ["sign", "verify"]);
  const pub = b64u(new Uint8Array(await crypto.subtle.exportKey("raw", kp.publicKey))); let c = 0;
  return { pub, keyId: await keyIdOf(pub), async send(address, d) {
    const m = { v: 1, from: { pub, name }, ts: Date.now(), nonce: "live" + crypto.randomUUID().replaceAll("-", "").slice(0, 20) + (++c), kind: "note", d };
    const sig = await crypto.subtle.sign({ name: "Ed25519" }, kp.privateKey, signedBytes({ to: address, from: pub, ts: m.ts, nonce: m.nonce, kind: m.kind, dHash: await sha256Hex(d) }));
    return fetch(BASE + "/v1/open/" + address, { method: "POST", body: JSON.stringify({ ...m, sig: b64u(new Uint8Array(sig)) }) });
  } };
}
const owner = await mk("open-smoke"); const ADDR = owner.ownerId + ".live-" + crypto.randomUUID().replaceAll("-", "").slice(0, 12);
const inbox = async (cursor = 0) => (await fetch(`${BASE}/v1/open/${ADDR}/inbox?cursor=${cursor}`, { headers: H(owner.token) })).json();

const s = await sender("unpaired"); const t0 = performance.now();
assert.equal((await s.send(ADDR, "hello from an unpaired sender")).status, 202);
const box = await inbox(); const ms = Math.round(performance.now() - t0);
assert.equal(box.items.length, 1); assert.equal(box.items[0].from.verified, true); assert.equal(box.items[0].trust, "data");
assert.ok(ms < 3000, "took " + ms); ok(`an unpaired sender reached the inbox in ${ms} ms (< 3000), verified From ${box.items[0].from.keyId}, body is data`);
assert.equal((await fetch(`${BASE}/v1/open/${ADDR}/inbox`)).status, 401); ok("reading the mailbox without the owner token is 401");

const bad = await sender("spammer"); await bad.send(ADDR, "before");
assert.equal((await fetch(BASE + "/v1/open/blocks", { method: "POST", headers: H(owner.token), body: JSON.stringify({ keyId: bad.keyId }) })).status, 200);
assert.equal((await bad.send(ADDR, "after block")).status, 202);
assert.ok(!(await inbox()).items.some(i => i.from.keyId === bad.keyId)); ok("a blocked sender is dropped: none of its messages is readable");

const burst = await sender("burst"); const codes = [];
for (let i = 0; i < SENDER_LIMIT.limit + 3; i++) codes.push((await burst.send(ADDR, "b" + i)).status);
assert.equal(codes.filter(c => c === 202).length, SENDER_LIMIT.limit); assert.ok(codes.slice(SENDER_LIMIT.limit).every(c => c === 429), codes.join());
ok(`a burst over the limit got 429 after ${SENDER_LIMIT.limit} accepted (${codes.join(",")})`);
console.log(`RESULT ${n}/${n} open-mailbox-live-smoke`);
