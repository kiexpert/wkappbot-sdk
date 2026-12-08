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
export async function forward(line, state) {
  let msg; try { msg = JSON.parse(line); } catch { return null; }
  const notification = msg.id === undefined;
  const fail = (m) => notification ? null : JSON.stringify({ jsonrpc: "2.0", id: msg.id, error: { code: -32000, message: m } });
  try {
    let tok = state.tok ?? (state.tok = loadToken());
    if (tok?.seat && tok.expires_at < Date.now() + 60000) tok = state.tok = null;
    if (!tok?.access_token) tok = state.tok = await mintSeatToken();
    let r;
    if (tok?.access_token) {
      r = await post("/mcp", line, tok.access_token, state.session);
      if (r.status === 401 && tok.seat) state.tok = await mintSeatToken();
      else if (r.status === 401) state.tok = await refresh(tok);
      if (r.status === 401 && state.tok) r = await post("/mcp", line, state.tok.access_token, state.session);
      if (r.status === 401) { state.tok = null; r = await post("/skills/mcp", line); } // expired: degrade to public tools
    } else {
      r = await post("/skills/mcp", line);
    }
    if (r.session) state.session = r.session;
    if (notification) return null;
    if (r.status === 503) return fail("AppBot phone is offline; skill search still works via wkappbot_cli 'skill ...'");
    if (r.status >= 400 || !r.text.trim()) return fail("gateway HTTP " + r.status);
    return unwrap(r.text);
  } catch (e) { return fail("gateway unreachable: " + (e?.name || "error")); }
}
if (import.meta.url === `file://${process.argv[1]}` || process.argv[1]?.endsWith("wkappbot-mcp-bridge")) {
  const state = {};
  const rl = createInterface({ input: process.stdin });
  let chain = Promise.resolve();
  rl.on("line", (line) => { if (line.trim()) chain = chain.then(async () => { const out = await forward(line, state); if (out) process.stdout.write(out + "\n"); }); });
}
