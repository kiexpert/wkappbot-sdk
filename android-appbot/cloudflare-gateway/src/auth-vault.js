// Private GitHub file vault for SDK-managed OAuth sessions.
// Never store raw access/refresh tokens in a commit, log or public repository.
// One encrypted document per device/client; CAS updates prevent lost writes.
const REPO = "kiexpert/personal-docs";
export const VAULT_PREFIX = "appbot/auth/v1";
// Cloudflare Workers Web Crypto limits PBKDF2 to 100,000 iterations.
const ITERATIONS = 100000;
const encoder = new TextEncoder();
const decoder = new TextDecoder();
const CLIENT = /^appbot_[0-9a-f]{32}$/;
const DEVICE = /^[0-9a-f]{24}$/;
const GITHUB = "https://api.github.com/repos/" + REPO + "/contents/";

function assertIdentity(deviceId, clientId) {
  if (!DEVICE.test(deviceId) || !CLIENT.test(clientId))
    throw new Error("Invalid vault identity");
}
function b64url(bytes) {
  return btoa(String.fromCharCode(...bytes)).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}
function unb64url(s) {
  if (typeof s !== "string" || !/^[A-Za-z0-9_-]+$/.test(s))
    throw new Error("Invalid vault encoding");
  const padded = s.replace(/-/g, "+").replace(/_/g, "/") + "=".repeat((4 - s.length % 4) % 4);
  return Uint8Array.from(atob(padded), ch => ch.charCodeAt(0));
}
function mustBeConfigured(env) {
  if (typeof env?.AUTH_GITHUB_TOKEN !== "string" || !env.AUTH_GITHUB_TOKEN ||
      typeof env?.AUTH_VAULT_KEY !== "string" || env.AUTH_VAULT_KEY.length < 16)
    throw new Error("OAuth vault not configured");
}
export function vaultConfigured(env) {
  try { mustBeConfigured(env); return true; } catch { return false; }
}
function pathFor(deviceId, clientId) {
  assertIdentity(deviceId, clientId);
  return VAULT_PREFIX + "/" + deviceId + "/" + clientId + ".json";
}
const context = (deviceId, clientId) => "WKAppBot/oauth-v1/" + deviceId + "/" + clientId;
async function derive(passphrase, salt) {
  const material = await crypto.subtle.importKey("raw", encoder.encode(passphrase),
    "PBKDF2", false, ["deriveKey"]);
  return crypto.subtle.deriveKey({
    name: "PBKDF2", salt, iterations: ITERATIONS, hash: "SHA-256"
  }, material, { name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"]);
}
// The one sealing: a passphrase, the text the box is bound to, any JSON value.
export async function seal(passphrase, context, value) {
  if (typeof passphrase !== "string" || passphrase.length < 16)
    throw new Error("Vault passphrase is too short");
  const salt = crypto.getRandomValues(new Uint8Array(16));
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const key = await derive(passphrase, salt);
  const encrypted = new Uint8Array(await crypto.subtle.encrypt({
    name: "AES-GCM", iv, additionalData: encoder.encode(context)
  }, key, encoder.encode(JSON.stringify(value))));
  return { salt: b64url(salt), iv: b64url(iv), ciphertext: b64url(encrypted) };
}
export async function unseal(passphrase, context, box) {
  const salt = unb64url(box.salt), iv = unb64url(box.iv);
  if (salt.length !== 16 || iv.length !== 12) throw new Error("Invalid vault IV/salt");
  const key = await derive(passphrase, salt);
  const plain = await crypto.subtle.decrypt({
    name: "AES-GCM", iv, additionalData: encoder.encode(context)
  }, key, unb64url(box.ciphertext));
  return JSON.parse(decoder.decode(plain));
}
export async function sealVault(passphrase, deviceId, clientId, session) {
  assertIdentity(deviceId, clientId);
  if (session?.device_id !== deviceId || session?.client_id !== clientId ||
      !/^[0-9a-f]{64}$/.test(session?.refresh_token || ""))
    throw new Error("Vault session identity mismatch");
  return {
    version: 1, device_id: deviceId, client_id: clientId,
    algorithm: "AES-256-GCM/PBKDF2-SHA256", iterations: ITERATIONS,
    ...await seal(passphrase, context(deviceId, clientId), session)
  };
}
export async function openVault(passphrase, deviceId, clientId, envelope) {
  assertIdentity(deviceId, clientId);
  if (!envelope || envelope.version !== 1 ||
      envelope.device_id !== deviceId || envelope.client_id !== clientId ||
      envelope.iterations !== ITERATIONS)
    throw new Error("Vault envelope identity mismatch");
  const data = await unseal(passphrase, context(deviceId, clientId), envelope);
  if (data.device_id !== deviceId || data.client_id !== clientId ||
      !/^[0-9a-f]{64}$/.test(data.refresh_token || ""))
    throw new Error("Vault plaintext identity mismatch");
  return data;
}
async function github(env, path, options = {}) {
  const response = await fetch(GITHUB + path, {
    ...options,
    headers: {
      "Authorization": "Bearer " + env.AUTH_GITHUB_TOKEN.trim(),
      "User-Agent": "WKAppBot-OAuth-Vault",
      "Accept": "application/vnd.github+json",
      "X-GitHub-Api-Version": "2022-11-28",
      "Cache-Control": "no-store",
      ...(options.body ? { "Content-Type": "application/json" } : {})
    },
    redirect: "manual",
    signal: AbortSignal.timeout(15000)
  });
  return response;
}
export async function loadVault(env, deviceId, clientId) {
  mustBeConfigured(env);
  const response = await github(env, pathFor(deviceId, clientId));
  if (response.status === 404) return null;
  if (!response.ok) throw new Error("Private vault read: HTTP " + response.status);
  const file = await response.json();
  if (file.type !== "file" || typeof file.content !== "string" || !file.sha)
    throw new Error("Malformed private vault file");
  const raw = atob(file.content.replace(/\s/g, ""));
  const data = await openVault(env.AUTH_VAULT_KEY, deviceId, clientId, JSON.parse(raw));
  return { session: data, sha: file.sha };
}
export async function saveVault(env, deviceId, clientId, session) {
  mustBeConfigured(env);
  const path = pathFor(deviceId, clientId);
  // Encryption keys and plaintext credentials never enter the Git history.
  const envelope = await sealVault(env.AUTH_VAULT_KEY, deviceId, clientId, session);
  const body = btoa(JSON.stringify(envelope));
  for (let attempt = 0; attempt < 3; attempt++) {
    const old = await github(env, path);
    let sha;
    if (old.status === 200) {
      const info = await old.json();
      if (!info.sha) throw new Error("Private vault missing blob SHA");
      sha = info.sha;
    } else if (old.status !== 404) {
      throw new Error("Private vault read: HTTP " + old.status);
    }
    const payload = { message: "auth(vault): rotate encrypted device session",
      content: body, branch: "main" };
    if (sha) payload.sha = sha;
    const result = await github(env, path, { method: "PUT", body: JSON.stringify(payload) });
    if (result.ok) return true;
    if (result.status !== 409 && result.status !== 422)
      throw new Error("Private vault write: HTTP " + result.status);
  }
  throw new Error("Private vault concurrent update conflict");
}
export async function listVaultFiles(env) {
  mustBeConfigured(env);
  const root = await github(env, VAULT_PREFIX);
  if (root.status === 404) return [];
  if (!root.ok) throw new Error("Private vault listing: HTTP " + root.status);
  const devices = await root.json();
  if (!Array.isArray(devices)) throw new Error("Invalid vault directory");
  const files = [];
  for (const entry of devices) {
    if (entry.type !== "dir" || !DEVICE.test(entry.name)) continue;
    const child = await github(env, VAULT_PREFIX + "/" + entry.name);
    if (!child.ok) throw new Error("Private vault directory: HTTP " + child.status);
    const items = await child.json();
    if (!Array.isArray(items)) throw new Error("Invalid vault client list");
    for (const item of items) {
      if (item.type !== "file" || !/^appbot_[0-9a-f]{32}\.json$/.test(item.name)) continue;
      files.push({ device_id: entry.name, client_id: item.name.slice(0, -5) });
    }
  }
  return files;
}
