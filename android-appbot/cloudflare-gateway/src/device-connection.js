import { countCall } from "./qa.js";
import { seenStore } from "./github-notice.js";
import { applyWatchSync, watchMatches, WATCH_BODY } from "./github-watch-registry.js";
import { budget } from "./qwen.js";
import { settingsStore } from "./settings.js";
// The Durable Object that holds the phone socket (see DeviceConnection).
import { seatGate } from "./seat.js";
import { RECEIPT_REASONS } from "./required-skills.js";
import { ContinuationVault } from "./explicit-continuation.js";
import { offlineAlertRoute, offlineAlertUrl, resetOfflineAlert, OFFLINE_ALERT_STABLE_MS } from "./offline-alert.js";

// Single-owner Durable Object: one phone socket and a bounded number of
// in-flight HTTP requests. WebSocket hibernation avoids always-on CPU billing.
export class DeviceConnection {
  constructor(ctx, env) {
    this.ctx = ctx;
    this.env = env;
    this.pending = new Map();
    this.pendingReceipts = new Map();
    this.continuations = new ContinuationVault();
    this.socketGenerations = new WeakMap();
    this.socketConnectedAt = new WeakMap();
  }
  onlineSocket() {
    return this.ctx.getWebSockets().find(ws => ws.readyState === 1);
  }
  continuationGeneration(socket) {
    if (!socket) return null;
    if (!this.socketGenerations.has(socket)) this.socketGenerations.set(socket, crypto.randomUUID());
    return this.socketGenerations.get(socket);
  }
  async fetch(request) {
    const path = new URL(request.url).pathname;
    if (path === "/vault-key") {
      // Unreachable from the public Worker router; only the Worker holds a DO stub.
      return this.ctx.blockConcurrencyWhile(async () => {
        let key = await this.ctx.storage.get("oauth-vault-master-v1");
        if (!key) {
          key = [...crypto.getRandomValues(new Uint8Array(32))]
            .map(v => v.toString(16).padStart(2, "0")).join("");
          await this.ctx.storage.put("oauth-vault-master-v1", key);
        }
        return new Response(key, { headers: { "Cache-Control": "no-store" } });
      });
    }
    if (path === "/seat-gate" && request.method === "POST") {
      const { seat, nonce, now } = await request.json();
      return this.ctx.blockConcurrencyWhile(async () => Response.json(await seatGate(this.ctx.storage, seat, nonce, now)));
    }
    if (path === "/qa-count" && request.method === "POST") {
      const { now } = await request.json();
      return this.ctx.blockConcurrencyWhile(async () => Response.json(await countCall(this.ctx.storage, now)));
    }
    if (path === "/ai-budget" && request.method === "POST") {
      const { door, neurons, now } = await request.json();
      if (door !== "chat" && door !== "qa") return new Response("Bad request", { status: 400 });
      return this.ctx.blockConcurrencyWhile(async () => Response.json(await budget(this.ctx.storage, door, Number(neurons) || 0, now)));
    }
    if (path === "/github-watch-match" && request.method === "POST") {
      if (this.env.GITHUB_WATCH_REGISTRY_ENABLED !== "1") return Response.json({ matched: false });
      const raw=await request.text();
      if (raw.length > 2048) return new Response("Bad request", { status: 400 });
      let fact; try { fact=JSON.parse(raw); } catch { return new Response("Bad request", { status: 400 }); }
      const matched=await watchMatches(this.ctx.storage,fact);
      return matched===null ? new Response("Watch store unavailable",{status:503}) : Response.json({matched});
    }
    if (path === "/github-seen" && request.method === "POST") {
      const ask = await request.json();
      return this.ctx.blockConcurrencyWhile(() => seenStore(this.ctx.storage, ask));
    }
    if (path === "/settings-store" && request.method === "POST") {
      const op = await request.json();
      return this.ctx.blockConcurrencyWhile(() => settingsStore(this.ctx.storage, op, this.env));
    }
    if (path === "/relay-kv" && request.method === "POST") {
      const { op, key, value } = await request.json();
      if (typeof key !== "string" || !/^(?:client|code|grant|refresh|access|dev|pair):[A-Za-z0-9_]{1,80}$/.test(key))
        return new Response("Bad key", { status: 400 });
      const k = "relay:" + key;
      if (op === "put") await this.ctx.storage.put(k, value);
      else if (op === "delete") await this.ctx.storage.delete(k);
      else if (op !== "get") return new Response("Bad op", { status: 400 });
      return Response.json({ value: op === "get" ? (await this.ctx.storage.get(k)) ?? null : null }, { headers: { "Cache-Control": "no-store" } });
    }
    if (path === "/continuation" && request.method === "POST") {
      // Internal DO route, callable only by the authenticated owner gateway.
      const raw = await request.text();
      if (raw.length > 1024) return new Response("Too large", { status: 413 });
      let value; try { value = JSON.parse(raw); } catch { return new Response("Bad request", { status: 400 }); }
      const socket = this.onlineSocket();
      const generation = this.continuationGeneration(socket);
      const matches = generation && value?.generation === generation;
      const out = !matches ? null : value?.op === "issue" ? await this.continuations.issue(value, socket)
        : value?.op === "claim" ? await this.continuations.claim(value, socket) : null;
      return Response.json({ value: out }, { headers: { "Cache-Control": "no-store" } });
    }
    if (path === "/receipt" && request.method === "POST") {
      // Internal socket only. "Sent" does not prove the phone accepted the receipt.
      const text = await request.text();
      if (text.length > 1024) return new Response("Too large", { status: 413 });
      let frame;
      try { frame = JSON.parse(text); } catch { return new Response("Bad receipt", { status: 400 }); }
      if (frame?.type !== "gate_receipt") return new Response("Bad receipt", { status: 400 });
      // A phone may reconnect while the request body is being read.
      const socket = this.onlineSocket();
      if (!socket) return Response.json({ sent: false, status: "phone_offline" });
      const requested = frame._bridgeContinuation;
      const generation = requested ? this.continuationGeneration(socket) : null;
      // Verify the generation of the socket that will actually receive this frame, before sending.
      if (requested && requested !== generation) return Response.json({ sent: false, status: "phone_offline" });
      delete frame._bridgeContinuation;
      if (frame.kind !== "read") {
        try { socket.send(JSON.stringify(frame)); return Response.json({ sent: true, ...(generation ? { generation } : {}) }); }
        catch { return Response.json({ sent: false, status: "phone_offline" }); }
      }
      if (this.pendingReceipts.size >= 16) return Response.json({ sent: false, status: "phone_busy" });
      const ack = crypto.randomUUID();
      return new Promise(resolve => {
        const finish = (status, reason) => {
          clearTimeout(timer);
          this.pendingReceipts.delete(ack);
          resolve(Response.json({ sent: status !== "phone_offline", status, ...(reason ? { reason } : {}), ...(generation && status === "recorded" ? { generation } : {}) }));
        };
        const timer = setTimeout(() => finish("ack_timeout"), 1500);
        this.pendingReceipts.set(ack, { socket, finish });
        try { socket.send(JSON.stringify({ ...frame, ack })); }
        catch { finish("phone_offline"); }
      });
    }
    if (path === "/offline-alert" && request.method === "POST") {
      // Internal only: opt-in offline alert cooldown gate, bearer-hash memory and failed-window release (offline-alert.js).
      const ask = await request.json().catch(() => ({}));
      return this.ctx.blockConcurrencyWhile(() => offlineAlertRoute(this.ctx.storage, ask));
    }
    if (path === "/status")
      return Response.json({ online: !!this.onlineSocket() });
    if (path === "/connect") {
      if (request.headers.get("upgrade")?.toLowerCase() !== "websocket")
        return new Response("WebSocket required", { status: 426 });
      for (const ws of this.ctx.getWebSockets()) {
        try { ws.close(4001, "Replaced by authenticated device"); } catch {}
      }
      const pair = new WebSocketPair();
      const client = pair[0], server = pair[1];
      this.ctx.acceptWebSocket(server);
      await this.scheduleOfflineAlertReset(server); // opt-in: clears the cooldown only after 2 stable minutes, never fails /connect
      return new Response(null, { status: 101, webSocket: client });
    }
    if (path !== "/forward" || request.method !== "POST")
      return new Response("Not found", { status: 404 });
    let payload;
    try { payload = await request.json(); } catch { return new Response("Bad request", { status: 400 }); }
    // A reconnect can happen while the payload is being read. Select the
    // current socket immediately before enqueue/send, not before that await.
    const socket = this.onlineSocket();
    if (!socket) return Response.json({ error: "device_offline" }, { status: 503 });
    // Internal-only, captured for the exact socket used for this ping/send.
    const probeGeneration = payload._continuationProbe === true ? this.continuationGeneration(socket) : null;
    if (payload._continuationGeneration && payload._continuationGeneration !== this.continuationGeneration(socket))
      return Response.json({ error: "device_disconnected" }, { status: 503 });
    delete payload._continuationProbe;
    delete payload._continuationGeneration;
    if (this.pending.size >= 16)
      return Response.json({ error: "device_busy" }, { status: 429 });
    const id = crypto.randomUUID();
    return new Promise(resolve => {
      const timer = setTimeout(() => {
        this.pending.delete(id);
        resolve(Response.json({ error: "device_timeout" }, { status: 504 }));
      }, 25_000);
      this.pending.set(id, { socket, finish: reply => {
        clearTimeout(timer);
        if (reply === null) {
          resolve(Response.json({ error: "device_disconnected" }, { status: 503 }));
          return;
        }
        const status = Number(reply.status);
        if (!Number.isInteger(status) || status < 200 || status > 599) {
          resolve(new Response("Invalid phone response", { status: 502 }));
          return;
        }
        const outgoing = new Headers();
        for (const header of ["content-type", "location", "www-authenticate", "cache-control"]) {
          if (typeof reply.headers?.[header] === "string")
            outgoing.set(header, reply.headers[header]);
        }
        const issued = reply.headers?.["mcp-session-id"];
        // The session header is issued by the server on initialize only. Even
        // a well-shaped header on an ordinary response must never replace the
        // client's existing session (and invalidate its required-skill ACKs).
        if (status === 200 && payload.method === "POST" && typeof payload.path === "string" && payload.path.split("?", 1)[0] === "/mcp" &&
            typeof payload.headers?.authorization === "string" && typeof issued === "string" &&
            /^[0-9a-f]{32}$/.test(issued)) {
          let call, answer;
          // The Android POST handler returns a single JSON object (never
          // JSON-RPC batches or SSE on POST); do not publish a session on an
          // error or a mismatched reply even if its HTTP status is 200.
          try { call = JSON.parse(payload.body); answer = JSON.parse(reply.body); } catch {}
          if (call?.jsonrpc === "2.0" && call.method === "initialize" &&
              (typeof call.id === "string" || Number.isFinite(call.id)) &&
              answer?.jsonrpc === "2.0" && answer.id === call.id &&
              answer.result && typeof answer.result === "object" &&
              !Array.isArray(answer.result) && !("error" in answer)) outgoing.set("Mcp-Session-Id", issued);
        }
        if (probeGeneration) outgoing.set("x-appbot-internal-continuation-generation", probeGeneration);
        outgoing.set("Cache-Control", "no-store");
        resolve(new Response(typeof reply.body === "string" ? reply.body : "", {
          status, headers: outgoing
        }));
      } });
      try { socket.send(JSON.stringify({ type: "http_request", id, ...payload })); }
      catch {
        clearTimeout(timer);
        this.pending.delete(id);
        resolve(Response.json({ error: "device_disconnected" }, { status: 503 }));
      }
    });
  }
  // Offline alert (opt-in): a reconnect clears the cooldown only once the new socket has stayed up OFFLINE_ALERT_STABLE_MS,
  // so a flapping phone cannot defeat the cooldown. Storage failures never fail the phone connection; unconfigured owners
  // never touch storage here. The durable alarm wakes the DO even after hibernation; alarm() re-checks the socket.
  async scheduleOfflineAlertReset(socket) {
    if (!offlineAlertUrl(this.env)) return;
    try {
      const now = Date.now();
      this.socketConnectedAt.set(socket, now);
      if (typeof socket.serializeAttachment === "function") {
        let previous = {};
        try { previous = socket.deserializeAttachment() || {}; } catch {}
        socket.serializeAttachment({ ...previous, connectedAt: now });
      }
      await this.ctx.storage.setAlarm(now + OFFLINE_ALERT_STABLE_MS);
    } catch { /* best effort: keep the phone connection and any cooldown as they are */ }
  }
  async alarm(now) {
    if (!offlineAlertUrl(this.env)) return;
    const at = Number.isFinite(now) ? now : Date.now(); // the runtime may pass an alarm info object, not a time
    try {
      const socket = this.onlineSocket();
      if (!socket) return; // gone again: the next connect schedules its own 2-minute window
      let since = this.socketConnectedAt.get(socket) || 0;
      if (!since) { try { since = Number(socket.deserializeAttachment?.()?.connectedAt) || 0; } catch {} }
      if (!since || at < since + OFFLINE_ALERT_STABLE_MS) return; // early alarm: the socket has not been stable long enough
      await resetOfflineAlert(this.ctx.storage);
    } catch { /* storage error: keep the cooldown and never break the socket */ }
  }
  webSocketMessage(ws, message) {
    if (ws !== this.onlineSocket() || typeof message !== "string") return;
    let msg;
    try { msg = JSON.parse(message); } catch { return; }
    if (msg.type === "watch_sync_hello") {
      if (message.length>2048 || Object.keys(msg).length!==2 || typeof msg.nonce!=="string" || !/^[A-Za-z0-9_-]{16,80}$/.test(msg.nonce)) return;
      return this.ctx.blockConcurrencyWhile(async () => {
        if (ws!==this.onlineSocket()) return;
        if (this.env.GITHUB_WATCH_REGISTRY_ENABLED!=="1") {
          try { ws.send(JSON.stringify({type:"watch_sync_ready",nonce:msg.nonce,ok:false,reason:"disabled"})); } catch {}
          return;
        }
        try {
          const previous=ws.deserializeAttachment()||{};
          const epoch=previous.watchEpoch||crypto.randomUUID();
          if(!previous.watchEpoch)ws.serializeAttachment({...previous,watchEpoch:epoch});
          ws.send(JSON.stringify({type:"watch_sync_ready",nonce:msg.nonce,ok:true,epoch}));
        } catch {}
      });
    }
    if (msg.type === "watch_sync") {
      if (message.length > WATCH_BODY) return;
      if (this.env.GITHUB_WATCH_REGISTRY_ENABLED !== "1") {
        if(Number.isSafeInteger(msg.revision) && typeof msg.nonce==="string" && /^[A-Za-z0-9_-]{16,80}$/.test(msg.nonce))
          try { ws.send(JSON.stringify({type:"watch_sync_ack",revision:msg.revision,nonce:msg.nonce,ok:false,reason:"disabled"})); } catch {}
        return;
      }
      return this.ctx.blockConcurrencyWhile(async () => {
        if (ws !== this.onlineSocket()) return;
        const out = await applyWatchSync(this.ctx.storage, msg, () => ws === this.onlineSocket(), ws.deserializeAttachment()?.watchEpoch);
        if (ws === this.onlineSocket()) {
          try { ws.send(JSON.stringify({ type: "watch_sync_ack", epoch: msg.epoch, revision: msg.revision, nonce: msg.nonce, ...out })); } catch {}
        }
      });
    }
    if (msg.type === "gate_receipt_ack" && typeof msg.ack === "string") {
      const wait = this.pendingReceipts.get(msg.ack);
      if (wait?.socket === ws && ["recorded", "pending_catalog", "phone_rejected"].includes(msg.status))
        wait.finish(msg.status, msg.status === "phone_rejected" && RECEIPT_REASONS.includes(msg.reason) ? msg.reason : undefined);
      return;
    }
    if (msg.type !== "http_response" || typeof msg.id !== "string") return;
    const wait = this.pending.get(msg.id);
    if (!wait || wait.socket !== ws) return;
    this.pending.delete(msg.id);
    wait.finish(msg);
  }
  webSocketClose(ws) { this.dropReceipts(ws); this.dropPending(ws); }
  webSocketError(ws) { this.dropReceipts(ws); this.dropPending(ws); }
  dropReceipts(ws) {
    for (const wait of this.pendingReceipts.values())
      if (wait.socket === ws) wait.finish("phone_offline");
  }
  dropPending(ws) {
    for (const [id, wait] of this.pending) {
      if (wait.socket !== ws) continue;
      this.pending.delete(id);
      wait.finish(null);
    }
  }
}
