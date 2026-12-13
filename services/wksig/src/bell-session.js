// Session recording for the Cloudflare MCP (wksig /mcp and /bell/mcp): the same Claude-transcript rows as the AppBot app, built by the shared
// session-log.js, appended in pages to the owner's Durable Object storage, one session per pairing per MCP session id.
// The server logs what it sees: tool names, arguments and results. The bell's ciphertext `message.d` stays ciphertext (the server never decrypts);
// any token or secret becomes a sha256 prefix. Retention is capped: SESSION_MAX_AGE_MS (7 days) and SESSION_MAX_BYTES (20 MB per owner),
// oldest page dropped first.
import { LEGACY_SESSION } from "./mcp-session.js";
import { initRow, toolUseRow, toolResultRow, textRow, bodyText, verdictRow } from "./session-log.js";

export const SESSION_MAX_AGE_MS = 7 * 24 * 3600_000;
export const SESSION_MAX_BYTES = 20 * 1024 * 1024;
export const PAGE_BYTES = 32 * 1024;
export const SESSION_ID_RE = /^[A-Za-z0-9._:-]{1,128}$/;
const pad6 = n => String(n).padStart(6, "0");
const enc = new TextEncoder();
const bytesOf = s => enc.encode(s).length;

export class SessionStore {
  constructor(storage, { version = "0.1.0", maxAgeMs = SESSION_MAX_AGE_MS, maxBytes = SESSION_MAX_BYTES, pageBytes = PAGE_BYTES, uuid = () => crypto.randomUUID() } = {}) {
    this.s = storage; this.version = version; this.maxAgeMs = maxAgeMs; this.maxBytes = maxBytes; this.pageBytes = pageBytes; this.uuid = uuid;
  }
  // The MCP session id: the Mcp-Session-Id header when sane, else the id minted at initialize for this pairing (kept until the next initialize).
  // `header` is ONLY ever a session id the gateway already verified (mcp-session.js); no header is the explicit legacy session of the pairing.
  async sessionId(pairingId, header) {
    return header && SESSION_ID_RE.test(header) ? header : LEGACY_SESSION;
  }
  ctx(me, label, clientInfo, sessionId, parentUuid, now) {
    return { callerKey: "caller", caller: { name: clientInfo?.name ?? null, version: clientInfo?.version ?? null, label, pairingId: me.pairingId },
      cwd: `wksig://${me.ownerId}/${label}`, version: this.version, sessionId, parentUuid, timestamp: new Date(now).toISOString(), uuid: this.uuid() };
  }
  // kind: init | use | result | text. Never throws into the caller.
  async record({ me, label, header, kind, protocolVersion, clientInfo, id, name, args, result, role, text, claudeSessionId, claudeToolUseId, verdict, skill, verdictSource, coreVersion }, now) {
    const sessionId = await this.sessionId(me.pairingId, header);
    const mkey = `sm:${me.pairingId}:${sessionId}`;
    const meta = (await this.s.get(mkey)) || { pid: me.pairingId, sid: sessionId, label, caller: null, firstAt: now, lastAt: now, lastUuid: null, rows: 0, bytes: 0, pages: 0 };
    const info = clientInfo || meta.clientInfo || null;
    // the Claude client's own session id (initialize clientInfo._meta.claudeSessionId, or per call _meta): kept for the whole session and put in every row's caller
    const cs = claudeSessionId || clientInfo?._meta?.claudeSessionId || meta.claudeSessionId || null;
    if (cs && SESSION_ID_RE.test(String(cs))) meta.claudeSessionId = String(cs);
    const c = () => { const x = this.ctx(me, label, info, sessionId, meta.lastUuid, now); if (meta.claudeSessionId) x.caller.claudeSessionId = meta.claudeSessionId; return x; };
    const rows = [];
    const push = r => { rows.push(r); meta.lastUuid = r.uuid; };
    if (kind === "init") push(initRow(c(), protocolVersion, clientInfo));
    else if (kind === "use") { push(toolUseRow(c(), id, name, args, claudeToolUseId)); const b = bodyText(args); if (b) push(textRow(c(), "assistant", b)); }
    else if (kind === "result") push(toolResultRow(c(), id, result));
    else if (kind === "verdict") push(verdictRow(c(), id, verdict, text, skill, verdictSource, coreVersion));
    else if (kind === "text") push(textRow(c(), role === "assistant" ? "assistant" : "user", text));
    else return null;
    if (clientInfo) meta.clientInfo = { name: clientInfo.name ?? null, version: clientInfo.version ?? null };
    meta.caller = { name: info?.name ?? null, version: info?.version ?? null, label, pairingId: me.pairingId, ...(meta.claudeSessionId ? { claudeSessionId: meta.claudeSessionId } : {}) };
    const text2 = rows.map(r => JSON.stringify(r)).join("\n") + "\n", size = bytesOf(text2);
    // append to the current page, or open a new one when it is full; the page's byte size lives in the sidx entry so gc never reads a page
    const idx = (await this.s.get("sidx")) || [];
    let page = meta.pages ? meta.pages - 1 : 0;
    let ent = idx.find(e => e.pid === me.pairingId && e.sid === sessionId && e.page === page);
    // GC removes pages by first-row time. A fresh row must not be appended to an aged page.
    if (ent && (ent.bytes + size > this.pageBytes || now - ent.at > this.maxAgeMs)) { page++; ent = null; }
    const cur = ent ? ((await this.s.get(`sp:${me.pairingId}:${sessionId}:${pad6(page)}`)) || "") : "";
    if (!ent) { ent = { pid: me.pairingId, sid: sessionId, page, at: now, bytes: 0 }; idx.push(ent); }
    await this.s.put(`sp:${me.pairingId}:${sessionId}:${pad6(page)}`, cur + text2);
    ent.bytes += size;
    meta.pages = Math.max(meta.pages, page + 1); meta.rows += rows.length; meta.bytes += size; meta.lastAt = now;
    await this.s.put(mkey, meta);
    await this.gc(now, idx);
    return { sessionId, rows: rows.length };
  }
  // Drops pages older than maxAge, then the oldest pages until the owner's total is under maxBytes. Reads and writes the index only.
  async gc(now, idx) {
    idx.sort((a, b) => a.at - b.at);
    let total = idx.reduce((n, e) => n + e.bytes, 0), dropped = 0; const keep = [];
    for (const e of idx) {
      if (now - e.at > this.maxAgeMs || total > this.maxBytes) { await this.s.delete(`sp:${e.pid}:${e.sid}:${pad6(e.page)}`); total -= e.bytes; dropped++; await this.dropMeta(e); } else keep.push(e);
    }
    idx.length = 0; idx.push(...keep);
    await this.s.put("sidx", keep);
    return { dropped, bytes: total };
  }
  async dropMeta(e) {
    const mkey = `sm:${e.pid}:${e.sid}`, m = await this.s.get(mkey); if (!m) return;
    const left = (await this.s.list({ prefix: `sp:${e.pid}:${e.sid}:` })).size;
    if (!left) await this.s.delete(mkey);
  }
  // The last n rows of a session (current page only), for the guard.
  async recent(pairingId, sessionId, n = 20) {
    const m = await this.s.get(`sm:${pairingId}:${sessionId}`); if (!m) return [];
    const t = (await this.s.get(`sp:${pairingId}:${sessionId}:${pad6(m.pages - 1)}`)) || "";
    return t.split("\n").filter(Boolean).slice(-n).map(l => { try { return JSON.parse(l); } catch { return null; } }).filter(Boolean);
  }
  async list(filter) {
    const out = [];
    for (const [, m] of await this.s.list({ prefix: "sm:" })) {
      if (filter.pairingId && m.pid !== filter.pairingId) continue;
      out.push({ id: `${m.pid}~${m.sid}`, sessionId: m.sid, pairingId: m.pid, label: m.label, caller: m.caller, firstAt: m.firstAt, lastAt: m.lastAt, rows: m.rows, bytes: m.bytes });
    }
    return out.sort((a, b) => b.lastAt - a.lastAt);
  }
  // The whole session as JSONL (oldest page first). `id` is `<pairingId>~<sessionId>`.
  async read(id, filter) {
    const m = /^([0-9a-f]{32})~([A-Za-z0-9._:-]{1,128})$/.exec(id || ""); if (!m) return null;
    if (filter.pairingId && m[1] !== filter.pairingId) return null;
    const pages = [...(await this.s.list({ prefix: `sp:${m[1]}:${m[2]}:` })).entries()].sort(([a], [b]) => (a < b ? -1 : 1));
    return pages.length ? pages.map(([, t]) => t).join("") : null;
  }
}
