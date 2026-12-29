// Helpers shared by the gateway modules (device stub, vault key, auth) and the one public origin.
import { vaultConfigured } from "./auth-vault.js";

// Private bidirectional phone connection. The Android owner generates a random
// 256-bit key locally; its identical value must be saved ONCE as SDK Actions
// APPBOT_DEVICE_KEY, then deployed as the Worker DEVICE_KEY secret. Neither the
// device key nor MCP/OAuth credentials appear in logs, URLs or repository files.
export const BRIDGE_METHODS = new Map([
  ["/mcp", ["POST", "GET"]],
  ["/.well-known/oauth-protected-resource", ["GET"]],
  ["/.well-known/oauth-protected-resource/mcp", ["GET"]],
  ["/.well-known/oauth-authorization-server", ["GET"]],
  ["/register", ["POST"]],
  ["/authorize", ["GET", "POST"]],
  ["/authorize/status", ["GET"]],
  ["/token", ["POST"]],
  ["/revoke", ["POST"]],
]);
export const MAX_BODY = 1_048_576;
export const enc = new TextEncoder();

export async function hexDigest(value) {
  return [...new Uint8Array(await crypto.subtle.digest("SHA-256", enc.encode(value)))]
    .map(b => b.toString(16).padStart(2, "0")).join("");
}
export function constantEqual(a, b) {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}
export function getDeviceStub(env) {
  return env.DEVICE.get(env.DEVICE.idFromName("owner-device-v1"));
}
export async function deviceAuthorized(request, env) {
  const expected = env.DEVICE_KEY;
  if (typeof expected !== "string" || !/^[0-9a-f]{64}$/.test(expected)) return false;
  const token = request.headers.get("authorization")?.match(/^Device ([0-9a-f]{64})$/)?.[1];
  if (!token) return false;
  const id = request.headers.get("x-appbot-device-id");
  if (!id || id !== (await hexDigest(token)).slice(0, 24)) return false;
  return constantEqual(await hexDigest(token), await hexDigest(expected));
}
// The encryption key is created once in the existing SQLite-backed device DO.
// Private GitHub holds ciphertext only; SDK Actions never needs the decryption key.
export async function vaultEnvironment(env) {
  if (!env?.AUTH_GITHUB_TOKEN || !env?.DEVICE) return null;
  if (vaultConfigured(env)) return env;
  const response = await getDeviceStub(env).fetch("https://device.internal/vault-key");
  if (!response.ok) throw new Error("Device vault key unavailable");
  const key = await response.text();
  const derived = { AUTH_GITHUB_TOKEN: env.AUTH_GITHUB_TOKEN, AUTH_VAULT_KEY: key };
  if (!vaultConfigured(derived)) throw new Error("Device vault key invalid");
  return derived;
}
export function relayStore(stub) {
  const call = body => stub.fetch("https://device.internal/relay-kv", { method: "POST", body: JSON.stringify(body) });
  return {
    get: async key => (await (await call({ op: "get", key })).json()).value ?? null,
    put: async (key, value) => { await call({ op: "put", key, value }); },
    delete: async key => { await call({ op: "delete", key }); }
  };
}
// Another enrolled device (not the phone) lives in its own Durable Object, addressed by its device id.
export function otherDeviceStub(env, id) {
  return env.DEVICE.get(env.DEVICE.idFromName("device-" + id));
}
export const noStore = { "Cache-Control": "no-store" };

// Does the phone accept this bearer? (the same probe the relay OAuth uses)
export async function phoneAcceptsBearer(stub, token) {
  const probe = await stub.fetch("https://device.internal/forward", { method: "POST",
    headers: { "content-type": "application/json" }, body: JSON.stringify({ method: "POST", path: "/mcp",
      headers: { authorization: "Bearer " + token, "content-type": "application/json", accept: "application/json, text/event-stream" },
      body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/list", params: {} }) }) });
  return probe.status === 200;
}

// The one public origin of this gateway.
export const BASE = "https://wkappbot-mcp.kiexpert.workers.dev";
