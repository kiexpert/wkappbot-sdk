// The shared session-file schema: one JSON object per line in the shape of a Claude Code transcript, so the harness readers (wkhippo and the
// transcript tools) read it unchanged. The Android app has a Kotlin port of exactly this field list; both are pinned by ONE fixture,
// docs/guide/session-jsonl-fixture.json, so they cannot drift. Pure functions, no I/O, no clock, no randomness: the caller passes uuid and time.
//
//   row = { type: 'system' | 'user' | 'assistant', uuid, parentUuid (null for the first row), sessionId, timestamp (ISO 8601 UTC),
//           cwd, version, <callerKey>: {...}, message?: { role, content: [blocks] } , subtype?/protocolVersion?/clientInfo? on the init row }
//   blocks: { type: 'tool_use', id, name, input } | { type: 'tool_result', tool_use_id, content: [{type:'text', text}], is_error } | { type: 'text', text }
//
// Redaction: a Bearer value, a value under a key named like token/authorization/password/secret/api key/credential/cookie/private key, and any run
// of 40 or more hex characters become `sha256:<12 hex>`. The ciphertext `message.d` of the bell is base64url, not hex, and stays as it arrived.
export const ROW_KEYS = ["type", "uuid", "parentUuid", "sessionId", "timestamp", "cwd", "version"];
const SECRET_KEY = /(token|authorization|password|passwd|secret|api[_-]?key|bearer|credential|cookie|private[_-]?key)/i;
const BEARER = /(bearer\s+)([A-Za-z0-9._~+/=-]{8,})/gi;
const LONG_HEX = /\b[0-9a-fA-F]{40,}\b/g;

export async function sha256Hex(text) {
  return [...new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text)))].map(b => b.toString(16).padStart(2, "0")).join("");
}
// A synchronous SHA-256 (the builders are pure and synchronous, and the Kotlin port tags with the same real SHA-256).
const K = new Uint32Array([0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2]);
export function sha256Sync(text) {
  const msg = new TextEncoder().encode(text), l = msg.length, total = (((l + 9 + 63) >> 6) << 6);
  const buf = new Uint8Array(total); buf.set(msg); buf[l] = 0x80;
  const dv = new DataView(buf.buffer); dv.setUint32(total - 4, (l * 8) >>> 0); dv.setUint32(total - 8, Math.floor((l * 8) / 4294967296));
  const H = new Uint32Array([0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19]), w = new Uint32Array(64);
  const rotr = (x, n) => (x >>> n) | (x << (32 - n));
  for (let o = 0; o < total; o += 64) {
    for (let i = 0; i < 16; i++) w[i] = dv.getUint32(o + i * 4);
    for (let i = 16; i < 64; i++) { const s0 = rotr(w[i-15], 7) ^ rotr(w[i-15], 18) ^ (w[i-15] >>> 3), s1 = rotr(w[i-2], 17) ^ rotr(w[i-2], 19) ^ (w[i-2] >>> 10); w[i] = (w[i-16] + s0 + w[i-7] + s1) >>> 0; }
    let [a, b, c, d, e, f, g, h] = H;
    for (let i = 0; i < 64; i++) {
      const S1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25), ch = (e & f) ^ (~e & g), t1 = (h + S1 + ch + K[i] + w[i]) >>> 0;
      const S0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22), mj = (a & b) ^ (a & c) ^ (b & c), t2 = (S0 + mj) >>> 0;
      h = g; g = f; f = e; e = (d + t1) >>> 0; d = c; c = b; b = a; a = (t1 + t2) >>> 0;
    }
    H[0] += a; H[1] += b; H[2] += c; H[3] += d; H[4] += e; H[5] += f; H[6] += g; H[7] += h;
  }
  return [...H].map(x => x.toString(16).padStart(8, "0")).join("");
}
export const tag = s => "sha256:" + sha256Sync(s).slice(0, 12);
export function redactString(s) { return s.replace(BEARER, (_, a, b) => a + tag(b)).replace(LONG_HEX, m => tag(m)); }
export function redact(v, key = "") {
  if (typeof v === "string") return SECRET_KEY.test(key) ? tag(v) : redactString(v);
  if (Array.isArray(v)) return v.map(x => redact(x, key));
  if (v && typeof v === "object") return Object.fromEntries(Object.entries(v).map(([k, x]) => [k, redact(x, k)]));
  return v;
}

