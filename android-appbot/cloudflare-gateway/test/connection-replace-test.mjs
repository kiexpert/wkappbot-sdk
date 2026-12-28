import assert from "node:assert/strict";
import { DeviceConnection } from "../src/device-connection.js";

const payload = { method: "POST", path: "/mcp", headers: { authorization: "Bearer fixture-only" }, body: "{}" };
const reply = (id, value) => JSON.stringify({type: "http_response", id, status: 200, body: value, headers: {}});
let oldSends = 0, newSends = 0;
const old = { readyState: 1, send() { oldSends++; } };
let current = old, releaseBody;
const replacement = { readyState: 1, send(raw) {
  newSends++;
  const { id } = JSON.parse(raw);
  // Closing a superseded socket must not disconnect this new request.
  bridge.webSocketClose(old);
  bridge.webSocketMessage(replacement, reply(id, "replacement response"));
}};
const bridge = new DeviceConnection({getWebSockets: () => [current]}, {});
const pending = bridge.fetch({
  url: "https://device.internal/forward", method: "POST",
  json: () => new Promise(resolve => { releaseBody = resolve; }),
});
current = replacement;
releaseBody(payload);
// Baseline would wait 25 s. Race fails quickly without altering production timeout.
const result = await Promise.race([pending, new Promise(resolve => setTimeout(() => resolve(null), 100))]);
assert.equal(oldSends, 0, "a request whose body finishes after reconnect must not use the old socket");
assert.equal(newSends, 1);
assert.equal(result?.status, 200);
assert.equal(await result.text(), "replacement response");
assert.equal(bridge.pending.size, 0);

let oldId, newId;
const a = { readyState: 1, send(raw) { oldId = JSON.parse(raw).id; } };
const b = { readyState: 1, send(raw) { newId = JSON.parse(raw).id; } };
current = a;
const fwd = () => bridge.fetch(new Request("https://device.internal/forward", { method: "POST", body: JSON.stringify(payload) }));
const p1 = fwd();
while (!oldId) await new Promise(r => setTimeout(r, 0));
current = b;
const p2 = fwd();
while (!newId) await new Promise(r => setTimeout(r, 0));
bridge.webSocketClose(a);
bridge.webSocketMessage(a, reply(newId, "wrong socket"));
bridge.webSocketMessage(b, reply(newId, "good"));
assert.equal((await p1).status, 503);
assert.equal(await (await p2).text(), "good");
assert.equal(bridge.pending.size, 0);
console.log("PASS 2 reconnect races: no stale dispatch, no cross-socket cancellation/reply");
