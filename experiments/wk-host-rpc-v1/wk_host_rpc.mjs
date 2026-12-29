// wk_host_rpc.mjs — wk_host/1 single immutable JSONL RPC boundary (Node 24, zero external deps).
//
// One frame shape for every capability call:
//   request : {"v":1,"id":<id>,"cap":"<cap>","op":"<op>","args":{...}}
//   response: {"v":1,"id":<id>,"ok":<bool>,"result":<any>,"err":null|{"code":"ERR_...","message":"..."}}
//
// Handshake (cap "host", op "hello" | "negotiate"):
//   args   : {"supported_versions":[2,1],"declared_caps":[...]}
//   result : {"selected_version":1,"supported_versions":[1],"declared_caps":[...],
//             "granted_caps":[...],"refused_caps":[...],"ops":{...},"audit_format":"..."}
//
// Invariants:
//   - Forward compatibility: unknown fields in the envelope, in args, or in nested objects are
//     IGNORED (never an error). An unknown capability or an unknown operation on a known
//     capability is a clean ERR_UNSUPPORTED_CAP response (never a throw, never a crash).
//   - Default DENY: only capabilities that the client declared in the hello handshake AND the
//     host policy makes available are granted. Everything else is refused before any handler.
//   - Secret boundary: vault values never appear in a response, a result, or the audit log.
//     vault.inject returns metadata only; the host resolves the value inside http.fetch and
//     applies it to the outgoing header at the last moment.
//   - Single audit point: dispatch() writes exactly one append-only JSONL line per frame
//     through #record(). The line holds structural metadata only: no arg values, no secrets.
//
// Host policy (default DENY on any capability key that is absent):
//   {
//     capabilities: {
//       'http.fetch':   { domains: ['api.github.com'], methods: ['GET','HEAD'],
//                         timeout_ms: 2000, max_response_bytes: 65536, max_redirects: 3 },
//       'vault.inject': { keys: ['gh_token'], headers: ['Authorization'] },
//       'fs.kv':        { max_keys: 128, max_value_bytes: 4096 },
//       exec:           { ... },   // handler supplied by the host integrator
//       speak:          { ... },
//       'ui.render':    { ... },
//     }
//   }

import { appendFileSync, existsSync, readFileSync } from 'node:fs';
import { performance } from 'node:perf_hooks';
import { domainAllowed, validateUrl } from '../wk-host-net-wasm/wk_host_net.mjs';

export const PROTOCOL = Object.freeze({ VERSION: 1, AUDIT_FORMAT: 'wk_host.rpc.audit/1' });
export const HOST_SUPPORTED_VERSIONS = Object.freeze([1]);

// The six primitive capabilities of wk_host/1 and their operations.
export const CAPS = Object.freeze(['exec', 'http.fetch', 'vault.inject', 'fs.kv', 'speak', 'ui.render']);
export const CAP_OPS = Object.freeze({
  exec: Object.freeze(['run']),
  'http.fetch': Object.freeze(['fetch']),
  'vault.inject': Object.freeze(['inject']),
  'fs.kv': Object.freeze(['get', 'set', 'delete', 'keys']),
  speak: Object.freeze(['say']),
  'ui.render': Object.freeze(['render']),
});

// Frame field order is part of the immutable v1 wire contract. Extra fields are ignored.
export const REQUEST_FIELDS = Object.freeze(['v', 'id', 'cap', 'op', 'args']);
export const RESPONSE_FIELDS = Object.freeze(['v', 'id', 'ok', 'result', 'err']);

// One audit JSONL line — structural metadata only, never an arg value or a secret value.
export const AUDIT_FIELDS = Object.freeze([
  'seq', 'ts', 'session', 'v', 'id', 'cap', 'op', 'decision', 'err', 'bytes', 'ms', 'arg_bytes',
]);

