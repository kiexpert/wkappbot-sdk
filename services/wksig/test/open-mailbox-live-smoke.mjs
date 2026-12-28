// Live proof of the open mailbox on the WkSig Worker (wrangler dev or the deployed Worker): an unpaired sender reaches an inbox in under 3 s,
// a blocked sender is dropped, a burst over the limit gets 429.
// usage: BELL_URL=http://127.0.0.1:8788 BELL_ADMIN_KEY=... node services/wksig/test/open-mailbox-live-smoke.mjs
import assert from "node:assert/strict";
import { signedBytes, keyIdOf, SENDER_LIMIT } from "../src/open-mailbox.js";
import { sha256Hex } from "../src/bell.js";
const BASE = (process.env.BELL_URL || "https://wksig.kiexpert.workers.dev").replace(/\/$/, "");
const ADMIN = process.env.BELL_ADMIN_KEY || "";
const EXPECTED_REVISION = process.env.WKSIG_EXPECT_SHA || "";
assert.ok(ADMIN, "open mailbox smoke requires the test pairing admin credential");
assert.ok(!EXPECTED_REVISION || /^[a-f0-9]{40}$/.test(EXPECTED_REVISION), "invalid expected release SHA");
const request = (path, options = {}) =>
  fetch(BASE + path, { ...options, redirect: "error", signal: AbortSignal.timeout(5000) });
const wait = ms => new Promise(resolve => setTimeout(resolve, ms));
const json = async r => r.json().catch(() => null);
function reason(body) {
  const accepted = ["unauthorized", "bad_signature", "invalid_arguments", "invalid_address",
    "bell_not_configured", "not_found", "rate_limited", "stale_timestamp"];
  return accepted.includes(body?.error) ? body.error : "unrecognized_response";
}
let ready = false;
for (let i = 0; i < 7; i++) {
  const r = await request("/health/open-mailbox").catch(() => null);
  const h = r?.ok ? await json(r) : null;
  if (h?.openMailbox === 1 && (!EXPECTED_REVISION || h.revision === EXPECTED_REVISION)) { ready = true; break; }
  if (i < 6) await wait(1000 * Math.min(5, i + 1));
}
assert.ok(ready, "open mailbox capability or expected Worker revision is not live");
const b64u = u8 => btoa(String.fromCharCode(...u8)).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
const H = t => ({ authorization: "Bearer " + t, "content-type": "application/json" });
let n = 0; const ok = m => { n++; console.log("PASS " + m); };
async function createSmokeOwner() {
  // Read-only credential readiness probe, then create exactly one isolated smoke-test pairing.
  const admin = { "x-bell-admin": ADMIN, "content-type": "application/json" };
  for (let i = 0; ; i++) {
    const r = await request("/v1/admin/sessions", { headers: admin });
    if (r.status === 400 && (await json(r))?.error === "invalid_arguments") break;
    if (r.status !== 401 || i >= 5) throw new Error(`open mailbox admin readiness failed: HTTP ${r.status}`);
    await wait(1000 * Math.min(5, i + 1));
  }
  const r = await request("/v1/admin/pairings", {
    method: "POST", headers: admin, body: JSON.stringify({ label: "open-smoke" }),
  });
  const row = await json(r);
  assert.equal(r.status, 201, `creating isolated smoke pairing: ${reason(row)}`);
  assert.ok(/^[a-f0-9]{16}$/.test(row?.ownerId || "") && row?.token?.startsWith(row.ownerId + "."),
    "isolated smoke pairing did not return a valid owner and credential");
  return row;
}
async function sender(name) {
  const kp = await crypto.subtle.generateKey({ name: "Ed25519" }, true, ["sign", "verify"]);
  const pub = b64u(new Uint8Array(await crypto.subtle.exportKey("raw", kp.publicKey))); let c = 0;
  return { pub, keyId: await keyIdOf(pub), async send(address, d) {
    const m = { v: 1, from: { pub, name }, ts: Date.now(), nonce: "live" + crypto.randomUUID().replaceAll("-", "").slice(0, 20) + (++c), kind: "note", d };
    const sig = await crypto.subtle.sign({ name: "Ed25519" }, kp.privateKey, signedBytes({ to: address, from: pub, ts: m.ts, nonce: m.nonce, kind: m.kind, dHash: await sha256Hex(d) }));
    return request("/v1/open/" + address, { method: "POST", body: JSON.stringify({ ...m, sig: b64u(new Uint8Array(sig)) }) });
  } };
}
const owner = await createSmokeOwner(); const ADDR = owner.ownerId + ".live-" + crypto.randomUUID().replaceAll("-", "").slice(0, 12);
const inbox = async (cursor = 0) => {
  const r = await request(`/v1/open/${ADDR}/inbox?cursor=${cursor}`, { headers: H(owner.token) });
  const row = await json(r);
  assert.equal(r.status, 200, `reading isolated smoke inbox: ${reason(row)}`);
  return row;
};

const s = await sender("unpaired"); const t0 = performance.now();
const first = await s.send(ADDR, "hello from an unpaired sender");
if (first.status !== 202) throw new Error(`sending signed unpaired smoke message: HTTP ${first.status} (${reason(await json(first))})`);
const box = await inbox(); const ms = Math.round(performance.now() - t0);
assert.equal(box.items.length, 1); assert.equal(box.items[0].from.verified, true); assert.equal(box.items[0].trust, "data");
assert.ok(ms < 3000, "took " + ms); ok(`an unpaired sender reached the inbox in ${ms} ms (< 3000), verified From ${box.items[0].from.keyId}, body is data`);
assert.equal((await request(`/v1/open/${ADDR}/inbox`)).status, 401); ok("reading the mailbox without the owner token is 401");

const bad = await sender("spammer"); await bad.send(ADDR, "before");
assert.equal((await request("/v1/open/blocks", { method: "POST", headers: H(owner.token), body: JSON.stringify({ keyId: bad.keyId }) })).status, 200);
assert.equal((await bad.send(ADDR, "after block")).status, 202);
assert.ok(!(await inbox()).items.some(i => i.from.keyId === bad.keyId)); ok("a blocked sender is dropped: none of its messages is readable");

const burst = await sender("burst"); const codes = [];
for (let i = 0; i < SENDER_LIMIT.limit + 3; i++) codes.push((await burst.send(ADDR, "b" + i)).status);
assert.equal(codes.filter(c => c === 202).length, SENDER_LIMIT.limit); assert.ok(codes.slice(SENDER_LIMIT.limit).every(c => c === 429), codes.join());
ok(`a burst over the limit got 429 after ${SENDER_LIMIT.limit} accepted (${codes.join(",")})`);
console.log(`RESULT ${n}/${n} open-mailbox-live-smoke`);
