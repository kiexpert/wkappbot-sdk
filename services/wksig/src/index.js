import { decide, HARNESS_CORE_VERSION } from "./harness-core.js";
import { redact, argsSha256 } from "./session-log.js";
import { SessionStore, SESSION_MAX_AGE_MS, SESSION_MAX_BYTES, SESSION_ID_RE } from "./bell-session.js";
import { ChannelCore, CHANNEL_RE, PEER_RE, IDLE_MS, windowAllow } from "./core.js";
import { Owner } from "./bell.js";
import { bellFetch } from "./bell-http.js";
import { StreamHub, STREAM_HEADERS, KEEPALIVE_MS, gateFrame } from "./bell-stream.js";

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

// The notification bell: one Durable Object per ownerId (the DO is single-threaded: every request and alarm is serialized).
// Wake adapters send a hint only (eventId), never a body. The PR-comment adapter needs BELL_WAKE_PAT (a fine-grained token that can
// comment on the wake repo only); without it the wake route is recorded as no_adapter and the receiver polls.
export const GATE_BUDGET_MS = 1500; // the longest the Worker waits for the app's verdict
export class OwnerBell {
  constructor(ctx, env) {
    this.ctx = ctx;
    const adapters = {
      async wake(kind, event, recipient, key, target) {
        // only a REGISTERED target is ever contacted; the repo and PR come from the owner's registration, never from a caller
        if (kind !== "pr_comment" || !env.BELL_WAKE_PAT || !target || target.kind !== "pr_comment") return null;
        const m = /^([\w.-]+)\/([\w.-]+)#(\d+)$/.exec(target.ref || "");
        if (!m) return null;
        const r = await fetch(`https://api.github.com/repos/${m[1]}/${m[2]}/issues/${m[3]}/comments`, {
          method: "POST", headers: { authorization: `Bearer ${env.BELL_WAKE_PAT}`, "user-agent": "wksig-bell", accept: "application/vnd.github+json" },
          body: JSON.stringify({ body: `bell eventId=${event.eventId}` }),
        });
        if (!r.ok) throw new Error("wake_http_" + r.status);
        return { receiptId: String((await r.json()).id) };
      },
    };
    this.core = new Owner(ctx.storage, { adapters, setAlarm: ms => ctx.storage.setAlarm(ms) });
    this.hub = new StreamHub();
    this.gates = new Map(); this.gateBudgetMs = Number(env?.GATE_BUDGET_MS) > 0 ? Number(env.GATE_BUDGET_MS) : GATE_BUDGET_MS;
    this.ticker = null;
  }
  // GET /v1/stream (already authenticated by the Worker): one SSE response per subscription, inbox hints only.
  stream(request) {
    const pid = request.headers.get("x-bell-pairing") || "";
    const { readable, writable } = new TransformStream();
    const w = writable.getWriter(), enc = new TextEncoder();
    const sink = { write: str => w.write(enc.encode(str)), close: () => w.close() };
    const sub = this.hub.subscribe(pid, sink);
    if (!sub.ok) return new Response(JSON.stringify({ error: "rate_limited", retryAfter: sub.retryAfter }), { status: 429, headers: { "content-type": "application/json", "retry-after": String(sub.retryAfter) } });
    request.signal?.addEventListener("abort", () => { sub.unsubscribe(); w.close().catch(() => {}); });
    if (!this.ticker) { this.ticker = setInterval(() => { this.hub.keepalive(); if (!this.hub.total()) { clearInterval(this.ticker); this.ticker = null; } }, KEEPALIVE_MS); this.ticker?.unref?.(); }
    return new Response(readable, { headers: STREAM_HEADERS });
  }
  async fetch(request) {
    if (new URL(request.url).pathname === "/stream") return this.stream(request);
    const a = await request.json();
    const now = Date.now();
    const c = this.core;
    let r;
    switch (a.op) {
      case "create": r = await c.createPairing(a.label, now, a.secretHash, a.scopes); break;
      // MCP session files (bell-session.js): "slog" appends rows, "slist"/"sread" read them. The scope is decided HERE from the stored pairing, never from the caller.
      case "slog": r = { status: 200, body: await this.sessionLog(a, now) }; break;
      case "gate_response": r = await this.gateResponse(a); break;
      case "sgate": r = { status: 200, body: await this.gate(a, now) }; break;
      case "slist": case "sread": r = await this.sessionRead(a); break;
      case "auth": r = { ok: await c.authenticate(a.pairingId, a.secret) }; break;
      case "revoke": r = await c.revoke(a.pairingId, now); this.hub.closeAll(a.pairingId); break;
      case "target": r = await c.registerTarget(a.id, a.kind, a.ref); break;
      case "recipients": r = await c.recipients(a.me, now); break;
      case "send":
        r = await c.send(a.me, a.body, now);
        if (r.status === 202 && !r.body.duplicate && a.body?.to?.pairingId) this.hub.publish(a.body.to.pairingId, r.body.eventId); // a hint, never the body
        break;
      case "inbox": r = await c.inbox(a.me, a.q || {}, now); break;
      case "ack": r = await c.ack(a.me, a.eventId, now); break;
      case "event": r = await c.getEvent(a.me, a.eventId, now); break;
      default: r = { status: 400, body: { error: "bad_op" } };
    }
    return Response.json(r);
  }
  get sessions() { return (this._sessions ||= new SessionStore(this.ctx.storage)); }
  async sessionLog(a, now) {
    try {
      const label = await this.core.labelOf(a.me.pairingId); let last = null;
      for (const e of a.events || []) last = await this.sessions.record({ me: a.me, label, header: a.header, ...e }, now);
      return { sessionId: last?.sessionId ?? null };
    } catch { return { sessionId: null }; } // a recording problem never fails the MCP call
  }
  // The harness gate: judge the call BEFORE it runs, recording the tool_use row and the verdict row. A recording failure never blocks (fail open);
  // only harness-core's own "block" verdict does.
  // The app gate: a gate_request frame goes to the owner's pairings holding scope gate.answer that have a stream open (never the caller itself).
  // Returns null when no app is online (the Worker decides alone, verdictSource=worker), else {answer|null} after at most GATE_BUDGET_MS.
  async askApp(a, caller, recentRows) {
    const targets = [];
    for (const pid of this.hub.subscribed()) if (pid !== a.me.pairingId && (await this.core.scopesOf(pid)).includes("gate.answer")) targets.push(pid);
    if (!targets.length) return null;
    const requestId = crypto.randomUUID().replaceAll("-", "");
    let rows = recentRows.slice(-8); let frame;
    for (;;) { frame = gateFrame({ requestId, toolUseId: String(a.id), tool: a.tool, args: redact(a.args ?? {}), argsSha256: argsSha256(a.args), caller, recentRows: rows }); if (frame.length <= 12_000 || !rows.length) break; rows = rows.slice(1); }
    let done; const answered = new Promise(res => { done = res; });
    this.gates.set(requestId, { targets, done });
    let timer;
    try {
      this.hub.publishFrame(targets, frame);
      const timeout = new Promise(res => { timer = setTimeout(() => res(null), this.gateBudgetMs); });
      return { answer: await Promise.race([answered, timeout]) };
    } finally { clearTimeout(timer); this.gates.delete(requestId); }
  }
  // POST /v1/gate/response from the app pairing: only a pairing holding gate.answer, only for a request THIS owner's Worker has pending and addressed to it.
  async gateResponse(a) {
    const g = this.gates.get(String(a.requestId || ""));
    if (!g || !g.targets.includes(a.me.pairingId) || !(await this.core.scopesOf(a.me.pairingId)).includes("gate.answer")) return { status: 404, body: { error: "unknown_request" } };
    if (!["allow", "warn", "block"].includes(a.verdict)) return { status: 400, body: { error: "invalid_arguments" } };
    g.done({ verdict: a.verdict, text: String(a.text ?? "").slice(0, 2000), skill: typeof a.skill === "string" ? a.skill.slice(0, 100) : null });
    return { status: 200, body: { ok: true } };
  }
  async gate(a, now) {
    let d = { verdict: "allow", text: "", skill: null }, sessionId = null, label = "", recentRows = [];
    // 1. read the context best effort, then JUDGE FIRST in its own try: a storage failure can never skip the guard
    try {
      label = await this.core.labelOf(a.me.pairingId);
      const sid = a.header && SESSION_ID_RE.test(a.header) ? a.header : await this.sessions.s.get("sc:" + a.me.pairingId);
      if (sid) recentRows = await this.sessions.recent(a.me.pairingId, sid);
    } catch { /* the guard still runs, with no history */ }
    const caller = { ownerId: a.me.ownerId ?? null, pairingId: a.me.pairingId, label };
    try { d = decide({ tool: a.tool, args: a.args, caller, recentRows }) || d; } catch { /* a guard crash fails open */ }
    // 1b. ask the owner's app (it holds the full local history). It wins only when it ANSWERED IN TIME; otherwise this Worker's own verdict stands.
    const workerVerdict = d.verdict; let source = "worker", appVerdict = null;
    try {
      const asked = await this.askApp(a, caller, recentRows);
      if (asked) { source = asked.answer ? "app" : "worker-fallback"; if (asked.answer) { appVerdict = asked.answer.verdict; d = asked.answer; } }
    } catch { /* an app problem falls back to the Worker's verdict */ }
    // 2. record the tool_use row and any verdict, best effort: a recording failure never changes the verdict
    try {
      const first = await this.sessions.record({ me: a.me, label, header: a.header, kind: "use", id: a.id, name: a.tool, args: a.args, claudeSessionId: a.claudeSessionId, claudeToolUseId: a.claudeToolUseId }, now);
      sessionId = first?.sessionId ?? null;
      if (d.verdict !== "allow" || source !== "worker") await this.sessions.record({ me: a.me, label, header: a.header, kind: "verdict", id: a.id, verdict: d.verdict, text: d.text, skill: d.skill, verdictSource: source, coreVersion: source === "app" ? undefined : HARNESS_CORE_VERSION, ...(source === "worker" ? {} : { workerVerdict, appVerdict: appVerdict ?? "none" }) }, now);
    } catch { /* recording only */ }
    return { sessionId, verdict: d.verdict, text: d.text, skill: d.skill };
  }
  // admin: sees every session of this owner; a pairing with the sessions.read scope: the same; any other pairing: only its own.
  async sessionRead(a) {
    let filter = {};
    if (!a.admin) { const scopes = await this.core.scopesOf(a.me.pairingId); if (!scopes.includes("sessions.read")) filter = { pairingId: a.me.pairingId }; }
    if (a.op === "slist") return { status: 200, body: { retention: { days: SESSION_MAX_AGE_MS / 86400000, maxBytes: SESSION_MAX_BYTES }, sessions: await this.sessions.list(filter) } };
    const t = await this.sessions.read(a.id, filter);
    return t === null ? { status: 404, body: { error: "not_found" } } : { status: 200, body: { jsonl: t } };
  }
  async alarm() { await this.core.alarm(Date.now()); }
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
    const bell = await bellFetch(request, env);
    if (bell) return bell;
    const m = /^\/c\/([0-9a-f]{32})$/.exec(url.pathname);
    if (!m || !CHANNEL_RE.test(m[1])) return new Response("Not found", { status: 404 });
    if (!PEER_RE.test(url.searchParams.get("peer") || "")) return new Response("bad peer", { status: 400 });
    const gate = await env.LIMITER.get(env.LIMITER.idFromName(await ipKey(request))).fetch("https://limiter/hit").then(r => r.json());
    if (!gate.ok) return new Response("rate limited", { status: 429, headers: { "Retry-After": "60" } });
    return env.CHANNEL.get(env.CHANNEL.idFromName(m[1])).fetch(request);
  }
};
