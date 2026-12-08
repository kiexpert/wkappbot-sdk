import { ChannelCore, CHANNEL_RE, PEER_RE, IDLE_MS, windowAllow } from "./core.js";

const IP_CONNECT_LIMIT = { limit: 30, windowMs: 60_000 };

// One Durable Object per channel id. WebSocket hibernation: messages are pushed to peers
// without holding the object in memory while idle.
export class Channel {
  constructor(ctx) { this.ctx = ctx; this.core = new ChannelCore(ctx.storage); }
  async fetch(request) {
    const peer = new URL(request.url).searchParams.get("peer") || "";
    if (request.headers.get("upgrade")?.toLowerCase() !== "websocket") return new Response("WebSocket required", { status: 426 });
    const now = Date.now();
    const joined = await this.core.join(peer, this.ctx.getWebSockets().length, now);
    if (joined.error) return new Response(joined.error, { status: joined.error === "channel_full" ? 409 : 400 });
    const pair = new WebSocketPair();
    this.ctx.acceptWebSocket(pair[1], [peer]);
    pair[1].send(JSON.stringify({ t: "ring", frames: joined.ring }));
    await this.ctx.storage.setAlarm(now + IDLE_MS);
    return new Response(null, { status: 101, webSocket: pair[0] });
  }
  async webSocketMessage(ws, message) {
    const peer = this.ctx.getTags(ws)[0];
    const r = await this.core.frame(peer, typeof message === "string" ? message : "", Date.now());
    if (r.error) return ws.send(JSON.stringify({ t: "err", reason: r.error }));
    const out = JSON.stringify({ t: "f", ...r.envelope });
    for (const other of this.ctx.getWebSockets()) if (other !== ws) { try { other.send(out); } catch {} }
    await this.ctx.storage.setAlarm(Date.now() + IDLE_MS);
  }
  async webSocketClose(ws, code) { try { ws.close(code, "bye"); } catch {} }
  async alarm() {
    const r = await this.core.expire(Date.now());
    if (r.expired) for (const ws of this.ctx.getWebSockets()) try { ws.close(1001, "expired"); } catch {}
    else await this.ctx.storage.setAlarm(r.nextAt);
  }
}

// Per-IP connection limiter (one tiny DO per hashed IP).
export class IpLimiter {
  constructor(ctx) { this.ctx = ctx; }
  async fetch() {
    return Response.json({ ok: await windowAllow(this.ctx.storage, "connect", IP_CONNECT_LIMIT, Date.now()) });
  }
}

async function ipKey(request) {
  const ip = request.headers.get("cf-connecting-ip") || "unknown";
  const d = await crypto.subtle.digest("SHA-256", new TextEncoder().encode("wksig-ip:" + ip));
  return [...new Uint8Array(d)].slice(0, 12).map(b => b.toString(16).padStart(2, "0")).join("");
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.pathname === "/health") return Response.json({ wksig: true });
    const m = /^\/c\/([0-9a-f]{32})$/.exec(url.pathname);
    if (!m || !CHANNEL_RE.test(m[1])) return new Response("Not found", { status: 404 });
    if (!PEER_RE.test(url.searchParams.get("peer") || "")) return new Response("bad peer", { status: 400 });
    const gate = await env.LIMITER.get(env.LIMITER.idFromName(await ipKey(request))).fetch("https://limiter/hit").then(r => r.json());
    if (!gate.ok) return new Response("rate limited", { status: 429, headers: { "Retry-After": "60" } });
    return env.CHANNEL.get(env.CHANNEL.idFromName(m[1])).fetch(request);
  }
};
