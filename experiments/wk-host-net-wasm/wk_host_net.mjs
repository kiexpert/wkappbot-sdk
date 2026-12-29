// wk_host_net.mjs — wk_host/0 Phase 1 capability host (Node 24, worker_threads).
//
// Minimal working slice of the Wisdom Kernel WASM Capability Host spec:
//   - manifest (id, version, abi, wasm.sha256 pin) verified BEFORE the module is compiled;
//     a missing/empty http.fetch domain allowlist refuses the load (default DENY)
//   - http.fetch : HTTPS only, explicit domain allowlist (exact, or *.suffix = ONE extra
//                  label), GET/HEAD read-only, no body, no guest-supplied headers,
//                  redirects re-validated hop by hop, deadline + response-size cap
//   - vault.inject : resolves a key alias (e.g. "gh_token") to its secret inside the host and
//                  applies it to the outgoing header (Authorization: Bearer ...) only.
//                  The secret value NEVER enters guest WASM linear memory, the response, or
//                  the audit log; the returned object hides it behind a non-enumerable Symbol
//   - dispatch() : the ONE place every capability call is audited as append-only JSONL
//                  {seq, ts, module, sha256, session, cap, op, target, domain, status,
//                  decision, err, bytes, ms} — never a secret, header value or response body
//
// The guest runs in a worker_threads Worker (guest_worker.mjs); its single import
// wk_host.host_fetch blocks on a SharedArrayBuffer mailbox while this main thread performs
// the async fetch. The main thread is never blocked.

import { Worker } from 'node:worker_threads';
import { createHash } from 'node:crypto';
import { appendFileSync, readFileSync, existsSync } from 'node:fs';
import { performance } from 'node:perf_hooks';

export const ERR = Object.freeze({
  OK: 0,
  EPERM: -1,
  ENOTINMANIFEST: -2,
  EINVAL: -3,
  EDEADLINE: -4,
  ENOSPC: -5,
  EBADRESP: -6,
  EAGAIN: -7,
});

export const MAILBOX = Object.freeze({ CONTROL_BYTES: 16, BODY_OFFSET: 24, BODY_CAP: 256 * 1024 });

// Symbol-keyed slot that carries the secret-bearing header value from vault.inject to the
// fetch call on the host side. Non-enumerable: JSON.stringify / Object.assign / spread drop it.
const VAULT_VALUE = Symbol('wk_host.vault_value');

// Phase 1 vault policy: only the Authorization header, formatted as a Bearer token.
export const INJECT_HEADERS = Object.freeze({
  Authorization: (secret) => `Bearer ${secret}`,
});

const DEFAULT_METHODS = ['GET', 'HEAD'];
const REQUEST_FIELDS = ['method', 'url', 'body', 'vault'];
const MAX_REQUEST_BYTES = 1024;
const REQUIRED_EXPORTS = ['memory', 'wk_abi_version', 'wk_inbuf', 'wk_inbuf_cap', 'wk_outbuf', 'wk_outbuf_cap', 'wk_repo_info', 'wk_fetch_raw'];

export class HostError extends Error {
  constructor(code) {
    super(code);
    this.name = 'HostError';
    this.code = code;
  }
}

const deny = (code, err) => ({ decision: 'deny', code, err, status: null, bytes: 0, body: null });

/** Exact hostname match, or "*.suffix" matching exactly ONE extra label (never the bare suffix). */
export function domainAllowed(hostname, domains) {
  const h = String(hostname || '').toLowerCase();
  if (!h) return false;
  for (const raw of domains || []) {
    const d = String(raw).toLowerCase();
    if (d.startsWith('*.')) {
      const suffix = d.slice(2);
      if (suffix && h.endsWith('.' + suffix)) {
        const label = h.slice(0, h.length - suffix.length - 1);
        if (label.length > 0 && !label.includes('.')) return true;
      }
    } else if (h === d) {
      return true;
    }
  }
  return false;
}

