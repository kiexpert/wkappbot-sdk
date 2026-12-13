// HTTP and MCP layer of the bell: REST /v1 is the source contract, the MCP notify_* tools map one to one onto it.
// ownerId comes from the token; the DO for that owner authenticates the pairing. Nothing here logs a body.
import { parseToken, newOwnerId, OWNER_RE, sha256Hex, SEND_ROUTES } from "./bell.js";

const json = (body, status = 200, headers = {}) => new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json", ...headers } });
const out = r => json(r.body, r.status, r.status === 429 ? { "retry-after": String(r.body.retryAfter ?? 1) } : {});

export const TOOLS = [
  ["notify_recipients", "List the other AIs of this owner: ready (listening) or paired_offline, with how each wakes. (GET /v1/recipients)", {}, []],
  ["notify_send", "Send one ciphertext message (text = base64url-style ciphertext) to exactly one recipient. Retry-safe by requestId. (POST /v1/events)", { recipientId: { type: "string" }, text: { type: "string" }, requestId: { type: "string" }, kind: { type: "string" }, expiresInSeconds: { type: "integer" }, route: { type: "string", enum: SEND_ROUTES } }, ["recipientId", "text", "requestId"]],
  ["notify_receive", "Fetch your inbox page. The first call registers you as a live recipient; every call renews a 45 s presence lease. Optional wake: the id of a wake target the owner registered (never a URL). Listing is not an ACK. (GET /v1/inbox)", { cursor: { type: "integer" }, max: { type: "integer" }, wake: { type: "string" } }, []],
  ["notify_ack", "Acknowledge an event (idempotent). Not 'read', not 'done'. (POST /v1/events/{eventId}/ack)", { eventId: { type: "string" } }, ["eventId"]],
  ["notify_status", "Route states and the three evidence records of an event you sent. (GET /v1/events/{eventId})", { eventId: { type: "string" } }, ["eventId"]],
].map(([name, description, properties, required]) => ({ name, description, inputSchema: { type: "object", properties, required }, annotations: { readOnlyHint: name === "notify_recipients" || name === "notify_status" } }));

// Calls the owner's DO. `op` + args; the DO returns {status, body}.
async function ownerCall(env, ownerId, op, args = {}) {
  const stub = env.OWNER.get(env.OWNER.idFromName(ownerId));
  const r = await stub.fetch("https://owner.internal/", { method: "POST", body: JSON.stringify({ op, ...args }) });
  return r.json();
}

async function authed(request, env) {
  const t = parseToken(request.headers.get("authorization"));
  if (!t) return null;
  const r = await ownerCall(env, t.ownerId, "auth", { pairingId: t.pairingId, secret: t.secret });
  return r.ok ? { ownerId: t.ownerId, pairingId: t.pairingId } : null;
}
const unauthorized = () => json({ error: "unauthorized" }, 401, { "www-authenticate": 'Bearer realm="wksig-bell"' });

async function adminOk(request, env) {
  const key = request.headers.get("x-bell-admin") || "";
  return !!env.BELL_ADMIN_KEY && (await sha256Hex(key)) === (await sha256Hex(env.BELL_ADMIN_KEY));
}

