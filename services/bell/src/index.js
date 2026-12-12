// wkappbot-bell: the notification bell Worker. One Durable Object (BellMailbox) per pairing; the Worker authenticates the bearer,
// turns the five MCP tools into mailbox calls and never logs, returns in errors or emits in health any message body.
import { Mailbox, Directory, callTool, TOOLS, parseToken, newPairing, RETENTION_MS, sha256Hex } from "./core.js";

const json = (body, status = 200, headers = {}) => new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json", ...headers } });

// The DO is a thin storage host: every call is {op, ...args}; the logic lives in core.js.
export class BellMailbox {
  constructor(state) { this.state = state; this.box = new Mailbox(state.storage); }
  async fetch(request) {
    const a = await request.json();
    const now = Date.now();
    const b = this.box;
    let r;
    switch (a.op) {
      case "init": r = await b.init(a.label, a.secret, now); await this.state.storage.setAlarm(now + RETENTION_MS); break;
      case "meta": { const m = await b.meta(); r = m ? { label: m.label, leaseUntil: m.leaseUntil, seq: m.seq } : null; break; }
      case "authenticate": r = { ok: await b.authenticate(a.secret) }; break;
      case "deposit": r = await b.deposit(a.recipientId, a.from, a.fromLabel, a.requestId, a.d, now); break;
      case "receive": r = await b.receive(a.max, now, a.wake); break;
      case "ack": r = await b.ack(a.messageId, now); break;
      case "statusFor": r = await b.statusFor(a.messageId, a.askerId); break;
      case "ring": r = await b.ring(now); break;
      case "rate": r = { ok: await b.rate(a.key, a.cfg, now) }; break;
      default: r = { error: "bad_op" };
    }
    return json(r ?? { error: "none" });
  }
  async alarm() {
    await this.box.gc(Date.now());
    const left = await this.box.pending(Date.now());
    if (left.length) await this.state.storage.setAlarm(Date.now() + 3600_000); // keep sweeping while rows remain
  }
}

// One registry DO per deployment (one owner): the pairings, their presence leases and wake hints.
export class BellDirectory {
  constructor(state) { this.dir = new Directory(state.storage); }
  async fetch(request) {
    const a = await request.json();
    let r = { ok: true };
    switch (a.op) {
      case "register": await this.dir.register(a.id, a.label, Date.now()); break;
      case "remove": await this.dir.remove(a.id); break;
      case "presence": r = { ok: await this.dir.presence(a.id, a.leaseUntil, a.wake) }; break;
      case "get": r = (await this.dir.get(a.id)) ?? { missing: true }; break;
      case "list": r = await this.dir.list(); break;
      default: r = { error: "bad_op" };
    }
    return json(r);
  }
}
function remoteDir(env) {
  const stub = env.DIRECTORY.get(env.DIRECTORY.idFromName("owner"));
  const call = (op, args = {}) => stub.fetch("https://bell.internal/", { method: "POST", body: JSON.stringify({ op, ...args }) }).then(r => r.json());
  return {
    register: (id, label) => call("register", { id, label }),
    remove: id => call("remove", { id }),
    presence: (id, leaseUntil, wake) => call("presence", { id, leaseUntil, wake }).then(r => r.ok),
    get: async id => { const r = await call("get", { id }); return r.missing ? null : r; },
    list: () => call("list"),
  };
}

// A Mailbox-shaped proxy over a DO stub, so callTool works identically in the Worker and in tests.
function remoteBox(env, id) {
  const stub = env.MAILBOX.get(env.MAILBOX.idFromName(id));
  const call = (op, args = {}) => stub.fetch("https://bell.internal/", { method: "POST", body: JSON.stringify({ op, ...args }) }).then(r => r.json());
  return {
    meta: async () => { const m = await call("meta"); return m && m.label !== undefined ? m : null; },
    deposit: (recipientId, from, fromLabel, requestId, d) => call("deposit", { recipientId, from, fromLabel, requestId, d }),
    receive: (max, now, wake) => call("receive", { max, wake }),
    ack: messageId => call("ack", { messageId }),
    statusFor: (messageId, askerId) => call("statusFor", { messageId, askerId }),
    rate: (key, cfg) => call("rate", { key, cfg }).then(r => r.ok),
    ring: () => call("ring"),
    authenticate: secret => call("authenticate", { secret }).then(r => r.ok),
    init: (label, secret) => call("init", { label, secret }),
  };
}

