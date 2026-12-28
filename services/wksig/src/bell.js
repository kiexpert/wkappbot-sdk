// The notification bell: one Owner object per ownerId, independent of the Workers runtime so it can be tested in Node.
// Contract: kiexpert/wksig CLAUDE.md section 8 (REST /v1 is the source; the MCP notify_* tools are one-to-one wrappers).
// The bell only ever stores opaque AES-GCM ciphertext `d`; the key lives in the pairing link fragment. ownerId and the sender always
// come from the verified token, never from a body. Logs and wakes carry eventId, time, channel and result only.
import { parseEnvelope } from "./bell-envelope.js";
export const RETENTION_MS = 24 * 3600_000;
export const LEASE_MS = 45_000;                 // presence lease renewed by every inbox call
export const ACK_DEADLINE_MS = 120_000 + 15_000; // 2 min plus 15 s grace, then the human fallback
export const MAX_D = 16384;
export const MAX_PENDING = 64;
export const SENDER_LIMIT = { limit: 30, windowMs: 60_000 };
export const RECIPIENT_LIMIT = { limit: 60, windowMs: 60_000 };
export const WAKE_BACKOFF_MS = [5_000, 15_000, 60_000, 300_000]; // bounded exponential, then the wake route is failed
export const D_RE = /^[A-Za-z0-9_\-+/=.]{1,16384}$/;
export const REQUEST_RE = /^[A-Za-z0-9_-]{1,64}$/;
export const PAIRING_RE = /^[0-9a-f]{32}$/;
export const OWNER_RE = /^[0-9a-f]{16}$/;
export const KIND_RE = /^[a-z0-9][a-z0-9._-]{0,63}$/;
export const TARGET_RE = /^[a-z0-9][a-z0-9_-]{0,31}$/; // a registered wake target id, never a URL
export const TARGET_KINDS = ["pr_comment", "sse"];
export const SEND_ROUTES = ["auto", "poll", "sse", "pr_comment"];
const TERMINAL = new Set(["acked", "expired", "failed", "cancelled"]);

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
export const newOwnerId = () => hex(8);

// Bearer <ownerId>.<pairingId>.<secret>
export function parseToken(header) {
  const m = /^Bearer ([0-9a-f]{16})\.([0-9a-f]{32})\.([A-Za-z0-9_-]{20,64})$/.exec(header || "");
  return m ? { ownerId: m[1], pairingId: m[2], secret: m[3] } : null;
}
const fail = (status, error, extra = {}) => ({ status, body: { error, ...extra } });
const ok = (status, body) => ({ status, body });

export class Owner {
  // adapters: { wake(kind, event, recipient, key, target) -> {receiptId}, fallback(event, recipient, key) -> {receiptId}, dismiss(event, recipient, key) }
  // setAlarm(ms) must be awaited before send returns 202.
  constructor(storage, { adapters = {}, setAlarm = async () => {} } = {}) { this.s = storage; this.ad = adapters; this.setAlarm = setAlarm; }

