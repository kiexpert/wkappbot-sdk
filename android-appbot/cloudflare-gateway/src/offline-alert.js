// Opt-in offline alert: when a real MCP tools/call arrives while the phone's WebSocket is down (device_offline, 503),
// tell the owner once per cooldown window. Off unless OFFLINE_ALERT_WEBHOOK_URL is set; the alert carries only fixed
// text and the time (never a bearer, session id, tool name or argument).
const KEY = "offline-alert-last";
export const DEFAULT_COOLDOWN_MS = 5 * 60 * 1000;

export function offlineAlertUrl(env) {
  const raw = typeof env?.OFFLINE_ALERT_WEBHOOK_URL === "string" ? env.OFFLINE_ALERT_WEBHOOK_URL.trim() : "";
  if (!raw) return null;
  try {
    const url = new URL(raw);
    return url.protocol === "https:" || url.protocol === "http:" ? url : null;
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

// Runs in the Durable Object, one call at a time: one alert per cooldown window.
export async function offlineAlertGate(storage, ask) {
  const now = Number.isFinite(ask?.now) ? ask.now : Date.now();
  const wait = Number.isFinite(ask?.cooldownMs) && ask.cooldownMs >= 0 ? ask.cooldownMs : 0;
  const last = await storage.get(KEY);
  if (typeof last === "number" && now - last >= 0 && now - last < wait) return Response.json({ send: false });
  await storage.put(KEY, now);
  return Response.json({ send: true });
}

// The device reconnected (DeviceConnection /connect): the next offline tool call may alert at once.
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
  return fetch(url, { method: "POST", ...init, signal: AbortSignal.timeout(5000) });
}

// Never throws; delivery failures are logged with fixed words only (the URL can hold a topic token).
export async function notifyOfflineToolCall(env, stub, reply, now) {
  const url = offlineAlertUrl(env);
  if (!url) return false;
  const failure = await reply.json().catch(() => null);
  if (failure?.error !== "device_offline") return false;
  const gate = await stub.fetch("https://device.internal/offline-alert", {
    method: "POST", headers: { "content-type": "application/json" },
    body: JSON.stringify({ now, cooldownMs: offlineAlertCooldownMs(env) })
  }).then(r => r.json()).catch(() => null);
  if (gate?.send !== true) return false;
  const alert = offlineAlertMessage(now);
  // FCM extension point: one more sender beside the webhook, e.g. `await sendFcmPush(env, alert);` — alert is only { text, at }.
  try { await deliverOfflineAlert(url, alert); return true; }
  catch { console.warn("AppBot offline alert delivery failed"); return false; }
}