const base = (ctx, type) => ({ type, uuid: ctx.uuid, parentUuid: ctx.parentUuid ?? null, sessionId: ctx.sessionId, timestamp: ctx.timestamp, cwd: ctx.cwd, version: ctx.version, [ctx.callerKey]: ctx.caller });
export const initRow = (ctx, protocolVersion, clientInfo) => ({ ...base(ctx, "system"), subtype: "init", protocolVersion, clientInfo: clientInfo ? redact(clientInfo) : null });
// Canonical JSON: object keys sorted at every depth, no whitespace. argsSha256 is the SHA-256 of it, computed BEFORE redaction, so the kih matcher can
// compare a call with the Claude VM transcript without seeing a secret. claudeToolUseId is the tool_use id the Claude client sent (MCP request _meta), when it did.
export const canonical = v => JSON.stringify(v, (_, x) => (x && typeof x === "object" && !Array.isArray(x) ? Object.fromEntries(Object.keys(x).sort().map(k => [k, x[k]])) : x));
export const argsSha256 = args => sha256Sync(canonical(args ?? {}));
export const toolUseRow = (ctx, id, name, input, claudeToolUseId) => ({ ...base(ctx, "assistant"), message: { role: "assistant", content: [{ type: "tool_use", id: String(id), name, input: redact(input ?? {}), argsSha256: argsSha256(input), ...(claudeToolUseId ? { claudeToolUseId: String(claudeToolUseId) } : {}) }] } });
export function toolResultRow(ctx, id, result) {
  const texts = (Array.isArray(result?.content) ? result.content : []).map(b => b?.text).filter(t => typeof t === "string" && t.length);
  const text = texts.length ? texts.join("\n") : JSON.stringify(result ?? {});
  return { ...base(ctx, "user"), message: { role: "user", content: [{ type: "tool_result", tool_use_id: String(id), content: [{ type: "text", text: redactString(text) }], is_error: !!result?.isError }] } };
}
export const textRow = (ctx, role, text) => ({ ...base(ctx, role), message: { role, content: [{ type: "text", text: redactString(String(text)) }] } });
// One guard decision (harness-core) recorded next to the call it judged.
export const verdictRow = (ctx, id, verdict, text, skill, verdictSource, coreVersion, workerVerdict, appVerdict) => ({ ...base(ctx, "system"), subtype: "harness_verdict", toolUseId: String(id), verdict, text: redactString(String(text ?? "")), skill: skill ?? null, ...(verdictSource ? { verdictSource } : {}), ...(coreVersion ? { coreVersion } : {}), ...(workerVerdict ? { workerVerdict } : {}), ...(appVerdict ? { appVerdict } : {}) });
// A body or prompt carried in a call's arguments is also written as a text block (the ciphertext of a bell message stays ciphertext).
export const bodyText = args => { for (const k of ["text", "prompt", "body", "message"]) if (typeof args?.[k] === "string" && args[k]) return args[k]; return null; };

// Replays a script of operations into rows; the fixture and both platforms use the same operation names.
export function replay(script, { callerKey, caller, cwd, version, sessionId, ts, uuidOf }) {
  const rows = []; let parent = null, n = 0;
  const next = () => { n++; return { callerKey, caller, cwd, version, sessionId, timestamp: new Date(Date.parse(ts) + (n - 1) * 1000).toISOString(), uuid: uuidOf(n), parentUuid: parent }; };
  const push = r => { rows.push(r); parent = r.uuid; };
  for (const s of script) {
    if (s.op === "init") push(initRow(next(), s.protocolVersion, s.clientInfo));
    else if (s.op === "toolUse") { push(toolUseRow(next(), s.id, s.name, s.args, s.claudeToolUseId)); const b = bodyText(s.args); if (b) push(textRow(next(), "assistant", b)); }
    else if (s.op === "toolResult") push(toolResultRow(next(), s.id, s.result));
    else if (s.op === "verdict") push(verdictRow(next(), s.id, s.verdict, s.text, s.skill, s.verdictSource, s.coreVersion));
    else if (s.op === "text") push(textRow(next(), s.role, s.text));
  }
  return rows;
}