export const ERR_CODES = Object.freeze({
  ERR_PARSE: 'ERR_PARSE',
  ERR_FRAME: 'ERR_FRAME',
  ERR_VERSION: 'ERR_VERSION',
  ERR_UNSUPPORTED_VERSION: 'ERR_UNSUPPORTED_VERSION',
  ERR_NOT_NEGOTIATED: 'ERR_NOT_NEGOTIATED',
  ERR_UNSUPPORTED_CAP: 'ERR_UNSUPPORTED_CAP',
  ERR_CAP_DENIED: 'ERR_CAP_DENIED',
  ERR_ARGS: 'ERR_ARGS',
  ERR_POLICY_DENIED: 'ERR_POLICY_DENIED',
  ERR_REDIRECT_DENIED: 'ERR_REDIRECT_DENIED',
  ERR_TIMEOUT: 'ERR_TIMEOUT',
  ERR_NETWORK: 'ERR_NETWORK',
  ERR_RESPONSE_TOO_LARGE: 'ERR_RESPONSE_TOO_LARGE',
  ERR_VAULT_DENIED: 'ERR_VAULT_DENIED',
  ERR_VAULT_UNAVAILABLE: 'ERR_VAULT_UNAVAILABLE',
  ERR_UNAVAILABLE: 'ERR_UNAVAILABLE',
  ERR_LIMIT: 'ERR_LIMIT',
  ERR_INTERNAL: 'ERR_INTERNAL',
});

const NAME_RE = /^[A-Za-z0-9][A-Za-z0-9._-]{0,47}$/;
const KEY_RE = /^[A-Za-z0-9._:-]{1,64}$/;
const HEADER_RE = /^[A-Za-z][A-Za-z0-9-]{0,63}$/;
// Visible ASCII without spaces: refuses CR, LF, NUL, other control characters and non-ASCII.
const SAFE_VALUE_RE = /^[\x21-\x7E]+$/;
// Formatted header value: printable ASCII including the single space after "Bearer".
const HEADER_VALUE_RE = /^[\x20-\x7E]+$/;
const MAX_LINE_BYTES = 256 * 1024;

const errObj = (code, message, extra) => (
  extra && typeof extra === 'object'
    ? { code, message: message ?? code, ...extra }
    : { code, message: message ?? code }
);

const deny = (code, message, extra) => ({ ok: false, result: null, err: errObj(code, message, extra), bytes: 0 });

function resultBytes(result) {
  try {
    const text = JSON.stringify(result);
    return text === undefined ? 0 : Buffer.byteLength(text, 'utf8');
  } catch {
    return 0;
  }
}

const allow = (result) => ({ ok: true, result, err: null, bytes: resultBytes(result) });

function argsByteLength(args) {
  try {
    const text = JSON.stringify(args);
    return text === undefined ? 0 : Buffer.byteLength(text, 'utf8');
  } catch {
    return 0;
  }
}

function intInRange(value, min, max, fallback) {
  return Number.isInteger(value) && value >= min && value <= max ? value : fallback;
}

export class RpcError extends Error {
  constructor(code, message) {
    super(message ?? code);
    this.name = 'RpcError';
    this.code = Object.prototype.hasOwnProperty.call(ERR_CODES, code) ? code : ERR_CODES.ERR_INTERNAL;
  }
}

function isRedirectStatus(status) {
  return status === 301 || status === 302 || status === 303 || status === 307 || status === 308;
}

async function readCapped(res, max) {
  if (!res.body) return { ok: true, body: new Uint8Array(0) };
  const reader = res.body.getReader();
  const chunks = [];
  let total = 0;
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      total += value.byteLength;
      if (total > max) {
        try { await reader.cancel(); } catch { /* ignore */ }
        return { ok: false, body: null };
      }
      chunks.push(value);
    }
  } catch (e) {
    try { await reader.cancel(); } catch { /* ignore */ }
    throw e;
  }
  const body = new Uint8Array(total);
  let off = 0;
  for (const c of chunks) { body.set(c, off); off += c.byteLength; }
  return { ok: true, body };
}

function validId(id) {
  return Number.isSafeInteger(id) || (typeof id === 'string' && id.length > 0 && id.length <= 64);
}

/**
 * Normalize a JSONL line or a frame object. Unknown fields are ignored; only the immutable v1
 * envelope fields are validated. Returns { frame } or { error, id }.
 */
