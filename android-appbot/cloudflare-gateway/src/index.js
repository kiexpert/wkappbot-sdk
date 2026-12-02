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

function redirectLocation(value, upstream) {
  // Phone OAuth authorizes only ChatGPT callback URLs. Never create open redirects.
  let u;
  try { u = new URL(value); } catch { return null; }
  if (u.protocol !== "https:" || u.hostname !== "chatgpt.com" ||
      (u.pathname !== "/connector_platform_oauth_redirect" &&
       !/^\/connector\/oauth\/[A-Za-z0-9_-]{8,160}$/.test(u.pathname))) return null;
  if (u.searchParams.get("iss") === upstream) u.searchParams.set("iss", BASE);
  return u.toString();
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.origin !== BASE) return new Response("Unknown gateway origin", { status: 421 });
    const upstream = deviceOrigin(env);
    if (url.pathname === "/health" && request.method === "GET") {
      return Response.json({ gateway: true, configured: !!upstream }, {
        headers: { "Cache-Control": "no-store" }
      });
    }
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
