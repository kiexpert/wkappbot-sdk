// Notification bell: mailbox logic independent of the Workers runtime so it can be tested in Node.
// One Mailbox per pairing. The bell only ever stores opaque ciphertext `d` (base64url-style text); the AES-GCM key lives in the
// pairing link fragment and never reaches the worker. The sender id always comes from the verified token, never from an argument.
export const RETENTION_MS = 24 * 3600_000;   // hard cap on how long a message is kept
export const LEASE_MS = 45_000;              // a receiver counts as listening for this long after notify_receive
export const MAX_D = 16384;                  // characters of ciphertext per message
export const MAX_PENDING = 64;               // unacked messages per recipient
export const RING_SIZE = 64;                 // frames replayed to a late joiner
export const SEND_LIMIT = { limit: 30, windowMs: 60_000 }; // per sender, across all recipients
export const D_RE = /^[A-Za-z0-9_\-+/=.]{1,16384}$/;     // refuses spaces and braces: plaintext JSON cannot pass
export const REQUEST_RE = /^[A-Za-z0-9_-]{1,64}$/;
export const PAIRING_RE = /^[0-9a-f]{32}$/;

const enc = new TextEncoder();
export async function sha256Hex(text) {
  return [...new Uint8Array(await crypto.subtle.digest("SHA-256", enc.encode(text)))].map(b => b.toString(16).padStart(2, "0")).join("");
}
function constantEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}
const hex = n => [...crypto.getRandomValues(new Uint8Array(n))].map(b => b.toString(16).padStart(2, "0")).join("");
const b64u = n => btoa(String.fromCharCode(...crypto.getRandomValues(new Uint8Array(n)))).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
const pad = n => String(n).padStart(12, "0");

export function newPairing() { return { pairingId: hex(16), secret: b64u(32) }; }
export function parseToken(header) {
  const m = /^Bearer ([0-9a-f]{32})\.([A-Za-z0-9_-]{20,64})$/.exec(header || "");
  return m ? { pairingId: m[1], secret: m[2] } : null;
}

