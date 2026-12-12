// Live smoke of the bell against `wrangler dev` or the deployed Worker.
// usage: BELL_URL=http://127.0.0.1:8787 BELL_ADMIN_KEY=... node services/bell/test/live-smoke.mjs
import assert from "node:assert/strict";
const BASE = (process.env.BELL_URL || "https://wkappbot-bell.kiexpert.workers.dev").replace(/\/$/, "");
const ADMIN = process.env.BELL_ADMIN_KEY || "";
let n = 0;
const ok = (name, extra = "") => { n++; console.log(`PASS ${name} ${extra}`.trim()); };
const post = (path, body, headers = {}) => fetch(BASE + path, { method: "POST", headers: { "content-type": "application/json", ...headers }, body: JSON.stringify(body) });
const rpc = async (token, name, args) => {
  const r = await post("/mcp", { jsonrpc: "2.0", id: 1, method: "tools/call", params: { name, arguments: args } }, { authorization: "Bearer " + token });
  assert.equal(r.status, 200, name + " http " + r.status);
  const j = await r.json();
  return { isError: j.result.isError, body: JSON.parse(j.result.content[0].text) };
};
const mk = async label => { const r = await post("/pairings", { label }, { "x-bell-admin": ADMIN }); assert.equal(r.status, 201, "create pairing " + r.status); return r.json(); };

const health = await (await fetch(BASE + "/health")).json();
assert.equal(health.wkappbot_bell, true); ok("health");
assert.equal((await post("/pairings", { label: "x" }, { "x-bell-admin": "wrong" })).status, 401); ok("pairing creation needs the admin key");
assert.equal((await post("/mcp", { jsonrpc: "2.0", id: 1, method: "tools/list" })).status, 401); ok("mcp without a token is 401");
const [A, B, C] = [await mk("A"), await mk("B"), await mk("C")];
const list = await post("/mcp", { jsonrpc: "2.0", id: 2, method: "tools/list" }, { authorization: "Bearer " + A.token });
assert.equal((await list.json()).result.tools.length, 5); ok("tools/list has 5 tools");
const CT = "Zm9vYmFy" + Date.now().toString(36);
const before = (await rpc(A.token, "notify_recipients", {})).body.recipients.find(x => x.recipientId === B.pairingId);
assert.equal(before.state, "paired_offline"); ok("a fresh pairing that never listened is paired_offline");
const reg = (await rpc(B.token, "notify_receive", { wake: "https://example.invalid/sse/b" })).body;
assert.equal(reg.registered, true);
const after = (await rpc(A.token, "notify_recipients", {})).body.recipients.find(x => x.recipientId === B.pairingId);
assert.equal(after.state, "ready"); assert.equal(after.wake, "sse"); ok("the first notify_receive registers B: ready to A, wake kind sse");

const t0 = performance.now();
const sent = (await rpc(A.token, "notify_send", { recipientId: B.pairingId, text: CT, requestId: "live1" })).body;
assert.equal(sent.state, "queued"); assert.equal(sent.wake, "sse"); ok("A sends to B", "(B is ready: wake sse)");
const got = (await rpc(B.token, "notify_receive", {})).body.messages;
assert.equal(got.length, 1); assert.equal(got[0].text, CT); assert.equal(got[0].from, "A"); ok("B receives the ciphertext, sender label from the token");
assert.equal((await rpc(B.token, "notify_ack", { messageId: sent.messageId })).body.state, "delivered");
const ms = Math.round(performance.now() - t0);
assert.equal((await rpc(A.token, "notify_status", { messageId: sent.messageId })).body.state, "delivered"); ok("B acks, A sees delivered", `send-to-ack ${ms} ms`);
const dup = (await rpc(A.token, "notify_send", { recipientId: B.pairingId, text: CT, requestId: "live1" })).body;
assert.equal(dup.messageId, sent.messageId); ok("retry with the same requestId returns the same message");
assert.equal((await rpc(A.token, "notify_send", { recipientId: B.pairingId, text: CT + "x", requestId: "live1" })).body.error, "request_id_reused"); ok("different text on the same requestId is refused");
assert.equal((await rpc(A.token, "notify_send", { recipientId: B.pairingId, text: "plain text", requestId: "live2" })).body.error, "not_ciphertext"); ok("plaintext is refused");

// isolation: C is not allowed to send to B, and cannot read or ack or query B's mail
const s2 = (await rpc(A.token, "notify_send", { recipientId: B.pairingId, text: CT + "2", requestId: "live3" })).body;
const unknown = await rpc(C.token, "notify_send", { recipientId: "0".repeat(32), text: CT, requestId: "c2" });
assert.equal(unknown.body.error, "unknown_recipient"); ok("an unknown id is unknown_recipient");
assert.equal((await rpc(C.token, "notify_receive", {})).body.messages.length, 0); ok("C receives none of B's mail");
assert.equal((await rpc(C.token, "notify_ack", { messageId: s2.messageId })).body.error, "not_found"); ok("C cannot ack B's message");
assert.equal((await rpc(C.token, "notify_status", { messageId: s2.messageId })).body.error, "not_found"); ok("C cannot read B's message status");
assert.equal((await rpc(B.token, "notify_status", { messageId: s2.messageId })).body.error, "not_found"); ok("the recipient is not the sender: status is not_found");
assert.equal((await fetch(BASE + "/ring", { headers: { authorization: "Bearer " + C.pairingId + ".wrongwrongwrongwrongwrong" } })).status, 401); ok("a wrong secret is 401");

// ring + ETag
const r1 = await fetch(BASE + "/ring", { headers: { authorization: "Bearer " + B.token } });
const etag = r1.headers.get("etag"); const ring = await r1.json();
assert.equal(ring.t, "ring"); assert.ok(ring.frames.length >= 1); ok("ring returns wksig-shaped frames", `etag ${etag}`);
const r2 = await fetch(BASE + "/ring", { headers: { authorization: "Bearer " + B.token, "if-none-match": etag } });
assert.equal(r2.status, 304); ok("ring answers 304 for an unchanged ETag");
console.log(`RESULT ${n}/${n} bell-live-smoke ${BASE.startsWith("http://127") ? "(wrangler dev)" : "(deployed)"}`);
