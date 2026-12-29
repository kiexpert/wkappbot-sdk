// guest_worker.mjs — worker_threads side of the wk_host/0 Phase 1 prototype.
//
// The guest .wasm runs HERE, never on the host's main thread. Its single import
// `wk_host.host_fetch` is implemented below as a synchronous bridge:
//   - read the request JSON out of the guest's linear memory (bounds checked),
//   - postMessage it to the host main thread,
//   - Atomics.wait on the SharedArrayBuffer mailbox until the host has written the reply
//     (the main thread performs the async fetch; it is never blocked),
//   - copy [status:u32][body_len:u32][body] into the guest's out buffer (bounds checked).
// The worker never sees a vault secret: the secret exists only on the host main thread and
// is applied to the outgoing Authorization header there.
//
// SAB layout: [0..3] Int32 control = [state(0 idle,2 ready), rc, status, bodyLen]
//             [24..]   response body bytes (up to BODY_CAP)

import { parentPort, workerData } from 'node:worker_threads';

const { wasmBytes, sab, mailboxTimeoutMs, maxMemoryBytes } = workerData;
const ctl = new Int32Array(sab, 0, 4);
const respBody = new Uint8Array(sab, 24);

const ERR_EINVAL = -3;
const ERR_EDEADLINE = -4;
const ERR_ENOSPC = -5;

const dec = new TextDecoder();
const enc = new TextEncoder();

let exports = null;

function guestBytes() {
  return new Uint8Array(exports.memory.buffer);
}

function hostFetch(reqPtr, reqLen, outPtr, outCap) {
  const bytes = guestBytes();
  if (!Number.isInteger(reqPtr) || !Number.isInteger(reqLen) || !Number.isInteger(outPtr) || !Number.isInteger(outCap)) return ERR_EINVAL;
  if (reqPtr < 0 || reqLen < 0 || outPtr < 0 || outCap < 0) return ERR_EINVAL;
  if (reqPtr + reqLen > bytes.length || outPtr + outCap > bytes.length) return ERR_EINVAL;
  const reqText = dec.decode(bytes.slice(reqPtr, reqPtr + reqLen));

  Atomics.store(ctl, 0, 0);
  parentPort.postMessage({ type: 'host_fetch', req: reqText });
  const w = Atomics.wait(ctl, 0, 0, mailboxTimeoutMs);
  if (w === 'timed-out') return ERR_EDEADLINE;

  const rc = Atomics.load(ctl, 1);
  if (rc < 0) return rc;
  const status = Atomics.load(ctl, 2) >>> 0;
  const bodyLen = Atomics.load(ctl, 3) >>> 0;
  if (8 + bodyLen > outCap) return ERR_ENOSPC;

  const out = guestBytes();
  const dv = new DataView(exports.memory.buffer);
  dv.setUint32(outPtr, status, true);
  dv.setUint32(outPtr + 4, bodyLen, true);
  if (bodyLen > 0) out.set(respBody.subarray(0, bodyLen), outPtr + 8);
  return 8 + bodyLen;
}

const mod = new WebAssembly.Module(wasmBytes);
const instance = new WebAssembly.Instance(mod, { wk_host: { host_fetch: hostFetch } });
exports = instance.exports;

const inPtr = exports.wk_inbuf();
const inCap = exports.wk_inbuf_cap();
const outPtr = exports.wk_outbuf();
const outCap = exports.wk_outbuf_cap();

function handleCall(msg) {
  const { id, op } = msg;
  if (op === 'repo_info') {
    const owner = enc.encode(String(msg.owner ?? ''));
    const repo = enc.encode(String(msg.repo ?? ''));
    if (owner.length + repo.length > outCap) {
      parentPort.postMessage({ type: 'call_result', id, rc: ERR_EINVAL, out: null });
      return;
    }
    // Stage the name arguments in the OUT buffer area: the guest reads them into its request
    // buffer (inbuf) first, then host_fetch overwrites outbuf with the response.
    const mem = guestBytes();
    mem.set(owner, outPtr);
    mem.set(repo, outPtr + owner.length);
    const rc = exports.wk_repo_info(outPtr, owner.length, outPtr + owner.length, repo.length, msg.vault ? 1 : 0);
    let out = null;
    if (rc >= 0 && rc <= outCap) out = dec.decode(new Uint8Array(exports.memory.buffer, outPtr, rc));
    parentPort.postMessage({ type: 'call_result', id, rc, out });
    return;
  }
  if (op === 'fetch_raw') {
    const req = enc.encode(String(msg.req ?? ''));
    if (req.length > inCap) {
      parentPort.postMessage({ type: 'call_result', id, rc: ERR_EINVAL, status: null, body: null });
      return;
    }
    guestBytes().set(req, inPtr);
    const rc = exports.wk_fetch_raw(req.length);
    let status = null, body = null;
    if (rc >= 8) {
      const dv = new DataView(exports.memory.buffer);
      status = dv.getUint32(outPtr, true);
      const bodyLen = dv.getUint32(outPtr + 4, true);
      body = dec.decode(new Uint8Array(exports.memory.buffer, outPtr + 8, bodyLen));
    }
    parentPort.postMessage({ type: 'call_result', id, rc, status, body });
    return;
  }
  if (op === 'dump_memory') {
    parentPort.postMessage({ type: 'call_result', id, rc: 0, memory: guestBytes().slice() });
    return;
  }
  if (op === 'bounds_probe') {
    // Calls the import bridge with out-of-range pointers: must be refused by the bridge's own
    // memory.buffer bounds check without ever reaching the host mail thread.
    const r1 = hostFetch(0x7ffffff0, 16, outPtr, 8);
    const r2 = hostFetch(inPtr, 4, 0x7ffffff0, 16);
    const r3 = hostFetch(-1, 4, outPtr, 8);
    parentPort.postMessage({ type: 'call_result', id, rc: 0, results: [r1, r2, r3] });
    return;
  }
  parentPort.postMessage({ type: 'call_result', id, rc: ERR_EINVAL, error: 'unknown_op' });
}

parentPort.on('message', (msg) => {
  if (!msg || msg.type !== 'call') return;
  // Runtime memory ceiling from the manifest (max_memory_mb): refuse further calls if the
  // guest ever grew its linear memory past it.
  if (maxMemoryBytes && exports.memory.buffer.byteLength > maxMemoryBytes) {
    parentPort.postMessage({ type: 'call_result', id: msg.id, rc: -1, error: 'memory_limit_exceeded' });
    return;
  }
  try {
    handleCall(msg);
  } catch (e) {
    parentPort.postMessage({ type: 'call_result', id: msg.id, rc: -1, error: 'worker_exception' });
  }
});

parentPort.postMessage({
  type: 'ready',
  memoryBytes: exports.memory.buffer.byteLength,
  abiVersion: exports.wk_abi_version(),
});