// MCP wrappers: each tool is exactly one /v1 operation.
async function mcp(request, env, me) {
  let msg; try { msg = await request.json(); } catch { return json({ error: "bad_json" }, 400); }
  const id = msg?.id ?? null;
  const rawHeader = request.headers.get("mcp-session-id");
  // The session id is verified against owner + pairing BEFORE anything else (gate, logging, tools). One indistinguishable answer for an unknown,
  // another pairing's, an expired and a malformed id; a storage failure refuses (fail closed); a rejected id never becomes a fresh session.
  const notFound = () => json({ jsonrpc: "2.0", id: null, error: { code: -32001, message: "session not found" } }, 404);
  const unavailable = () => json({ jsonrpc: "2.0", id: null, error: { code: -32002, message: "session check unavailable" } }, 503);
  let header; // the verified session id, or undefined = the explicit legacy session
  if (msg?.method === "initialize") {
    try { header = (await ownerCall(env, me.ownerId, "msession_open", { me })).body?.id; } catch { return unavailable(); }
    if (typeof header !== "string") return unavailable();
  } else if (rawHeader !== null) {
    let ok; try { ok = (await ownerCall(env, me.ownerId, "msession_check", { me, id: rawHeader })).body?.ok === true; } catch { return unavailable(); }
    if (!ok) return notFound();
    header = rawHeader;
  }
  // recording is best effort and never changes the answer
  const slog = events => ownerCall(env, me.ownerId, "slog", { me, header, events }).then(r => r.body?.sessionId ?? null, () => null);
  const rpc = (result, extra = {}) => json({ jsonrpc: "2.0", id, result }, 200, extra);
  switch (msg?.method) {
    case "initialize": {
      await slog([{ kind: "init", protocolVersion: msg.params?.protocolVersion ?? null, clientInfo: msg.params?.clientInfo ?? null, claudeSessionId: msg.params?._meta?.claudeSessionId }]);
      return rpc({ protocolVersion: "2025-03-26", capabilities: { tools: {} }, serverInfo: { name: "wksig-bell", version: "0.1.0" } }, { "mcp-session-id": header });
    }
    case "notifications/initialized": return new Response(null, { status: 202 });
    case "tools/list": return rpc({ tools: TOOLS });
    case "tools/call": {
      const a = msg.params?.arguments || {};
      const mt = msg.params?._meta || {}, tool = msg.params?.name;
      // the harness gate runs where the call lands: it records the tool_use row, then judges the call (harness-core) before anything runs
      const g = await ownerCall(env, me.ownerId, "sgate", { me, header, id, tool, args: a, claudeSessionId: mt.claudeSessionId, claudeToolUseId: mt.claudeToolUseId ?? mt["claudecode/toolUseId"] }).then(x => x.body || { verdict: "allow" }, () => ({ verdict: "allow" }));
      let result;
      if (g.verdict === "block") result = { content: [{ type: "text", text: g.text || "blocked by harness" }], isError: true };
      else {
        let r;
        switch (tool) {
          case "notify_recipients": r = await ownerCall(env, me.ownerId, "recipients", { me }); break;
          case "notify_send": r = await ownerCall(env, me.ownerId, "send", { me, body: { version: 1, requestId: a.requestId, to: { pairingId: a.recipientId }, kind: a.kind || "message", message: { d: a.text }, expiresInSeconds: a.expiresInSeconds, route: a.route } }); break;
          case "notify_receive": r = await ownerCall(env, me.ownerId, "inbox", { me, q: { cursor: Number(a.cursor) || 0, limit: Number(a.max) || 16, wake: a.wake } }); break;
          case "notify_ack": r = await ownerCall(env, me.ownerId, "ack", { me, eventId: String(a.eventId || a.messageId || "") }); break;
          case "notify_status": r = await ownerCall(env, me.ownerId, "event", { me, eventId: String(a.eventId || a.messageId || "") }); break;
          default: r = { status: 404, body: { error: "unknown_tool", message: "unknown tool: " + tool } };
        }
        result = { content: [{ type: "text", text: JSON.stringify(r.body) }], isError: r.status >= 400 };
      }
      await slog([{ kind: "result", id, result }]);
      return rpc(result);
    }
    default: return json({ jsonrpc: "2.0", id, error: { code: -32601, message: "method not found" } });
  }
}

// GET /v1/sessions (list) and /v1/sessions/<id>.jsonl (stream). The owner is always the token's (or the admin's explicit) owner, so nobody reads another owner's files.
async function sessionsResponse(env, ownerId, rest, who) {
  if (rest === "" || rest === "/") return out(await ownerCall(env, ownerId, "slist", who));
  const m = /^\/([^/]{1,200})\.jsonl$/.exec(rest);
  if (!m) return json({ error: "not_found" }, 404);
  const r = await ownerCall(env, ownerId, "sread", { ...who, id: decodeURIComponent(m[1]) });
  return r.status === 200 ? new Response(r.body.jsonl, { headers: { "content-type": "application/x-ndjson; charset=utf-8", "cache-control": "no-store" } }) : out(r);
}

