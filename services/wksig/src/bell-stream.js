// SSE v1 for the bell (Dot's proposal): GET /v1/stream, same Bearer as the inbox, never a token in the URL.
//   event: bell
//   data: {"v":1,"type":"inbox_hint","eventId":"..."}
// plus a ': keepalive' comment every 25 s. HINTS ONLY: never a body, key, count or another pairing's event id. The SSE order is not a
// cursor: a receiver reads /v1/inbox from its own stored cursor on connect, on reconnect and on every hint, so a missed or duplicated
// hint is corrected by the inbox and by eventId.
export const KEEPALIVE_MS = 25_000;
export const MAX_STREAMS_PER_PAIRING = 4;
export const CONNECT_LIMIT = { limit: 20, windowMs: 60_000 };
export const STREAM_HEADERS = { "content-type": "text/event-stream", "cache-control": "no-store" };
export const hintFrame = eventId => `event: bell\ndata: ${JSON.stringify({ v: 1, type: "inbox_hint", eventId })}\n\n`;
// A gate request to the owner's app pairing: the Worker asks the app (which holds the full local history) to judge a tool call before it runs.
export const gateFrame = req => `event: gate\ndata: ${JSON.stringify({ v: 1, type: "gate_request", ...req })}\n\n`;
export const KEEPALIVE_FRAME = ": keepalive\n\n";
export const CONNECTED_FRAME = ": connected\n\n";

// sinks: { write(string) -> void|Promise, close() }. A sink that throws or rejects is dropped.
export class StreamHub {
  constructor() { this.subs = new Map(); this.connects = new Map(); }
  count(pairingId) { return this.subs.get(pairingId)?.size ?? 0; }
  subscribe(pairingId, sink, now = Date.now()) {
    const w = Math.floor(now / CONNECT_LIMIT.windowMs), c = this.connects.get(pairingId);
    const rec = c && c.w === w ? c : { w, n: 0 };
    if (rec.n >= CONNECT_LIMIT.limit) return { ok: false, retryAfter: Math.max(1, Math.ceil(((w + 1) * CONNECT_LIMIT.windowMs - now) / 1000)) };
    if (this.count(pairingId) >= MAX_STREAMS_PER_PAIRING) return { ok: false, retryAfter: 5 };
    rec.n++; this.connects.set(pairingId, rec);
    const set = this.subs.get(pairingId) || new Set(); set.add(sink); this.subs.set(pairingId, set);
    this._send(pairingId, sink, CONNECTED_FRAME);
    return { ok: true, unsubscribe: () => { const s = this.subs.get(pairingId); s?.delete(sink); if (s && !s.size) this.subs.delete(pairingId); } };
  }
  _send(pairingId, sink, frame) {
    const drop = () => { const s = this.subs.get(pairingId); s?.delete(sink); if (s && !s.size) this.subs.delete(pairingId); };
    try { Promise.resolve(sink.write(frame)).catch(drop); } catch { drop(); }
  }
  // One hint to the recipient's own streams only. Returns how many streams got it.
  publish(pairingId, eventId) {
    const set = this.subs.get(pairingId); if (!set) return 0;
    const frame = hintFrame(eventId);
    for (const sink of [...set]) this._send(pairingId, sink, frame);
    return set.size;
  }
  // The same frame to each listed pairing's own streams. Returns how many streams got it.
  publishFrame(pairingIds, frame) {
    let n = 0;
    for (const pid of pairingIds) { const set = this.subs.get(pid); if (!set) continue; for (const sink of [...set]) { this._send(pid, sink, frame); n++; } }
    return n;
  }
  subscribed() { return [...this.subs.keys()]; }
  keepalive() { for (const [pid, set] of this.subs) for (const sink of [...set]) this._send(pid, sink, KEEPALIVE_FRAME); }
  closeAll(pairingId) { const set = this.subs.get(pairingId); if (!set) return; this.subs.delete(pairingId); for (const sink of set) { try { Promise.resolve(sink.close()).catch(() => {}); } catch {} } }
  total() { let n = 0; for (const s of this.subs.values()) n += s.size; return n; }
}