export function normalizeFrame(input) {
  let frame;
  if (typeof input === 'string') {
    if (Buffer.byteLength(input, 'utf8') > MAX_LINE_BYTES) {
      return { error: errObj(ERR_CODES.ERR_LIMIT, 'frame_too_large'), id: null };
    }
    try {
      frame = JSON.parse(input);
    } catch {
      return { error: errObj(ERR_CODES.ERR_PARSE, 'invalid_json'), id: null };
    }
  } else {
    frame = input;
  }
  if (frame === null || typeof frame !== 'object' || Array.isArray(frame)) {
    return { error: errObj(ERR_CODES.ERR_FRAME, 'frame_not_object'), id: null };
  }
  const id = validId(frame.id) ? frame.id : null;
  if (!Number.isSafeInteger(frame.v) || frame.v < 1) {
    return { error: errObj(ERR_CODES.ERR_FRAME, 'v_invalid'), id };
  }
  if (id === null) return { error: errObj(ERR_CODES.ERR_FRAME, 'id_invalid'), id: null };
  if (typeof frame.cap !== 'string' || !NAME_RE.test(frame.cap)) {
    return { error: errObj(ERR_CODES.ERR_FRAME, 'cap_invalid'), id };
  }
  if (typeof frame.op !== 'string' || !NAME_RE.test(frame.op)) {
    return { error: errObj(ERR_CODES.ERR_FRAME, 'op_invalid'), id };
  }
  let args = frame.args;
  if (args === undefined) args = {};
  if (args === null || typeof args !== 'object' || Array.isArray(args)) {
    return { error: errObj(ERR_CODES.ERR_FRAME, 'args_invalid'), id };
  }
  // Anything outside REQUEST_FIELDS in the envelope is ignored by design.
  return { frame: { v: frame.v, id, cap: frame.cap, op: frame.op, args } };
}

export function toJsonl(value) {
  return JSON.stringify(value) + '\n';
}

class RpcHostImpl {
  #policy;
  #capabilities;
  #secrets;
  #fetchImpl;
  #handlers;
  #auditFile;
  #session;
  #now;
  #seq = 0;
  #lines = [];
  #kv = new Map();
  #negotiated = null;
  #allowedCaps = new Set();
  #trace;