async function authed(request, env) {
  const t = parseToken(request.headers.get("authorization"));
  if (!t) return null;
  const box = remoteBox(env, t.pairingId);
  if (!(await box.authenticate(t.secret))) return null;
  return (await remoteDir(env).get(t.pairingId)) ? { pairingId: t.pairingId } : null; // revoked = removed from the directory
}

async function mcp(request, env) {
  const me = await authed(request, env);
  if (!me) return json({ error: "unauthorized" }, 401, { "www-authenticate": 'Bearer realm="wkappbot-bell"' });
  let msg; try { msg = await request.json(); } catch { return json({ error: "bad_json" }, 400); }
  const id = msg?.id ?? null;
  const ok = result => json({ jsonrpc: "2.0", id, result });
  switch (msg?.method) {
    case "initialize": return ok({ protocolVersion: "2025-03-26", capabilities: { tools: {} }, serverInfo: { name: "wkappbot-bell", version: "0.1.0" } });
    case "notifications/initialized": return new Response(null, { status: 202 });
    case "tools/list": return ok({ tools: TOOLS });
    case "tools/call": {
      const r = await callTool(msg.params?.name, msg.params?.arguments || {}, me, pid => remoteBox(env, pid), Date.now(), remoteDir(env));
      return ok({ content: [{ type: "text", text: JSON.stringify(r.body) }], isError: !!r.isError });
    }
    default: return json({ jsonrpc: "2.0", id, error: { code: -32601, message: "method not found" } });
  }
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.pathname === "/health" && request.method === "GET") return json({ wkappbot_bell: true, version: "0.1.0" });
    if (url.pathname === "/mcp" && request.method === "POST") return mcp(request, env);
    // Owner-only: create a pairing. The token is shown once; only its hash is stored.
    if (url.pathname === "/pairings" && request.method === "POST") {
      const key = request.headers.get("x-bell-admin") || "";
      if (!env.BELL_ADMIN_KEY || (await sha256Hex(key)) !== (await sha256Hex(env.BELL_ADMIN_KEY))) return json({ error: "unauthorized" }, 401);
      const { label } = await request.json().catch(() => ({}));
      const p = newPairing();
      const r = await remoteBox(env, p.pairingId).init(label, p.secret);
      if (!r.error) await remoteDir(env).register(p.pairingId, String(label || "").slice(0, 64));
      return r.error ? json(r, 500) : json({ pairingId: p.pairingId, token: `${p.pairingId}.${p.secret}`, label: String(label || "") }, 201);
    }
    // Owner-only: revoke a pairing. Its presence is removed and its mailbox is no longer addressable.
    if (url.pathname === "/revoke" && request.method === "POST") {
      const key = request.headers.get("x-bell-admin") || "";
      if (!env.BELL_ADMIN_KEY || (await sha256Hex(key)) !== (await sha256Hex(env.BELL_ADMIN_KEY))) return json({ error: "unauthorized" }, 401);
      const { pairingId } = await request.json().catch(() => ({}));
      await remoteDir(env).remove(String(pairingId || ""));
      return json({ ok: true });
    }
    // wksig-shaped ring with an ETag so an idle poll is one small 304.
    if (url.pathname === "/ring" && request.method === "GET") {
      const me = await authed(request, env);
      if (!me) return json({ error: "unauthorized" }, 401);
      const r = await remoteBox(env, me.pairingId).ring();
      if (request.headers.get("if-none-match") === r.etag) return new Response(null, { status: 304, headers: { etag: r.etag } });
      return json(r.ring, 200, { etag: r.etag });
    }
    return json({ error: "not_found" }, 404);
  },
};
