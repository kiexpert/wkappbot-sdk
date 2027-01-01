// Opt-in offline alert: when a real MCP tools/call arrives while the phone's WebSocket is down (device_offline, 503),
// tell the owner once per cooldown window. Off unless OFFLINE_ALERT_WEBHOOK_URL is set; the alert carries only fixed
// text and the time (never a bearer, session id, tool name or argument).
import { hexDigest } from "./gateway-shared.js";

const KEY = "offline-alert-last";
const BEARER_KEY = "offline-alert-bearers";
const MAX_BEARERS = 16;
export const DEFAULT_COOLDOWN_MS = 5 * 60 * 1000;
// A reconnected socket must stay up this long before its reconnect clears the cooldown (flapping must not defeat it).
export const OFFLINE_ALERT_STABLE_MS = 2 * 60 * 1000;

export function offlineAlertUrl(env) {
  const raw = typeof env?.OFFLINE_ALERT_WEBHOOK_URL === "string" ? env.OFFLINE_ALERT_WEBHOOK_URL.trim() : "";
  if (!raw) return null;
  try {
    const url = new URL(raw);
    return url.protocol === "https:" ? url : null; // https only: the URL can hold a topic secret
  } catch { return null; }
}

export function offlineAlertCooldownMs(env) {
  const raw = env?.OFFLINE_ALERT_COOLDOWN_MS;
  if (raw === undefined || raw === null || raw === "") return DEFAULT_COOLDOWN_MS;
  const n = Number(raw);
  return Number.isFinite(n) && n >= 0 ? Math.min(n, 86_400_000) : DEFAULT_COOLDOWN_MS;
}

// POST /mcp body: a JSON-RPC tools/call (or a batch holding one). tools/list, initialize and ping are not tool calls.
export function isToolCallRequest(body) {
  let msg; try { msg = JSON.parse(body); } catch { return false; }
  const one = m => m?.jsonrpc === "2.0" && m?.method === "tools/call";
  return Array.isArray(msg) ? msg.some(one) : one(msg);
}

export function offlineAlertMessage(now) {
  return { text: "AppBot offline: tool call received", at: new Date(now).toISOString() };
}

async function knownBearers(storage) {
  const list = await storage.get(BEARER_KEY);
  return Array.isArray(list) ? list.filter(h => typeof h === "string") : [];
}

// Runs in the Durable Object, one call at a time: one alert per cooldown window. Only a connection the gateway verified
// itself (relayGrant, verified:true) or a bearer hash the phone already accepted with 2xx may open the window.
export async function offlineAlertGate(storage, ask) {
  const now = Number.isFinite(ask?.now) ? ask.now : Date.now();
  const wait = Number.isFinite(ask?.cooldownMs) && ask.cooldownMs >= 0 ? ask.cooldownMs : 0;
  if (ask?.verified !== true) {
    const hash = typeof ask?.hash === "string" ? ask.hash : "";
    if (!hash || !(await knownBearers(storage)).includes(hash)) return Response.json({ send: false });
  }
  const last = await storage.get(KEY);
  if (typeof last === "number" && now - last >= 0 && now - last < wait) return Response.json({ send: false });
  await storage.put(KEY, now);
  return Response.json({ send: true });
}

// The phone answered this bearer with 2xx: remember only its SHA-256 hash (never the token), newest 16.
export async function rememberOfflineAlertBearer(storage, hash) {
  if (typeof hash !== "string" || !/^[0-9a-f]{64}$/.test(hash)) return Response.json({ remembered: false });
  const next = [...(await knownBearers(storage)).filter(h => h !== hash), hash].slice(-MAX_BEARERS);
  await storage.put(BEARER_KEY, next);
  return Response.json({ remembered: true });
}

// Delivery failed after the gate opened the window: reopen it, but only if it is still the window this call opened.
export async function releaseOfflineAlert(storage, now) {
  const last = await storage.get(KEY);
  const released = Number.isFinite(now) && last === now;
  if (released) await storage.delete(KEY);
  return Response.json({ released });
}

// Internal DO route dispatcher: gate (default), remember a bearer hash, release a failed delivery window.
export async function offlineAlertRoute(storage, ask) {
  const op = ask?.op;
  if (op === "remember") return rememberOfflineAlertBearer(storage, ask.hash);
  if (op === "release") return releaseOfflineAlert(storage, ask.now);
  return offlineAlertGate(storage, ask);
}

// The device stayed connected long enough: the next offline tool call may alert at once.
export async function resetOfflineAlert(storage) {
  await storage.delete(KEY);
}

// ntfy topics take a plain-text POST; any other URL gets a small JSON POST.
const NTFY = /(^|\.)ntfy\./i;

async function deliverOfflineAlert(url, alert) {
  const init = NTFY.test(url.hostname)
    ? { headers: { "content-type": "text/plain; charset=utf-8", "Title": "AppBot offline" },
        body: alert.text + " (" + alert.at + ")" }
    : { headers: { "content-type": "application/json" },
        body: JSON.stringify({ event: "appbot_offline", ...alert }) };
  // redirect: "manual" — a 3xx is a failed delivery, never followed to another host.
  return fetch(url, { method: "POST", ...init, redirect: "manual", signal: AbortSignal.timeout(5000) });
}

// After the phone answered POST /mcp with 2xx for a bearer: keep the token's hash so a later offline call can alert.
export async function rememberMcpBearer(stub, auth) {
  if (typeof auth !== "string" || !auth) return false;
  const hash = await hexDigest(auth);
  return stub.fetch("https://device.internal/offline-alert", { method: "POST",
    body: JSON.stringify({ op: "remember", hash }) }).then(r => r.json()).then(r => r?.remembered === true).catch(() => false);
}

// Never throws; delivery failures are logged with fixed words and a status code only (the URL can hold a topic token).
export async function notifyOfflineToolCall(env, stub, reply, now, opts = {}) {
  const url = offlineAlertUrl(env);
  if (!url) return false;
  const failure = await reply.json().catch(() => null);
  if (failure?.error !== "device_offline") return false;
  const verified = opts.verified === true;
  const hash = !verified && typeof opts.auth === "string" && opts.auth ? await hexDigest(opts.auth) : null;
  if (!verified && !hash) return false;
  const gateAt = Number.isFinite(now) ? now : Date.now();
  const gate = await stub.fetch("https://device.internal/offline-alert", {
    method: "POST", headers: { "content-type": "application/json" },
    body: JSON.stringify({ now: gateAt, cooldownMs: offlineAlertCooldownMs(env), hash, verified })
  }).then(r => r.json()).catch(() => null);
  if (gate?.send !== true) return false;
  const alert = offlineAlertMessage(gateAt);
  // FCM extension point: one more sender beside the webhook, e.g. `await sendFcmPush(env, alert);` — alert is only { text, at }.
  const release = () => stub.fetch("https://device.internal/offline-alert", { method: "POST",
    body: JSON.stringify({ op: "release", now: gateAt }) }).catch(() => {});
  let response;
  try { response = await deliverOfflineAlert(url, alert); }
  catch { console.warn("AppBot offline alert delivery failed: network error"); await release(); return false; }
  if (!response.ok) {
    console.warn("AppBot offline alert delivery failed: status " + response.status); // status only, never the URL
    await release();
    return false;
  }
  return true;
}
