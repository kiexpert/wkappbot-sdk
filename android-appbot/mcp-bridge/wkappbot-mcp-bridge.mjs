#!/usr/bin/env node
// stdio MCP bridge for the AppBot phone gateway. No dependencies (Node >= 18).
// Claude Code speaks newline-delimited JSON-RPC on stdin/stdout; every request is
// forwarded to the gateway /mcp with a bearer, or to the public /skills/mcp when no
// token is stored, so the server always loads. Tokens are read from a 0600 file
// (APPBOT_TOKEN_FILE, default <home>/.wkappbot/appbot-token.json) and never printed.
import { readFileSync, writeFileSync, mkdirSync, chmodSync } from "node:fs";
import { homedir } from "node:os";
import { dirname, join } from "node:path";
import { createInterface } from "node:readline";
import { createHmac, randomBytes } from "node:crypto";
import { openSessionProfile } from "./session-profile.mjs";

const BASE = (process.env.APPBOT_GATEWAY || "https://wkappbot-mcp.kiexpert.workers.dev").replace(/\/$/, "");
const TOKEN_FILE = process.env.APPBOT_TOKEN_FILE || join(homedir(), ".wkappbot", "appbot-token.json");

export function loadToken(file = TOKEN_FILE) {
  try { return JSON.parse(readFileSync(file, "utf8")); } catch { return null; }
}
export function saveToken(tok, file = TOKEN_FILE) {
  mkdirSync(dirname(file), { recursive: true, mode: 0o700 });
  writeFileSync(file, JSON.stringify(tok), { mode: 0o600 });
  try { chmodSync(file, 0o600); } catch {}
}
// Seat mode: APPBOT_SEAT_ID + APPBOT_SEAT_KEY (from the seat'"'"'s secret store, never printed) mint a <=1h access token.
export async function mintSeatToken(file = TOKEN_FILE) {
  const seat = process.env.APPBOT_SEAT_ID, key = process.env.APPBOT_SEAT_KEY;
  if (!seat || !key) return null;
  const stamp = String(Date.now()), nonce = randomBytes(16).toString("hex");
  const sig = createHmac("sha256", key).update(`seat-token:v1:${stamp}:${nonce}:${seat}`).digest("hex");
  const res = await fetch(BASE + "/seat/token", { method: "POST", signal: AbortSignal.timeout(30000),
    headers: { "x-appbot-time": stamp, "x-appbot-nonce": nonce, "x-appbot-seat": seat, "x-appbot-signature": sig } });
  if (!res.ok) return null;
  const j = await res.json();
  if (!j.access_token) return null;
  const tok = { access_token: j.access_token, seat: true, expires_at: Date.now() + j.expires_in * 1000 };
  saveToken(tok, file);
  return tok;
}
async function post(path, body, bearer, session) {
  const headers = { "content-type": "application/json", accept: "application/json, text/event-stream" };
  // Also send the bearer as X-AppBot-Authorization: a cloud session proxy may replace
  // Authorization for this host with its own connector credential.
  if (bearer) headers.authorization = headers["x-appbot-authorization"] = "Bearer " + bearer;
  if (session) headers["mcp-session-id"] = session;
  const res = await fetch(BASE + path, { method: "POST", headers, body, signal: AbortSignal.timeout(60000) });
  return { status: res.status, text: await res.text(), session: res.headers.get("mcp-session-id") };
}
export async function refresh(tok, file = TOKEN_FILE) {
  if (!tok?.refresh_token || !tok?.client_id) return null;
  const form = new URLSearchParams({ grant_type: "refresh_token", refresh_token: tok.refresh_token, client_id: tok.client_id });
  const res = await fetch(BASE + "/token", { method: "POST", headers: { "content-type": "application/x-www-form-urlencoded" }, body: form, signal: AbortSignal.timeout(30000) });
  if (!res.ok) return null;
  const j = await res.json();
  if (!j.access_token) return null;
  const next = { ...tok, access_token: j.access_token, refresh_token: j.refresh_token || tok.refresh_token };
  saveToken(next, file);
  return next;
}
// SSE bodies ("data: {...}") are unwrapped to the JSON-RPC message.
function unwrap(text) {
  const t = text.trim();
  if (t.startsWith("{") || t.startsWith("[")) return t;
  const line = t.split("\n").find(l => l.startsWith("data:"));
  return line ? line.slice(5).trim() : t;
}
// Only an authenticated, matched initialize response can set a transport session.
function initializedSession(response, request) {
  if (response.status !== 200 || !/^[0-9a-f]{32}$/.test(response.session || "")) return null;
  try {
    const answer = JSON.parse(unwrap(response.text));
    return answer?.jsonrpc === "2.0" && answer.id === request.id &&
      answer.result && typeof answer.result === "object" && !Array.isArray(answer.result) &&
      typeof answer.result.protocolVersion === "string" && !("error" in answer) ? response.session : null;
  } catch { return null; }
}
function clearProfileLease(state) {
  try { state.profile?.clear(); }
  catch (e) { state.profileBroken = true; throw e; }
}
function invalidateSession(state) {
  // Memory first: a storage failure must never leave a live old session in use.
  state.resumedNotice = false;
  state.pendingInit = null;
  state.session = null;
  state.sessionToken = null;
  clearProfileLease(state);
}
function saveProfileLease(state, bearer, params, id, result) {
  try { state.profile?.save(BASE, bearer, params, id, result); }
  catch (e) {
    state.session = null; state.sessionToken = null; state.pendingInit = null;
    state.profileBroken = true; throw e;
  }
}
async function renewToken(tok) {
  return tok.seat ? mintSeatToken() : refresh(tok);
}
// Reopen the HTTP session transparently for the NEXT explicit client request.
// No previous tool is replayed, no skill receipt is inherited, and the next
// request still goes through the new phone session's own gate.
async function reopenSession(state, tok) {
  const init = JSON.parse(state.initLine);
  let response = await post("/mcp", state.initLine, tok.access_token);
  if (response.status === 401) {
    tok = state.tok = await renewToken(tok);
    if (!tok?.access_token) return { publicOnly: true };
    response = await post("/mcp", state.initLine, tok.access_token);
    if (response.status === 401) { state.tok = null; return { publicOnly: true }; }
  }
  const next = initializedSession(response, init);
  if (!next) return null;
  const ready = await post("/mcp", '{"jsonrpc":"2.0","method":"notifications/initialized"}', tok.access_token, next);
  if (ready.status !== 202) return null;
  state.session = next;
  state.sessionToken = tok.access_token;
  saveProfileLease(state, tok.access_token, init.params, next, JSON.parse(unwrap(response.text)).result);
  return { tok };
}
export async function forward(line, state) {
  let msg; try { msg = JSON.parse(line); } catch { return null; }
  const notification = msg.id === undefined;
  const initialize = msg.method === "initialize" && !notification;
  const fail = (m) => notification ? null : JSON.stringify({ jsonrpc: "2.0", id: msg.id, error: { code: -32000, message: m } });
  const resetMessage = "AppBot MCP session ended; the previous tool was not replayed. Read on-load in the new session before retrying.";
  try {
    if (state.profileBroken) return fail("AppBot local profile storage failed; no tool ran.");
    // Only a process's first downstream initialize may resume its explicitly
    // enrolled local profile. A second initialize is deliberately fresh.
    const tryResume = initialize && state.profile && !state.profileAttempted;
    if (initialize) { if (!tryResume) invalidateSession(state); state.profileAttempted = true; state.initLine = null; }
    let tok = state.tok ?? (state.tok = loadToken());
    // Seat tokens have separate mint/rotation provenance. Until a verified
    // seat-profile binding exists, never resume through this opt-in road.
    if (state.profile && (tok?.seat || process.env.APPBOT_SEAT_ID || process.env.APPBOT_SEAT_KEY)) {
      invalidateSession(state);
      return fail("Persistent native profile is unavailable for seat authentication.");
    }
    if (tok?.seat && tok.expires_at < Date.now() + 60000) tok = state.tok = null;
    if (!tok?.access_token) tok = state.tok = await mintSeatToken();
    if (tryResume) {
      const lease = tok?.access_token ? state.profile.load(BASE, tok.access_token, msg.params) : null;
      if (lease) {
        // Exact current phone authentication AND existing lease must pass.
        // A downstream profile identity is never sent as permission.
        const probe = { jsonrpc: "2.0", id: randomBytes(16).toString("hex"), method: "tools/list", params: {} };
        const verified = await post("/mcp", JSON.stringify(probe), tok.access_token, lease.sid);
        let reply; try { reply = JSON.parse(unwrap(verified.text)); } catch {}
        if (verified.status === 200 && reply?.jsonrpc === "2.0" && reply.id === probe.id &&
            Array.isArray(reply.result?.tools) && reply.result?._meta?.["appbot/isolatedDiagnostic"] === true && !("error" in reply)) {
          state.session = lease.sid; state.sessionToken = tok.access_token;
          state.initLine = line; state.resumedNotice = true;
          // This is the original matched upstream initialize result for the
          // still-valid session, not a newly invented session or receipt.
          return JSON.stringify({ jsonrpc: "2.0", id: msg.id, result: lease.result });
        }
      }
      clearProfileLease(state); // identity remains; lease must freshly initialize.
    }
    if (notification && msg.method === "notifications/initialized" && state.resumedNotice) {
      state.resumedNotice = false; return null; // upstream was already initialized
    }
    if (state.session && state.sessionToken !== tok?.access_token) {
      invalidateSession(state);
      return fail(resetMessage);
    }
    let r;
    if (tok?.access_token) {
      if (!initialize && !state.session && state.initLine) {
        if (notification) return null;
        const reopened = await reopenSession(state, tok);
        if (reopened?.publicOnly) {
          const publicReply = await post("/skills/mcp", line);
          if (publicReply.status >= 400 || !publicReply.text.trim()) return fail("gateway HTTP " + publicReply.status);
          return unwrap(publicReply.text); // no phone session, no private receipt
        }
        tok = reopened?.tok;
        if (!tok) return fail("AppBot MCP could not reinitialize; no tool ran. Retry the on-load read after the connection recovers.");
      }
      r = await post("/mcp", line, tok.access_token, state.session);
      if (r.status === 401) {
        const hadSession = !!state.session;
        invalidateSession(state);
        state.tok = await renewToken(tok);
        // A refreshed bearer is a different owner key to the phone. Never
        // submit the old session id with it or replay the interrupted tool.
        if (hadSession) return fail(resetMessage);
        if (state.tok) {
          tok = state.tok;
          r = await post("/mcp", line, tok.access_token);
        }
      }
      if (r.status === 404 && state.session) {
        invalidateSession(state);
        return fail(resetMessage);
      }
      if (r.status === 401) {
        state.tok = null;
        r = await post("/skills/mcp", line); // expired: public tools never record a private receipt
      } else if (initialize && r.status === 200) {
        const next = initializedSession(r, msg);
        if (!next) return fail("AppBot MCP initialize returned no verified session id.");
        state.session = next;
        state.sessionToken = tok.access_token;
      }
    } else {
      r = await post("/skills/mcp", line);
    }
    if (notification) {
      if (msg.method === "notifications/initialized" && r.status === 202 && state.session && state.pendingInit) {
        saveProfileLease(state, state.sessionToken, state.pendingInit.params, state.session, state.pendingInit.result);
        state.pendingInit = null;
      }
      return null;
    }
    if (r.status === 503) return fail("AppBot phone is offline; skill search still works via wkappbot_cli 'skill ...'");
    if (r.status >= 400 || !r.text.trim()) return fail("gateway HTTP " + r.status);
    if (initialize) {
      try {
        const answer = JSON.parse(unwrap(r.text));
        if (answer?.jsonrpc === "2.0" && answer.id === msg.id && answer.result &&
            typeof answer.result === "object" && !Array.isArray(answer.result) && !("error" in answer))
          { state.initLine = line; if (state.session) state.pendingInit = { params: msg.params, result: answer.result }; }
      } catch {}
    }
    return unwrap(r.text);
  } catch (e) { return fail("gateway unreachable: " + (e?.name || "error")); }
}
if (import.meta.url === `file://${process.argv[1]}` || process.argv[1]?.endsWith("wkappbot-mcp-bridge")) {
  const state = {};
  if (process.env.APPBOT_SESSION_PROFILE_DIR) {
    state.profile = openSessionProfile(process.env.APPBOT_SESSION_PROFILE_DIR);
    process.once("exit", () => state.profile.close());
    for (const signal of ["SIGINT", "SIGTERM"]) process.once(signal, () => { state.profile.close(); process.exit(0); });
  }
  const rl = createInterface({ input: process.stdin });
  let chain = Promise.resolve();
  rl.on("line", (line) => { if (line.trim()) chain = chain.then(async () => { const out = await forward(line, state); if (out) process.stdout.write(out + "\n"); }); });
}
