// The phone bridge: device pairing/enrolment routes, MCP and OAuth forwarding to the phone, vault capture of managed tokens.
import { BASE, BRIDGE_METHODS, MAX_BODY, deviceAuthorized, enc, getDeviceStub, hexDigest, noStore, otherDeviceStub, phoneAcceptsBearer, relayStore, vaultEnvironment } from "./gateway-shared.js";
import { loadVault, saveVault } from "./auth-vault.js";
import { interceptMcpSkill, skillReceiptTarget } from "./skills.js";
import { receiptFrame, receiptCallerKey, REQUIRED_SKILL_IDS, DEAD_SESSION_REASONS, RECEIPT_REASONS } from "./required-skills.js";
import { DEVICE_ID, deviceKeyValid, deviceRecords, enrollDevice, issuePairingCode } from "./devices.js";
import { isClaudeCallback, isRelayClient, relayHandle, relayMetadata, relayPhoneToken, revokeGrant } from "./relay-oauth.js";
import { parseContinuation, continuationOwner, continuationRefusal, hasContinuationMaterial, refusalId, ISOLATED_DIAGNOSTIC_META } from "./explicit-continuation.js";

// A diagnostic label, not a session id/credential; an authenticated caller can
// compare its read ACK and refusal without ever exposing the actual header.
async function onLoadTrace(session) {
  return /^[0-9a-f]{32}$/.test(session || "")
    ? (await hexDigest("appbot-onload-trace-v1|" + session)).slice(0, 16) : null;
}
// ChatGPT may create a new transport session per call. Its documented
// params._meta["openai/session"] is a conversation correlation hint, NOT
// authority. Only report a per-bearer keyed diagnostic after the phone has
// already authenticated a read receipt/refusal. Never use it in dispatch,
// receipt attribution, authorization, or session recovery.
async function hostedTrace(body, auth, env, request) {
  let value;
  try {
    const msg = JSON.parse(body);
    value = msg?.method === "tools/call" ? msg?.params?._meta?.["openai/session"] : undefined;
  } catch {}
  let conversation = value === undefined ? "absent" : "invalid";
  if (typeof value === "string" && /^[!-~]{1,256}$/.test(value)) {
    try {
      const key = await crypto.subtle.importKey("raw", enc.encode(env.DEVICE_KEY),
        { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
      const mac = await crypto.subtle.sign("HMAC", key,
        enc.encode(JSON.stringify(["appbot-hosted-conversation-diagnostic-v1", auth, value])));
      conversation = [...new Uint8Array(mac)].slice(0, 16).map(x => x.toString(16).padStart(2, "0")).join("");
    } catch { conversation = "unavailable"; }
  }
  // This is edge telemetry only, and does not verify OpenAI's certificate
  // chain or SAN. Ignore ordinary client-supplied certificate headers.
  const tls = request.cf?.tlsClientAuth;
  const cert = tls?.certPresented === "1"
    ? (tls.certVerified === "SUCCESS" && tls.certRevoked !== "1" ? "edge-verified" : "present")
    : "absent";
  // The caller's protocol header is a diagnostic hint, not a negotiated
  // version or authority. Never reflect an arbitrary supplied header value.
  const header = request.headers.get("mcp-protocol-version");
  const known = ["2024-11-05", "2025-03-26", "2025-06-18", "2025-11-25", "2026-07-28"];
  const version = header === null ? "absent" : known.includes(header) ? header : "other";
  return "host-conversation=" + conversation + " edge-client-cert=" + cert + " mcp-protocol=" + version;
}
function isOnLoadStatusProbe(body) {
  try {
    const msg = JSON.parse(body);
    const args = msg?.params?.arguments?.args;
    return msg?.method === "tools/call" && msg?.params?.name === "wkappbot_cli" &&
      (args === "apk-update status" ||
       (Array.isArray(args) && args.length === 2 && args[0] === "apk-update" && args[1] === "status"));
  } catch { return false; }
}

// Diagnostic classification only: the only named tool added is the read-only
// window list, with its existing optional arguments. No session or dispatch changes.
function namedWindowsProbe(body) {
  try {
    const m = JSON.parse(body), p = m?.params, a = p?.arguments ?? {};
    return m?.jsonrpc === "2.0" && (typeof m.id === "string" || Number.isFinite(m.id)) &&
      m.method === "tools/call" && p?.name === "a11y_windows" && a &&
      typeof a === "object" && !Array.isArray(a) && Object.keys(a).every(k => k === "budget" || k === "keep") ? m : null;
  } catch { return null; }
}

export async function bridgeRequest(request, env, url) {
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
    if (hasContinuationMaterial(body)) return continuationRefusal(refusalId(body));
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
  let body = request.method === "POST" ? await request.text() : "";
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
  // Explicit proof of possession resumes ONE previously verified phone
  // session, rather than treating caller metadata as receipt authority. All
  // phone gates continue to see their original, independently verified id.
  const continuation = url.pathname === "/mcp" && request.method === "POST" ? parseContinuation(body) : null;
  if (!continuation && hasContinuationMaterial(body)) return continuationRefusal(refusalId(body));
  let receiptSession = request.headers.get("mcp-session-id") || "";
  let continuationKey = null, continuationDeadline, continuationGeneration;
  const continuationRpc = async value => stub.fetch("https://device.internal/continuation", {
    method: "POST", body: JSON.stringify(value),
  }).then(r => r.json()).then(r => r.value).catch(() => null);
  if (continuation) {
    if (continuation.invalid || !auth || !/^[0-9a-f]{32}$/.test(receiptSession)) return continuationRefusal(continuation.id, continuation.budgetInvalid === true);
    continuationKey = await continuationOwner(auth);
    if (!continuationKey) return continuationRefusal(continuation.id);
    {
      // Authenticate current transport/bearer and require phone diagnostic-isolation support.
      // Receipt ownership alone does not establish current token validity.
      const pingId = crypto.randomUUID();
      const verified = await stub.fetch("https://device.internal/forward", { method:"POST", headers:{"content-type":"application/json"},
        body:JSON.stringify({ method:"POST", path:"/mcp", _continuationProbe:true, headers:{ authorization:auth, "mcp-session-id":receiptSession, "content-type":"application/json", accept:"application/json" },
          body:JSON.stringify({ jsonrpc:"2.0", id:pingId, method:"tools/list", params:{} }) }) })
        .then(async r => { if (!r.ok) return null; const j = await r.json(); return j?.jsonrpc === "2.0" && j.id === pingId && j.result?._meta?.[ISOLATED_DIAGNOSTIC_META] === true && !j.error ? r.headers.get("x-appbot-internal-continuation-generation") : null; }).catch(() => null);
      if (!verified) return continuationRefusal(continuation.id);
      continuationGeneration = verified;
      if (continuation.stage !== "read") {
        const claimed = await continuationRpc({ op:"claim", owner:continuationKey, ticket:continuation.ticket, stage:continuation.stage, generation:continuationGeneration });
        if (!claimed || !/^[0-9a-f]{32}$/.test(claimed.source || "") || !Number.isSafeInteger(claimed.deadline)) return continuationRefusal(continuation.id);
        receiptSession = claimed.source; continuationDeadline = claimed.deadline;
      }
    }
    // Strip the capability before local skill handling or sending to the
    // phone, the harness, its journals, or diagnostic metadata.
    body = continuation.body;
  }
  const offerContinuation = async (answered, stage, source) => {
    const content = answered?.result?.content?.[0];
    if (typeof content?.text !== "string" || (stage === "search" && enc.encode(content.text).length + 512 > continuation.budget)) return false;
    const ticket = await continuationRpc({ op:"issue", owner:continuationKey, source, stage, generation:continuationGeneration,
      ...(continuationDeadline !== undefined ? { deadline:continuationDeadline } : {}) });
    if (typeof ticket !== "string" || !/^sc1_[0-9a-f]{64}$/.test(ticket)) {
      content.text = "[explicit continuation unavailable; no new capability]\n\n" + content.text;
      return false;
    }
    content.text += "\n\n[explicit continuation: " + ticket + "; next=" + stage + "; one use; do not expose in chat or logs]";
    return true;
  };
  if (url.pathname === "/mcp" && request.method === "POST" && auth) {
    let servedSkill;
    const local = await interceptMcpSkill(body, env, skill => { servedSkill = skill; });
    if (local) {
      // The gateway answered a skill command itself: tell the phone's gate, or its on-load/skills lock never learns the session read it.
      const session = receiptSession;
      const target = skillReceiptTarget(body);
      if (target && local.ok) {
        const answered = await local.clone().json().catch(() => null);
        if (answered?.result && !answered.result.isError) {
          let status = session ? "session_header_invalid" : "session_header_missing";
          let reason, delivered;
          if (/^[0-9a-f]{32}$/.test(session)) {
            const frame = await receiptFrame(env, session, target, servedSkill);
            const owner = frame ? await receiptCallerKey(auth) : null;
            if (frame && owner) {
              delivered = await stub.fetch("https://device.internal/receipt", {
                method: "POST", body: JSON.stringify({ ...frame, owner, ...(continuation ? { _bridgeContinuation:continuationGeneration } : {}) }),
              }).then(r => r.json()).catch(() => null);
              const allowed = ["recorded", "pending_catalog", "phone_rejected", "phone_offline", "phone_busy", "ack_timeout"];
              status = allowed.includes(delivered?.status) ? delivered.status : "receipt_unconfirmed";
              if (status === "phone_rejected" && RECEIPT_REASONS.includes(delivered?.reason)) reason = delivered.reason;
            } else status = "not_receipt_eligible";
          }
          // Keep the exact returned skill body. Expose only an outcome, never the owner key,
          // session header, hash, or a grant that a client could replay.
          if (target.kind === "read" && REQUIRED_SKILL_IDS.includes(target.id)) {
            const detail = {
              session_header_missing: "MCP session header did not reach the bridge. Retrying the same read without a session will not clear the lock.",
              session_header_invalid: "The bridge did not receive a valid MCP session header.",
              pending_catalog: "The phone received the read but has not confirmed it against its current catalogue.",
              phone_rejected: "The phone did not accept this read for the current session or catalogue.",
              phone_offline: "The phone bridge is offline.",
              phone_busy: "The phone bridge is busy; retry the read on the same session.",
              ack_timeout: "The phone did not confirm receipt in time; retry the read on the same session.",
              not_receipt_eligible: "The body did not qualify for a receipt against the active catalogue.",
              receipt_unconfirmed: "The phone did not confirm whether it recorded this read.",
            };
            // The phone no longer holds this session (restart, expiry, or a bearer refreshed since initialize). The gateway answered the read
            // itself, so the client would never get the 404 that makes it re-initialize; answer as the phone would. Nothing is granted.
            if (DEAD_SESSION_REASONS.includes(reason)) {
              // Unknown, foreign and expired answer alike: a difference would tell a caller whether a session id is another
              // owner's. The category stays in the operator log (fixed words only, no ids).
              console.log("on-load receipt refused: " + reason);
              return Response.json({ jsonrpc: "2.0", id: answered.id ?? null, error: { code: -32001, message: "session not found" } },
                { status: 404, headers: { "Cache-Control": "no-store" } });
            }
            const trace = status === "recorded" ? await onLoadTrace(session) : null;
            if (trace) {
              // Explicit success is necessary: a plain body was previously
              // indistinguishable from a cached or separately served skill.
              answered.result.content[0].text = "[on-load read confirmed] trace=" + trace +
                " (diagnostic only; same MCP session required). " +
                await hostedTrace(body, auth, env, request) + "\n\n" + answered.result.content[0].text;
            } else if (detail[status]) {
              // Some clients expose only the first text block or truncate at a byte budget.
              // Put the non-secret failure before the unmodified body, not in a second
              // block that can vanish. This is a diagnostic, never a receipt.
              answered.result.content[0].text = "[on-load read not confirmed] " + detail[status] + (reason ? " (reason: " + reason + ")" : "") + "\n\n" + answered.result.content[0].text;
            }
            answered.result._meta = { ...answered.result._meta, "appbot/onLoadReceipt": { status,
              ...(reason ? { reason } : {}), ...(trace ? { trace } : {}) } };
            if (continuation?.stage === "read") {
              if (status !== "recorded" || delivered?.generation !== continuationGeneration) return continuationRefusal(continuation.id);
              continuationGeneration = delivered.generation;
              await offerContinuation(answered, "search", session);
            }
            return Response.json(answered, { headers: local.headers });
          }
          if (continuation?.stage === "search") {
            // A search frame is queued on the existing authenticated socket.
            // It is NOT proof of permission: the phone gate checks it before
            // the next status request. Failure or lost socket fails closed.
            if (delivered?.sent !== true || delivered.generation !== continuationGeneration) return continuationRefusal(continuation.id);
            await offerContinuation(answered, "status", session);
            return Response.json(answered, { headers: local.headers });
          }
        }
      }
      return continuation ? continuationRefusal(continuation.id) : local;
    }
  }
  if (continuation && continuation.stage !== "status") return continuationRefusal(continuation.id);
  const headers = {};
  for (const name of ["authorization", "content-type", "accept",
                      "mcp-protocol-version", "mcp-session-id"]) {
    const value = name === "authorization" ? auth : name === "mcp-session-id" ? receiptSession : request.headers.get(name);
    if (value) headers[name] = value;
  }
  const reply = await stub.fetch("https://device.internal/forward", {
    method: "POST", headers: { "content-type": "application/json" },
    redirect: "manual", // OAuth authorization 302 must reach the client, never be followed by the gateway.
    body: JSON.stringify({ method: request.method, path: url.pathname + url.search,
                           headers, body, ...(continuation ? { _continuationGeneration: continuationGeneration } : {}) })
  });
  if (relayGrant && reply.status === 401) await revokeGrant(store, relayGrant.grantId); // phone token revoked in the app
  const namedProbe = url.pathname === "/mcp" && request.method === "POST" ? namedWindowsProbe(body) : null;
  if (url.pathname === "/mcp" && request.method === "POST" && auth && reply.ok && (isOnLoadStatusProbe(body) || namedProbe)) {
    const trace = await onLoadTrace(headers["mcp-session-id"]);
    if (trace) {
      const answered = await reply.clone().json().catch(() => null);
      const first = answered?.result?.content?.[0];
      // A real skills-lock refusal is emitted only after phone authentication
      // and session verification. This does not turn any refusal into success.
      if ((!namedProbe || (answered?.jsonrpc === "2.0" && answered.id === namedProbe.id && !("error" in answered))) &&
          answered?.result?.isError === true && typeof first?.text === "string" &&
          first.text.startsWith("REFUSED[skills-lock]:")) {
        first.text += "\n[on-load refusal diagnostic] " + await hostedTrace(body, auth, env, request) + " trace=" + trace;
        const outHeaders = new Headers(reply.headers);
        outHeaders.delete("content-length");
        return Response.json(answered, { status: reply.status, headers: outHeaders });
      }
    }
  }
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
