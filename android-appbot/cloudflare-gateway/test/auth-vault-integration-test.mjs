import assert from "node:assert/strict";
import gateway, { DeviceConnection } from "../src/index.js";
import { loadVault } from "../src/auth-vault.js";

const BASE = "https://wkappbot-mcp.kiexpert.workers.dev";
const secret = "a".repeat(64);
const deviceId = [...new Uint8Array(await crypto.subtle.digest("SHA-256",
  new TextEncoder().encode(secret)))].map(b => b.toString(16).padStart(2, "0"))
  .join("").slice(0, 24);
const master = "test-only-durable-oauth-vault-master-key";
const client1 = "appbot_" + "b".repeat(32);
const client2 = "appbot_" + "c".repeat(32);
const files = new Map();
let sequence = 1;
let refreshCalls = 0;
globalThis.fetch = async (target, options = {}) => {
  const uri = new URL(target);
  assert.equal(uri.hostname, "api.github.com");
  assert.equal(options.headers.Authorization, "Bearer test-only-private-repo-token");
  const path = uri.pathname.split("/contents/")[1];
  const prior = files.get(path);
  if (options.method === "PUT") {
    const proposed = JSON.parse(options.body);
    if ((prior?.sha || undefined) !== proposed.sha)
      return Response.json({}, { status: 409 });
    const content = atob(proposed.content);
    assert.equal(content.includes("e".repeat(64)), false);
    files.set(path, { content, sha: "sha" + sequence++ });
    return Response.json({}, { status: prior ? 200 : 201 });
  }
  if (path === "appbot/auth/v1")
    return Response.json([{ type: "dir", name: deviceId }]);
  if (path === "appbot/auth/v1/" + deviceId)
    return Response.json([client1, client2].map(c => ({ type: "file", name: c + ".json" })));
  if (!prior) return Response.json({}, { status: 404 });
  return Response.json({ type: "file", sha: prior.sha, content: btoa(prior.content) });
};
const stub = {
  fetch: async (uri, options) => {
    const path = new URL(typeof uri === "string" ? uri : uri.url).pathname;
    if (path === "/status") return Response.json({ online: true });
    if (path === "/vault-key") return new Response(master);
    if (path === "/relay-kv") return Response.json({ value: null }); // no record: not a Claude client
    if (path !== "/forward") throw Error("Unexpected private DO path " + path);
    const payload = JSON.parse(options.body);
    const params = new URLSearchParams(payload.body);
    assert.equal(payload.path, "/token");
    assert.equal(payload.headers["x-appbot-client-session"], undefined);
    if (params.get("grant_type") === "refresh_token") refreshCalls++;
    return Response.json({
      access_token: (refreshCalls ? "1" : "d").repeat(64),
      refresh_token: (refreshCalls ? "2" : "e").repeat(64),
      token_type: "Bearer", scope: "appbot:control", expires_in: 600
    });
  }
};
const env = {
  DEVICE_KEY: secret,
  AUTH_GITHUB_TOKEN: "test-only-private-repo-token",
  DEVICE: { idFromName: n => { assert.equal(n, "owner-device-v1"); return "owner"; },
            get: id => { assert.equal(id, "owner"); return stub; } }
};
const vaultEnv = { AUTH_GITHUB_TOKEN: env.AUTH_GITHUB_TOKEN, AUTH_VAULT_KEY: master };
async function issue(client, managed) {
  const form = new URLSearchParams({
    client_id: client, grant_type: "authorization_code",
    code: "f".repeat(64), resource: BASE + "/mcp"
  });
  const headers = { "content-type": "application/x-www-form-urlencoded" };
  if (managed) headers["x-appbot-client-session"] = "managed";
  return gateway.fetch(new Request(BASE + "/token", { method: "POST",
    headers, body: form }), env);
}
const first = await issue(client1, true);
assert.equal(first.status, 200);
assert.equal(first.headers.get("x-appbot-vault"), "stored");
assert.equal((await loadVault(vaultEnv, deviceId, client1)).session.managed, true);
const second = await issue(client2, false);
assert.equal(second.status, 200);
assert.equal((await loadVault(vaultEnv, deviceId, client2)).session.managed, false);
let pending;
await gateway.scheduled({}, env, { waitUntil: p => { pending = p; } });
await pending;
assert.equal(refreshCalls, 1, "Only SDK-managed session is rotated");
assert.equal((await loadVault(vaultEnv, deviceId, client1)).session.refresh_token, "2".repeat(64));
assert.equal((await loadVault(vaultEnv, deviceId, client2)).session.refresh_token, "e".repeat(64));

const saved = new Map();
const ctx = { storage: {
  get: async k => saved.get(k), put: async (k, v) => { saved.set(k, v); }
}, blockConcurrencyWhile: f => f(), getWebSockets: () => [] };
const realDo = new DeviceConnection(ctx, {});
const read = () => realDo.fetch(new Request("https://device.internal/vault-key"))
  .then(r => r.text());
const k1 = await read(), k2 = await read();
assert.equal(k1, k2, "Vault master key must not rotate across requests");
assert.match(k1, /^[a-f0-9]{64}$/);
console.log("PASS: real gateway encrypted token capture, managed-only cron rotation and durable DO master key");

