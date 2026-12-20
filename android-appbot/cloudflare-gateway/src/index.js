
import { saveVault, listVaultFiles, loadVault, vaultConfigured } from "./auth-vault.js";
import { summarizePortalTree, portalAddressTarget } from "./portal-summary.js";
import { skillsHttp, interceptMcpSkill, skillReceiptTarget } from "./skills.js";
import { requiredHttp, receiptFrame } from "./required-skills.js";
import { handleSeatToken, seatGate } from "./seat.js";
import { issuePairingCode, enrollDevice, deviceKeyValid, deviceRecords, DEVICE_ID } from "./devices.js";
import { relayHandle, relayMetadata, relayPhoneToken, revokeGrant, isRelayClient, isClaudeCallback } from "./relay-oauth.js";

// Private bidirectional phone connection. The Android owner generates a random
// 256-bit key locally; its identical value must be saved ONCE as SDK Actions
// APPBOT_DEVICE_KEY, then deployed as the Worker DEVICE_KEY secret. Neither the
// device key nor MCP/OAuth credentials appear in logs, URLs or repository files.
const BRIDGE_METHODS = new Map([
  ["/mcp", ["POST", "GET"]],
  ["/.well-known/oauth-protected-resource", ["GET"]],
  ["/.well-known/oauth-protected-resource/mcp", ["GET"]],
  ["/.well-known/oauth-authorization-server", ["GET"]],
  ["/register", ["POST"]],
  ["/authorize", ["GET", "POST"]],
  ["/token", ["POST"]],
  ["/revoke", ["POST"]],
]);
const MAX_BODY = 1_048_576;
const enc = new TextEncoder();