  constructor({
    policy = {},
    secrets = {},
    fetchImpl = globalThis.fetch,
    handlers = {},
    auditFile = null,
    session = 's1',
    now = Date.now,
    trace = null,
  } = {}) {
    this.#policy = policy && typeof policy === 'object' && !Array.isArray(policy) ? policy : {};
    const caps = this.#policy.capabilities;
    this.#capabilities = caps && typeof caps === 'object' && !Array.isArray(caps) ? caps : {};
    const restrict = Array.isArray(this.#policy.allowed_caps) ? new Set(this.#policy.allowed_caps) : null;
    for (const cap of CAPS) {
      const entry = this.#capabilities[cap];
      if (entry !== null && typeof entry === 'object' && !Array.isArray(entry)) {
        if (restrict === null || restrict.has(cap)) this.#allowedCaps.add(cap);
      }
    }
    this.#secrets = secrets && typeof secrets === 'object' && !Array.isArray(secrets) ? { ...secrets } : {};
    this.#fetchImpl = typeof fetchImpl === 'function' ? fetchImpl : globalThis.fetch;
    this.#handlers = handlers && typeof handlers === 'object' && !Array.isArray(handlers) ? { ...handlers } : {};
    this.#auditFile = typeof auditFile === 'string' && auditFile.length > 0 ? auditFile : null;
    this.#session = typeof session === 'string' && session.length > 0 ? session.slice(0, 64) : 's1';
    this.#now = typeof now === 'function' ? now : Date.now;
    // Optional TraceRing (experiments/wk-host-trace): omitted -> behavior is 100% unchanged.
    this.#trace = trace && typeof trace.beginSpan === 'function' ? trace : null;
    if (this.#auditFile && existsSync(this.#auditFile)) {
      // Append-only across runs: continue the monotonic seq from the last recorded line.
      const text = readFileSync(this.#auditFile, 'utf8');
      for (const line of text.split('\n')) {
        if (!line.trim()) continue;
        try {
          const e = JSON.parse(line);
          if (Number.isInteger(e.seq) && e.seq > this.#seq) this.#seq = e.seq;
        } catch { /* ignore malformed tail */ }
      }
    }
  }

  #resetSession() {
    this.#negotiated = null;
  }

  /** Convenience handshake: accepts hello args or a full hello frame. Audited via dispatch(). */
  async negotiate(hello = {}, id = 'hello') {
    if (hello && typeof hello === 'object' && typeof hello.cap === 'string' && hello.args && typeof hello.args === 'object') {
      return this.dispatch({ ...hello, cap: 'host', op: hello.op === 'negotiate' ? 'negotiate' : 'hello' });
    }
    const args = hello && typeof hello === 'object' && !Array.isArray(hello) ? hello : {};
    return this.dispatch({ v: PROTOCOL.VERSION, id, cap: 'host', op: 'hello', args });
  }

  /**
   * The single entry point for every JSONL line or frame. Always writes one audit line through
   * #record() and returns a response object with exactly the five v1 response fields.
   */
  async dispatch(input) {
    const t0 = performance.now();
    let audit = { v: null, id: null, cap: null, op: null, arg_bytes: 0 };
    let out;
    const norm = normalizeFrame(input);
    if (norm.error) {
      audit.id = norm.id ?? null;
      out = deny(norm.error.code, norm.error.message);
    } else {
      const f = norm.frame;
      audit = { v: f.v, id: f.id, cap: f.cap, op: f.op, arg_bytes: argsByteLength(f.args) };
      out = await this.#route(f);
    }
    const ms = Math.round((performance.now() - t0) * 1000) / 1000;
    this.#record({
      v: audit.v,
      id: audit.id,
      cap: audit.cap,
      op: audit.op,
      decision: out.ok ? 'allow' : 'deny',
      err: out.ok ? null : (out.err?.code ?? ERR_CODES.ERR_INTERNAL),
      bytes: typeof out.bytes === 'number' ? out.bytes : 0,
      ms,
      arg_bytes: audit.arg_bytes,
    });
    return {
      v: PROTOCOL.VERSION,
      id: audit.id ?? null,
      ok: out.ok === true,
      result: out.ok === true ? (out.result ?? null) : null,
      err: out.ok === true ? null : (out.err ?? errObj(ERR_CODES.ERR_INTERNAL, 'internal')),
    };
  }

  async #route(f) {
    if (f.cap === 'host' && (f.op === 'hello' || f.op === 'negotiate')) return await this.#handshake(f);
    // Mandatory spans (see experiments/wk-host-trace/TRACE_SPEC.md): recorded even while the
    // guest asked for enabled:false. Without { trace } none of this runs.
    let gateDeny;
    if (this.#trace) {
      const gs = this.#trace.beginSpan('gate.check');
      gateDeny = this.#gate(f);
      gs.end(gateDeny ? 'denied' : 'ok');
    } else {
      gateDeny = this.#gate(f);
    }
    if (gateDeny) return gateDeny;
    try {
      if (f.cap === 'vault.inject') return this.#traced('vault.inject', () => this.#vaultInject(f.args));
      if (f.cap === 'http.fetch') return await this.#traced('http.fetch', () => this.#httpFetch(f.args));
      if (f.cap === 'fs.kv') return this.#fsKv(f.op, f.args);
      const handler = this.#handlers[`${f.cap}.${f.op}`];
      if (typeof handler !== 'function') return deny(ERR_CODES.ERR_UNAVAILABLE, 'handler_not_configured');
      const ctx = Object.freeze({ id: f.id, cap: f.cap, op: f.op, session: this.#session, version: this.#negotiated.version });
      const result = await handler(f.args, ctx);
      return allow(result === undefined ? null : result);
    } catch (e) {
      if (e instanceof RpcError) return deny(e.code, e.message);
      return deny(ERR_CODES.ERR_INTERNAL, 'internal');
    }
  }

  // Authorization gate: returns a deny result, or null when the call may proceed.
  #gate(f) {
    const neg = this.#negotiated;
    if (!neg) return deny(ERR_CODES.ERR_NOT_NEGOTIATED, 'hello_required');
    if (f.v !== neg.version) {
      return deny(ERR_CODES.ERR_VERSION, 'frame_version_not_negotiated', { negotiated_version: neg.version });
    }
    if (f.cap === 'host') return deny(ERR_CODES.ERR_UNSUPPORTED_CAP, 'unknown_operation', { scope: 'op' });
    if (!Object.prototype.hasOwnProperty.call(CAP_OPS, f.cap)) {
      return deny(ERR_CODES.ERR_UNSUPPORTED_CAP, 'unknown_capability', { scope: 'cap' });
    }
    if (!neg.granted.has(f.cap)) return deny(ERR_CODES.ERR_CAP_DENIED, 'capability_not_granted');
    if (!CAP_OPS[f.cap].includes(f.op)) {
      return deny(ERR_CODES.ERR_UNSUPPORTED_CAP, 'unknown_operation', { scope: 'op' });
    }
    return null;
  }

