// wksig channel logic, independent of the Workers runtime so it can be tested in Node.
// The relay only ever handles opaque ciphertext frames (base64url-style text). The key
// lives in the link fragment of the client URL and is never sent to the server.
export const MAX_PEERS = 8;
export const RING_SIZE = 64;           // last frames kept per peer for late joiners
export const MAX_FRAME = 16384;        // characters
export const IDLE_MS = 24 * 3600_000;  // idle channels expire
export const FRAME_LIMIT = { limit: 30, windowMs: 10_000 };    // per peer
export const CHANNEL_LIMIT = { limit: 200, windowMs: 10_000 }; // per channel
const FRAME_RE = /^[A-Za-z0-9_\-+/=.]{1,16384}$/; // refuses spaces/braces: plaintext JSON cannot pass
export const CHANNEL_RE = /^[0-9a-f]{32}$/;       // 128-bit random channel id
export const PEER_RE = /^[a-z0-9]{8,32}$/;

// Fixed-window counter in storage; returns true when the action is allowed.
export async function windowAllow(storage, key, { limit, windowMs }, now) {
  const w = Math.floor(now / windowMs);
  const cur = (await storage.get(key)) || { w, n: 0 };
  const rec = cur.w === w ? cur : { w, n: 0 };
  if (rec.n >= limit) return false;
  rec.n++;
  await storage.put(key, rec);
  return true;
}

export class ChannelCore {
  constructor(storage) { this.s = storage; }
  async join(peer, peerCount, now) {
    if (!PEER_RE.test(peer)) return { error: "bad_peer" };
    if (peerCount >= MAX_PEERS) return { error: "channel_full" };
    await this.s.put("last", now);
    const frames = [];
    for (const [k, ring] of await this.s.list({ prefix: "ring:" })) for (const f of ring) frames.push(f);
    frames.sort((a, b) => a.seq - b.seq);
    return { ring: frames };
  }
  async frame(peer, text, now) {
    if (typeof text !== "string" || text.length > MAX_FRAME) return { error: "frame_too_large" };
    if (!FRAME_RE.test(text)) return { error: "not_ciphertext" };
    if (!(await windowAllow(this.s, "rate:" + peer, FRAME_LIMIT, now))) return { error: "rate_limited" };
    if (!(await windowAllow(this.s, "rate-channel", CHANNEL_LIMIT, now))) return { error: "channel_rate_limited" };
    const seq = ((await this.s.get("seq")) || 0) + 1;
    const env = { from: peer, seq, d: text };
    const ring = (await this.s.get("ring:" + peer)) || [];
    ring.push(env);
    while (ring.length > RING_SIZE) ring.shift();
    await this.s.put("seq", seq);
    await this.s.put("ring:" + peer, ring);
    await this.s.put("last", now);
    return { envelope: env };
  }
  // Idle expiry: when nothing happened for IDLE_MS, wipe everything.
  async expire(now) {
    const last = (await this.s.get("last")) || 0;
    if (now - last >= IDLE_MS) { await this.s.deleteAll(); return { expired: true }; }
    return { expired: false, nextAt: last + IDLE_MS };
  }
}
