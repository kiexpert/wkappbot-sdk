// Worker-side OAuth for the claude.ai custom connector (owner order, PR 0).
//
// Why: the connector's own OAuth token never worked against the phone (401), because the
// phone only knows tokens it issued itself. Here the Worker completes the OAuth flow:
//   1. /register  - dynamic client registration (Claude callback URLs only).
//   2. /authorize - the owner pastes the phone-issued token ONCE on this page.
//   3. /token     - the Worker issues its OWN long-lived access token and a refresh token
//                   that never expires and is never rotated; both map to the phone token.
//   4. /mcp       - a relay token is swapped for the stored phone token before forwarding.
//   5. /revoke    - ends a grant (RFC 7009). A phone token that stops working ends it too.
// Records live in the device Durable Object storage (no extra binding, no secret in git).
// Only SHA-256 hashes of relay tokens are stored; the phone token is stored as given.
// Relay client ids start with "rly_" so the phone-owned flow (ChatGPT, SDK sessions) keeps working.

export const RELAY_ACCESS_MS = 365 * 86_400_000;
const CODE_MS = 10 * 60_000;
const CLAUDE_CALLBACKS = new Set([
  "https://claude.ai/api/mcp/auth_callback", "https://claude.com/api/mcp/auth_callback"]);
const enc = new TextEncoder();

const hex = bytes => [...new Uint8Array(bytes)].map(b => b.toString(16).padStart(2, "0")).join("");
const sha256 = async v => hex(await crypto.subtle.digest("SHA-256", enc.encode(v)));
const random = n => hex(crypto.getRandomValues(new Uint8Array(n)));
const b64url = bytes => btoa(String.fromCharCode(...new Uint8Array(bytes)))
  .replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
const noStore = { "Cache-Control": "no-store" };
const json = (obj, status = 200) => Response.json(obj, { status, headers: noStore });
const oauthError = (error, status = 400) => json({ error }, status);

export const isRelayClient = id => /^rly_[0-9a-f]{32}$/.test(id || "");
export const isRelayToken = t => /^rly_(?:at|rt)_[0-9a-f]{64}$/.test(t || "");

export function isClaudeCallback(value) {
  try {
    const u = new URL(value);
    return u.protocol === "https:" && !u.port && !u.username && !u.password &&
      CLAUDE_CALLBACKS.has(u.origin + u.pathname) && !u.search && !u.hash;
  } catch { return false; }
}

export function relayMetadata(base, path) {
  if (path === "/.well-known/oauth-authorization-server") return {
    issuer: base, authorization_endpoint: base + "/authorize", token_endpoint: base + "/token",
    registration_endpoint: base + "/register", revocation_endpoint: base + "/revoke",
    response_types_supported: ["code"], grant_types_supported: ["authorization_code", "refresh_token"],
    code_challenge_methods_supported: ["S256"], token_endpoint_auth_methods_supported: ["none"],
    scopes_supported: ["appbot:control"]
  };
  return { resource: base + "/mcp", authorization_servers: [base], scopes_supported: ["appbot:control"],
           bearer_methods_supported: ["header"] };
}