// One synthetic socket: header fidelity on the real DeviceConnection relay, no live requests.
const fixtureMcpId = "a".repeat(32);
let responseStatus = 200;
let responseSession = fixtureMcpId;
let responseBody = JSON.stringify({jsonrpc:"2.0",id:1,result:{protocolVersion:"2025-11-25",serverInfo:{name:"fixture",version:"1"},capabilities:{tools:{}}}});
let forwarded;
const socket = {
  readyState: 1,
  send(raw) {
    forwarded = JSON.parse(raw);
    const reply = JSON.stringify({
      type: "http_response", id: forwarded.id, status: responseStatus, body: responseBody,
      headers: { "content-type": "application/json", "mcp-session-id": responseSession, "set-cookie": "fixture" },
    });
    queueMicrotask(() => relayDo.webSocketMessage(socket, reply));
  },
};
const relayDo = new DeviceConnection({ getWebSockets: () => [socket] }, {});
const exchange = (path, headers = { authorization: "Bearer fixture" }, body = JSON.stringify({jsonrpc:"2.0",id:1,method:"initialize"})) =>
  relayDo.fetch(new Request("https://device.internal/forward", {
    method: "POST", body: JSON.stringify({ path, method: "POST", headers, body }),
  }));
const firstMcp = await exchange("/mcp", { authorization: "Bearer fixture", "mcp-session-id": fixtureMcpId });
assert.equal(forwarded.headers["mcp-session-id"], fixtureMcpId);
assert.equal(firstMcp.headers.get("mcp-session-id"), fixtureMcpId);
assert.equal(firstMcp.headers.get("set-cookie"), null);
assert.equal((await exchange("/token")).headers.get("mcp-session-id"), null);
assert.equal((await exchange("/mcp", {})).headers.get("mcp-session-id"), null);
responseStatus = 401;
assert.equal((await exchange("/mcp")).headers.get("mcp-session-id"), null);
responseStatus = 200;
responseSession = "malformed";
assert.equal((await exchange("/mcp")).headers.get("mcp-session-id"), null);
responseSession = fixtureMcpId;
assert.equal((await exchange("/mcp", { authorization: "Bearer fixture", "mcp-session-id": fixtureMcpId },
  JSON.stringify({jsonrpc:"2.0",id:2,method:"tools/call"}))).headers.get("mcp-session-id"), null,
  "ordinary tool response must not replace initialized session");
assert.equal((await exchange("/mcp", { authorization: "Bearer fixture" }, "{")).headers.get("mcp-session-id"), null,
  "malformed requests cannot mint a session");
assert.equal((await exchange("/mcp", { authorization: "Bearer fixture" }, JSON.stringify({jsonrpc:"2.0",method:"initialize"}))).headers.get("mcp-session-id"), null,
  "initialize notification is not a request");
const validInitResponse = responseBody;
for (const badReply of [
  {jsonrpc:"2.0",id:1,error:{code:-32603,message:"fixture"}},
  {jsonrpc:"2.0",id:42,result:{}},
  [{jsonrpc:"2.0",id:1,result:{}}],
]) {
  responseBody = JSON.stringify(badReply);
  assert.equal((await exchange("/mcp")).headers.get("mcp-session-id"), null);
}
responseBody = validInitResponse;
assert.equal((await exchange("/mcp", {authorization:"Bearer fixture"},
  JSON.stringify([{jsonrpc:"2.0",id:1,method:"initialize"}]))).headers.get("mcp-session-id"), null);
assert.equal((await exchange("/mcp", {authorization:"Bearer fixture",accept:"application/json, text/event-stream"})).headers.get("mcp-session-id"), fixtureMcpId);
console.log("PASS: Device Bridge forwards only a valid authenticated initialization response session header");

// Exercise the complete Worker -> DO -> synthetic phone over real loopback
// HTTP. The phone deliberately echoes a different well-formed session header
// on an ordinary response; the host must only see the initialized session.
const { createServer, request: httpRequest } = await import("node:http");
const loopEnv = { DEVICE_KEY: secret, DEVICE: { idFromName: n => n, get: () => ({
  fetch: (uri, init) => relayDo.fetch(new Request(uri, init)),
}) } };
const loop = createServer(async (req, res) => {
  try {
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    const result = await gateway.fetch(new Request(BASE + req.url, {
      method: req.method, headers: req.headers, body: Buffer.concat(chunks),
    }), loopEnv);
    res.writeHead(result.status, Object.fromEntries(result.headers));
    res.end(await result.text());
  } catch { res.writeHead(500); res.end(); }
});
await new Promise((resolve, reject) => loop.listen(0, "127.0.0.1", resolve).once("error", reject));
const call = (method, session) => new Promise((resolve, reject) => {
  const req = httpRequest({ hostname: "127.0.0.1", port: loop.address().port, path: "/mcp",
    method: "POST", headers: { authorization: "Bearer fixture",
      "content-type": "application/json", ...(session ? {"mcp-session-id":session} : {}) } },
  res => { res.resume(); res.on("end", () => resolve(res)); });
  req.once("error", reject);
  req.end(JSON.stringify({jsonrpc:"2.0",id:1,method}));
});
try {
  responseSession = fixtureMcpId;
  const initial = await call("initialize");
  assert.equal(initial.statusCode,200);
  assert.equal(initial.headers["mcp-session-id"],fixtureMcpId);
  responseSession = "b".repeat(32);
  const ordinary = await call("tools/list",fixtureMcpId);
  assert.equal(ordinary.statusCode,200);
  assert.equal(forwarded.headers["mcp-session-id"],fixtureMcpId);
  assert.equal(ordinary.headers["mcp-session-id"],undefined);
} finally { await new Promise(resolve => loop.close(resolve)); }
console.log("PASS: loopback Worker/DO handshake retains the actual initialized session, no replacement on tools/list");