export class Mailbox {
  constructor(storage) { this.s = storage; }
  async init(label, secret, now) {
    if (await this.s.get("meta")) return { error: "exists" };
    await this.s.put("meta", { label: String(label || "").slice(0, 64), tokenHash: await sha256Hex(secret), createdAt: now, leaseUntil: 0, seq: 0, wake: null });
    return { ok: true };
  }
  async meta() { return await this.s.get("meta"); }
  async authenticate(secret) {
    const m = await this.meta();
    return !!m && constantEqual(m.tokenHash, await sha256Hex(secret));
  }
  // Drops rows older than the retention cap. Called on every operation and from the DO alarm.
  async gc(now) {
    for (const [k, v] of await this.s.list({ prefix: "m:" })) {
      if (now - v.sentAt >= RETENTION_MS) { await this.s.delete(k); await this.s.delete("i:" + v.messageId); }
    }
    for (const [k, v] of await this.s.list({ prefix: "r:" })) if (now - v.at >= RETENTION_MS) await this.s.delete(k);
  }
  async pending(now) {
    const out = [];
    for (const [, v] of await this.s.list({ prefix: "m:" })) if (!v.ackedAt && now - v.sentAt < RETENTION_MS) out.push(v);
    return out.sort((a, b) => a.seq - b.seq);
  }
  // Called on the RECIPIENT's mailbox by a verified sender.
  async deposit(recipientId, from, fromLabel, requestId, d, now) {
    const m = await this.meta();
    if (!m) return { error: "unknown_recipient" };
    await this.gc(now);
    const dup = await this.s.get(`r:${from}:${requestId}`);
    if (dup) return dup.d === d ? { messageId: dup.messageId, state: "queued", duplicate: true, listening: m.leaseUntil > now } : { error: "request_id_reused" };
    if ((await this.pending(now)).length >= MAX_PENDING) return { error: "recipient_full" };
    m.seq += 1;
    const messageId = recipientId + "." + hex(6);
    await this.s.put("meta", m);
    await this.s.put("m:" + pad(m.seq), { messageId, seq: m.seq, from, fromLabel, d, sentAt: now, ackedAt: 0 });
    await this.s.put("i:" + messageId, m.seq);
    await this.s.put(`r:${from}:${requestId}`, { messageId, d, at: now });
    return { messageId, state: "queued", seq: m.seq, listening: m.leaseUntil > now };
  }
  async receive(max, now, wake) {
    await this.gc(now);
    const m = await this.meta();
    m.leaseUntil = now + LEASE_MS;
    if (wake !== undefined) m.wake = wake;
    await this.s.put("meta", m);
    const rows = (await this.pending(now)).slice(0, Math.max(1, Math.min(max || 16, 64)));
    return { messages: rows.map(v => ({ messageId: v.messageId, seq: v.seq, from: v.fromLabel, d: v.d, sentAt: v.sentAt })), leaseMs: LEASE_MS, leaseUntil: m.leaseUntil, wake: m.wake };
  }
  async ack(messageId, now) {
    const seq = await this.s.get("i:" + messageId);
    if (!seq) return { error: "not_found" };
    const key = "m:" + pad(seq), v = await this.s.get(key);
    if (!v) return { error: "not_found" };
    if (!v.ackedAt) { v.ackedAt = now; await this.s.put(key, v); }
    return { messageId, state: "delivered" };
  }
  // Only the original sender sees the state; everyone else gets not_found.
  async statusFor(messageId, askerId) {
    const seq = await this.s.get("i:" + messageId);
    const v = seq ? await this.s.get("m:" + pad(seq)) : null;
    if (!v || v.from !== askerId) return { error: "not_found" };
    return { messageId, state: v.ackedAt ? "delivered" : "queued", sentAt: v.sentAt, ackedAt: v.ackedAt || undefined };
  }
  // The last RING_SIZE unacked frames in the wksig shape, plus the ETag value (the newest seq).
  async ring(now) {
    const rows = (await this.pending(now)).slice(-RING_SIZE);
    const m = await this.meta();
    return { etag: `"${m.seq}"`, ring: { t: "ring", frames: rows.map(v => ({ from: v.fromLabel, seq: v.seq, d: v.d })) } };
  }
  async rate(key, { limit, windowMs }, now) {
    const w = Math.floor(now / windowMs);
    const cur = (await this.s.get(key)) || { w, n: 0 };
    const rec = cur.w === w ? cur : { w, n: 0 };
    if (rec.n >= limit) return false;
    rec.n++;
    await this.s.put(key, rec);
    return true;
  }
}