async function hexDigest(value) {
  return [...new Uint8Array(await crypto.subtle.digest("SHA-256", enc.encode(value)))]
    .map(b => b.toString(16).padStart(2, "0")).join("");
}
function constantEqual(a, b) {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}
function getDeviceStub(env) {
  return env.DEVICE.get(env.DEVICE.idFromName("owner-device-v1"));
}
async function deviceAuthorized(request, env) {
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
async function vaultEnvironment(env) {
  if (!env?.AUTH_GITHUB_TOKEN || !env?.DEVICE) return null;
  if (vaultConfigured(env)) return env;
  const response = await getDeviceStub(env).fetch("https://device.internal/vault-key");
  if (!response.ok) throw new Error("Device vault key unavailable");
  const key = await response.text();
  const derived = { AUTH_GITHUB_TOKEN: env.AUTH_GITHUB_TOKEN, AUTH_VAULT_KEY: key };
  if (!vaultConfigured(derived)) throw new Error("Device vault key invalid");
  return derived;
}
function relayStore(stub) {
  const call = body => stub.fetch("https://device.internal/relay-kv", { method: "POST", body: JSON.stringify(body) });
  return {
    get: async key => (await (await call({ op: "get", key })).json()).value ?? null,
    put: async (key, value) => { await call({ op: "put", key, value }); },
    delete: async key => { await call({ op: "delete", key }); }
  };
}
// Another enrolled device (not the phone) lives in its own Durable Object, addressed by its device id.
function otherDeviceStub(env, id) {
  return env.DEVICE.get(env.DEVICE.idFromName("device-" + id));
}
const noStore = { "Cache-Control": "no-store" };

// Does the phone accept this bearer? (the same probe the relay OAuth uses)
async function phoneAcceptsBearer(stub, token) {
  const probe = await stub.fetch("https://device.internal/forward", { method: "POST",
    headers: { "content-type": "application/json" }, body: JSON.stringify({ method: "POST", path: "/mcp",
      headers: { authorization: "Bearer " + token, "content-type": "application/json", accept: "application/json, text/event-stream" },
      body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/list", params: {} }) }) });
  return probe.status === 200;
}

async function bridgeRequest(request, env, url) {
  const stub = getDeviceStub(env);
  const registry = relayStore(stub);
  const phoneId = (await hexDigest(env.DEVICE_KEY)).slice(0, 24);
  // --- more than one device behind the gateway (devices.js): the phone issues a single-use pairing code, the new device enrolls with it ---
  if (url.pathname === "/device/pair/code") {
    if (request.method !== "POST") return new Response("Method not allowed", { status: 405, headers: { Allow: "POST" } });
    if (!(await deviceAuthorized(request, env))) return new Response("Device not authorized", { status: 401 });
    let label = ""; try { label = (await request.json()).label; } catch {}
    return Response.json(await issuePairingCode(registry, label, Date.now()), { headers: noStore });
  }
  if (url.pathname === "/device/enroll") {
    if (request.method !== "POST") return new Response("Method not allowed", { status: 405, headers: { Allow: "POST" } });
    const raw = await request.text();
    if (raw.length > 4096) return new Response("Request too large", { status: 413 });
    let body = {}; try { body = JSON.parse(raw); } catch {}
    const result = await enrollDevice(registry, body || {}, Date.now(), phoneId);
    return Response.json(result.status === 200 ? { device_id: result.device_id, label: result.label } : { error: result.error },
      { status: result.status, headers: noStore });
  }
  if (url.pathname === "/devices") {
    if (request.method !== "GET") return new Response("Method not allowed", { status: 405, headers: { Allow: "GET" } });
    const bearer = (request.headers.get("authorization") || "").match(/^Bearer (\S+)$/)?.[1] || "";
    if (!bearer || !(await phoneAcceptsBearer(stub, bearer))) return new Response("", { status: 401, headers: noStore });
    const onlineOf = async s => !!(await s.fetch("https://device.internal/status").then(r => r.json()).catch(() => ({}))).online;
    const list = [{ device_id: phoneId, label: "phone", role: "phone", online: await onlineOf(stub) }];
    for (const d of await deviceRecords(registry))
      list.push({ device_id: d.id, label: d.label, role: "device", online: await onlineOf(otherDeviceStub(env, d.id)) });
    return Response.json({ devices: list }, { headers: noStore });
  }
  const routed = url.pathname.match(/^\/d\/([0-9a-f]{24})\/mcp$/);
  if (url.pathname.startsWith("/d/") && !routed) return new Response("Not found", { status: 404 });
  if (routed && routed[1] === phoneId) {
    url = new URL(url); url.pathname = "/mcp"; // the phone is also addressable by its own id
  } else if (routed) {
    if (!["POST", "GET"].includes(request.method)) return new Response("Method not allowed", { status: 405, headers: { Allow: "POST, GET" } });
    if (!(await registry.get("dev:" + routed[1]))) return Response.json({ error: "device_unknown" }, { status: 404, headers: noStore });
    const size = Number(request.headers.get("content-length") || 0);
    if (size > MAX_BODY) return new Response("Request too large", { status: 413 });
    const body = request.method === "POST" ? await request.text() : "";
    if (enc.encode(body).length > MAX_BODY) return new Response("Request too large", { status: 413 });
    const appAuth = request.headers.get("x-appbot-authorization") || "";
    const auth = /^Bearer [\x21-\x7e]{16,4096}$/.test(appAuth) ? appAuth : request.headers.get("authorization");
    const headers = {};
    for (const name of ["authorization", "content-type", "accept", "mcp-protocol-version", "mcp-session-id"]) {
      const value = name === "authorization" ? auth : request.headers.get(name);
      if (value) headers[name] = value;
    }
    // The device validates the bearer itself (its own ClientRegistry); the gateway only routes by id and never sends it to another device.
    return otherDeviceStub(env, routed[1]).fetch("https://device.internal/forward", { method: "POST",
      headers: { "content-type": "application/json" }, redirect: "manual",
      body: JSON.stringify({ method: request.method, path: "/mcp", headers, body }) });
  }
  if (url.pathname === "/device/connect") {
    if (request.method !== "GET" ||
        request.headers.get("upgrade")?.toLowerCase() !== "websocket")
      return new Response("WebSocket upgrade required", { status: 426 });
    const claimed = request.headers.get("x-appbot-device-id") || "";
    if (claimed !== phoneId) {
      // An enrolled device: its own key, its own Durable Object; never the phone's.
      const key = request.headers.get("authorization")?.match(/^Device ([0-9a-f]{64})$/)?.[1];
      if (!key || !DEVICE_ID.test(claimed) || !(await deviceKeyValid(registry, claimed, key)))
        return new Response("Device not authorized", { status: 401 });
      return otherDeviceStub(env, claimed).fetch(new Request("https://device.internal/connect", request));
    }
    if (!(await deviceAuthorized(request, env)))
      return new Response("Device not authorized", { status: 401 });
    // Do not relay bearer credentials to the owner phone before checking
    // its long random device key. A previous phone is closed on replacement.
    return stub.fetch(new Request("https://device.internal/connect", request));
  }
  const methods = BRIDGE_METHODS.get(url.pathname);
  if (!methods) return new Response("Not found", { status: 404 });
  if (!methods.includes(request.method)) return new Response("Method not allowed", {
    status: 405, headers: { Allow: methods.join(", ") }
  });
  const size = Number(request.headers.get("content-length") || 0);
  if (size > MAX_BODY) return new Response("Request too large", { status: 413 });
  const body = request.method === "POST" ? await request.text() : "";
  if (enc.encode(body).length > MAX_BODY) return new Response("Request too large", { status: 413 });
  // Skill search/read/list never needs the phone; answer when a bearer is present
  // (unauthenticated clients still get the 401 that starts OAuth discovery).
  // A cloud session proxy may replace Authorization for this host with its own connector
  // credential; X-AppBot-Authorization carries the same bearer past it. The phone still
  // validates the token, so this adds no new way in.
  const appAuth = request.headers.get("x-appbot-authorization") || "";
  let auth = /^Bearer [\x21-\x7e]{16,4096}$/.test(appAuth) ? appAuth : request.headers.get("authorization");
  // Claude connector: the Worker itself is the OAuth server (relay-oauth.js). Relay-owned
  // clients/tokens are handled here; everything else keeps the phone-owned flow.
  const store = relayStore(stub);
  const ctx = { store, base: BASE, now: () => Date.now(),
    checkPhone: async token => (await stub.fetch("https://device.internal/forward", { method: "POST",
      headers: { "content-type": "application/json" }, body: JSON.stringify({ method: "POST", path: "/mcp",
        headers: { authorization: "Bearer " + token, "content-type": "application/json",
                   accept: "application/json, text/event-stream" },
        body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/list", params: {} }) }) })).status === 200 };
  if (request.method === "GET" && url.pathname.startsWith("/.well-known/oauth-"))
    return Response.json(relayMetadata(BASE, url.pathname.replace(/\/mcp$/, "")), { headers: { "Cache-Control": "no-store" } });
  let relayGrant = null;
  const form = request.method === "POST" && url.pathname !== "/mcp" ? new URLSearchParams(body) : url.searchParams;
  const relayRoute = url.pathname === "/revoke" ||
    (url.pathname === "/register" && (() => { try { const u = JSON.parse(body).redirect_uris; return Array.isArray(u) && u.length > 0 && u.every(isClaudeCallback); } catch { return false; } })()) ||
    ((url.pathname === "/authorize" || url.pathname === "/token") && isRelayClient(form.get("client_id")));
  if (relayRoute) {
    const handled = await relayHandle(new Request(request.url, { method: request.method, body: request.method === "POST" ? body : undefined }), url, ctx);
    if (handled) return handled;
  }
  const bearer = (auth || "").match(/^Bearer (\S+)$/)?.[1] || "";
  if (url.pathname === "/mcp" && bearer.startsWith("rly_")) {
    relayGrant = await relayPhoneToken(store, bearer, ctx.now);
    if (!relayGrant) return new Response("", { status: 401, headers: { "Cache-Control": "no-store",
      "WWW-Authenticate": 'Bearer resource_metadata="' + BASE + '/.well-known/oauth-protected-resource", scope="appbot:control"' } });
    auth = "Bearer " + relayGrant.phone;
  }
  if (url.pathname === "/mcp" && request.method === "POST" && auth) {
    const local = await interceptMcpSkill(body, env);
    if (local) {
      // The gateway answered a skill command itself: tell the phone's gate, or its on-load/skills lock never learns the session read it.
      const session = request.headers.get("mcp-session-id") || "";
      const target = skillReceiptTarget(body);
      if (target && local.ok && /^[0-9a-f]{32}$/.test(session)) {
        const answered = await local.clone().json().catch(() => null);
        if (answered?.result && !answered.result.isError) {
          const frame = await receiptFrame(env, session, target);
          if (frame) await stub.fetch("https://device.internal/receipt", { method: "POST", body: JSON.stringify(frame) }).catch(() => {});
        }
      }
      return local;
    }
  }
  const headers = {};
  for (const name of ["authorization", "content-type", "accept",
                      "mcp-protocol-version", "mcp-session-id"]) {
    const value = name === "authorization" ? auth : request.headers.get(name);
    if (value) headers[name] = value;
  }
  const reply = await stub.fetch("https://device.internal/forward", {
    method: "POST", headers: { "content-type": "application/json" },
    redirect: "manual", // OAuth authorization 302 must reach the client, never be followed by the gateway.
    body: JSON.stringify({ method: request.method, path: url.pathname + url.search,
                           headers, body })
  });
  if (relayGrant && reply.status === 401) await revokeGrant(store, relayGrant.grantId); // phone token revoked in the app
  // A phone-issued token is stored only AFTER the owner OAuth server issued it.
  // No client-supplied device ID, no external session impersonation.
  // SDK-managed credentials may be refreshed independently without rotating
  // third-party clients' refresh tokens.
  if (url.pathname === "/token" && request.method === "POST" &&
      reply.ok && env.AUTH_GITHUB_TOKEN) {
    let vaultStage = "key";
    try {
      const privateEnv = await vaultEnvironment(env);
      vaultStage = "parse";
      const clientId = new URLSearchParams(body).get("client_id") || "";
      if (!/^appbot_[0-9a-f]{32}$/.test(clientId)) throw new Error("Invalid client");
      const issued = await reply.clone().json();
      if (!/^[0-9a-f]{64}$/.test(issued.refresh_token || "") ||
          !/^[0-9a-f]{64}$/.test(issued.access_token || ""))
        throw new Error("Invalid phone token payload");
      const deviceId = (await hexDigest(env.DEVICE_KEY)).slice(0, 24);
      vaultStage = "read";
      const previous = await loadVault(privateEnv, deviceId, clientId);
      const now = Date.now();
      const session = {
        device_id: deviceId, client_id: clientId,
        // Only SDK-owned sessions are marked managed by an authenticated
        // private-GitHub Action, never from public OAuth metadata.
        // Session management is an optional client preference, not a grant
        // of access. Only the phone's successful owner-approved token issue
        // authorizes this record; ChatGPT clients default to unmanaged.
        managed: previous?.session?.managed === true ||
          (request.headers.get("x-appbot-client-session") === "managed" &&
           new URLSearchParams(body).get("grant_type") === "authorization_code"),
        created_at: previous?.session?.created_at || now,
        rotated_at: now,
        access_token: issued.access_token,
        refresh_token: issued.refresh_token,
        access_expires_at: now + Number(issued.expires_in || 3600) * 1000,
        refresh_expires_at: Number.MAX_SAFE_INTEGER, // the phone's refresh token never expires; only the owner's revoke ends it
        scope: issued.scope || "appbot:control",
        resource: BASE + "/mcp"
      };
      vaultStage = "write";
      await saveVault(privateEnv, deviceId, clientId, session);
      const resultHeaders = new Headers(reply.headers);
      resultHeaders.set("X-AppBot-Vault", "stored");
      return new Response(reply.body, { status: reply.status, headers: resultHeaders });
    } catch (error) {
      // Fail open for the already-approved token, but report only a bounded,
      // credential-free diagnostic category to the authenticated test client.
      // Never return exception messages, URLs, request bodies or tokens.
      const reason = error instanceof Error ? error.message : "";
      const known = /^(?:Private vault (?:read|write|directory|listing): HTTP (?:401|403|404|409|422|429|500|502|503)|OAuth vault not configured|Device vault key unavailable|Device vault key invalid|Invalid client|Invalid phone token payload|Private vault concurrent update conflict|Malformed private vault file|Private vault missing blob SHA|Invalid vault identity|Vault session identity mismatch|Vault envelope identity mismatch|Vault plaintext identity mismatch|Invalid vault IV\/salt)$/;
      console.error("AppBot vault capture failed stage=" + vaultStage +
        " error_type=" + (error instanceof Error ? error.name : "unknown"));
      const resultHeaders = new Headers(reply.headers);
      resultHeaders.set("X-AppBot-Vault-Reason", vaultStage + ":" +
        (known.test(reason) ? reason.replaceAll(" ", "_") : "internal_error"));
      resultHeaders.set("X-AppBot-Vault", "error");
      return new Response(reply.body, { status: reply.status, headers: resultHeaders });
    }
  }
  return reply;
}

// Single-owner Durable Object: one phone socket and a bounded number of
// in-flight HTTP requests. WebSocket hibernation avoids always-on CPU billing.
export class DeviceConnection {
  constructor(ctx, env) {
    this.ctx = ctx;
    this.pending = new Map();
  }
  onlineSocket() {
    return this.ctx.getWebSockets().find(ws => ws.readyState === 1);
  }
  async fetch(request) {
    const path = new URL(request.url).pathname;
    if (path === "/vault-key") {
      // Unreachable from the public Worker router; only the Worker holds a DO stub.
      return this.ctx.blockConcurrencyWhile(async () => {
        let key = await this.ctx.storage.get("oauth-vault-master-v1");
        if (!key) {
          key = [...crypto.getRandomValues(new Uint8Array(32))]
            .map(v => v.toString(16).padStart(2, "0")).join("");
          await this.ctx.storage.put("oauth-vault-master-v1", key);
        }
        return new Response(key, { headers: { "Cache-Control": "no-store" } });
      });
    }
    if (path === "/seat-gate" && request.method === "POST") {
      const { seat, nonce, now } = await request.json();
      return this.ctx.blockConcurrencyWhile(async () => Response.json(await seatGate(this.ctx.storage, seat, nonce, now)));
    }
    if (path === "/relay-kv" && request.method === "POST") {
      const { op, key, value } = await request.json();
      if (typeof key !== "string" || !/^(?:client|code|grant|refresh|access|dev|pair):[A-Za-z0-9_]{1,80}$/.test(key))
        return new Response("Bad key", { status: 400 });
      const k = "relay:" + key;
      if (op === "put") await this.ctx.storage.put(k, value);
      else if (op === "delete") await this.ctx.storage.delete(k);
      else if (op !== "get") return new Response("Bad op", { status: 400 });
      return Response.json({ value: op === "get" ? (await this.ctx.storage.get(k)) ?? null : null }, { headers: { "Cache-Control": "no-store" } });
    }
    if (path === "/receipt" && request.method === "POST") {
      // Gate receipt for a skill call the gateway answered: pushed over the device bridge only, never stored or relayed anywhere else.
      const socket = this.onlineSocket();
      if (!socket) return Response.json({ sent: false });
      const text = await request.text();
      if (text.length > 1024) return new Response("Too large", { status: 413 });
      try { socket.send(text); } catch { return Response.json({ sent: false }); }
      return Response.json({ sent: true });
    }
    if (path === "/status")
      return Response.json({ online: !!this.onlineSocket() });
    if (path === "/connect") {
      if (request.headers.get("upgrade")?.toLowerCase() !== "websocket")
        return new Response("WebSocket required", { status: 426 });
      for (const ws of this.ctx.getWebSockets()) {
        try { ws.close(4001, "Replaced by authenticated device"); } catch {}
      }
      const pair = new WebSocketPair();
      const client = pair[0], server = pair[1];
      this.ctx.acceptWebSocket(server);
      return new Response(null, { status: 101, webSocket: client });
    }
    if (path !== "/forward" || request.method !== "POST")
      return new Response("Not found", { status: 404 });
    const socket = this.onlineSocket();
    if (!socket) return Response.json({ error: "device_offline" }, { status: 503 });
    if (this.pending.size >= 16)
      return Response.json({ error: "device_busy" }, { status: 429 });
    let payload;
    try { payload = await request.json(); } catch { return new Response("Bad request", { status: 400 }); }
    const id = crypto.randomUUID();
    return new Promise(resolve => {
      const timer = setTimeout(() => {
        this.pending.delete(id);
        resolve(Response.json({ error: "device_timeout" }, { status: 504 }));
      }, 25_000);
      this.pending.set(id, reply => {
        clearTimeout(timer);
        if (reply === null) {
          resolve(Response.json({ error: "device_disconnected" }, { status: 503 }));
          return;
        }
        const status = Number(reply.status);
        if (!Number.isInteger(status) || status < 200 || status > 599) {
          resolve(new Response("Invalid phone response", { status: 502 }));
          return;
        }
        const outgoing = new Headers();
        for (const header of ["content-type", "location", "www-authenticate", "cache-control"]) {
          if (typeof reply.headers?.[header] === "string")
            outgoing.set(header, reply.headers[header]);
        }
        const issued = reply.headers?.["mcp-session-id"];
        if (status === 200 && payload.method === "POST" && typeof payload.path === "string" && payload.path.split("?", 1)[0] === "/mcp" &&
            typeof payload.headers?.authorization === "string" && typeof issued === "string" &&
            /^[0-9a-f]{32}$/.test(issued)) outgoing.set("Mcp-Session-Id", issued);
        outgoing.set("Cache-Control", "no-store");
        resolve(new Response(typeof reply.body === "string" ? reply.body : "", {
          status, headers: outgoing
        }));
      });
      try { socket.send(JSON.stringify({ type: "http_request", id, ...payload })); }
      catch {
        clearTimeout(timer);
        this.pending.delete(id);
        resolve(Response.json({ error: "device_disconnected" }, { status: 503 }));
      }
    });
  }
  webSocketMessage(ws, message) {
    if (ws !== this.onlineSocket() || typeof message !== "string") return;
    let msg;
    try { msg = JSON.parse(message); } catch { return; }
    if (msg.type !== "http_response" || typeof msg.id !== "string") return;
    const finish = this.pending.get(msg.id);
    if (!finish) return;
    this.pending.delete(msg.id);
    finish(msg);
  }
  webSocketClose(ws) { this.dropPending(); }
  webSocketError(ws) { this.dropPending(); }
  dropPending() {
    for (const finish of this.pending.values()) finish(null);
    this.pending.clear();
  }
}

// Single-phone MCP + OAuth gateway. Device owns authorization and executes tools.
// Credentials are forwarded ONLY to the explicitly configured Cloudflare quick tunnel.
// No arbitrary upstream override, unauthenticated control route, or origin redirects.
const BASE = "https://wkappbot-mcp.kiexpert.workers.dev";
const METHODS = new Map([
  ["/mcp", ["GET", "POST", "DELETE"]],
  ["/mcp/events", ["GET"]],
  ["/.well-known/oauth-protected-resource", ["GET"]],
  ["/.well-known/oauth-protected-resource/mcp", ["GET"]],
  ["/.well-known/oauth-authorization-server", ["GET"]],
  ["/register", ["POST"]],
  ["/authorize", ["GET", "POST"]],
  ["/token", ["POST"]],
]);

function deviceOrigin(env) {
  const raw = env.DEVICE_ORIGIN;
  if (typeof raw !== "string" || raw.trim() !== raw) return null;
  let url;
  try { url = new URL(raw); } catch { return null; }
  if (url.protocol !== "https:" || url.port || url.username || url.password ||
      url.pathname !== "/" || url.search || url.hash ||
      !/^[a-z0-9-]+\.trycloudflare\.com$/.test(url.hostname)) return null;
  return url.origin;
}

function mapResource(value, upstream) {
  if (value === BASE) return upstream;
  if (value === BASE + "/mcp") return upstream + "/mcp";
  return value;
}

function remapAuthorizationUrl(target, upstream) {
  const res = target.searchParams.get("resource");
  if (res !== null) target.searchParams.set("resource", mapResource(res, upstream));
}

function metadata(body, path, upstream) {
  const obj = JSON.parse(body);
  if (path === "/.well-known/oauth-authorization-server") {
    // Only replace documented issuer-relative endpoints.
    for (const key of ["issuer", "authorization_endpoint", "token_endpoint", "registration_endpoint"]) {
      const value = obj[key];
      if (value === upstream || (typeof value === "string" && value.startsWith(upstream + "/")))
        obj[key] = BASE + value.slice(upstream.length);
    }
  } else {
    if (obj.resource === upstream + "/mcp") obj.resource = BASE + "/mcp";
    if (Array.isArray(obj.authorization_servers))
      obj.authorization_servers = obj.authorization_servers.map(x => x === upstream ? BASE : x);
  }
  return JSON.stringify(obj);
}

// Claude custom-connector OAuth callbacks, exact origin + path only.
const CLAUDE_CALLBACKS = new Set(["https://claude.ai/api/mcp/auth_callback", "https://claude.com/api/mcp/auth_callback"]);

function redirectLocation(value, upstream) {
  // Phone OAuth authorizes only ChatGPT and Claude callback URLs. Never create open redirects.
  let u;
  try { u = new URL(value); } catch { return null; }
  if (u.protocol === "https:" && !u.port && !u.username && !u.password && CLAUDE_CALLBACKS.has(u.origin + u.pathname)) {
    if (u.searchParams.get("iss") === upstream) u.searchParams.set("iss", BASE);
    return u.toString();
  }
  if (u.protocol !== "https:" || u.hostname !== "chatgpt.com" ||
      (u.pathname !== "/connector_platform_oauth_redirect" &&
       !/^\/connector\/oauth\/[A-Za-z0-9_-]{8,160}$/.test(u.pathname))) return null;
  if (u.searchParams.get("iss") === upstream) u.searchParams.set("iss", BASE);
  return u.toString();
}

// Refresh only SDK-managed sessions. Third-party ChatGPT clients retain exclusive
// control of their own rotating refresh token, avoiding cross-client invalidation.
async function refreshManagedSessions(env) {
  if (!env?.DEVICE || !/^[a-f0-9]{64}$/.test(env.DEVICE_KEY || "") ||
      !env.AUTH_GITHUB_TOKEN) return;
  const status = await getDeviceStub(env).fetch("https://device.internal/status");
  if (!status.ok || !(await status.json()).online) return;
  const vaultEnv = await vaultEnvironment(env);
  const deviceId = (await hexDigest(env.DEVICE_KEY)).slice(0, 24);
  const files = await listVaultFiles(vaultEnv);
  let refreshed = 0;
  for (const file of files) {
    // Legacy bridge has exactly one authenticated phone. Unrelated device
    // records are never refreshed or routed to the wrong phone.
    if (file.device_id !== deviceId) continue;
    const saved = await loadVault(vaultEnv, file.device_id, file.client_id);
    const session = saved?.session;
    if (!session?.managed || !session.refresh_token) continue;
    if (session.refresh_expires_at <= Date.now()) continue;
    if (session.access_expires_at > Date.now() + 15 * 60000) continue;
    const body = new URLSearchParams({
      grant_type: "refresh_token",
      client_id: file.client_id,
      refresh_token: session.refresh_token,
      resource: BASE + "/mcp"
    }).toString();
    const request = new Request(BASE + "/token", {
      method: "POST",
      headers: { "content-type": "application/x-www-form-urlencoded" },
      body
    });
    const response = await bridgeRequest(request, env, new URL(request.url));
    // Name which half failed (the phone's refresh, or storing the rotated token), with bounded values only: an HTTP status, or the vault header and reason the /token branch sets.
    if (response.status !== 200) throw new Error("Managed token refresh failed: HTTP " + (Number.isInteger(response.status) ? response.status : 0));
    const vault = response.headers.get("x-appbot-vault");
    if (vault !== "stored") {
      const bounded = v => (/^[A-Za-z0-9:_.-]{1,80}$/.test(v || "") ? v : "none");
      throw new Error("Managed token refreshed but not stored: vault " + bounded(vault) + ", reason " + bounded(response.headers.get("x-appbot-vault-reason")));
    }
    refreshed++;
  }
  console.log("AppBot managed OAuth sessions refreshed: " + refreshed);
  return refreshed;
}
export default {
  async scheduled(_event, env, ctx) {
    ctx.waitUntil(refreshManagedSessions(env).catch(() => {
      // Avoid leaking token response bodies or credential-bearing errors.
      console.error("AppBot encrypted OAuth refresh failed");
    }));
  },
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.origin !== BASE) return new Response("Unknown gateway origin", { status: 421 });
    const upstream = deviceOrigin(env);
    const bridgeConfigured = !!env.DEVICE && /^[0-9a-f]{64}$/.test(env.DEVICE_KEY || "");
    // Dedicated seat token mint (see seat.js for the limits).
    if (url.pathname === "/seat/token" && request.method === "POST") {
      if (!bridgeConfigured || !env.AUTH_GITHUB_TOKEN) return new Response("Unavailable", { status: 503 });
      return handleSeatToken(request, env, {
        now: () => Date.now(),
        gate: async (seat, nonce, now) => (await getDeviceStub(env).fetch("https://device.internal/seat-gate", {
          method: "POST", body: JSON.stringify({ seat, nonce, now }) })).json(),
        loadSession: async () => {
          const vaultEnv = await vaultEnvironment(env);
          const deviceId = (await hexDigest(env.DEVICE_KEY)).slice(0, 24);
          return (await loadVault(vaultEnv, deviceId, env.SEAT_CLIENT_ID))?.session || null;
        }
      });
    }
    // Narrow owner CI probe; never return screen contents or OAuth credentials.
    if (url.pathname === "/owner-probe" && request.method === "POST") {
      const secret = env.AUTH_GITHUB_TOKEN?.trim();
      if (!secret || !bridgeConfigured) return new Response("Unavailable", { status: 503 });
      const raw = await request.text();
      if (raw.length > 512) return new Response("Request too large", {status:413});
      let payload={mode:"probe"};
      if (raw) {
        try {payload=JSON.parse(raw);} catch {return new Response("Bad request",{status:400});}
      }
      if (payload?.mode !== "probe" && payload?.mode !== "portal-summary" && payload?.mode !== "portal-action")
        return new Response("Unknown action", {status:400});
      // v1 remains available exclusively for the old fixed boolean test.
      // v2 covers every byte of the request body to block mode tampering.
      if (raw && payload.mode === "probe") return new Response("Bad request",{status:400});
      if (!raw && payload.mode !== "probe") return new Response("Bad request",{status:400});
      const key = await crypto.subtle.importKey("raw", enc.encode(secret), {name:"HMAC",hash:"SHA-256"}, false, ["verify"]);
      const stamp = request.headers.get("x-appbot-time") || "";
      const sig = request.headers.get("x-appbot-signature") || "";
      const signed = raw ? "owner-probe:v2:"+stamp+":"+(await hexDigest(raw)) : "owner-probe:v1:"+stamp;
      // Return only a bounded failure category, never keys, signatures or bodies.
      const deny = stage => new Response("Unauthorized", {status:401,headers:{
        "X-AppBot-Auth-Stage":stage,"Cache-Control":"no-store"
      }});
      if (!/^\d{13}$/.test(stamp) || Math.abs(Date.now()-Number(stamp)) > 60000)
        return deny("timestamp");
      if (!/^[a-f0-9]{64}$/.test(sig)) return deny("signature-format");
      const valid = await crypto.subtle.verify("HMAC", key,
        Uint8Array.from(sig.match(/../g), x=>parseInt(x,16)), enc.encode(signed));
      if (!valid) return deny("signature-mismatch");
      // Which step failed, reported with the failure (stage + our own bounded message, never a token, key or response body): a bare 502 hid the cause of a deploy workflow that stayed red.
      let stage = "refresh";
      try {
        await refreshManagedSessions(env);
        stage = "vault";
        const v = await vaultEnvironment(env);
        const deviceId = (await hexDigest(env.DEVICE_KEY)).slice(0,24);
        for (const f of await listVaultFiles(v)) {
          if (f.device_id !== deviceId) continue;
          const s = (await loadVault(v, f.device_id, f.client_id))?.session;
          if (!s?.managed || s.access_expires_at <= Date.now()) continue;
          const call = async (method, params={}) => {
            const q = new Request(BASE+"/mcp",{method:"POST",headers:{"authorization":"Bearer "+s.access_token,"content-type":"application/json","accept":"application/json, text/event-stream"},body:JSON.stringify({jsonrpc:"2.0",id:1,method,params})});
            const response = await bridgeRequest(q,env,new URL(q.url));
            if (!response.ok) throw Error("MCP unavailable");
            return (await response.json()).result;
          };
          stage = "tools_list";
          const tools = await call("tools/list");
          if (payload.mode === "portal-summary") {
            if (!tools?.tools?.some(t=>t.name==="a11y_tree")) throw Error("Tool unavailable");
            const tree = await call("tools/call",{name:"a11y_tree",arguments:{}});
            if (tree?.isError || !Array.isArray(tree?.content)) throw Error("Accessibility tree unavailable");
            const summary = summarizePortalTree(tree.content.find(c=>c.type==="text")?.text);
            return Response.json({ok:summary.ok,screen:summary},{headers:{"Cache-Control":"no-store"}});
          }
          if (payload.mode === "portal-action") {
            // Narrow GUI navigation only; no arbitrary MCP tool execution.
            // Sign-in, consent, upload and final publication require an owner.
            const allowedClicks = new Set([
              "Chrome","크롬","인터넷","브라우저","Samsung Internet",
              "Plugins","플러그인","Upload new or existing plugin",
              "Upload plugin","Create plugin","With MCP","MCPs",
              "Connect","Continue","Next","Select","Choose file",
              "Downloads","파일","다운로드","Sign in","Log in",
              "OpenAI","OpenAI Platform","Go"
            ]);
            const action=payload.action;
            if (action === "open_browser") {
              // Operate entirely within one phone session so a chat app cannot
              // reclaim focus between separate 15s GitHub Actions requests.
              await call("tools/call",{name:"global_action",arguments:{name:"home"}});
              await new Promise(resolve=>setTimeout(resolve,550));
              const tree = await call("tools/call",{name:"a11y_tree",arguments:{}});
              const summary = summarizePortalTree(tree?.content?.find(c=>c.type==="text")?.text);
              const controls = summary.controls || [];
              const choices=["Chrome","크롬","인터넷","Samsung Internet"];
              const match=choices.find(x=>controls.some(c=>c.label.toLowerCase()===x.toLowerCase()));
              if (!match) return Response.json({ok:false,action,performed:false,
                reason:"browser_icon_not_visible",screen:summary},
                {status:409,headers:{"Cache-Control":"no-store"}});
              const clicked=await call("tools/call",{name:"a11y_click",arguments:{query:match}});
              const performed=!clicked?.isError &&
                clicked?.content?.some(c=>c.type==="text" && c.text?.trim()==="true");
              await new Promise(resolve=>setTimeout(resolve,550));
              const next=await call("tools/call",{name:"a11y_tree",arguments:{}});
              const screen=summarizePortalTree(next?.content?.find(c=>c.type==="text")?.text);
              return Response.json({ok:performed,action,performed,screen},
                {status:performed?200:409,headers:{"Cache-Control":"no-store"}});
            }
            let toolName, toolArgs;
            if (action==="home" || action==="back") {
              toolName="global_action"; toolArgs={name:action};
            } else if (action==="click" && allowedClicks.has(payload.query)) {
              toolName="a11y_click"; toolArgs={query:payload.query};
            } else if (action==="open_portal" &&
              (payload.url==="https://chatgpt.com/plugins" ||
               payload.url==="https://platform.openai.com/apps" ||
               payload.url==="https://platform.openai.com/plugins")) {
              toolName="open_portal";toolArgs={url:payload.url};
            } else if (action==="type_portal_url" &&
              (payload.url==="https://chatgpt.com/plugins" ||
               payload.url==="https://platform.openai.com/apps" ||
               payload.url==="https://platform.openai.com/plugins")) {
              // A wrong focused app must never receive a URL or account data.
              const tree=await call("tools/call",{name:"a11y_tree",arguments:{}});
              if (tree?.isError) throw Error("Accessibility tree unavailable");
              const scope=portalAddressTarget(tree?.content?.find(c=>c.type==="text")?.text);
              if (!scope) return Response.json({ok:false,reason:"scoped_address_bar_unavailable"},{status:409});
              toolName="a11y_type";toolArgs={text:payload.url,...scope};
            } else {
              return new Response("Disallowed portal action",{status:400});
            }
            if (!tools?.tools?.some(t=>t.name===toolName))
              return Response.json({ok:false,reason:"tool_unavailable"},{status:503});
            const executed=await call("tools/call",{name:toolName,arguments:toolArgs});
            const completed=!executed?.isError &&
              executed?.content?.some(c=>{
                if(c.type!=="text")return false;
                if(toolName!=="a11y_type")return c.text?.trim()==="true";
                try { const reply=JSON.parse(c.text); return reply?.ok===true && reply?.code==="VERIFIED"; }
                catch { return false; }
              });
            let screen;
            if (completed) {
              await new Promise(resolve=>setTimeout(resolve,400));
              const tree=await call("tools/call",{name:"a11y_tree",arguments:{}});
              screen=summarizePortalTree(tree?.content?.find(c=>c.type==="text")?.text);
            }
            return Response.json({ok:completed,action,performed:completed,screen},
              {status:completed?200:409,headers:{"Cache-Control":"no-store"}});
          }
          stage = "a11y_find";
          if (!tools?.tools?.some(t=>t.name==="a11y_find")) throw Error("Tool unavailable");
          const found = await call("tools/call",{name:"a11y_find",arguments:{query:"__wkappbot_owner_probe_no_match__"}});
          return Response.json({ok:!!found?.content && !found.isError,tools_list:true,a11y_find:!!found?.content && !found.isError},{headers:{"Cache-Control":"no-store"}});
        }
        return Response.json({ok:false,stage:"no_managed_session"},{status:503,headers:{"Cache-Control":"no-store"}});
      } catch (e) {
        // Every message thrown on this path is one of this Worker's own fixed strings (vault HTTP statuses, "MCP unavailable", ...); anything else reports only its class.
        const msg = e instanceof Error && /^[A-Za-z0-9 :./,()_-]{1,120}$/.test(e.message || "") ? e.message : (e?.name || "Error");
        return Response.json({ok:false,stage,error:msg},{status:502,headers:{"Cache-Control":"no-store"}});
      }
    }
    // OpenAI developer portal requires this exact URL and plaintext token.
    // Value is supplied later through a Worker secret; never guess/derive it.
    if (url.pathname === "/.well-known/openai-apps-challenge" && request.method === "GET") {
      const token=env.OPENAI_APPS_CHALLENGE;
      if (typeof token !== "string" || !token || token !== token.trim() ||
          token.length > 2048 || /[\r\n]/.test(token))
        return new Response("Not configured", {status:404});
      return new Response(token, {status:200,headers:{
        "Content-Type":"text/plain; charset=utf-8","Cache-Control":"no-store"
      }});
    }
    // Public read-only skills endpoint: works with the phone offline, no credentials.
    if (url.pathname === "/skills/mcp") return skillsHttp(request, env);
    if (url.pathname === "/skills/required") return requiredHttp(request, env);
    if (url.pathname === "/health" && request.method === "GET") {
      const online = bridgeConfigured ? await getDeviceStub(env).fetch("https://device.internal/status").then(r => r.json()).catch(() => ({ online: false })) : { online: false };
      return Response.json({ gateway: true, configured: bridgeConfigured || !!upstream,
        transport: bridgeConfigured ? "websocket" : "tunnel",
        deviceOnline: !!online.online }, {
        headers: { "Cache-Control": "no-store" }
      });
    }
    if (bridgeConfigured) return bridgeRequest(request, env, url);
    if (url.pathname === "/device/connect") return new Response("Device key not provisioned", { status: 503 });
    const methods = METHODS.get(url.pathname);
    if (!methods) return new Response("Not found", { status: 404 });
    if (!methods.includes(request.method)) return new Response("Method not allowed", {
      status: 405, headers: { Allow: methods.join(", ") }
    });
    if (!upstream) return new Response("Phone tunnel not configured", {
      status: 503, headers: { "Cache-Control": "no-store" }
    });

    const target = new URL(url.pathname + url.search, upstream);
    const headers = new Headers(request.headers);
    for (const key of ["host", "content-length", "cf-connecting-ip", "cf-ray",
                       "x-forwarded-host", "x-forwarded-proto", "x-real-ip",
                       "forwarded", "cookie"]) headers.delete(key);
    if (url.pathname === "/authorize" && request.method === "GET")
      remapAuthorizationUrl(target, upstream);

    let body;
    if (request.method !== "GET" && request.method !== "HEAD") {
      if ((url.pathname === "/authorize" || url.pathname === "/token") &&
          request.method === "POST") {
        // Do not let arbitrary form content or a forged resource bypass phone checks.
        if (request.headers.get("content-length") &&
            Number(request.headers.get("content-length")) > 16384)
          return new Response("Request too large", { status: 413 });
        const raw = await request.text();
        if (raw.length > 16384) return new Response("Request too large", { status: 413 });
        const params = new URLSearchParams(raw);
        if (params.has("resource"))
          params.set("resource", mapResource(params.get("resource"), upstream));
        body = params.toString();
        headers.set("content-type", "application/x-www-form-urlencoded");
      } else {
        body = request.body;
      }
    }
    let res;
    try {
      res = await fetch(target, {
        method: request.method, headers, body, redirect: "manual",
        signal: AbortSignal.timeout(60000)
      });
    } catch {
      return new Response("Phone tunnel unavailable", {
        status: 502, headers: { "Cache-Control": "no-store" }
      });
    }
    const out = new Headers(res.headers);
    for (const key of ["content-length", "set-cookie", "access-control-allow-origin",
                       "access-control-allow-credentials"]) out.delete(key);
    const challenge = out.get("www-authenticate");
    if (challenge)
      out.set("www-authenticate", challenge.replaceAll(
        upstream + "/.well-known/oauth-protected-resource",
        BASE + "/.well-known/oauth-protected-resource"
      ));
    if (res.status >= 300 && res.status < 400) {
      const loc = out.get("location");
      const mapped = loc && url.pathname === "/authorize" ?
        redirectLocation(loc, upstream) : null;
      if (loc && !mapped) return new Response("Unexpected redirect", { status: 502 });
      if (mapped) out.set("location", mapped);
    }
    if (res.ok && request.method === "GET" &&
        url.pathname.startsWith("/.well-known/oauth-")) {
      try {
        const data = metadata(await res.text(), url.pathname, upstream);
        out.set("content-type", "application/json; charset=utf-8");
        return new Response(data, { status: res.status, headers: out });
      } catch {
        return new Response("Invalid device OAuth metadata", { status: 502 });
      }
    }
    // MCP JSON-RPC and OAuth token responses are passed through unchanged.
    return new Response(res.body, { status: res.status, headers: out });
  }
};
