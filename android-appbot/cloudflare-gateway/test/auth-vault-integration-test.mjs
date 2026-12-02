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
    if (path !== "/forward") throw Error("Unexpected private DO path " + path);
    const payload = JSON.parse(options.body);
    const params = new URLSearchParams(payload.body);
    assert.equal(payload.path, "/token");
    assert.equal(payload.headers["x-appbot-client-session"], undefined);
    if (params.get("grant_type") === "refresh_token") refreshCalls++;
    return Response.json({
      access_token: (refreshCalls ? "1" : "d").repeat(64),
      refresh_token: (refreshCalls ? "2" : "e").repeat(64),
      token_type: "Bearer", scope: "appbot:control", expires_in: 3600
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