const esc = s => String(s).replace(/[&<>"']/g, c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
const AUTH_FIELDS = ["client_id", "redirect_uri", "state", "code_challenge", "code_challenge_method", "scope", "response_type"];

function authorizePage(params, message) {
  const hidden = AUTH_FIELDS.map(k => `<input type="hidden" name="${k}" value="${esc(params.get(k) || "")}">`).join("");
  return new Response(`<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>AppBot connector</title><body style="font:16px system-ui;max-width:32rem;margin:2rem auto;padding:0 16px">
<h1>Connect Claude to your AppBot phone</h1>
<p>Paste the access token shown in the AppBot app (Settings, Relay token). It is kept on this Worker and
never shown again. You can revoke it in the app at any time.</p>${message ? `<p><b>${esc(message)}</b></p>` : ""}
<form method="post" action="/authorize">${hidden}
<input name="phone_token" type="password" autocomplete="off" required style="width:100%;padding:8px" placeholder="phone token">
<p><button type="submit" style="padding:8px 16px">Authorize</button></p></form></body>`,
    { status: 200, headers: { ...noStore, "Content-Type": "text/html; charset=utf-8",
      "Content-Security-Policy": "default-src 'none'; style-src 'unsafe-inline'; form-action 'self' https://claude.ai https://claude.com",
      "X-Frame-Options": "DENY", "Referrer-Policy": "no-referrer" } });
}

// store: { get(key), put(key, value), delete(key) } over durable storage.
// checkPhone(token): resolves true when the phone accepts the token (online and valid).
export async function relayHandle(request, url, ctx) {
  const { store, base, now, checkPhone } = ctx;
  const path = url.pathname;
  const clientOf = async id => (isRelayClient(id) ? await store.get("client:" + id) : null);

  if (path === "/register" && request.method === "POST") {
    let reg;
    try { reg = JSON.parse(await request.text()); } catch { return oauthError("invalid_client_metadata"); }
    const uris = reg?.redirect_uris;
    if (!Array.isArray(uris) || !uris.length || uris.length > 4 || !uris.every(isClaudeCallback))
      return oauthError("invalid_redirect_uri");
    const client_id = "rly_" + random(16);
    await store.put("client:" + client_id, { redirect_uris: uris, created_at: now() });
    return json({ client_id, redirect_uris: uris, token_endpoint_auth_method: "none",
      grant_types: ["authorization_code", "refresh_token"], response_types: ["code"],
      scope: "appbot:control" }, 201);
  }

  if (path === "/authorize") {
    const form = request.method === "POST" ? new URLSearchParams(await request.text()) : url.searchParams;
    const client = await clientOf(form.get("client_id"));
    const redirect = form.get("redirect_uri");
    if (!client || !client.redirect_uris.includes(redirect)) return new Response("Invalid client or redirect", { status: 400 });
    if (form.get("response_type") !== "code" || form.get("code_challenge_method") !== "S256" ||
        !/^[A-Za-z0-9_-]{43,128}$/.test(form.get("code_challenge") || ""))
      return new Response("PKCE S256 required", { status: 400 });
    if (request.method === "GET") return authorizePage(form, "");
    const phone = (form.get("phone_token") || "").trim();
    if (!/^[\x21-\x7e]{16,4096}$/.test(phone) || !(await checkPhone(phone)))
      return authorizePage(form, "The phone rejected that token (or the phone is offline). Try again.");
    const code = "rly_cd_" + random(32);
    await store.put("code:" + (await sha256(code)), { client_id: form.get("client_id"), redirect_uri: redirect,
      code_challenge: form.get("code_challenge"), phone_token: phone, expires_at: now() + CODE_MS });
    const target = new URL(redirect);
    target.searchParams.set("code", code);
    if (form.get("state")) target.searchParams.set("state", form.get("state"));
    target.searchParams.set("iss", base);
    return new Response(null, { status: 302, headers: { ...noStore, Location: target.toString() } });
  }

  if (path === "/token" && request.method === "POST") {
    const form = new URLSearchParams(await request.text());
    const grant = form.get("grant_type");
    if (grant === "authorization_code") {
      const key = "code:" + (await sha256(form.get("code") || ""));
      const rec = await store.get(key);
      if (rec) await store.delete(key); // single use, consumed before any check
      if (!rec || rec.expires_at < now() || rec.client_id !== form.get("client_id") ||
          rec.redirect_uri !== form.get("redirect_uri")) return oauthError("invalid_grant");
      const verifier = form.get("code_verifier") || "";
      if (!/^[A-Za-z0-9._~-]{43,128}$/.test(verifier) ||
          b64url(await crypto.subtle.digest("SHA-256", enc.encode(verifier))) !== rec.code_challenge)
        return oauthError("invalid_grant");
      const refresh = "rly_rt_" + random(32);
      const grantId = random(12);
      await store.put("grant:" + grantId, { client_id: rec.client_id, phone_token: rec.phone_token,
        refresh_hash: await sha256(refresh), created_at: now() });
      await store.put("refresh:" + (await sha256(refresh)), grantId);
      return issue(store, grantId, refresh, now);
    }
    if (grant === "refresh_token") {
      const refresh = form.get("refresh_token") || "";
      const grantId = isRelayToken(refresh) ? await store.get("refresh:" + (await sha256(refresh))) : null;
      const rec = grantId && await store.get("grant:" + grantId);
      if (!rec || rec.client_id !== form.get("client_id")) return oauthError("invalid_grant");
      return issue(store, grantId, refresh, now); // same refresh token: retry-safe, never rotated
    }
    return oauthError("unsupported_grant_type");
  }

  if (path === "/revoke" && request.method === "POST") {
    const token = new URLSearchParams(await request.text()).get("token") || "";
    if (isRelayToken(token)) {
      const h = await sha256(token);
      const grantId = (await store.get("refresh:" + h)) || (await store.get("access:" + h))?.grant_id;
      await revokeGrant(store, grantId);
    }
    return new Response(null, { status: 200, headers: noStore }); // RFC 7009: always 200
  }
  return null;
}

async function issue(store, grantId, refresh, now) {
  const access = "rly_at_" + random(32);
  const t = now();
  await store.put("access:" + (await sha256(access)), { grant_id: grantId, expires_at: t + RELAY_ACCESS_MS });
  const rec = await store.get("grant:" + grantId);
  // keep the newest 4 accesses valid so a lost response never locks the owner out
  const list = [...(rec.access_hashes || []), await sha256(access)];
  while (list.length > 4) await store.delete("access:" + list.shift());
  await store.put("grant:" + grantId, { ...rec, access_hashes: list });
  return json({ access_token: access, token_type: "Bearer", expires_in: RELAY_ACCESS_MS / 1000,
                refresh_token: refresh, scope: "appbot:control" });
}

export async function revokeGrant(store, grantId) {
  if (!grantId) return;
  const rec = await store.get("grant:" + grantId);
  if (!rec) return;
  for (const h of rec.access_hashes || []) await store.delete("access:" + h);
  await store.delete("refresh:" + rec.refresh_hash);
  await store.delete("grant:" + grantId);
}

// Resolve a relay bearer to {phone, grantId}, or null (unknown, revoked, expired).
export async function relayPhoneToken(store, bearer, now) {
  if (!/^rly_at_[0-9a-f]{64}$/.test(bearer || "")) return null;
  const a = await store.get("access:" + (await sha256(bearer)));
  if (!a || a.expires_at < now()) return null;
  const phone = (await store.get("grant:" + a.grant_id))?.phone_token;
  return phone ? { phone, grantId: a.grant_id } : null;
}