// The registry of one owner's pairings: id, label, presence lease and wake hint. Nobody registers by hand beyond the pairing itself:
// the first notify_receive of a token renews its lease, which is what makes it show up as ready; once the lease lapses it is paired_offline.
export const WAKE_RE = /^[A-Za-z0-9:\/._~?&=%#@+-]{1,256}$/; // a PR URL or an SSE endpoint; no spaces, no quotes, no braces
export class Directory {
  constructor(storage) { this.s = storage; }
  async register(id, label, now) { await this.s.put("p:" + id, { id, label, leaseUntil: 0, wake: null, createdAt: now }); }
  async remove(id) { await this.s.delete("p:" + id); }
  async presence(id, leaseUntil, wake) {
    const p = await this.s.get("p:" + id);
    if (!p) return false;
    p.leaseUntil = leaseUntil;
    if (wake !== undefined) p.wake = wake;
    await this.s.put("p:" + id, p);
    return true;
  }
  async get(id) { return (await this.s.get("p:" + id)) || null; }
  async list() { return [...(await this.s.list({ prefix: "p:" })).values()]; }
}
const wakeKind = w => (!w ? "poll" : /^https?:\/\/[^ ]*\/pull\//.test(w) ? "pr_comment" : /^https?:/.test(w) ? "sse" : "poll");

// The five tools. `box(id)` returns the Mailbox of any pairing (a DO stub in the worker, a map in tests); `me` is the verified caller.
export async function callTool(name, args, me, box, now, dir) {
  const mine = box(me.pairingId);
  const meta = await mine.meta();
  const bad = (error, message) => ({ isError: true, body: { error, message } });
  switch (name) {
    case "notify_recipients": {
      const out = [];
      for (const p of await dir.list()) {
        if (p.id === me.pairingId) continue;
        const ready = p.leaseUntil > now;
        out.push({ recipientId: p.id, name: p.label, canReceive: ready, state: ready ? "ready" : "paired_offline", wake: ready ? wakeKind(p.wake) : "paired_offline" });
      }
      return { body: { recipients: out } };
    }
    case "notify_send": {
      const { recipientId, text, requestId } = args || {};
      if (!PAIRING_RE.test(recipientId || "")) return bad("unknown_recipient", "unknown recipient");
      if (!REQUEST_RE.test(requestId || "")) return bad("invalid_arguments", "requestId must be 1-64 characters of A-Z a-z 0-9 _ -");
      if (typeof text !== "string" || text.length > MAX_D) return bad("message_too_large", `at most ${MAX_D} characters`);
      if (!D_RE.test(text)) return bad("not_ciphertext", "the text must be base64url-style ciphertext (A-Za-z0-9_-+/=.), never plaintext");
      if (recipientId === me.pairingId) return bad("invalid_arguments", "a pairing cannot notify itself");
      const target = await dir.get(recipientId);
      if (!target) return bad("unknown_recipient", "unknown recipient");
      if (!(await mine.rate("rate:send", SEND_LIMIT, now))) return bad("rate_limited", "too many sends");
      const r = await box(recipientId).deposit(recipientId, me.pairingId, meta.label, requestId, text, now);
      if (r.error) return bad(r.error, r.error === "unknown_recipient" ? "unknown recipient" : r.error);
      return { body: { messageId: r.messageId, state: r.state, wake: r.listening ? wakeKind(target.wake) : "paired_offline", duplicate: r.duplicate || undefined } };
    }
    case "notify_receive": {
      const wake = args?.wake === undefined ? undefined : (typeof args.wake === "string" && WAKE_RE.test(args.wake) ? args.wake : null);
      if (args?.wake !== undefined && wake === null) return bad("invalid_arguments", "wake must be a URL-like string of at most 256 characters without spaces");
      const r = await mine.receive(Number(args?.max) || 16, now, wake);
      await dir.presence(me.pairingId, r.leaseUntil, wake);
      return { body: { messages: r.messages.map(x => ({ ...x, text: x.d, d: undefined })), leaseMs: r.leaseMs, registered: true } };
    }
    case "notify_ack": {
      const r = await mine.ack(String(args?.messageId || ""), now);
      return r.error ? bad(r.error, "unknown message") : { body: r };
    }
    case "notify_status": {
      const id = String(args?.messageId || "");
      const recipient = id.split(".")[0];
      if (!PAIRING_RE.test(recipient)) return bad("not_found", "unknown message");
      const r = await box(recipient).statusFor(id, me.pairingId);
      return r.error ? bad(r.error, "unknown message") : { body: r };
    }
    default:
      return bad("unknown_tool", "unknown tool: " + name);
  }
}

export const TOOLS = [
  ["notify_recipients", "List the other AIs of this owner: ready (listening) or paired_offline, with how each wakes.", {}, []],
  ["notify_send", "Send one ciphertext message (text = base64url-style ciphertext) to exactly one recipient. Retry-safe by requestId.", { recipientId: { type: "string" }, text: { type: "string" }, requestId: { type: "string" } }, ["recipientId", "text", "requestId"]],
  ["notify_receive", "Fetch your pending messages. The first call registers you as a live recipient; every call renews a 45 s presence lease. Optional wake: a PR URL or SSE endpoint recording how to wake you.", { max: { type: "integer" }, wake: { type: "string" } }, []],
  ["notify_ack", "Acknowledge a fetched message (idempotent).", { messageId: { type: "string" } }, ["messageId"]],
  ["notify_status", "State of a message you sent (only the sender sees it).", { messageId: { type: "string" } }, ["messageId"]],
].map(([name, description, properties, required]) => ({ name, description, inputSchema: { type: "object", properties, required }, annotations: { readOnlyHint: name === "notify_recipients" || name === "notify_status" } }));