/** URL policy shared by the initial request and every redirect hop. */
export function validateUrl(urlStr) {
  if (typeof urlStr !== 'string' || urlStr.length === 0 || urlStr.length > 2048) return { ok: false, err: 'url_invalid', hostname: null };
  let u;
  try {
    u = new URL(urlStr);
  } catch {
    return { ok: false, err: 'url_invalid', hostname: null };
  }
  const hostname = (u.hostname || '').toLowerCase();
  if (u.protocol !== 'https:') return { ok: false, err: 'scheme_denied', hostname };
  if (u.username !== '' || u.password !== '') return { ok: false, err: 'credentials_denied', hostname };
  if (u.port !== '' && u.port !== '443') return { ok: false, err: 'port_denied', hostname };
  if (hostname.length === 0) return { ok: false, err: 'url_invalid', hostname };
  if (hostname.startsWith('[') || hostname.includes(':') || /^\d{1,3}(\.\d{1,3}){3}$/.test(hostname)) return { ok: false, err: 'ip_denied', hostname };
  return { ok: true, url: u, hostname };
}

/**
 * Verify manifest + wasm bytes. Throws HostError on the first violation (default DENY).
 * Returns the normalized policy object the host enforces.
 */
export function verifyManifest(manifest, wasmBytes) {
  if (!manifest || typeof manifest !== 'object' || Array.isArray(manifest)) throw new HostError('manifest_invalid');
  if (manifest.abi !== 'wk-host/0') throw new HostError('manifest_abi_unsupported');
  if (typeof manifest.id !== 'string' || manifest.id.length === 0) throw new HostError('manifest_id_missing');
  const pinned = manifest?.wasm?.sha256;
  if (typeof pinned !== 'string' || !/^[0-9a-f]{64}$/.test(pinned)) throw new HostError('wasm_sha256_missing');
  const bytes = wasmBytes instanceof Uint8Array ? wasmBytes : new Uint8Array(wasmBytes);
  const sha256 = createHash('sha256').update(bytes).digest('hex');
  if (sha256 !== pinned) throw new HostError('wasm_sha256_mismatch');
  if (!WebAssembly.validate(bytes)) throw new HostError('wasm_invalid');
  let mod;
  try {
    mod = new WebAssembly.Module(bytes);
  } catch {
    throw new HostError('wasm_invalid');
  }
  for (const im of WebAssembly.Module.imports(mod)) {
    if (!(im.module === 'wk_host' && im.name === 'host_fetch' && im.kind === 'function')) throw new HostError('wasm_unknown_import');
  }
  const exportNames = WebAssembly.Module.exports(mod).map((e) => e.name);
  for (const name of REQUIRED_EXPORTS) {
    if (!exportNames.includes(name)) throw new HostError('wasm_export_missing');
  }
  const http = manifest?.capabilities?.['http.fetch'];
  const domains = http && Array.isArray(http.domains) ? http.domains.filter((d) => typeof d === 'string' && d.length > 0) : [];
  if (!http || domains.length === 0) throw new HostError('cap_http_not_in_manifest');
  const methods = Array.isArray(http.methods) && http.methods.length > 0 ? http.methods.map((m) => String(m).toUpperCase()) : DEFAULT_METHODS.slice();
  for (const m of methods) {
    if (m !== 'GET' && m !== 'HEAD') throw new HostError('manifest_method_not_readonly');
  }
  const vaultDeclared = manifest?.capabilities?.vault !== undefined && manifest?.capabilities?.vault !== null;
  const vaultKeys = Array.isArray(manifest?.capabilities?.vault?.keys) ? manifest.capabilities.vault.keys.filter((k) => typeof k === 'string' && k.length > 0) : [];
  const maxMemoryMb = Number.isFinite(manifest?.wasm?.max_memory_mb) ? manifest.wasm.max_memory_mb : 4;
  if (maxMemoryMb <= 0 || maxMemoryMb > 64) throw new HostError('manifest_max_memory_out_of_range');
  return { id: manifest.id, version: manifest.version ?? null, sha256, mod, domains, methods, vaultDeclared, vaultKeys, maxMemoryMb };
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

export class CapabilityHost {
  #manifest;
  #wasmBytes;
  #secrets;
  #fetchImpl;
  #timeoutMs;
  #maxResponseBytes;
  #maxRedirects;
  #auditFile;
  #session;
  #now;
  #cfg = null;
  #seq = 0;
  #lines = [];
  #worker = null;
  #sab = null;
  #ctl = null;
  #callId = 0;
  #pending = new Map();
  #started = false;
  #memoryBytes = 0;
  #ready = null;

  constructor({ manifest, wasmBytes, secrets = {}, fetchImpl = globalThis.fetch, timeoutMs = 5000, maxResponseBytes = 64 * 1024, maxRedirects = 3, auditFile = null, session = 's1', now = Date.now }) {
    this.#manifest = manifest;
    this.#wasmBytes = wasmBytes instanceof Uint8Array ? wasmBytes : new Uint8Array(wasmBytes);
    this.#secrets = { ...secrets };
    this.#fetchImpl = fetchImpl;
    if (!Number.isInteger(timeoutMs) || timeoutMs < 1 || timeoutMs > 60000) throw new HostError('limit_out_of_range');
    if (!Number.isInteger(maxResponseBytes) || maxResponseBytes < 1 || maxResponseBytes > MAILBOX.BODY_CAP) throw new HostError('limit_out_of_range');
    if (!Number.isInteger(maxRedirects) || maxRedirects < 0 || maxRedirects > 8) throw new HostError('limit_out_of_range');
    this.#timeoutMs = timeoutMs;
    this.#maxResponseBytes = maxResponseBytes;
    this.#maxRedirects = maxRedirects;
    this.#auditFile = auditFile;
    this.#session = session;
    this.#now = now;
    if (auditFile && existsSync(auditFile)) {
      // Append-only across runs: continue the monotonic seq from the last line.
      const text = readFileSync(auditFile, 'utf8');
      for (const line of text.split('\n')) {
        if (!line.trim()) continue;
        try {
          const e = JSON.parse(line);
          if (Number.isInteger(e.seq) && e.seq > this.#seq) this.#seq = e.seq;
        } catch { /* ignore malformed tail */ }
      }
    }
  }

  /** Verify the manifest/pin, spawn the worker, instantiate the guest. Refuses on any violation. */
  async start() {
    try {
      this.#cfg = verifyManifest(this.#manifest, this.#wasmBytes);
    } catch (e) {
      if (e instanceof HostError) {
        const target = typeof this.#manifest?.id === 'string' ? this.#manifest.id : null;
        await this.dispatch('manifest', 'load', { target }, () => ({ decision: 'deny', code: ERR.EPERM, err: e.code }));
      }
      throw e;
    }
    if (this.#started) return this;
    this.#sab = new SharedArrayBuffer(MAILBOX.BODY_OFFSET + MAILBOX.BODY_CAP);
    this.#ctl = new Int32Array(this.#sab, 0, 4);
    const worker = new Worker(new URL('./guest_worker.mjs', import.meta.url), {
      workerData: {
        wasmBytes: this.#wasmBytes,
        sab: this.#sab,
        mailboxTimeoutMs: this.#timeoutMs + 2000,
        maxMemoryBytes: this.#cfg.maxMemoryMb * 1024 * 1024,
      },
    });
    this.#worker = worker;
    this.#ready = new Promise((resolve, reject) => {
      worker.on('message', (msg) => {
        if (msg?.type === 'ready') { this.#memoryBytes = msg.memoryBytes; resolve(msg); return; }
        if (msg?.type === 'host_fetch') { this.#onWorkerHostFetch(msg.req); return; }
        if (msg?.type === 'call_result') {
          const p = this.#pending.get(msg.id);
          if (p) { this.#pending.delete(msg.id); p.resolve(msg); }
        }
      });
      worker.on('error', (err) => reject(err));
      worker.on('exit', () => {
        for (const p of this.#pending.values()) p.reject(new HostError('worker_exited'));
        this.#pending.clear();
      });
    });
    try {
      await this.#ready;
    } catch (e) {
      await worker.terminate();
      this.#worker = null;
      await this.dispatch('manifest', 'load', { target: this.#cfg.id }, () => ({ decision: 'deny', code: ERR.EPERM, err: 'worker_start_failed' }));
      throw new HostError('worker_start_failed');
    }
    if (this.#memoryBytes > this.#cfg.maxMemoryMb * 1024 * 1024) {
      await worker.terminate();
      this.#worker = null;
      await this.dispatch('manifest', 'load', { target: this.#cfg.id }, () => ({ decision: 'deny', code: ERR.EPERM, err: 'wasm_memory_exceeds_manifest' }));
      throw new HostError('wasm_memory_exceeds_manifest');
    }
    this.#started = true;
    return this;
  }

  /**
   * The single capability dispatch point. Every capability call (http.fetch, vault, manifest
   * load refusals) is audited here as one append-only JSONL line with a monotonic seq.
   */
  async dispatch(cap, op, rec, work) {
    const t0 = performance.now();
    let result;
    try {
      result = await work();
      if (!result || typeof result !== 'object') result = deny(ERR.EPERM, 'internal');
    } catch (e) {
      const code = typeof e?.code === 'string' && /^[a-z0-9_]{1,48}$/.test(e.code) ? e.code : 'internal';
      result = deny(ERR.EPERM, code);
    }
    if (result.status !== undefined && result.status !== null) rec.status = result.status;
    if (typeof result.bytes === 'number') rec.bytes = result.bytes;
    this.#record({
      cap,
      op,
      target: rec.target ?? null,
      domain: rec.domain ?? null,
      status: rec.status ?? null,
      decision: result.decision === 'allow' ? 'allow' : 'deny',
      err: result.decision === 'allow' ? null : (result.err ?? 'internal'),
      bytes: rec.bytes ?? 0,
      ms: Math.round((performance.now() - t0) * 1000) / 1000,
    });
    return result;
  }

  #record(e) {
    const seq = ++this.#seq;
    const entry = {
      seq,
      ts: this.#now(),
      module: this.#cfg?.id ?? (typeof this.#manifest?.id === 'string' ? this.#manifest.id : null),
      sha256: this.#cfg?.sha256 ?? null,
      session: this.#session,
      cap: e.cap,
      op: e.op,
      target: e.target ?? null,
      domain: e.domain ?? null,
      status: e.status ?? null,
      decision: e.decision,
      err: e.err ?? null,
      bytes: e.bytes ?? 0,
      ms: e.ms ?? 0,
    };
    const line = JSON.stringify(entry);
    this.#lines.push(entry);
    if (this.#auditFile) appendFileSync(this.#auditFile, line + '\n');
    return entry;
  }

  /**
   * vault.inject(handle, headerName) — resolve a key alias to a secret and format the header
   * value entirely inside the host. The returned object exposes only {header}; the value sits
   * behind a non-enumerable Symbol that only the fetch path reads. JSON.stringify of the
   * result contains no secret. Audited through dispatch(): target = alias only.
   */
  async vaultInject(handle, headerName) {
    const rec = { target: typeof handle === 'string' ? handle : null };
    return this.dispatch('vault', 'inject', rec, () => {
      if (!this.#cfg.vaultDeclared) return { ...deny(ERR.ENOTINMANIFEST, 'vault_not_in_manifest'), ok: false };
      if (typeof handle !== 'string' || !this.#cfg.vaultKeys.includes(handle)) return { ...deny(ERR.ENOTINMANIFEST, 'vault_key_not_in_manifest'), ok: false };
      if (typeof headerName !== 'string' || !Object.prototype.hasOwnProperty.call(INJECT_HEADERS, headerName)) return { ...deny(ERR.EPERM, 'vault_header_denied'), ok: false };
      const secret = this.#secrets[handle];
      if (typeof secret !== 'string' || secret.length === 0) return { ...deny(ERR.EPERM, 'vault_secret_unavailable'), ok: false };
      const res = { decision: 'allow', ok: true, code: ERR.OK, err: null, header: headerName };
      Object.defineProperty(res, VAULT_VALUE, { value: INJECT_HEADERS[headerName](secret), enumerable: false });
      return res;
    });
  }

  async #onWorkerHostFetch(reqText) {
    let result;
    try {
      result = await this.#processFetch(reqText);
    } catch {
      result = deny(ERR.EPERM, 'internal');
    }
    this.#writeMailbox(result);
  }

  #writeMailbox(result) {
    const ctl = this.#ctl;
    if (result.decision === 'allow' && result.body) {
      const body = result.body;
      if (body.byteLength > MAILBOX.BODY_CAP) {
        Atomics.store(ctl, 1, ERR.ENOSPC); Atomics.store(ctl, 2, 0); Atomics.store(ctl, 3, 0);
      } else {
        new Uint8Array(this.#sab, MAILBOX.BODY_OFFSET, body.byteLength).set(body);
        Atomics.store(ctl, 1, 0);
        Atomics.store(ctl, 2, result.status >>> 0);
        Atomics.store(ctl, 3, body.byteLength);
      }
    } else {
      Atomics.store(ctl, 1, typeof result.code === 'number' ? result.code : ERR.EPERM);
      Atomics.store(ctl, 2, 0);
      Atomics.store(ctl, 3, 0);
    }
    Atomics.store(ctl, 0, 2);
    Atomics.notify(ctl, 0, 1);
  }

  async #processFetch(reqText) {
    const rec = { target: null, domain: null, status: null, bytes: 0 };
    return this.dispatch('http.fetch', 'fetch', rec, async () => {
      if (typeof reqText !== 'string' || reqText.length === 0 || Buffer.byteLength(reqText, 'utf8') > MAX_REQUEST_BYTES) return deny(ERR.EINVAL, 'request_invalid');
      let req;
      try { req = JSON.parse(reqText); } catch { return deny(ERR.EINVAL, 'request_invalid'); }
      if (req === null || typeof req !== 'object' || Array.isArray(req)) return deny(ERR.EINVAL, 'request_invalid');
      for (const k of Object.keys(req)) {
        if (!REQUEST_FIELDS.includes(k)) return deny(ERR.EINVAL, 'request_field_unknown');
      }
      const method = typeof req.method === 'string' ? req.method.toUpperCase() : '';
      rec.target = method || '-';
      if (!this.#cfg.methods.includes(method)) return deny(ERR.EPERM, 'http_method_denied');
      if (req.body !== undefined && req.body !== null && req.body !== '') return deny(ERR.EPERM, 'http_body_denied');

      const v = validateUrl(req.url);
      if (v.hostname) rec.domain = v.hostname;
      if (!v.ok) return deny(ERR.EPERM, 'http_' + v.err);
      if (!domainAllowed(v.hostname, this.#cfg.domains)) { rec.domain = v.hostname; return deny(ERR.EPERM, 'http_domain_denied'); }
      rec.domain = v.hostname;

      let injected = null;
      if (req.vault !== undefined) {
        if (!Array.isArray(req.vault) || req.vault.length !== 1) return deny(ERR.EPERM, 'vault_invalid');
        const vv = req.vault[0];
        if (vv === null || typeof vv !== 'object' || Array.isArray(vv) || typeof vv.handle !== 'string' || typeof vv.header !== 'string') return deny(ERR.EINVAL, 'vault_invalid');
        const inj = await this.vaultInject(vv.handle, vv.header);
        if (!inj.ok) return deny(inj.code, inj.err);
        injected = inj;
      }
      return this.#doFetch(v.url, method, injected, rec);
    });
  }

  async #doFetch(startUrl, startMethod, injected, rec) {
    const signal = AbortSignal.timeout(this.#timeoutMs);
    let current = startUrl;
    let method = startMethod;
    for (let hop = 0; hop <= this.#maxRedirects; hop++) {
      const headers = new Headers();
      if (injected) headers.set(injected.header, injected[VAULT_VALUE]);
      let res;
      try {
        res = await this.#fetchImpl(current.href, { method, headers, redirect: 'manual', signal });
      } catch (e) {
        const name = e?.name;
        if (name === 'TimeoutError' || name === 'AbortError') return deny(ERR.EDEADLINE, 'timeout');
        return deny(ERR.EAGAIN, 'network_error');
      }
      if (isRedirectStatus(res.status)) {
        rec.status = res.status;
        try { await res.body?.cancel?.(); } catch { /* ignore */ }
        const loc = res.headers.get('location');
        if (!loc) return deny(ERR.EBADRESP, 'redirect_missing_location');
        if (hop === this.#maxRedirects) return deny(ERR.EPERM, 'redirect_limit');
        let nextUrl;
        try { nextUrl = new URL(loc, current); } catch { return deny(ERR.EPERM, 'redirect_invalid'); }
        const rv = validateUrl(nextUrl.href);
        if (rv.hostname) rec.domain = rv.hostname;
        if (!rv.ok) return deny(ERR.EPERM, 'redirect_' + rv.err);
        if (!domainAllowed(rv.hostname, this.#cfg.domains)) { rec.domain = rv.hostname; return deny(ERR.EPERM, 'redirect_domain_denied'); }
        rec.domain = rv.hostname;
        rec.status = null;
        if (res.status === 303) method = 'GET';
        current = rv.url;
        continue;
      }
      rec.status = res.status;
      let read;
      try {
        read = await readCapped(res, this.#maxResponseBytes);
      } catch (e) {
        const name = e?.name;
        if (name === 'TimeoutError' || name === 'AbortError') return deny(ERR.EDEADLINE, 'timeout');
        return deny(ERR.EAGAIN, 'network_error');
      }
      if (!read.ok) return deny(ERR.ENOSPC, 'response_too_large');
      rec.bytes = read.body.byteLength;
      return { decision: 'allow', code: ERR.OK, err: null, status: res.status, bytes: read.body.byteLength, body: read.body };
    }
    return deny(ERR.EPERM, 'redirect_limit');
  }

  /** JS-level http.fetch capability entry (same pipeline + audit as the guest path). No vault secret leak. */
  async fetchCapability(req) {
    const text = typeof req === 'string' ? req : JSON.stringify(req);
    const r = await this.#processFetch(text);
    return { decision: r.decision, err: r.err ?? null, code: r.code ?? 0, status: r.status ?? null, bytes: r.bytes ?? 0, body: r.body ? new TextDecoder().decode(r.body) : null };
  }

  #callWorker(payload) {
    if (!this.#started || !this.#worker) return Promise.reject(new HostError('host_not_started'));
    const id = ++this.#callId;
    return new Promise((resolve, reject) => {
      this.#pending.set(id, { resolve, reject });
      this.#worker.postMessage({ type: 'call', id, ...payload });
    });
  }

  /** Run the guest's wk_repo_info(owner, repo, useVault). Returns {rc, out, json}. */
  async repoInfo(owner, repo, { vault = true } = {}) {
    const r = await this.#callWorker({ op: 'repo_info', owner, repo, vault: vault ? 1 : 0 });
    let json = null;
    if (typeof r.rc === 'number' && r.rc >= 0 && typeof r.out === 'string') {
      try { json = JSON.parse(r.out); } catch { /* leave null */ }
    }
    return { rc: r.rc, out: r.out ?? null, json };
  }

  /** Run the guest's wk_fetch_raw: arbitrary request JSON from guest memory through host_fetch. */
  async fetchRaw(req) {
    const text = typeof req === 'string' ? req : JSON.stringify(req);
    const r = await this.#callWorker({ op: 'fetch_raw', req: text });
    return { rc: r.rc, status: r.status ?? null, body: r.body ?? null };
  }

  /** Copy of the guest's linear memory (for the secret-byte-zero proof). */
  async dumpGuestMemory() {
    const r = await this.#callWorker({ op: 'dump_memory' });
    return r.memory instanceof Uint8Array ? r.memory : new Uint8Array(r.memory);
  }

  /** Boundary probe: calls the host_fetch import bridge with out-of-range pointers. */
  async probeBounds() {
    const r = await this.#callWorker({ op: 'bounds_probe' });
    return r.results;
  }

  async close() {
    const w = this.#worker;
    this.#worker = null;
    this.#started = false;
    if (w) await w.terminate();
  }

  get auditEntries() { return this.#lines.slice(); }
  get auditJsonl() { return this.#lines.map((e) => JSON.stringify(e)).join('\n'); }
  get meta() {
    if (!this.#cfg) return null;
    return { id: this.#cfg.id, version: this.#cfg.version, sha256: this.#cfg.sha256, domains: [...this.#cfg.domains], methods: [...this.#cfg.methods], vaultKeys: [...this.#cfg.vaultKeys], maxMemoryMb: this.#cfg.maxMemoryMb, memoryBytes: this.#memoryBytes };
  }
}
