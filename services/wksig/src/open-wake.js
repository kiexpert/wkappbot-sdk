// PR wake is an opt-in transport for a recipient's open mailbox. Senders never
// choose a destination, and wake attempts never receive the sender or body.
const ADDRESS = /^[0-9a-f]{16}\.[A-Za-z0-9_-]{8,64}$/;
const TARGET = /^[a-z0-9_-]{1,32}$/;
const KEY = "open-wake:v1";
const MAX_ROUTES = 8;
export const WAKE_SPACING_MS = 60_000;
const DAY_MS = 24 * 60 * 60 * 1000;
const MAX_HINT_AGE_MS = DAY_MS;
const MAX_PER_DAY = 24;
function readyAt(s, now) {
  const day = Math.floor(now / DAY_MS);
  return Math.max(s.allowedAt, s.day === day && s.used >= MAX_PER_DAY ? (day + 1) * DAY_MS : 0);
}
const response = (status, body) => ({ status, body });
const fresh = () => ({ allowedAt: 0, routes: [] });

export async function armEarliest(storage, at) {
  if (at == null) return;
  const current = await storage.getAlarm();
  if (current == null || current > at) await storage.setAlarm(at);
}

export class OpenWake {
  constructor(storage, { target, send, arm }) {
    this.storage = storage;
    this.target = target;
    this.send = send;
    this.arm = arm;
  }

  async configure(address, targetId) {
    if (!ADDRESS.test(address ?? "") || (targetId !== null && !TARGET.test(targetId ?? ""))) {
      return response(400, { error: "invalid_arguments" });
    }
    if (targetId !== null && (await this.target(targetId))?.kind !== "pr_comment") {
      return response(404, { error: "target_not_found" });
    }
    return this.storage.transaction(async tx => {
      const s = (await tx.get(KEY)) ?? fresh();
      const prior = s.routes.find(x => x.address === address);
      if (targetId === null) {
        s.routes = s.routes.filter(x => x.address !== address);
      } else if (prior?.targetId !== targetId) {
        if (!prior && s.routes.length >= MAX_ROUTES) return response(409, { error: "too_many_wake_routes" });
        s.routes = s.routes.filter(x => x.address !== address);
        s.routes.push({ address, targetId, revision: crypto.randomUUID(), pendingAt: null });
      }
      await tx.put(KEY, s);
      return response(200, { ok: true, enabled: targetId !== null });
    });
  }

  async enqueue(address, now) {
    const at = await this.storage.transaction(async tx => {
      const s = await tx.get(KEY);
      const route = s?.routes.find(x => x.address === address);
      if (!route) return null;
      if (route.pendingAt == null) {
        route.pendingAt = now;
        await tx.put(KEY, s);
      }
      return Math.max(now + 1, readyAt(s, now));
    });
    await this.arm(at);
  }

  async alarm(now) {
    const claimed = await this.storage.transaction(async tx => {
      const s = await tx.get(KEY);
      if (!s) return { next: null };
      for (const route of s.routes) {
        if (route.pendingAt != null && now - route.pendingAt >= MAX_HINT_AGE_MS) route.pendingAt = null;
      }
      const pending = s.routes.filter(r => r.pendingAt != null).sort((a, b) => a.pendingAt - b.pendingAt);
      const ready = readyAt(s, now);
      if (!pending.length || now < ready) {
        await tx.put(KEY, s);
        return { next: pending.length ? ready : null };
      }
      const route = pending[0];
      route.pendingAt = null; // claim durably BEFORE external I/O; ambiguous failures are never retried
      const day = Math.floor(now / DAY_MS);
      s.used = s.day === day ? s.used + 1 : 1;
      s.day = day;
      s.allowedAt = now + WAKE_SPACING_MS;
      await tx.put(KEY, s);
      return { route: { ...route }, next: pending.length > 1 ? readyAt(s, now) : null };
    });
    await this.arm(claimed.next);
    if (!claimed.route) return;
    const route = claimed.route;
    const target = await this.target(route.targetId);
    const s = await this.storage.get(KEY);
    if (target?.kind !== "pr_comment" || !s?.routes.some(x => x.revision === route.revision)) return;
    const eventId = "open-" + crypto.randomUUID().replace(/-/g, "");
    try { await this.send({ eventId }, target); }
    catch { /* inbox remains durable; do not duplicate a comment on an ambiguous upstream error */ }
  }
}
