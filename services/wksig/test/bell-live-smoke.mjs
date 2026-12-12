// Live smoke of the bell on the WkSig Worker: wrangler dev or the deployed Worker.
// usage: BELL_URL=http://127.0.0.1:8788 BELL_ADMIN_KEY=... node services/wksig/test/bell-live-smoke.mjs
import assert from "node:assert/strict";
const BASE = (process.env.BELL_URL || "https://wksig.kiexpert.workers.dev").replace(/\/$/, "");
const ADMIN = process.env.BELL_ADMIN_KEY || "";
let n = 0;
const ok = (name, extra = "") => { n++; console.log(`PASS ${name} ${extra}`.trim()); };
const h = t => ({ authorization: "Bearer " + t, "content-type": "application/json" });
// A fresh deploy needs a moment before the Worker version that holds a just-uploaded secret serves: poll the first admin call until it stops answering 401.
{
  const waits = [1, 2, 4, 8, 15]; let waited = 0;
  for (let i = 0; ; i++) {
    const r = await fetch(BASE + "/v1/admin/revoke", { method: "POST", headers: { "x-bell-admin": ADMIN, "content-type": "application/json" }, body: JSON.stringify({ ownerId: "0".repeat(16), pairingId: "none" }) }); // creates nothing: 401 = key not live yet, 404 = live
    if (r.status !== 401 || i >= waits.length) { console.log(`PASS the admin key is live on the Worker (first answer ${r.status} after ${waited} s of waiting)`); break; }
    await new Promise(r2 => setTimeout(r2, waits[i] * 1000)); waited += waits[i];
  }
}
const mk = async (label, ownerId) => { const r = await fetch(BASE + "/v1/admin/pairings", { method: "POST", headers: { "x-bell-admin": ADMIN, "content-type": "application/json" }, body: JSON.stringify({ label, ownerId }) }); assert.equal(r.status, 201, "create pairing " + r.status); return r.json(); };
const mcp = async (token, name, args) => {
  const r = await fetch(BASE + "/mcp", { method: "POST", headers: h(token), body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/call", params: { name, arguments: args } }) });
  assert.equal(r.status, 200); const j = await r.json(); return { isError: j.result.isError, body: JSON.parse(j.result.content[0].text) };
};
const ev = (to, requestId, d) => ({ version: 1, requestId, to: { pairingId: to }, kind: "task.completed", message: { d }, expiresInSeconds: 3600 });
import { seal } from "../src/bell-envelope.js";
const KEY = crypto.getRandomValues(new Uint8Array(32)); // a throwaway key for this run
let seq = 0; const CTn = async (to = "1".repeat(32)) => seal({ key: KEY, toId: to, fromId: "2".repeat(32), kind: "task.completed", text: "live " + (++seq) });
const CT = await CTn();

assert.equal((await (await fetch(BASE + "/health")).json()).wksig, true); ok("health");
assert.equal((await fetch(BASE + "/v1/admin/pairings", { method: "POST", headers: { "x-bell-admin": "wrong" }, body: "{}" })).status, 401); ok("pairing creation needs the admin key");
assert.equal((await fetch(BASE + "/v1/recipients")).status, 401); ok("/v1 without a token is 401");
const A = await mk("A"), B = await mk("B", A.ownerId), C = await mk("C"); // C belongs to ANOTHER owner
const tg = await fetch(BASE + "/v1/admin/targets", { method: "POST", headers: { "x-bell-admin": ADMIN, "content-type": "application/json" }, body: JSON.stringify({ ownerId: A.ownerId, id: "phone-sse", kind: "sse" }) }); assert.equal(tg.status, 200); ok("the owner registers a wake target");
const rec0 = await (await fetch(BASE + "/v1/recipients", { headers: h(A.token) })).json();
assert.deepEqual(rec0.recipients.map(x => [x.name, x.state, x.registered]), [["B", "paired_offline", true]]); ok("recipients: B is registered but paired_offline; the other owner's C is invisible");
assert.equal((await fetch(BASE + "/v1/inbox?wake=" + encodeURIComponent("https://example.invalid/sse/b"), { headers: h(B.token) })).status, 400); ok("a wake URL is refused; only a registered target id is accepted");
const first = await (await fetch(BASE + "/v1/inbox?wake=phone-sse", { headers: h(B.token) })).json();
assert.equal(first.registered, true);
const rec1 = await (await fetch(BASE + "/v1/recipients", { headers: h(A.token) })).json();
assert.equal(rec1.recipients[0].state, "ready"); assert.equal(rec1.recipients[0].wake, "sse"); ok("the first inbox call registers B: ready, wake sse");

const t0 = performance.now();
const sent = await fetch(BASE + "/v1/events", { method: "POST", headers: h(A.token), body: JSON.stringify(ev(B.pairingId, "live1", CT)) });
assert.equal(sent.status, 202); const { eventId } = await sent.json(); ok("POST /v1/events answers 202 with an eventId");
const inbox = await (await fetch(BASE + "/v1/inbox", { headers: h(B.token) })).json();
assert.equal(inbox.items.length, 1); assert.equal(inbox.items[0].d, CT); assert.equal(inbox.items[0].from, "A"); ok("B fetches the ciphertext; the sender label comes from the token");
let st = await (await fetch(BASE + "/v1/events/" + eventId, { headers: h(A.token) })).json();
assert.notEqual(st.state, "acked"); assert.ok(st.evidence.receive); assert.equal(st.evidence.ack, null); ok("fetching is not an ACK: receive evidence yes, ack evidence no");
const ack = await fetch(BASE + `/v1/events/${eventId}/ack`, { method: "POST", headers: h(B.token) }); assert.equal(ack.status, 200);
const msAB = Math.round(performance.now() - t0);
st = await (await fetch(BASE + "/v1/events/" + eventId, { headers: h(A.token) })).json();
assert.equal(st.state, "acked"); ok("B ACKs, A sees acked", `send-to-ack ${msAB} ms (A to B)`);
// and back: B to A
const t1 = performance.now();
await fetch(BASE + "/v1/inbox", { headers: h(A.token) });
const backD = await CTn(); const back = await fetch(BASE + "/v1/events", { method: "POST", headers: h(B.token), body: JSON.stringify(ev(A.pairingId, "live2", backD)) }); const back1 = await back.json();
const aIn = await (await fetch(BASE + "/v1/inbox", { headers: h(A.token) })).json(); assert.equal(aIn.items[0].d, backD);
await fetch(BASE + `/v1/events/${back1.eventId}/ack`, { method: "POST", headers: h(A.token) });
ok("B to A round trip", `send-to-ack ${Math.round(performance.now() - t1)} ms (B to A)`);
// duplicates, conflicts, plaintext, isolation
const dup = await (await fetch(BASE + "/v1/events", { method: "POST", headers: h(A.token), body: JSON.stringify(ev(B.pairingId, "live1", CT)) })).json();
assert.equal(dup.eventId, eventId); assert.equal(dup.duplicate, true); ok("duplicate requestId returns the same eventId");
assert.equal((await fetch(BASE + "/v1/events", { method: "POST", headers: h(A.token), body: JSON.stringify(ev(B.pairingId, "live1", await CTn())) })).status, 409); ok("same requestId with another body is a 409 conflict");
assert.equal((await fetch(BASE + "/v1/events", { method: "POST", headers: h(A.token), body: JSON.stringify(ev(B.pairingId, "live3", "plain text")) })).status, 400); ok("plaintext is refused");
assert.equal((await fetch(BASE + "/v1/events", { method: "POST", headers: h(C.token), body: JSON.stringify(ev(B.pairingId, "x1", CT)) })).status, 404); ok("another owner's pairing cannot address B (unknown recipient)");
assert.equal((await fetch(BASE + "/v1/events/" + eventId, { headers: h(C.token) })).status, 404); ok("another owner cannot read the event");
assert.equal((await fetch(BASE + `/v1/events/${eventId}/ack`, { method: "POST", headers: h(C.token) })).status, 404); ok("another owner cannot ACK it");
assert.equal((await fetch(BASE + "/v1/events/" + eventId, { headers: h(B.token) })).status, 404); ok("the recipient is not the sender: status is 404");
// the MCP wrappers
assert.equal((await mcp(A.token, "notify_recipients", {})).body.recipients.length, 1); ok("MCP notify_recipients");
const m = await mcp(A.token, "notify_send", { recipientId: B.pairingId, text: await CTn(), requestId: "live4" }); assert.equal(m.body.state, "accepted"); ok("MCP notify_send");
const mi = await mcp(B.token, "notify_receive", { cursor: 1 }); assert.equal(mi.body.items.length, 1); ok("MCP notify_receive with a cursor");
assert.equal((await mcp(B.token, "notify_ack", { eventId: m.body.eventId })).body.state, "acked"); ok("MCP notify_ack");
assert.equal((await mcp(A.token, "notify_status", { eventId: m.body.eventId })).body.state, "acked"); ok("MCP notify_status");
// SSE hints: B's stream gets exactly one inbox_hint with the eventId; the other owner's stream gets nothing
const openStream = async (token) => {
  const ac = new AbortController(); const r = await fetch(BASE + "/v1/stream", { headers: h(token), signal: ac.signal });
  assert.equal(r.status, 200); assert.equal(r.headers.get("content-type"), "text/event-stream");
  const rd = r.body.getReader(), dec = new TextDecoder(); let buf = ""; let pend = null;
  const pump = () => (pend ||= rd.read().then(x => { pend = null; if (x.value) buf += dec.decode(x.value); return x; }, () => { pend = null; return { done: true }; }));
  return { ac, waitFor: async (re, ms = 3000) => { const end = Date.now() + ms; while (Date.now() < end && !re.test(buf)) await Promise.race([pump(), new Promise(r2 => setTimeout(r2, 50))]); return buf; }, take: () => { const o = buf; buf = ""; return o; } };
};
assert.equal((await fetch(BASE + "/v1/stream?token=" + encodeURIComponent(B.token))).status, 401); ok("a token in the URL is not accepted for the stream");
const sB = await openStream(B.token), sC = await openStream(C.token);
await sB.waitFor(/: connected/); sB.take(); await sC.waitFor(/: connected/); sC.take();
const t2 = performance.now();
const hinted = await (await fetch(BASE + "/v1/events", { method: "POST", headers: h(A.token), body: JSON.stringify(ev(B.pairingId, "live-sse", await CTn())) })).json();
const frame = await sB.waitFor(/inbox_hint/);
assert.equal(frame, `event: bell\ndata: ${JSON.stringify({ v: 1, type: "inbox_hint", eventId: hinted.eventId })}\n\n`); ok("SSE: B gets exactly one inbox_hint with the eventId", `send-to-hint ${Math.round(performance.now() - t2)} ms`);
await new Promise(r2 => setTimeout(r2, 300)); assert.equal(sC.take(), ""); ok("SSE: another owner's stream sees nothing");
sB.ac.abort(); sC.ac.abort();
// revoke
const rv = await fetch(BASE + "/v1/admin/revoke", { method: "POST", headers: { "x-bell-admin": ADMIN, "content-type": "application/json" }, body: JSON.stringify({ ownerId: B.ownerId, pairingId: B.pairingId }) }); assert.equal(rv.status, 200);
assert.equal((await fetch(BASE + "/v1/inbox", { headers: h(B.token) })).status, 401); ok("a revoked pairing's token stops working");
console.log(`RESULT ${n}/${n} bell-live-smoke ${BASE.startsWith("http://127") ? "(wrangler dev)" : "(deployed)"}`);