  // Without secretHash the server makes the secret (returned once). With secretHash (SHA-256 hex of a secret the AI generated and keeps
  // locally) no secret ever exists outside that AI: the pairing is registered from the public hash, and registering the same label
  // with the same hash again returns the same pairing (idempotent); another hash under the same label is label_taken.
  async createPairing(label, now, secretHash, scopes) {
    const name = String(label || "").slice(0, 64);
    if (secretHash !== undefined && !/^[0-9a-f]{64}$/.test(secretHash || "")) return { error: "invalid_arguments", message: "secretHash must be 64 hex characters (SHA-256 of your secret)" };
    if (secretHash) {
      // label -> live pairingId index (l:<label>), so a registration costs O(1) instead of scanning every p: record
      await this.ensureLabelIndex();
      const id = await this.s.get("l:" + name);
      const p = id ? await this.s.get("p:" + id) : null;
      if (p && !p.revoked && p.label === name) return constantEqual(p.tokenHash, secretHash) ? { pairingId: p.pairingId, secret: null, existing: true } : { error: "label_taken" };
    }
    const pairingId = hex(16), secret = secretHash ? null : b64u(32);
    const granted = (Array.isArray(scopes) ? scopes : []).filter(x => x === "sessions.read"); // the only scope: read every session of this owner
    await this.s.put("p:" + pairingId, { pairingId, label: name, tokenHash: secretHash || await sha256Hex(secret), createdAt: now, leaseUntil: 0, wake: null, revoked: false, seq: 0, scopes: granted });
    await this.s.put("l:" + name, pairingId);
    return { pairingId, secret };
  }
  // One-time backfill for pairings created before the label index existed (flag key lidx).
  async ensureLabelIndex() {
    if (await this.s.get("lidx")) return;
    for (const [, p] of await this.s.list({ prefix: "p:" })) if (!p.revoked && !(await this.s.get("l:" + p.label))) await this.s.put("l:" + p.label, p.pairingId);
    await this.s.put("lidx", 1);
  }
  // Wake targets are registered by the owner (admin): {id, kind, ref}. A pairing's wake argument may only SELECT one of these ids;
  // the server never sends a request to an address that came from a caller.
  async registerTarget(id, kind, ref) {
    if (!TARGET_RE.test(id || "")) return fail(400, "invalid_arguments", { message: "target id: a-z 0-9 _ -, 1-32 characters" });
    if (!TARGET_KINDS.includes(kind)) return fail(400, "invalid_arguments", { message: "kind must be pr_comment or sse" });
    if (kind === "pr_comment" && !/^[\w.-]+\/[\w.-]+#\d+$/.test(ref || "")) return fail(400, "invalid_arguments", { message: "pr_comment ref must be owner/repo#number" });
    await this.s.put("t:" + id, { id, kind, ref: ref || null });
    return ok(200, { ok: true, id, kind });
  }
  async target(id) { return id ? (await this.s.get("t:" + id)) || null : null; }
  async wakeKindOf(p) { const t = await this.target(p.wake); return t ? t.kind : "poll"; }
  async pairing(id) { return (await this.s.get("p:" + id)) || null; }
  async scopesOf(pairingId) { return (await this.pairing(pairingId))?.scopes || []; }
  async labelOf(pairingId) { return (await this.pairing(pairingId))?.label || ""; }
  async authenticate(pairingId, secret) {
    const p = await this.pairing(pairingId);
    return !!p && !p.revoked && constantEqual(p.tokenHash, await sha256Hex(secret));
  }
  async revoke(pairingId, now) {
    const p = await this.pairing(pairingId);
    if (!p) return fail(404, "unknown_pairing");
    p.revoked = true; p.tokenHash = ""; await this.s.put("p:" + pairingId, p);
    if ((await this.s.get("l:" + p.label)) === pairingId) await this.s.delete("l:" + p.label); // a revoked label is free again
    let cancelled = 0;
    for (const [k, e] of await this.s.list({ prefix: "e:" })) {
      if (TERMINAL.has(e.state) || (e.from !== pairingId && e.to !== pairingId)) continue;
      e.state = "cancelled"; e.d = null; e.cancelledAt = now; await this.s.put(k, e); cancelled++;
    }
    await this.ensureAlarm(now);
    return ok(200, { ok: true, cancelled });
  }
  async rate(key, { limit, windowMs }, now) {
    const w = Math.floor(now / windowMs);
    const cur = (await this.s.get(key)) || { w, n: 0 };
    const rec = cur.w === w ? cur : { w, n: 0 };
    if (rec.n >= limit) return Math.max(1, Math.ceil(((w + 1) * windowMs - now) / 1000));
    rec.n++; await this.s.put(key, rec);
    return 0;
  }

  // GET /v1/recipients: registered is kept distinct from receivable now.
  async recipients(me, now) {
    const out = [];
    for (const [, p] of await this.s.list({ prefix: "p:" })) {
      if (p.pairingId === me.pairingId || p.revoked) continue;
      const ready = p.leaseUntil > now;
      out.push({ pairingId: p.pairingId, name: p.label, registered: true, receivable: ready, state: ready ? "ready" : "paired_offline", wake: ready ? await this.wakeKindOf(p) : "paired_offline" });
    }
    return ok(200, { recipients: out });
  }

  // POST /v1/events: 202 only after the event, its route state, nextAttemptAt and the alarm are stored.
  async send(me, body, now) {
    if (!body || typeof body !== "object" || body.version !== 1) return fail(400, "invalid_arguments", { message: "version must be 1" });
    const { requestId, kind = "message", route = "auto" } = body;
    if (!SEND_ROUTES.includes(route)) return fail(400, "invalid_route");
    const toId = body.to?.pairingId, d = body.message?.d;
    if (!REQUEST_RE.test(requestId || "")) return fail(400, "invalid_arguments", { message: "requestId must be 1-64 characters of A-Z a-z 0-9 _ -" });
    if (!PAIRING_RE.test(toId || "")) return fail(404, "unknown_recipient");
    if (!KIND_RE.test(kind)) return fail(400, "invalid_arguments", { message: "kind" });
    if (typeof d !== "string" || d.length > MAX_D) return fail(413, "message_too_large", { message: `at most ${MAX_D} characters` });
    if (!D_RE.test(d)) return fail(400, "not_ciphertext", { message: "message.d must be base64url-style ciphertext (A-Za-z0-9_-+/=.), never plaintext" });
    const envelope = parseEnvelope(d); // shape only: the server never decrypts
    if (!envelope) return fail(400, "envelope_invalid", { message: "message.d must be a version 1 envelope: 0x01, kid(8), nonce(12), AES-GCM ciphertext and tag, base64url" });
    const ttl = body.expiresInSeconds === undefined ? 86400 : body.expiresInSeconds;
    if (!Number.isInteger(ttl) || ttl < 60 || ttl > 86400) return fail(400, "invalid_arguments", { message: "expiresInSeconds must be 60..86400" });
    const to = await this.pairing(toId);
    if (!to || to.revoked) return fail(404, "unknown_recipient");
    const fingerprint = await sha256Hex(`${toId}|${kind}|${d}${route === "auto" ? "" : "|" + route}`);
    const dup = await this.s.get(`r:${me.pairingId}:${requestId}`);
    if (dup) return dup.fp === fingerprint ? ok(202, { eventId: dup.eventId, state: (await this.s.get("e:" + dup.eventId))?.state ?? "expired", duplicate: true }) : fail(409, "request_id_conflict");
    const selected = route === "auto" && toId === me.pairingId ? "poll" : route;
    const target = await this.target(to.wake);
    if (selected !== "auto" && selected !== "poll" && target?.kind !== selected) return fail(409, "route_unavailable");
    const wait = await this.rate("rate:s:" + me.pairingId, SENDER_LIMIT, now) || await this.rate("rate:r:" + toId, RECIPIENT_LIMIT, now);
    if (wait) return fail(429, "rate_limited", { retryAfter: wait });
    let open = 0;
    for (const [, e] of await this.s.list({ prefix: "e:" })) if (e.to === toId && !TERMINAL.has(e.state)) open++;
    if (open >= MAX_PENDING) return fail(409, "recipient_full");
    to.seq += 1; await this.s.put("p:" + toId, to);
    const from = await this.pairing(me.pairingId);
    const eventId = hex(12);
    const kindOfWake = selected === "auto" ? target?.kind ?? "poll" : selected;
    const wantsWake = to.leaseUntil > now && (kindOfWake === "pr_comment" || kindOfWake === "sse");
    const event = {
      ...(selected === "auto" ? {} : { route: selected }),
      ...(selected !== "auto" && wantsWake && kindOfWake === "pr_comment"
        ? { selectedTarget: { id: target.id, kind: target.kind, ref: target.ref } } : {}),
      version: 1, eventId, requestId, from: me.pairingId, fromLabel: from.label, to: toId, kind, d, kid: envelope.kid, seq: to.seq,
      createdAt: now, expiresAt: now + ttl * 1000, ackDeadlineAt: now + ACK_DEADLINE_MS, state: "accepted",
      wake: { kind: wantsWake ? kindOfWake : "none", state: wantsWake ? selected === "sse" ? "hint_only" : "pending" : "none", attempts: [], nextAttemptAt: wantsWake && (selected === "auto" || kindOfWake === "pr_comment") ? now : null, receiptId: null },
      receive: { at: null }, ack: { at: null }, fallback: { sentAt: null, receiptId: null }, dismiss: { sentAt: null },
    };
    await this.s.put("e:" + eventId, event);
    await this.s.put(`i:${toId}:${pad(to.seq)}`, eventId);
    await this.s.put(`r:${me.pairingId}:${requestId}`, { eventId, fp: fingerprint, at: now });
    await this.ensureAlarm(now); // the alarm is armed before 202 is returned
    return {
      ...ok(202, { eventId, state: "accepted", wake: wantsWake ? kindOfWake : selected === "auto" ? "paired_offline" : "poll" }),
      hint: selected === "auto" || selected === "sse" && wantsWake,
    };
  }

  // GET /v1/inbox: listing a page is not an ACK. It renews the presence lease (the first call registers the session as ready).
  async inbox(me, { cursor = 0, limit = 16, wake } = {}, now) {
    if (wake !== undefined && wake !== null && !(TARGET_RE.test(wake) && await this.target(wake))) return fail(400, "unknown_target", { message: "wake must be the id of a wake target the owner registered" });
    const p = await this.pairing(me.pairingId);
    p.leaseUntil = now + LEASE_MS;
    if (wake !== undefined) p.wake = wake;
    await this.s.put("p:" + me.pairingId, p);
    const items = [];
    const rows = await this.s.list({ prefix: `i:${me.pairingId}:` });
    for (const [, eventId] of rows) {
      const e = await this.s.get("e:" + eventId);
      if (!e || e.seq <= cursor || e.d === null || e.state === "expired" || e.state === "cancelled") continue;
      if (items.length >= Math.max(1, Math.min(limit, 64))) break;
      if (!e.receive.at) { e.receive.at = now; await this.s.put("e:" + eventId, e); }
      items.push({ eventId, seq: e.seq, from: e.fromLabel, fromId: e.from, kid: e.kid, kind: e.kind, d: e.d, createdAt: e.createdAt, expiresAt: e.expiresAt, acked: !!e.ack.at });
    }
    await this.ensureAlarm(now);
    return ok(200, { items, nextCursor: items.length ? items[items.length - 1].seq : cursor, leaseMs: LEASE_MS, registered: true });
  }

  // POST /v1/events/{eventId}/ack: the named recipient only; idempotent; a late ACK is recorded and dismisses the human fallback.
  async ack(me, eventId, now) {
    const e = await this.s.get("e:" + eventId);
    if (!e || e.to !== me.pairingId) return fail(404, "not_found");
    if (e.state === "cancelled") return fail(410, "cancelled");
    if (!e.ack.at) {
      e.ack.at = now;
      if (e.state !== "expired") e.state = "acked";
      if (e.wake.state === "pending" || e.wake.state === "retrying") {
        e.wake.nextAttemptAt = null;
        e.wake.state = "cancelled";
      }
      if (e.fallback.sentAt && !e.dismiss.sentAt) {
        e.dismiss.sentAt = now;
        try { await this.ad.dismiss?.(e, await this.pairing(e.to), `${eventId}:dismiss:1`); } catch { /* recorded; not a failure */ }
      }
      await this.s.put("e:" + eventId, e);
      await this.ensureAlarm(now);
    }
    return ok(200, { eventId, state: e.state === "expired" ? "expired" : "acked", ackedAt: e.ack.at, late: !!e.fallback.sentAt || e.state === "expired" });
  }

  // GET /v1/events/{eventId}: the sender sees the route states and the three evidence records (wake, receive, ack).
  async getEvent(me, eventId, now) {
    const e = await this.s.get("e:" + eventId);
    if (!e || e.from !== me.pairingId) return fail(404, "not_found");
    return ok(200, {
      eventId, state: e.state, kind: e.kind, createdAt: e.createdAt, expiresAt: e.expiresAt,
      ...(e.route ? { route: e.route } : {}),
      routes: { wake: { kind: e.wake.kind, state: e.wake.state, attempts: e.wake.attempts.map(a => ({ n: a.n, at: a.at, ok: a.ok })), nextAttemptAt: e.wake.nextAttemptAt }, fallback: { sentAt: e.fallback.sentAt }, dismiss: { sentAt: e.dismiss.sentAt } },
      evidence: { wake: e.wake.receiptId ? { receiptId: e.wake.receiptId } : null, receive: e.receive.at ? { at: e.receive.at } : null, ack: e.ack.at ? { at: e.ack.at } : null },
    });
  }

  // Earliest time anything needs attention: a wake attempt, the ACK deadline (fallback), or expiry.
  async nextAt() {
    let next = Infinity;
    for (const [, e] of await this.s.list({ prefix: "e:" })) {
      if (e.state === "cancelled" || e.state === "expired" || e.state === "failed") { next = Math.min(next, (e.expiresAt || e.createdAt) + RETENTION_MS); continue; } // only the final cleanup
      if (e.state === "acked") { next = Math.min(next, e.ack.at + RETENTION_MS); continue; }
      if (e.wake.nextAttemptAt !== null) next = Math.min(next, e.wake.nextAttemptAt);
      if (!e.route && !e.fallback.sentAt) next = Math.min(next, e.ackDeadlineAt);
      next = Math.min(next, e.expiresAt);
    }
    return next === Infinity ? null : next;
  }
  async ensureAlarm(now) {
    const at = await this.nextAt();
    if (at !== null) await this.setAlarm(Math.max(at, now + 1));
  }

  // The Durable Object alarm: expire, wake attempts (idempotent on eventId, channel, attempt), the human fallback in one step.
  async alarm(now) {
    for (const [key] of await this.s.list({ prefix: "e:" })) {
      let e = await this.s.get(key); // an earlier adapter call may have yielded to an ACK of this event
      if (!e) continue;
      if (e.state === "cancelled" || e.state === "expired") { if (now - (e.expiresAt || e.createdAt) > RETENTION_MS) await this.s.delete(key); continue; }
      let changed = false;
      if (e.state === "acked") {
        if (now - e.ack.at >= RETENTION_MS) await this.s.delete(key);
        continue;
      }
      if (e.expiresAt <= now) { e.state = "expired"; e.d = null; e.wake.nextAttemptAt = null; await this.s.put(key, e); continue; } // drop the body, keep minimal metadata
      if (e.wake.nextAttemptAt !== null && e.wake.nextAttemptAt <= now) {
        const rcp = await this.pairing(e.to);
        const currentTarget = await this.target(rcp?.wake);
        const beforeAttempt = await this.s.get(key);
        if (!beforeAttempt || TERMINAL.has(beforeAttempt.state) || beforeAttempt.ack.at ||
            beforeAttempt.wake.nextAttemptAt === null || beforeAttempt.wake.nextAttemptAt > now) continue;
        e = beforeAttempt;
        if (e.selectedTarget && (!rcp || rcp.revoked || rcp.leaseUntil <= now ||
            currentTarget?.id !== e.selectedTarget.id || currentTarget?.kind !== e.selectedTarget.kind || currentTarget?.ref !== e.selectedTarget.ref)) {
          e.wake.nextAttemptAt = null;
          e.wake.state = "cancelled";
          await this.s.put(key, e);
          continue;
        }
        const n = e.wake.attempts.length + 1;
        const attempt = { n, at: now, ok: false };
        e.wake.attempts.push(attempt); e.wake.nextAttemptAt = null;
        await this.s.put(key, e); // the attempt is recorded BEFORE the adapter runs: a restart never repeats attempt n
        try {
          const r = await this.ad.wake?.(e.wake.kind, e, rcp, `${e.eventId}:wake:${n}`, currentTarget);
          if (r?.receiptId) { attempt.ok = true; e.wake.receiptId = r.receiptId; e.wake.state = "sent"; if (e.state === "accepted") e.state = "attempted"; }
          else { attempt.ok = true; e.wake.state = "no_adapter"; }
        } catch {
          if (n < WAKE_BACKOFF_MS.length + 1) { e.wake.nextAttemptAt = now + WAKE_BACKOFF_MS[n - 1]; e.wake.state = "retrying"; }
          else e.wake.state = "failed";
        }
        // The adapter can yield to inbox/ACK/revoke; never overwrite newer terminal state or receipt evidence.
        const latest = await this.s.get(key);
        if (!latest || latest.ack.at || TERMINAL.has(latest.state)) continue;
        e.receive = latest.receive;
        changed = true;
      }
      if (!e.route && !e.ack.at && !e.fallback.sentAt && e.ackDeadlineAt <= now) {
        // check acked and write fallbackSentAt in one step (the DO is single-threaded; nothing interleaves here)
        e.fallback.sentAt = now;
        try { const r = await this.ad.fallback?.(e, await this.pairing(e.to), `${e.eventId}:fallback:1`); if (r?.receiptId) e.fallback.receiptId = r.receiptId; } catch { /* recorded as sent-at only */ }
        changed = true;
      }
      if (changed) await this.s.put(key, e);
    }
    await this.ensureAlarm(now);
    return { nextAt: await this.nextAt() };
  }
}
