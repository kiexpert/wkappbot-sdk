import assert from "node:assert/strict";
import { handleSeatToken, signSeat, seatGate } from "../src/seat.js";

const KEY = "k".repeat(40), CLIENT = "appbot_" + "a".repeat(32);
const env = { SEAT_KEY: KEY, SEAT_CLIENT_ID: CLIENT };
let now = 1_800_000_000_000;
const store = new Map();
const storage = { get: async k => store.get(k), put: async (k, v) => void store.set(k, v), delete: async k => void store.delete(k),
  list: async ({ prefix }) => new Map([...store].filter(([k]) => k.startsWith(prefix))) };
const session = () => ({ managed: true, client_id: CLIENT, access_token: "A".repeat(64), refresh_token: "R".repeat(64),
  scope: "appbot:control", access_expires_at: now + 7200_000 });
let sess = session();
const deps = { now: () => now, gate: (s, n, t) => seatGate(storage, s, n, t), loadSession: async () => sess };
let n = 0;
const nonce = () => (++n).toString(16).padStart(16, "0");
async function call({ seat = "seat-one", stamp = String(now), nn = nonce(), sig, key = KEY, e = env } = {}) {
  sig ??= await signSeat(key, stamp, nn, seat);
  return handleSeatToken(new Request("https://x/seat/token", { method: "POST", headers: {
    "x-appbot-time": stamp, "x-appbot-nonce": nn, "x-appbot-seat": seat, "x-appbot-signature": sig } }), e, deps);
}
let count = 0;
async function test(name, fn) { await fn(); count++; console.log("PASS " + name); }
const logs = []; const origLog = console.log; 

await test("valid request mints access token only, ttl<=1h, scope fixed", async () => {
  const r = await call(); assert.equal(r.status, 200);
  const j = await r.json();
  assert.equal(j.scope, "appbot:control"); assert.equal(j.expires_in, 3600);
  assert.ok(j.access_token); assert.equal("refresh_token" in j, false);
  assert.ok(!JSON.stringify(j).includes("R".repeat(64)));
});
await test("bad signature refused", async () => {
  assert.equal((await call({ key: "z".repeat(40) })).status, 401);
  assert.equal((await call({ sig: "0".repeat(64) })).status, 401);
  assert.equal((await call({ sig: "short" })).status, 401);
});
await test("stale timestamp refused (and future)", async () => {
  assert.equal((await call({ stamp: String(now - 61_000) })).status, 401);
  assert.equal((await call({ stamp: String(now + 30_000) })).status, 401);
  assert.equal((await call({ stamp: String(now - 59_000) })).status, 200);
});
await test("replayed nonce refused", async () => {
  const nn = nonce();
  assert.equal((await call({ nn })).status, 200);
  const r = await call({ nn }); assert.equal(r.status, 401);
  assert.equal((await r.json()).error, "replayed_nonce");
});
await test("signature binds seat id", async () => {
  const nn = nonce(); const sig = await signSeat(KEY, String(now), nn, "seat-one");
  assert.equal((await call({ seat: "seat-two", nn, sig })).status, 401);
});
await test("rate limit per seat id", async () => {
  now += 120_000; // fresh minute bucket
  let last; for (let i = 0; i < 8; i++) last = await call({ seat: "seat-rate" });
  assert.equal(last.status, 429);
  assert.equal((await call({ seat: "seat-other" })).status, 200);
});
await test("revoke switch, missing config, wrong client, near-expiry", async () => {
  now += 120_000;
  assert.equal((await call({ e: { ...env, SEAT_REVOKED: "1" } })).status, 503);
  assert.equal((await call({ e: { SEAT_CLIENT_ID: CLIENT } })).status, 503);
  sess = { ...session(), client_id: "appbot_" + "b".repeat(32) };
  assert.equal((await call()).status, 503);
  sess = { ...session(), access_expires_at: now + 60_000 };
  assert.equal((await call()).status, 503);
  sess = { ...session(), access_expires_at: now + 1800_000 };
  assert.equal((await (await call()).json()).expires_in, 1800);
});
await test("unauthenticated garbage cannot consume nonce/rate state", async () => {
  const before = store.size;
  await call({ sig: "0".repeat(64) }); await call({ key: "q".repeat(40) });
  assert.equal(store.size, before);
});
console.log("RESULT seat-test: ALL PASS " + count + " checks (bad signature, stale timestamp, replayed nonce refused)");