  // Runs a built-in capability inside a (mandatory) trace span when { trace } was supplied.
  #traced(name, fn) {
    const trace = this.#trace;
    const h = trace ? trace.beginSpan(name) : null;
    if (!h) return fn();
    try {
      const r = fn();
      if (r && typeof r.then === 'function') {
        return r.then(
          (v) => { h.end(v && v.ok === true ? 'ok' : 'denied'); return v; },
          (e) => { h.end('error'); throw e; },
        );
      }
      h.end(r && r.ok === true ? 'ok' : 'denied');
      return r;
    } catch (e) {
      h.end('error');
      throw e;
    }
  }

  async #handshake(f) {
    const a = f.args;
    const versions = a.supported_versions;
    if (!Array.isArray(versions) || versions.length === 0 || !versions.every((x) => Number.isSafeInteger(x) && x >= 1)) {
      this.#resetSession();
      return deny(ERR_CODES.ERR_FRAME, 'supported_versions_invalid');
    }
    let declared = a.declared_caps;
    if (declared === undefined) declared = [];
    if (!Array.isArray(declared)) {
      this.#resetSession();
      return deny(ERR_CODES.ERR_FRAME, 'declared_caps_invalid');
    }
    const declaredNorm = [];
    for (const c of declared) {
      if (typeof c === 'string' && NAME_RE.test(c) && !declaredNorm.includes(c)) declaredNorm.push(c);
    }
    const common = HOST_SUPPORTED_VERSIONS.filter((x) => versions.includes(x));
    if (common.length === 0) {
      this.#resetSession();
      return deny(ERR_CODES.ERR_UNSUPPORTED_VERSION, 'no_common_protocol_version', {
        supported_versions: [...HOST_SUPPORTED_VERSIONS],
      });
    }
    const selected = Math.max(...common);
    const granted = [];
    const refused = [];
    for (const cap of CAPS) {
      if (!declaredNorm.includes(cap)) continue;
      if (this.#allowedCaps.has(cap)) granted.push(cap);
      else refused.push({ cap, reason: 'not_allowed_by_host' });
    }
    for (const c of declaredNorm) {
      if (c === 'host' || Object.prototype.hasOwnProperty.call(CAP_OPS, c)) continue;
      refused.push({ cap: c, reason: 'unknown_capability' });
    }
    const ops = {};
    for (const cap of granted) ops[cap] = [...CAP_OPS[cap]];
    this.#negotiated = { version: selected, declared: declaredNorm, granted: new Set(granted) };
    return allow({
      selected_version: selected,
      supported_versions: [...HOST_SUPPORTED_VERSIONS],
      declared_caps: declaredNorm,
      granted_caps: granted,
      refused_caps: refused,
      ops,
      audit_format: PROTOCOL.AUDIT_FORMAT,
    });
  }

  // ---- vault --------------------------------------------------------------------------

  /**
   * Resolve a vault handle to its secret-bearing header value.
   * A secrets entry is either a plain string or { value, allowed_domains? }. When
   * allowed_domains is present the secret is bound to those domains (same rules as
   * http.fetch domains: exact host, or *.suffix matching exactly one extra label).
   * targetHostname is the host the value is about to be sent to; it is null only for the
   * metadata-only vault.inject call, where no secret ever leaves the host.
   */
  #resolveVault(handle, header, targetHostname = null) {
    if (typeof handle !== 'string' || !NAME_RE.test(handle)) {
      return deny(ERR_CODES.ERR_VAULT_DENIED, 'vault_handle_invalid');
    }
    if (typeof header !== 'string' || !HEADER_RE.test(header)) {
      return deny(ERR_CODES.ERR_VAULT_DENIED, 'vault_header_invalid');
    }
    const pol = this.#capabilities['vault.inject'];
    if (!pol) return deny(ERR_CODES.ERR_VAULT_DENIED, 'vault_policy_missing');
    const keys = Array.isArray(pol.keys) ? pol.keys.filter((k) => typeof k === 'string' && k.length > 0) : [];
    if (!keys.includes(handle)) return deny(ERR_CODES.ERR_VAULT_DENIED, 'vault_key_not_allowed');
    const headers = Array.isArray(pol.headers) && pol.headers.length
      ? pol.headers.filter((h) => typeof h === 'string')
      : ['Authorization'];
    if (!headers.includes(header)) return deny(ERR_CODES.ERR_VAULT_DENIED, 'vault_header_not_allowed');
    const entry = Object.prototype.hasOwnProperty.call(this.#secrets, handle) ? this.#secrets[handle] : undefined;
    let secret;
    let allowedDomains = null;
    if (typeof entry === 'string') {
      secret = entry;
    } else if (entry !== null && typeof entry === 'object' && !Array.isArray(entry) && typeof entry.value === 'string') {
      secret = entry.value;
      if (entry.allowed_domains !== undefined) {
        if (!Array.isArray(entry.allowed_domains) || !entry.allowed_domains.every((d) => typeof d === 'string' && d.length > 0)) {
          return deny(ERR_CODES.ERR_VAULT_DENIED, 'vault_domain_policy_invalid');
        }
        allowedDomains = entry.allowed_domains;
      }
    } else {
      return deny(ERR_CODES.ERR_VAULT_UNAVAILABLE, 'vault_secret_unavailable');
    }
    if (typeof secret !== 'string' || secret.length === 0) {
      return deny(ERR_CODES.ERR_VAULT_UNAVAILABLE, 'vault_secret_unavailable');
    }
    // Injection escape: CR/LF/NUL/control/space/non-ASCII secrets are refused, never sanitized.
    if (!SAFE_VALUE_RE.test(secret)) return deny(ERR_CODES.ERR_VAULT_DENIED, 'vault_secret_unsafe');
    const value = header === 'Authorization' ? `Bearer ${secret}` : secret;
    if (!HEADER_VALUE_RE.test(value)) return deny(ERR_CODES.ERR_VAULT_DENIED, 'vault_value_unsafe');
    if (allowedDomains !== null && targetHostname !== null && !domainAllowed(targetHostname, allowedDomains)) {
      return deny(ERR_CODES.ERR_VAULT_DENIED, 'vault_domain_not_allowed');
    }
    return { ok: true, handle, header, value };
  }

  #vaultInject(args) {
    // Only the metadata leaves the host; the value stays inside #resolveVault / the fetch call.
    const r = this.#resolveVault(args.handle, args.header);
    if (!r.ok) return r;
    return allow({ handle: r.handle, header: r.header, injectable: true });
  }

  // ---- http.fetch (policy + URL rules reused from wk_host/0, PR #1534) -----------------

  async #httpFetch(args) {
    const pol = this.#capabilities['http.fetch'];
    const domains = pol && Array.isArray(pol.domains)
      ? pol.domains.filter((d) => typeof d === 'string' && d.length > 0)
      : [];
    if (domains.length === 0) return deny(ERR_CODES.ERR_POLICY_DENIED, 'http_no_domains_in_policy');
    const methods = pol && Array.isArray(pol.methods) && pol.methods.length
      ? pol.methods.map((m) => String(m).toUpperCase())
      : ['GET', 'HEAD'];
    for (const m of methods) {
      if (m !== 'GET' && m !== 'HEAD') return deny(ERR_CODES.ERR_POLICY_DENIED, 'http_policy_not_readonly');
    }
    const timeoutMs = intInRange(pol?.timeout_ms, 1, 60000, 5000);
    const maxBytes = intInRange(pol?.max_response_bytes, 1, 64 * 1024, 64 * 1024);
    const maxRedirects = intInRange(pol?.max_redirects, 0, 8, 3);

    const method = typeof args.method === 'string' ? args.method.toUpperCase() : '';
    if (!methods.includes(method)) return deny(ERR_CODES.ERR_POLICY_DENIED, 'http_method_denied');
    if (args.body !== undefined && args.body !== null && args.body !== '') {
      return deny(ERR_CODES.ERR_POLICY_DENIED, 'http_body_denied');
    }
    const v = validateUrl(args.url);
    if (!v.ok) return deny(ERR_CODES.ERR_POLICY_DENIED, 'http_' + v.err);
    if (!domainAllowed(v.hostname, domains)) return deny(ERR_CODES.ERR_POLICY_DENIED, 'http_domain_denied');

    let injected = null;
    if (args.vault !== undefined && args.vault !== null) {
      if (!Array.isArray(args.vault) || args.vault.length !== 1) return deny(ERR_CODES.ERR_ARGS, 'vault_invalid');
      const vv = args.vault[0];
      if (vv === null || typeof vv !== 'object' || Array.isArray(vv)) {
        return deny(ERR_CODES.ERR_ARGS, 'vault_invalid');
      }
      if (!this.#negotiated.granted.has('vault.inject')) {
        return deny(ERR_CODES.ERR_CAP_DENIED, 'vault_capability_not_granted');
      }
      // Only handle/header are read from the vault entry: unknown fields (e.g. a guest-supplied
      // "value") are ignored, so a guest can never inject its own header value.
      const r = this.#resolveVault(vv.handle, vv.header, v.hostname);
      if (!r.ok) return r;
      injected = r;
    }
    return await this.#doFetch(v.url, method, injected, domains, { timeoutMs, maxBytes, maxRedirects });
  }

  async #doFetch(startUrl, startMethod, injected, domains, { timeoutMs, maxBytes, maxRedirects }) {
    const signal = AbortSignal.timeout(timeoutMs);
    let current = startUrl;
    let method = startMethod;
    // The injected secret header belongs to the origin it was resolved for. Once a redirect
    // leaves that origin (scheme+host+port) the header is stripped and never re-attached.
    let credential = injected;
    for (let hop = 0; hop <= maxRedirects; hop++) {
      const headers = new Headers();
      if (credential) headers.set(credential.header, credential.value);
      let res;
      try {
        res = await this.#fetchImpl(current.href, { method, headers, redirect: 'manual', signal });
      } catch (e) {
        const name = e?.name;
        if (name === 'TimeoutError' || name === 'AbortError') return deny(ERR_CODES.ERR_TIMEOUT, 'timeout');
        return deny(ERR_CODES.ERR_NETWORK, 'network_error');
      }
      if (isRedirectStatus(res.status)) {
        try { await res.body?.cancel?.(); } catch { /* ignore */ }
        const loc = res.headers.get('location');
        if (!loc) return deny(ERR_CODES.ERR_REDIRECT_DENIED, 'redirect_missing_location');
        if (hop === maxRedirects) return deny(ERR_CODES.ERR_REDIRECT_DENIED, 'redirect_limit');
        let nextUrl;
        try {
          nextUrl = new URL(loc, current);
        } catch {
          return deny(ERR_CODES.ERR_REDIRECT_DENIED, 'redirect_invalid');
        }
        const rv = validateUrl(nextUrl.href);
        if (!rv.ok) return deny(ERR_CODES.ERR_REDIRECT_DENIED, 'redirect_' + rv.err);
        if (!domainAllowed(rv.hostname, domains)) return deny(ERR_CODES.ERR_REDIRECT_DENIED, 'redirect_domain_denied');
        if (credential && rv.url.origin !== current.origin) credential = null;
        if (res.status === 303) method = 'GET';
        current = rv.url;
        continue;
      }
      let read;
      try {
        read = await readCapped(res, maxBytes);
      } catch (e) {
        const name = e?.name;
        if (name === 'TimeoutError' || name === 'AbortError') return deny(ERR_CODES.ERR_TIMEOUT, 'timeout');
        return deny(ERR_CODES.ERR_NETWORK, 'network_error');
      }
      if (!read.ok) return deny(ERR_CODES.ERR_RESPONSE_TOO_LARGE, 'response_too_large');
      return allow({
        status: res.status,
        bytes: read.body.byteLength,
        body: new TextDecoder().decode(read.body),
      });
    }
    return deny(ERR_CODES.ERR_REDIRECT_DENIED, 'redirect_limit');
  }

  // ---- fs.kv --------------------------------------------------------------------------

  #fsKv(op, args) {
    const pol = this.#capabilities['fs.kv'];
    const maxKeys = intInRange(pol?.max_keys, 1, 4096, 128);
    const maxValueBytes = intInRange(pol?.max_value_bytes, 1, 65536, 4096);
    if (op === 'keys') return allow({ keys: [...this.#kv.keys()].sort() });
    const key = args.key;
    if (typeof key !== 'string' || !KEY_RE.test(key)) return deny(ERR_CODES.ERR_ARGS, 'kv_key_invalid');
    if (op === 'get') {
      const found = this.#kv.has(key);
      return allow({ key, found, value: found ? structuredClone(this.#kv.get(key)) : null });
    }
    if (op === 'set') {
      if (!Object.prototype.hasOwnProperty.call(args, 'value')) return deny(ERR_CODES.ERR_ARGS, 'kv_value_missing');
      let bytes;
      try {
        bytes = Buffer.byteLength(JSON.stringify(args.value), 'utf8');
      } catch {
        return deny(ERR_CODES.ERR_ARGS, 'kv_value_invalid');
      }
      if (bytes > maxValueBytes) return deny(ERR_CODES.ERR_LIMIT, 'kv_value_too_large');
      if (!this.#kv.has(key) && this.#kv.size >= maxKeys) return deny(ERR_CODES.ERR_LIMIT, 'kv_capacity_reached');
      this.#kv.set(key, structuredClone(args.value));
      return allow({ key, stored: true, bytes });
    }
    if (op === 'delete') return allow({ key, deleted: this.#kv.delete(key) });
    return deny(ERR_CODES.ERR_UNSUPPORTED_CAP, 'unknown_operation', { scope: 'op' });
  }

  // ---- the single audit write point ---------------------------------------------------

  #record(e) {
    const entry = {
      seq: ++this.#seq,
      ts: this.#now(),
      session: this.#session,
      v: e.v ?? null,
      id: e.id ?? null,
      cap: e.cap ?? null,
      op: e.op ?? null,
      decision: e.decision,
      err: e.err ?? null,
      bytes: e.bytes ?? 0,
      ms: e.ms ?? 0,
      arg_bytes: e.arg_bytes ?? 0,
    };
    const line = JSON.stringify(entry);
    this.#lines.push(entry);
    if (this.#auditFile) appendFileSync(this.#auditFile, line + '\n');
    return entry;
  }

  get auditEntries() { return this.#lines.slice(); }
  get auditJsonl() { return this.#lines.map((e) => JSON.stringify(e)).join('\n'); }
  get negotiated() {
    if (!this.#negotiated) return null;
    return {
      version: this.#negotiated.version,
      declared_caps: [...this.#negotiated.declared],
      granted_caps: [...this.#negotiated.granted],
    };
  }
  get meta() {
    return {
      version: PROTOCOL.VERSION,
      audit_format: PROTOCOL.AUDIT_FORMAT,
      session: this.#session,
      supported_versions: [...HOST_SUPPORTED_VERSIONS],
      allowed_caps: [...this.#allowedCaps],
      granted_caps: this.#negotiated ? [...this.#negotiated.granted] : [],
      caps: CAPS.map((cap) => ({
        cap,
        ops: [...CAP_OPS[cap]],
        allowed: this.#allowedCaps.has(cap),
        granted: this.#negotiated ? this.#negotiated.granted.has(cap) : false,
      })),
    };
  }
}

export class RpcHost extends RpcHostImpl {}

export async function negotiate(host, hello) {
  return host.negotiate(hello);
}

export async function dispatch(host, frame) {
  return host.dispatch(frame);
}
