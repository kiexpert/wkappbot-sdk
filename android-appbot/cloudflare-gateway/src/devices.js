// Several devices behind one gateway: the phone stays the owner device (its DEVICE_KEY secret, unchanged); another device (a Linux VM, a desktop) is
// enrolled once with a single-use pairing code the PHONE issues, then connects with its own key and is reached at /d/<deviceId>/mcp.
// Only SHA-256 hashes of device keys and pairing codes are stored; nothing here ever logs a key or a code.

const enc = new TextEncoder();
export const DEVICE_ID = /^[0-9a-f]{24}$/;
export const MAX_DEVICES = 8;
export const CODE_TTL_MS = 5 * 60_000;
const CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"; // no 0/O/1/I
const MAX_FAILED_ENROLLS = 5;           // per window, whatever code was tried
const FAIL_WINDOW_MS = 10 * 60_000;

export async function sha256Hex(value) {
  return [...new Uint8Array(await crypto.subtle.digest("SHA-256", enc.encode(value)))]
    .map(b => b.toString(16).padStart(2, "0")).join("");
}
export const deviceIdOfKey = async key => (await sha256Hex(key)).slice(0, 24);

function constantEqual(a, b) {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}
export function cleanLabel(value, fallback = "device") {
  const s = typeof value === "string" ? [...value].filter(c => c >= " " && c !== "\u007f").join("").trim().slice(0, 40) : "";
  return s || fallback;
}
function newCode() {
  const bytes = crypto.getRandomValues(new Uint8Array(8));
  const chars = [...bytes].map(b => CODE_ALPHABET[b % CODE_ALPHABET.length]);
  return chars.slice(0, 4).join("") + "-" + chars.slice(4).join("");
}
const normalizeCode = value => (typeof value === "string" ? value.trim().toUpperCase() : "");
const codeKey = async code => "pair:" + (await sha256Hex("appbot-pair|" + code)).slice(0, 40);

// store: { get(key), put(key, value), delete(key) } over the owner DO's key-value area (keys: dev:<id|index>, pair:<hash|rate>).
export async function listDeviceIds(store) {
  const index = await store.get("dev:index");
  return Array.isArray(index) ? index.filter(id => DEVICE_ID.test(id)) : [];
}

/** The phone asks for a pairing code for one new device (the caller already proved the phone's device key). */
export async function issuePairingCode(store, label, now) {
  const code = newCode();
  await store.put(await codeKey(code), { label: cleanLabel(label), exp: now + CODE_TTL_MS });
  return { code, expires_in: CODE_TTL_MS / 1000 };
}

/** A new device presents the code and its own freshly generated 256-bit key; the id is the key hash prefix, as for the phone. */
export async function enrollDevice(store, { code, key, label }, now, phoneId) {
  const rate = (await store.get("pair:rate")) || { count: 0, resetAt: 0 };
  const window = rate.resetAt > now ? rate : { count: 0, resetAt: now + FAIL_WINDOW_MS };
  if (window.count >= MAX_FAILED_ENROLLS) return { status: 429, error: "too_many_attempts" };
  const fail = async (status, error) => { window.count += 1; await store.put("pair:rate", window); return { status, error }; };
  if (typeof key !== "string" || !/^[0-9a-f]{64}$/.test(key)) return fail(400, "invalid_key");
  const normalized = normalizeCode(code);
  if (!/^[A-Z2-9]{4}-[A-Z2-9]{4}$/.test(normalized)) return fail(400, "invalid_code");
  const k = await codeKey(normalized);
  const record = await store.get(k);
  await store.delete(k); // single use, whatever happens next
  if (!record || record.exp <= now) return fail(403, "code_unknown_or_expired");
  const id = await deviceIdOfKey(key);
  if (id === phoneId) return fail(409, "reserved");
  const ids = await listDeviceIds(store);
  if (!ids.includes(id) && ids.length >= MAX_DEVICES) return fail(409, "too_many_devices");
  await store.put("dev:" + id, { id, keyHash: await sha256Hex(key), label: record.label, createdAt: now });
  if (!ids.includes(id)) await store.put("dev:index", [...ids, id]);
  return { status: 200, device_id: id, label: record.label };
}

/** True when [key] is the enrolled key of device [id] (and id matches the key). */
export async function deviceKeyValid(store, id, key) {
  if (!DEVICE_ID.test(id || "") || !/^[0-9a-f]{64}$/.test(key || "")) return false;
  if (id !== (await deviceIdOfKey(key))) return false;
  const record = await store.get("dev:" + id);
  return !!record && typeof record.keyHash === "string" && constantEqual(record.keyHash, await sha256Hex(key));
}

export async function deviceRecords(store) {
  const out = [];
  for (const id of await listDeviceIds(store)) {
    const r = await store.get("dev:" + id);
    if (r) out.push({ id, label: r.label });
  }
  return out;
}
export async function removeDevice(store, id) {
  await store.delete("dev:" + id);
  await store.put("dev:index", (await listDeviceIds(store)).filter(x => x !== id));
}
