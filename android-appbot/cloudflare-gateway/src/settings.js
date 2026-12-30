// Owner-only store on the gateway: shared settings (not secret) and a sealed store for secrets.
// The sealed store has NO READER: nothing here, over HTTP or MCP, opens a box. A value goes in and can be replaced or
// deleted; a list shows names and dates. Handing a secret to a machine needs per-machine keys first.
import { seal } from "./auth-vault.js";
import { getDeviceStub, hexDigest, noStore } from "./gateway-shared.js";
import { ownerBearer, challenge, looksSecret } from "./qwen.js";

const PATH = /^\/(settings|secrets)(?:\/([^/]*))?$/;
const NAME = /^[A-Z][A-Z0-9_]{0,63}$/;
// A name like this belongs in the sealed store.
const SECRET_NAME = /KEY|TOKEN|SECRET|PASSWORD|PASSWD|PWD|CREDENTIAL|COOKIE|PRIVATE|(^|_)(PIN|PAT|PASS)(_|$)/;
// Bytes of UTF-8, not characters: each area is one stored entry, and the Durable Object takes 2 MB for one.
export const MAX_VALUE = 4096;
export const MAX_NAMES = 200;
export const MAX_LOG = 500;
// A value of MAX_VALUE bytes written as JSON, every character of it escaped, still fits.
export const MAX_BODY = MAX_VALUE * 6 + 64;
export const secretContext = name => "WKAppBot/secret-v1/" + name;

export const isSettingsPath = path => PATH.test(path) || path === "/settings-log";
const reply = (status, body) => Response.json(body, { status, headers: noStore });
const no = (status, reason) => reply(status, { ok: false, reason });

// Runs inside the Durable Object, one operation at a time. op: { area, method, name, value, who, now }.
export async function settingsStore(storage, { area, method, name, value, who, now }, env) {
  const note = async action => {
    const log = (await storage.get("settings-log")) || [];
    log.push({ at: new Date(now).toISOString(), who, action, name: name || "" });
    await storage.put("settings-log", log.slice(-MAX_LOG));
  };
  if (area === "log") return reply(200, { ok: true, log: (await storage.get("settings-log")) || [] });
  const key = "settings:" + area;
  const all = (await storage.get(key)) || {};
  if (method === "GET") {
    await note(area + " read");
    if (area === "secrets")
      return name ? no(405, "no-reader") : reply(200, { ok: true, secrets: Object.entries(all).map(([n, e]) => ({ name: n, at: e.at })) });
    if (!name) return reply(200, { ok: true, settings: all });
    return all[name] ? reply(200, { ok: true, name, ...all[name] }) : no(404, "unknown-name");
  }
  if (method === "DELETE") {
    if (!all[name]) return no(404, "unknown-name");
    delete all[name];
  } else {
    if (!all[name] && Object.keys(all).length >= MAX_NAMES) return no(409, "too-many");
    const at = new Date(now).toISOString();
    if (area === "secrets") {
      // The sealing key is a Worker secret, so it is not stored beside the boxes. Without it nothing is kept.
      const sealing = String(env.SECRET_STORE_KEY || "").trim();
      if (sealing.length < 32) return no(503, "off");
      all[name] = { at, box: await seal(sealing, secretContext(name), value) };
    } else all[name] = { at, value };
  }
  await storage.put(key, all);
  await note(area + (method === "DELETE" ? " delete" : " set"));
  return reply(200, { ok: true });
}

// The body as text, or null past MAX_BODY: a stated length is refused unread, and reading stops at the limit.
async function cappedText(request) {
  if (Number(request.headers.get("content-length")) > MAX_BODY) return null;
  if (!request.body) return "";
  const reader = request.body.getReader(), decoder = new TextDecoder();
  let text = "", size = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) return text + decoder.decode();
    size += value.byteLength;
    if (size > MAX_BODY) { await reader.cancel(); return null; }
    text += decoder.decode(value, { stream: true });
  }
}

// deps: authorize(request, env) and store(op), for the tests.
export async function handleSettings(request, env, deps = {}) {
  const who = await (deps.authorize || ownerBearer)(request, env);
  if (!who.ok) return new Response("Unauthorized", { status: 401, headers: { ...noStore, "WWW-Authenticate": challenge(who.why) } });
  const path = new URL(request.url).pathname, method = request.method;
  const [, area = "log", name = ""] = PATH.exec(path) || [];
  if (!["GET", "PUT", "DELETE"].includes(method) || area === "log" && method !== "GET") return no(405, "method");
  // A sealed secret is changed only with a sign-in the phone itself accepts. A relay grant (a connector's, long-lived)
  // shares the plain settings; it may not overwrite or delete a secret.
  if (area === "secrets" && method !== "GET" && /^Bearer rly_/.test(request.headers.get("authorization") || ""))
    return new Response("Unauthorized", { status: 401, headers: { ...noStore, "WWW-Authenticate": challenge("phone sign-in needed") } });
  if (path.endsWith("/") || (name && !NAME.test(name)) || (method !== "GET" && !name)) return no(400, "name");
  let value;
  if (method === "PUT") {
    const raw = await cappedText(request);
    if (raw === null) return no(413, "too-large");
    try { value = JSON.parse(raw).value; } catch { return no(400, "bad-request"); }
    if (typeof value !== "string" || !value || new TextEncoder().encode(value).byteLength > MAX_VALUE) return no(400, "value");
    if (area === "settings" && (SECRET_NAME.test(name) || looksSecret(value))) return no(400, "looks-secret");
  }
  // Which sign-in did it, without keeping anything of the sign-in itself.
  const by = (await hexDigest(request.headers.get("authorization") || "")).slice(0, 8);
  const op = { area, method, name, value, who: by, now: Date.now() };
  return deps.store ? deps.store(op) : getDeviceStub(env).fetch("https://device.internal/settings-store",
    { method: "POST", body: JSON.stringify(op) });
}