// Returns a Response, or null when the path is not a bell path (the relay keeps its own routes).
export async function bellFetch(request, env) {
  const url = new URL(request.url), path = url.pathname, method = request.method;
  if (!(path.startsWith("/v1/") || path === "/mcp" || path === "/bell/mcp")) return null;
  if (!env.OWNER) return json({ error: "bell_not_configured" }, 503);
  // owner-only administration
  if (path === "/v1/admin/pairings" && method === "POST") {
    if (!(await adminOk(request, env))) return unauthorized();
    const b = await request.json().catch(() => ({}));
    const ownerId = OWNER_RE.test(b.ownerId || "") ? b.ownerId : newOwnerId();
    const r = await ownerCall(env, ownerId, "create", { label: b.label, secretHash: b.secretHash, scopes: b.scopes });
    if (r.error) return json(r, r.error === "label_taken" ? 409 : 400);
    // with a client-held secret nothing secret is returned: the AI forms its token as <ownerId>.<pairingId>.<its own secret>
    if (r.secret === null) return json({ ownerId, pairingId: r.pairingId, label: String(b.label || ""), existing: !!r.existing, tokenFormat: "<ownerId>.<pairingId>.<your secret>" }, r.existing ? 200 : 201);
    return json({ ownerId, pairingId: r.pairingId, token: `${ownerId}.${r.pairingId}.${r.secret}`, label: String(b.label || "") }, 201);
  }
  if (path === "/v1/admin/targets" && method === "POST") { // register a wake target: {ownerId, id, kind: pr_comment|sse, ref: "owner/repo#number"}
    if (!(await adminOk(request, env))) return unauthorized();
    const b = await request.json().catch(() => ({}));
    if (!OWNER_RE.test(b.ownerId || "")) return json({ error: "invalid_arguments" }, 400);
    return out(await ownerCall(env, b.ownerId, "target", { id: b.id, kind: b.kind, ref: b.ref }));
  }
  if (path === "/v1/admin/sessions" || path.startsWith("/v1/admin/sessions/")) { // owner-side read of every session of one owner
    if (!(await adminOk(request, env))) return unauthorized();
    const o = url.searchParams.get("ownerId") || "";
    if (!OWNER_RE.test(o)) return json({ error: "invalid_arguments" }, 400);
    return sessionsResponse(env, o, path.slice("/v1/admin/sessions".length), { admin: true });
  }
  if (path === "/v1/admin/revoke" && method === "POST") {
    if (!(await adminOk(request, env))) return unauthorized();
    const b = await request.json().catch(() => ({}));
    if (!OWNER_RE.test(b.ownerId || "")) return json({ error: "invalid_arguments" }, 400);
    return out(await ownerCall(env, b.ownerId, "revoke", { pairingId: String(b.pairingId || "") }));
  }
  // Only a recipient owner/admin may bind their mailbox to a pre-registered target.
  if (path === "/v1/admin/open-wake" && method === "POST") {
    if (!(await adminOk(request, env))) return unauthorized();
    const b = await request.json().catch(() => null);
    const m = /^([0-9a-f]{16})\.[A-Za-z0-9_-]{8,64}$/.exec(b?.address || "");
    if (!m || !Object.hasOwn(b, "targetId") || (b.targetId !== null && typeof b.targetId !== "string")) return json({ error: "invalid_arguments" }, 400);
    if (b.targetId !== null && (typeof env.BELL_WAKE_PAT !== "string" || !env.BELL_WAKE_PAT.trim())) {
      return json({ error: "pr_wake_not_configured" }, 503);
    }
    return out(await ownerCall(env, m[1], "open_wake_config", { address: b.address, targetId: b.targetId }));
  }
  // The OPEN mailbox: anyone may send, no pairing and no token; the signature, the rate limits and the recipient's block list are the guards (open-mailbox.js).
  const om = /^\/v1\/open\/([0-9a-f]{16}\.[A-Za-z0-9_-]{8,64})$/.exec(path);
  if (om && method === "POST") {
    const text = await request.text().catch(() => ""); if (text.length > 16_384) return json({ error: "too_large" }, 413);
    let msg; try { msg = JSON.parse(text); } catch { return json({ error: "bad_json" }, 400); }
    return out(await ownerCall(env, om[1].slice(0, 16), "open_deliver", { address: om[1], msg }));
  }
  const me = await authed(request, env);
  if (!me) return unauthorized();
  // owner side of the open mailbox (the owner's own bell token; another owner's address is simply not found)
  if (path.startsWith("/v1/open/")) {
    if (path === "/v1/open/mailboxes" && method === "GET") return out(await ownerCall(env, me.ownerId, "open_boxes", {}));
    if (path === "/v1/open/blocks" && method === "GET") return out(await ownerCall(env, me.ownerId, "open_blocks", {}));
    if (path === "/v1/open/blocks" && method === "POST") { const b = await request.json().catch(() => ({})); return out(await ownerCall(env, me.ownerId, "open_block", { keyId: b.keyId, note: b.note })); }
    const ub = /^\/v1\/open\/blocks\/([0-9a-f]{16})$/.exec(path);
    if (ub && method === "DELETE") return out(await ownerCall(env, me.ownerId, "open_unblock", { keyId: ub[1] }));
    const ib = /^\/v1\/open\/([0-9a-f]{16}\.[A-Za-z0-9_-]{8,64})\/inbox$/.exec(path);
    if (ib && method === "GET" && ib[1].slice(0, 16) === me.ownerId) return out(await ownerCall(env, me.ownerId, "open_inbox", { address: ib[1], cursor: Number(url.searchParams.get("cursor")) || 0, limit: Number(url.searchParams.get("limit")) || 50 }));
    return json({ error: "not_found" }, 404);
  }
  if ((path === "/mcp" || path === "/bell/mcp") && method === "POST") return mcp(request, env, me);
  if ((path === "/v1/sessions" || path.startsWith("/v1/sessions/")) && method === "GET") return sessionsResponse(env, me.ownerId, path.slice("/v1/sessions".length), { me });
  if (path === "/v1/recipients" && method === "GET") return out(await ownerCall(env, me.ownerId, "recipients", { me }));
  if (path === "/v1/events" && method === "POST") {
    const body = await request.json().catch(() => null);
    return out(await ownerCall(env, me.ownerId, "send", { me, body }));
  }
  if (path === "/v1/stream" && method === "GET") { // SSE hints for the caller's own pairing; the subscription is chosen by the auth result, never by the URL
    const stub = env.OWNER.get(env.OWNER.idFromName(me.ownerId));
    return stub.fetch(new Request("https://owner.internal/stream", { headers: { "x-bell-pairing": me.pairingId }, signal: request.signal }));
  }
  if (path === "/v1/inbox" && method === "GET") {
    const wake = url.searchParams.has("wake") ? url.searchParams.get("wake") : undefined;
    return out(await ownerCall(env, me.ownerId, "inbox", { me, q: { cursor: Number(url.searchParams.get("cursor")) || 0, limit: Number(url.searchParams.get("limit")) || 16, wake } }));
  }
  const m = /^\/v1\/events\/([0-9a-f]{24})(\/ack)?$/.exec(path);
  if (m && m[2] && method === "POST") return out(await ownerCall(env, me.ownerId, "ack", { me, eventId: m[1] }));
  if (m && !m[2] && method === "GET") return out(await ownerCall(env, me.ownerId, "event", { me, eventId: m[1] }));
  return json({ error: "not_found" }, 404);
}
