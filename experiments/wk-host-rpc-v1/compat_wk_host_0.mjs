// compat_wk_host_0.mjs — adapter from the wk_host/0 (PR #1534) http.fetch request JSON shape
// to the wk_host/1 JSONL RPC frame, so legacy callers keep working unchanged.
//
// Legacy request (guest -> host, #1534):
//   {"method":"GET","url":"https://api.github.com/repos/acme/widgets",
//    "vault":[{"handle":"gh_token","header":"Authorization"}]}
// Legacy result (CapabilityHost.fetchCapability, #1534):
//   {decision, err, code, status, bytes, body}
//
// The adapter never sees or returns a secret value: the vault alias is carried as
// {handle, header} and the wk_host/1 host resolves it inside its own boundary.
// A legacy "body" argument is passed through; the wk_host/1 http.fetch policy refuses it.

import { RpcHost, PROTOCOL } from './wk_host_rpc.mjs';
import { ERR as LEGACY_ERR } from '../wk-host-net-wasm/wk_host_net.mjs';

const V1_TO_LEGACY = Object.freeze({
  ERR_POLICY_DENIED: LEGACY_ERR.EPERM,
  ERR_REDIRECT_DENIED: LEGACY_ERR.EPERM,
  ERR_CAP_DENIED: LEGACY_ERR.EPERM,
  ERR_UNSUPPORTED_CAP: LEGACY_ERR.ENOTINMANIFEST,
  ERR_NOT_NEGOTIATED: LEGACY_ERR.EPERM,
  ERR_VERSION: LEGACY_ERR.EINVAL,
  ERR_FRAME: LEGACY_ERR.EINVAL,
  ERR_PARSE: LEGACY_ERR.EINVAL,
  ERR_ARGS: LEGACY_ERR.EINVAL,
  ERR_VAULT_DENIED: LEGACY_ERR.EPERM,
  ERR_VAULT_UNAVAILABLE: LEGACY_ERR.EPERM,
  ERR_TIMEOUT: LEGACY_ERR.EDEADLINE,
  ERR_NETWORK: LEGACY_ERR.EAGAIN,
  ERR_RESPONSE_TOO_LARGE: LEGACY_ERR.ENOSPC,
  ERR_LIMIT: LEGACY_ERR.ENOSPC,
  ERR_UNAVAILABLE: LEGACY_ERR.EPERM,
  ERR_INTERNAL: LEGACY_ERR.EPERM,
});

function legacyFromError(err) {
  const code = V1_TO_LEGACY[err?.code] ?? LEGACY_ERR.EPERM;
  return {
    decision: 'deny',
    err: err?.message || err?.code || 'ERR_INTERNAL',
    code,
    status: null,
    bytes: 0,
    body: null,
  };
}

export class WkHost0FetchAdapter {
  #host;
  #nextId = 0;
  #negotiated = false;

  constructor(host) {
    if (!(host instanceof RpcHost)) throw new TypeError('RpcHost required');
    this.#host = host;
  }

  async #ensureNegotiated() {
    if (this.#negotiated) return null;
    const r = await this.#host.negotiate(
      { supported_versions: [PROTOCOL.VERSION], declared_caps: ['http.fetch', 'vault.inject'] },
      'compat-hello',
    );
    if (!r.ok) return r;
    this.#negotiated = true;
    return null;
  }

  /** Legacy request JSON string/object -> wk_host/1 frame -> legacy fetchCapability-shaped result. */
  async fetchCapability(req) {
    const helloFail = await this.#ensureNegotiated();
    if (helloFail) return legacyFromError(helloFail.err);

    let parsed;
    if (typeof req === 'string') {
      try {
        parsed = JSON.parse(req);
      } catch {
        return legacyFromError({ code: 'ERR_PARSE', message: 'invalid_json' });
      }
    } else {
      parsed = req;
    }
    if (parsed === null || typeof parsed !== 'object' || Array.isArray(parsed)) {
      return legacyFromError({ code: 'ERR_FRAME', message: 'frame_not_object' });
    }
    // Only the known legacy fields are carried into args; any extra legacy field is dropped.
    const args = { method: parsed.method, url: parsed.url };
    if (parsed.body !== undefined) args.body = parsed.body;
    if (parsed.vault !== undefined) args.vault = parsed.vault;
    const frame = { v: PROTOCOL.VERSION, id: ++this.#nextId, cap: 'http.fetch', op: 'fetch', args };
    const res = await this.#host.dispatch(frame);
    if (!res.ok) return legacyFromError(res.err);
    return {
      decision: 'allow',
      err: null,
      code: LEGACY_ERR.OK,
      status: res.result.status,
      bytes: res.result.bytes,
      body: res.result.body,
    };
  }
}
