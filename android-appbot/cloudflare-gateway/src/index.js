import { bridgeRequest } from "./bridge.js";
import { handleOwnerProbe, refreshManagedSessions } from "./owner-probe.js";
import { BASE, getDeviceStub, hexDigest, vaultEnvironment } from "./gateway-shared.js";
import { loadVault } from "./auth-vault.js";
import { skillsHttp } from "./skills.js";
import { requiredHttp, REQUIRED_SKILL_IDS } from "./required-skills.js";
import { handleSeatToken } from "./seat.js";
import { handleQa } from "./qa.js";
import { handleWebhook } from "./github-notice.js";
import { helpResponse } from "./public-help.js";
import { handleChat, budgetCall } from "./qwen.js";
import { handleSettings, isSettingsPath } from "./settings.js";
import { hasContinuationMaterial, continuationRefusal, refusalId } from "./explicit-continuation.js";
export { DeviceConnection } from "./device-connection.js";

// Single-phone MCP + OAuth gateway. Device owns authorization and executes tools.
// Credentials are forwarded ONLY to the explicitly configured Cloudflare quick tunnel.
// No arbitrary upstream override, unauthenticated control route, or origin redirects.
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

// RFC 8252 loopback callbacks the phone OAuth server registers for a local CLI (for example the Codex CLI): plain
// http, 127.0.0.1 or localhost, an explicit unprivileged port, /callback or /callback/<id>, no credentials or fragment.
// The same shape as the phone's OAuthClientRules.LOOPBACK, so the tunnel road and the bridge road both carry it.
// The raw text before the query must match that shape exactly, and WHATWG URL parsing must reproduce the same
// canonical origin + path: normalized look-alikes (uppercase scheme or host, leading-zero port, backslash, stripped
// tab/CR/LF, dot segments, 127.1 or a decimal IP) are refused.
const LOOPBACK_PREFIX = /^http:\/\/(127\.0\.0\.1|localhost):([1-9][0-9]{3,4})(\/callback(?:\/[A-Za-z0-9_-]{8,64})?)$/;

function isLoopbackCallback(value) {
  if (/[\s\u0000-\u001f\u007f\\#]/.test(value)) return false;
  const cut = value.indexOf("?");
  const raw = cut < 0 ? value : value.slice(0, cut);
  const m = LOOPBACK_PREFIX.exec(raw);
  if (!m) return false;
  const port = Number(m[2]);
  if (!Number.isInteger(port) || port < 1024 || port > 65535) return false;
  let u;
  try { u = new URL(value); } catch { return false; }
  if (u.protocol !== "http:" || u.username || u.password || u.hash) return false;
  if (u.hostname !== m[1] || u.port !== m[2] || u.pathname !== m[3]) return false;
  if (u.origin + u.pathname !== raw) return false;
  return u;
}

export function redirectLocation(value, upstream) {
  // Phone OAuth authorizes only the ChatGPT and Claude callbacks and a strict loopback callback. Never create open redirects.
  const loopback = isLoopbackCallback(value);
  if (loopback) {
    if (loopback.searchParams.get("iss") === upstream) loopback.searchParams.set("iss", BASE);
    return loopback.toString();
  }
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
    // Red-check triage for this repository's own workflow (GitHub OIDC, no shared secret); see qa.js.
    if (url.pathname === "/qa" && request.method === "POST") {
      if (!env.DEVICE) return new Response("Unavailable", { status: 503 }); // no daily counter, no call
      return handleQa(request, env, { count: async () => (await getDeviceStub(env).fetch("https://device.internal/qa-count",
        { method: "POST", body: JSON.stringify({ now: Date.now() }) })).json(), spend: budgetCall(env) });
    }
    // The owner's own Qwen, OpenAI shape, behind the owner check of /mcp; see qwen.js.
    if (url.pathname === "/v1/chat/completions") {
      if (!env.DEVICE) return new Response("Unavailable", { status: 503 }); // no owner check and no budget, no call
      return handleChat(request, env);
    }
    // GitHub webhook to the AI mailbox; answers 404 until the owner sets it up. See github-notice.js.
    if (url.pathname === "/github/webhook") return handleWebhook(request, env);
    // Shared settings and the sealed store, owner only; see settings.js.
    if (isSettingsPath(url.pathname)) {
      if (!env.DEVICE) return new Response("Unavailable", { status: 503 });
      return handleSettings(request, env);
    }
    // Narrow owner CI probe; never return screen contents or OAuth credentials.
    if (url.pathname === "/owner-probe" && request.method === "POST") return handleOwnerProbe(request, env, url, bridgeConfigured);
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
    if (url.pathname === "/skills/mcp") return skillsHttp(request, env, REQUIRED_SKILL_IDS);
    if (url.pathname === "/skills/required") return requiredHttp(request, env);
    if (url.pathname === "/health" && request.method === "GET") {
      const online = bridgeConfigured ? await getDeviceStub(env).fetch("https://device.internal/status").then(r => r.json()).catch(() => ({ online: false })) : { online: false };
      return Response.json({ gateway: true, configured: bridgeConfigured || !!upstream,
        transport: bridgeConfigured ? "websocket" : "tunnel",
        deviceOnline: !!online.online }, {
        headers: { "Cache-Control": "no-store" }
      });
    }
    if (url.pathname === "/" && request.method === "GET") return helpResponse();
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
      } else if (url.pathname === "/mcp" && request.method === "POST") {
        if (Number(request.headers.get("content-length")) > 1048576) return new Response("Request too large", { status:413 });
        body = await request.text();
        if (body.length > 1048576) return new Response("Request too large", { status:413 });
        if (hasContinuationMaterial(body)) return continuationRefusal(refusalId(body));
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
