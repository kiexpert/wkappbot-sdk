// test_wk_host_rpc.mjs — wk_host/1 JSONL RPC boundary contract tests (Node 24, zero deps).
// usage: node test_wk_host_rpc.mjs
//
// Secret hygiene: the vault secret is generated at runtime (never a literal in this file), and
// no failure detail ever prints it.

import { readFileSync, mkdtempSync, rmSync } from 'node:fs';
import { randomBytes } from 'node:crypto';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  RpcHost,
  RpcError,
  PROTOCOL,
  HOST_SUPPORTED_VERSIONS,
  CAPS,
  CAP_OPS,
  REQUEST_FIELDS,
  RESPONSE_FIELDS,
  AUDIT_FIELDS,
  ERR_CODES,
  negotiate,
  dispatch,
  normalizeFrame,
  toJsonl,
} from './wk_host_rpc.mjs';
import { WkHost0FetchAdapter } from './compat_wk_host_0.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));

let pass = 0;
let fail = 0;
const failures = [];
function check(name, cond, detail) {
  if (cond) {
    pass++;
  } else {
    fail++;
    const d = detail === undefined ? '' : ' :: ' + JSON.stringify(detail);
    failures.push(name + d);
    console.log('FAIL', name, detail === undefined ? '' : detail);
  }
}
function eq(name, got, want) {
  check(name, JSON.stringify(got) === JSON.stringify(want), { got, want });
}

const SECRET = 'ghp_' + randomBytes(20).toString('hex'); // runtime-only fake vault value
const BODY_MARKER = 'WKBODYMARKER_9f3a2c';
const ARG_MARKER = 'ARGVALUE_MARKER_7c1d';
// Built at runtime so that credential-bearing URLs do not look like mail addresses.
const credUrl = (userinfo, host, rest) => 'https://' + userinfo + '@' + host + rest;

// ---- mock HTTP server (same approach as experiments/wk-host-net-wasm/test.mjs) ---------
const repoBody = JSON.stringify({
  id: 9001,
  name: 'widgets',
  full_name: 'acme/widgets',
  private: false,
  owner: { login: 'acme', id: 1, full_name: 'NESTED_OWNER' },
  description: BODY_MARKER + ' "quoted" \\ backslash \\u2713',
  stargazers_count: 1234,
  default_branch: 'main',
  nested: { full_name: 'NOT_TOP_LEVEL', stargazers_count: 999999, default_branch: 'nope' },
});
const notFoundBody = '{"message":"Not Found"}';
const smallBody = '{"ok":true}';

const serverLog = [];
const server = http.createServer((req, res) => {
  const u = new URL(req.url, 'http://127.0.0.1');
  serverLog.push({
    path: u.pathname + u.search,
    method: req.method,
    authorization: req.headers.authorization ?? null,
  });
  const p = u.pathname;
  if (p === '/repos/acme/widgets') {
    res.writeHead(200, { 'content-type': 'application/json' });
    res.end(req.method === 'HEAD' ? undefined : repoBody);
    return;
  }
  if (p === '/repos/acme/headonly') {
    res.writeHead(200, { 'content-type': 'application/json' });
    res.end(req.method === 'HEAD' ? undefined : repoBody);
    return;
  }
  if (p === '/repos/acme/missing') {
    res.writeHead(404, { 'content-type': 'application/json' });
    res.end(notFoundBody);
    return;
  }
  if (p === '/x') {
    res.writeHead(200, { 'content-type': 'application/json' });
    res.end(smallBody);
    return;
  }
  if (p === '/redirect-ok') {
    res.writeHead(302, { location: 'https://api.github.com/repos/acme/widgets' });
    res.end();
    return;
  }
  if (p === '/redirect-evil') {
    res.writeHead(302, { location: 'https://evil.example/steal' });
    res.end();
    return;
  }
  if (p === '/redirect-cross') {
    res.writeHead(302, { location: 'https://sub.example.com/x' });
    res.end();
    return;
  }
  if (p === '/redirect-creds') {
    res.writeHead(302, { location: credUrl('user:pass', 'api.github.com', '/x') });
    res.end();
    return;
  }
  if (p === '/redirect-loop') {
    res.writeHead(301, { location: '/redirect-loop' });
    res.end();
    return;
  }
  if (p === '/redirect-noloc') {
    res.writeHead(302);
    res.end();
    return;
  }
  if (p === '/redirect-303') {
    res.writeHead(303, { location: 'https://api.github.com/x' });
    res.end();
    return;
  }
  if (p === '/big') {
    res.writeHead(200);
    res.end('A'.repeat(4096));
    return;
  }
  if (p === '/hang') {
    return; // never respond: deadline test
  }
  res.writeHead(404);
  res.end(notFoundBody);
});
const sockets = new Set();
server.on('connection', (s) => {
  sockets.add(s);
  s.on('close', () => sockets.delete(s));
});
await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
const port = server.address().port;

const fetchCalls = [];
async function mockFetch(url, init) {
  const u = new URL(String(url));
  const hdrs = new Headers(init?.headers);
  fetchCalls.push({
    url: String(url),
    host: u.hostname,
    method: init?.method ?? 'GET',
    authorization: hdrs.get('authorization'),
  });
  if (u.hostname !== 'api.github.com' && !u.hostname.endsWith('.example.com')) {
    return new Response('BLOCKED', { status: 200 });
  }
  const target = new URL(u.pathname + u.search, `http://127.0.0.1:${port}`);
  return await fetch(target, {
    method: init.method,
    headers: hdrs,
    redirect: 'manual',
    signal: init.signal,
  });
}

// ---- host policy + handlers -----------------------------------------------------------
function basePolicy() {
  return {
    capabilities: {
      exec: {},
      'http.fetch': {
        domains: ['api.github.com'],
        methods: ['GET', 'HEAD'],
        timeout_ms: 1000,
        max_response_bytes: 60000,
        max_redirects: 3,
      },
      'vault.inject': { keys: ['gh_token'], headers: ['Authorization'] },
      'fs.kv': { max_keys: 8, max_value_bytes: 64 },
      speak: { max_chars: 200 },
      'ui.render': { surfaces: ['main'] },
    },
  };
}
function policyWith(httpPatch = {}, kvPatch = {}) {
  const p = basePolicy();
  Object.assign(p.capabilities['http.fetch'], httpPatch);
  Object.assign(p.capabilities['fs.kv'], kvPatch);
  return p;
}
function noSpeakPolicy() {
  const p = basePolicy();
  delete p.capabilities.speak;
  return p;
}

const handlerCalls = [];
function makeHandlers() {
  return {
    'exec.run': async (args) => {
      handlerCalls.push({ cap: 'exec', args });
      return { exit_code: 0, stdout: 'ok:' + String(args.cmd ?? '') };
    },
    'speak.say': async (args) => {
      handlerCalls.push({ cap: 'speak', args });
      return { spoken: true, chars: String(args.text ?? '').length };
    },
    'ui.render.render': async (args) => {
      handlerCalls.push({ cap: 'ui.render', args });
      return { surface: String(args.surface ?? 'main'), rendered: true };
    },
  };
}

const openHosts = [];
function makeHost({
  policy = basePolicy(),
  secrets = { gh_token: SECRET },
  fetchImpl = mockFetch,
  handlers = makeHandlers(),
  auditFile = null,
  session = 's1',
  now = Date.now,
} = {}) {
  const host = new RpcHost({ policy, secrets, fetchImpl, handlers, auditFile, session, now });
  openHosts.push(host);
  return host;
}

const hello = (declared = [...CAPS], versions = [1]) => ({
  supported_versions: versions,
  declared_caps: declared,
});

let tmpDir = null;

try {
  // =====================================================================================
  // 0. ABI surface: six primitives, one frame, one audit line shape
  // =====================================================================================
  eq('abi.caps', [...CAPS], ['exec', 'http.fetch', 'vault.inject', 'fs.kv', 'speak', 'ui.render']);
  eq('abi.version', PROTOCOL.VERSION, 1);
  eq('abi.hostSupportedVersions', [...HOST_SUPPORTED_VERSIONS], [1]);
  eq('abi.requestFields', [...REQUEST_FIELDS], ['v', 'id', 'cap', 'op', 'args']);
  eq('abi.responseFields', [...RESPONSE_FIELDS], ['v', 'id', 'ok', 'result', 'err']);
  eq('abi.auditFields', [...AUDIT_FIELDS], ['seq', 'ts', 'session', 'v', 'id', 'cap', 'op', 'decision', 'err', 'bytes', 'ms', 'arg_bytes']);
  check('abi.capOpsAllSix', Object.keys(CAP_OPS).length === 6 && Object.values(CAP_OPS).every((a) => Array.isArray(a) && a.length > 0));
  check('abi.errCodesFrozen', Object.isFrozen(ERR_CODES) && ERR_CODES.ERR_UNSUPPORTED_CAP === 'ERR_UNSUPPORTED_CAP');
  check('abi.exports', typeof negotiate === 'function' && typeof dispatch === 'function' && typeof normalizeFrame === 'function' && typeof toJsonl === 'function');
  check('abi.rpcError', new RpcError('ERR_ARGS', 'x').code === 'ERR_ARGS' && new RpcError('NOT_A_CODE', 'y').code === 'ERR_INTERNAL');

  // =====================================================================================
  // 1. hello / negotiate handshake (v1, version down-negotiation, unknown fields)
  // =====================================================================================
  const h1 = makeHost();
  const r1 = await h1.negotiate(hello([...CAPS]), 1);
  check('hello.ok', r1.ok === true && r1.err === null);
  eq('hello.responseKeys', Object.keys(r1), ['v', 'id', 'ok', 'result', 'err']);
  eq('hello.selected_version', r1.result.selected_version, 1);
  eq('hello.supported_versions', r1.result.supported_versions, [1]);
  eq('hello.granted_caps', r1.result.granted_caps, [...CAPS]);
  eq('hello.declared_caps', r1.result.declared_caps, [...CAPS]);
  eq('hello.refused_caps', r1.result.refused_caps, []);
  eq('hello.ops.http', r1.result.ops['http.fetch'], ['fetch']);
  eq('hello.audit_format', r1.result.audit_format, 'wk_host.rpc.audit/1');
  eq('hello.auditLine', h1.auditEntries[0].cap + '/' + h1.auditEntries[0].op, 'host/hello');
  eq('hello.negotiatedState', h1.negotiated, { version: 1, declared_caps: [...CAPS], granted_caps: [...CAPS] });

  const h2 = makeHost();
  const aliasLine = JSON.stringify({ v: 1, id: 'n-1', cap: 'host', op: 'negotiate', args: hello(['http.fetch']) });
  const r2 = await h2.dispatch(aliasLine);
  check('negotiate.alias.ok', r2.ok === true);
  eq('negotiate.alias.granted', r2.result.granted_caps, ['http.fetch']);
  eq('negotiate.alias.opAudited', h2.auditEntries[0].op, 'negotiate');

  const h3 = makeHost({ policy: noSpeakPolicy() });
  const r3 = await h3.negotiate({
    supported_versions: [1],
    declared_caps: ['http.fetch', 'speak', 'quantum.teleport', 'http.fetch'],
  }, 3);
  eq('hello.subset.granted', r3.result.granted_caps, ['http.fetch']);
  eq('hello.declaredDedup', r3.result.declared_caps, ['http.fetch', 'speak', 'quantum.teleport']);
  check('hello.refused.notAllowed', r3.result.refused_caps.some((x) => x.cap === 'speak' && x.reason === 'not_allowed_by_host'));
  check('hello.refused.unknown', r3.result.refused_caps.some((x) => x.cap === 'quantum.teleport' && x.reason === 'unknown_capability'));
  eq('hello.ops.onlyGranted', Object.keys(r3.result.ops), ['http.fetch']);

  // A future v2 client that also supports v1 negotiates down to v1 (unknown fields ignored).
  const h4 = makeHost();
  const futureHello = JSON.stringify({
    v: 2,
    id: 'future-1',
    cap: 'host',
    op: 'hello',
    args: {
      supported_versions: [2, 1],
      declared_caps: ['http.fetch'],
      client: { name: 'v2-client', build: 9 },
      future_field: { nested: true },
    },
    trace: 'zzz',
  });
  const r4 = await h4.dispatch(futureHello);
  check('future2.hello.ok', r4.ok === true && r4.err === null);
  eq('future2.hello.selected', r4.result.selected_version, 1);
  eq('future2.hello.granted', r4.result.granted_caps, ['http.fetch']);

  const h5 = makeHost();
  const r5 = await h5.negotiate({ supported_versions: [2], declared_caps: ['http.fetch'] }, 5);
  check('v2only.fail', r5.ok === false && r5.err.code === 'ERR_UNSUPPORTED_VERSION');
  eq('v2only.supported_versions', r5.err.supported_versions, [1]);
  eq('v2only.no_session', h5.negotiated, null);
  const r5b = await h5.dispatch({ v: 1, id: 2, cap: 'fs.kv', op: 'keys', args: {} });
  check('v2only.nextDenied', r5b.ok === false && r5b.err.code === 'ERR_NOT_NEGOTIATED');

  const h6 = makeHost();
  eq('hello.missingVersions', (await h6.negotiate({ declared_caps: [] }, 1)).err.code, 'ERR_FRAME');
  eq('hello.emptyVersions', (await h6.negotiate({ supported_versions: [], declared_caps: [] }, 2)).err.code, 'ERR_FRAME');
  eq('hello.badDeclared', (await h6.negotiate({ supported_versions: [1], declared_caps: 'http.fetch' }, 3)).err.code, 'ERR_FRAME');
  const r6 = await h6.negotiate({ supported_versions: [1], declared_caps: ['http.fetch'], future: 1, trace_id: 'abc' }, 4);
  check('hello.extraArgs.ignored', r6.ok === true && r6.err === null);

  // =====================================================================================
  // 2. frame parsing / validation (clean errors, never a throw)
  // =====================================================================================
  const h7 = makeHost();
  const pre = await h7.dispatch({ v: 1, id: 1, cap: 'fs.kv', op: 'keys', args: {} });
  check('pre.notNegotiated', pre.ok === false && pre.err.code === 'ERR_NOT_NEGOTIATED');
  const badJson = await h7.dispatch('{not json');
  check('frame.parse', badJson.ok === false && badJson.err.code === 'ERR_PARSE' && badJson.id === null);
  const notObj = await h7.dispatch('[]');
  check('frame.array', notObj.ok === false && notObj.err.code === 'ERR_FRAME');
  const noId = await h7.dispatch({ v: 1, cap: 'fs.kv', op: 'keys', args: {} });
  check('frame.idMissing', noId.ok === false && noId.err.code === 'ERR_FRAME' && noId.id === null);
  const badCap = await h7.dispatch({ v: 1, id: 2, cap: 'http fetch', op: 'fetch', args: {} });
  check('frame.capChars', badCap.ok === false && badCap.err.code === 'ERR_FRAME');
  const badArgs = await h7.dispatch({ v: 1, id: 3, cap: 'fs.kv', op: 'keys', args: [] });
  check('frame.argsArray', badArgs.ok === false && badArgs.err.code === 'ERR_FRAME');
  const badV = await h7.dispatch({ v: 0, id: 4, cap: 'fs.kv', op: 'keys', args: {} });
  check('frame.vZero', badV.ok === false && badV.err.code === 'ERR_FRAME');
  const noArgs = await h7.dispatch({ v: 1, id: 5, cap: 'fs.kv', op: 'keys' });
  check('frame.argsOptional', noArgs.ok === false && noArgs.err.code === 'ERR_NOT_NEGOTIATED');
  const bigLine = await h7.dispatch(JSON.stringify({ v: 1, id: 6, cap: 'fs.kv', op: 'keys', args: { pad: 'x'.repeat(300 * 1024) } }));
  check('frame.tooLarge', bigLine.ok === false && bigLine.err.code === 'ERR_LIMIT');
  eq('frame.noCrash.auditCount', h7.auditEntries.length, 9);

  // =====================================================================================
  // 3. version pinning + unknown-field tolerance on live v1 calls
  // =====================================================================================
  const h8 = makeHost();
  await h8.negotiate(hello([...CAPS]), 1);
  const v2frame = await h8.dispatch({ v: 2, id: 9, cap: 'fs.kv', op: 'keys', args: {} });
  check('pin.v2.rejected', v2frame.ok === false && v2frame.err.code === 'ERR_VERSION' && v2frame.err.negotiated_version === 1);
  const v2line = await h8.dispatch('{"v":2,"id":10,"cap":"speak","op":"say","args":{"text":"hi"},"ext":1}');
  check('pin.v2.lineRejected', v2line.ok === false && v2line.err.code === 'ERR_VERSION');
  const extra = await h8.dispatch({
    v: 1,
    id: 11,
    cap: 'fs.kv',
    op: 'set',
    args: { key: 'k1', value: { a: 1 }, future_hint: 'ignored', flags: { x: true } },
    trace: { span: 7 },
    meta_v9: 'zz',
  });
  check('forward.unknownFields.ok', extra.ok === true && extra.result.stored === true);
  const get1 = await h8.dispatch({ v: 1, id: 12, cap: 'fs.kv', op: 'get', args: { key: 'k1', unknown: 42 } });
  eq('forward.unknownFields.value', get1.result.value, { a: 1 });

  // =====================================================================================
  // 4. capability gating: default DENY, undeclared, refused, unknown cap/op, re-negotiate
  // =====================================================================================
  const g1 = makeHost();
  await g1.negotiate({ supported_versions: [1], declared_caps: ['fs.kv'] }, 'g1');
  const gk = await g1.dispatch({ v: 1, id: 1, cap: 'fs.kv', op: 'keys', args: {} });
  eq('gate.granted.ok', gk.ok, true);
  handlerCalls.length = 0;
  const gExec = await g1.dispatch({ v: 1, id: 2, cap: 'exec', op: 'run', args: { cmd: 'echo', argv: ['x'] } });
  check('gate.undeclared.denied', gExec.ok === false && gExec.err.code === 'ERR_CAP_DENIED');
  check('gate.undeclared.handlerNotRun', !handlerCalls.some((c) => c.cap === 'exec'));
  const gUnknown = await g1.dispatch({ v: 1, id: 3, cap: 'quantum.teleport', op: 'beam', args: {} });
  check('gate.unknownCap', gUnknown.ok === false && gUnknown.err.code === 'ERR_UNSUPPORTED_CAP' && gUnknown.err.scope === 'cap');
  const gOp = await g1.dispatch({ v: 1, id: 4, cap: 'fs.kv', op: 'explode', args: {} });
  check('gate.unknownOp', gOp.ok === false && gOp.err.code === 'ERR_UNSUPPORTED_CAP' && gOp.err.scope === 'op');
  const gHost = await g1.dispatch({ v: 1, id: 5, cap: 'host', op: 'echo', args: {} });
  check('gate.hostUnknownOp', gHost.ok === false && gHost.err.code === 'ERR_UNSUPPORTED_CAP' && gHost.err.scope === 'op');

  const g2 = makeHost({ policy: noSpeakPolicy() });
  const g2h = await g2.negotiate({ supported_versions: [1], declared_caps: ['speak'] }, 'g2');
  check('gate.hostRefused.notGranted', g2h.ok === true && g2h.result.granted_caps.length === 0);
  const g2s = await g2.dispatch({ v: 1, id: 1, cap: 'speak', op: 'say', args: { text: 'hi' } });
  check('gate.hostRefused.denied', g2s.ok === false && g2s.err.code === 'ERR_CAP_DENIED');

  const g3 = makeHost();
  await g3.negotiate(hello([...CAPS]), 'g3a');
  const g3a = await g3.dispatch({ v: 1, id: 2, cap: 'exec', op: 'run', args: { cmd: 'x' } });
  eq('gate.reneg.before', g3a.ok, true);
  await g3.negotiate({ supported_versions: [1], declared_caps: ['fs.kv'] }, 'g3b');
  const g3b = await g3.dispatch({ v: 1, id: 4, cap: 'exec', op: 'run', args: { cmd: 'x' } });
  check('gate.reneg.afterDenied', g3b.ok === false && g3b.err.code === 'ERR_CAP_DENIED');

  const g4 = makeHost();
  await g4.negotiate(hello([...CAPS]), 'g4a');
  const g4fail = await g4.negotiate({ supported_versions: [9], declared_caps: [] }, 'g4b');
  check('gate.renegFail', g4fail.ok === false && g4fail.err.code === 'ERR_UNSUPPORTED_VERSION');
  const g4after = await g4.dispatch({ v: 1, id: 3, cap: 'fs.kv', op: 'keys', args: {} });
  check('gate.renegFail.failClosed', g4after.ok === false && g4after.err.code === 'ERR_NOT_NEGOTIATED');

  // =====================================================================================
  // 5. the six primitive capabilities
  // =====================================================================================
  const p1 = makeHost();
  await p1.negotiate(hello([...CAPS]), 1);
  handlerCalls.length = 0;
  const ex = await p1.dispatch({ v: 1, id: 10, cap: 'exec', op: 'run', args: { cmd: 'echo', argv: ['a', 'b'], timeout_ms: 1000, future_flag: true } });
  check('prim.exec.ok', ex.ok === true && ex.result.exit_code === 0 && ex.result.stdout === 'ok:echo');
  eq('prim.exec.argsPassed', handlerCalls.find((c) => c.cap === 'exec').args.cmd, 'echo');
  const sp = await p1.dispatch({ v: 1, id: 11, cap: 'speak', op: 'say', args: { text: '\uc548\ub155', voice: 'v1', extra: 1 } });
  check('prim.speak.ok', sp.ok === true && sp.result.spoken === true && sp.result.chars === 2);
  const ui = await p1.dispatch({ v: 1, id: 12, cap: 'ui.render', op: 'render', args: { surface: 'main', tree: { t: 'text', v: 'hi' }, unknown: 1 } });
  check('prim.ui.ok', ui.ok === true && ui.result.rendered === true && ui.result.surface === 'main');

  const kvSet = await p1.dispatch({ v: 1, id: 20, cap: 'fs.kv', op: 'set', args: { key: 'alpha', value: { n: 1, s: ARG_MARKER } } });
  check('prim.kv.set', kvSet.ok === true && kvSet.result.stored === true && kvSet.result.bytes > 0);
  const kvGet = await p1.dispatch({ v: 1, id: 21, cap: 'fs.kv', op: 'get', args: { key: 'alpha' } });
  check('prim.kv.get', kvGet.ok === true && kvGet.result.found === true && kvGet.result.value.n === 1);
  const kvKeys = await p1.dispatch({ v: 1, id: 22, cap: 'fs.kv', op: 'keys', args: {} });
  eq('prim.kv.keys', kvKeys.result.keys, ['alpha']);
  const kvDel = await p1.dispatch({ v: 1, id: 23, cap: 'fs.kv', op: 'delete', args: { key: 'alpha' } });
  check('prim.kv.delete', kvDel.ok === true && kvDel.result.deleted === true);
  const kvGone = await p1.dispatch({ v: 1, id: 24, cap: 'fs.kv', op: 'get', args: { key: 'alpha' } });
  check('prim.kv.gone', kvGone.ok === true && kvGone.result.found === false && kvGone.result.value === null);
  const kvBig = await p1.dispatch({ v: 1, id: 30, cap: 'fs.kv', op: 'set', args: { key: 'big', value: 'x'.repeat(65) } });
  check('prim.kv.tooLarge', kvBig.ok === false && kvBig.err.code === 'ERR_LIMIT');
  const kvBadKey = await p1.dispatch({ v: 1, id: 31, cap: 'fs.kv', op: 'set', args: { key: 'bad key!', value: 1 } });
  check('prim.kv.badKey', kvBadKey.ok === false && kvBadKey.err.code === 'ERR_ARGS');
  const kvMissing = await p1.dispatch({ v: 1, id: 32, cap: 'fs.kv', op: 'set', args: { key: 'novalue' } });
  check('prim.kv.missingValue', kvMissing.ok === false && kvMissing.err.code === 'ERR_ARGS');

  const p2 = makeHost({ policy: policyWith({}, { max_keys: 2 }) });
  await p2.negotiate(hello([...CAPS]), 1);
  eq('prim.kv.cap.1', (await p2.dispatch({ v: 1, id: 1, cap: 'fs.kv', op: 'set', args: { key: 'k1', value: 1 } })).ok, true);
  eq('prim.kv.cap.2', (await p2.dispatch({ v: 1, id: 2, cap: 'fs.kv', op: 'set', args: { key: 'k2', value: 2 } })).ok, true);
  const kvCap = await p2.dispatch({ v: 1, id: 3, cap: 'fs.kv', op: 'set', args: { key: 'k3', value: 3 } });
  check('prim.kv.capacity', kvCap.ok === false && kvCap.err.code === 'ERR_LIMIT');
  eq('prim.kv.overwrite', (await p2.dispatch({ v: 1, id: 4, cap: 'fs.kv', op: 'set', args: { key: 'k1', value: 9 } })).ok, true);
  await p2.dispatch({ v: 1, id: 5, cap: 'fs.kv', op: 'delete', args: { key: 'k2' } });
  eq('prim.kv.afterDelete', (await p2.dispatch({ v: 1, id: 6, cap: 'fs.kv', op: 'set', args: { key: 'k3', value: 3 } })).ok, true);

  const p3 = makeHost({ handlers: {} });
  await p3.negotiate(hello([...CAPS]), 1);
  const p3e = await p3.dispatch({ v: 1, id: 1, cap: 'exec', op: 'run', args: { cmd: 'echo' } });
  check('prim.handlerMissing.exec', p3e.ok === false && p3e.err.code === 'ERR_UNAVAILABLE');
  const p3s = await p3.dispatch({ v: 1, id: 2, cap: 'speak', op: 'say', args: { text: 'hi' } });
  check('prim.handlerMissing.speak', p3s.ok === false && p3s.err.code === 'ERR_UNAVAILABLE');
  const p3u = await p3.dispatch({ v: 1, id: 3, cap: 'ui.render', op: 'render', args: {} });
  check('prim.handlerMissing.ui', p3u.ok === false && p3u.err.code === 'ERR_UNAVAILABLE');

  const p4 = makeHost({
    handlers: {
      'exec.run': async () => { throw new RpcError('ERR_POLICY_DENIED', 'cmd_not_allowed'); },
      'speak.say': async () => { throw new Error('boom ' + SECRET); },
    },
  });
  await p4.negotiate(hello([...CAPS]), 1);
  const p4e = await p4.dispatch({ v: 1, id: 1, cap: 'exec', op: 'run', args: { cmd: 'rm' } });
  check('prim.handlerRpcError', p4e.ok === false && p4e.err.code === 'ERR_POLICY_DENIED' && p4e.err.message === 'cmd_not_allowed');
  const p4s = await p4.dispatch({ v: 1, id: 2, cap: 'speak', op: 'say', args: { text: 'hi' } });
  check('prim.handlerGenericError', p4s.ok === false && p4s.err.code === 'ERR_INTERNAL' && p4s.err.message === 'internal');
  check('prim.handlerErrorNoLeak', !JSON.stringify(p4s).includes(SECRET) && !p4.auditJsonl.includes(SECRET));

  // =====================================================================================
  // 6. vault.inject: secret never leaves the host; injection escape refused
  // =====================================================================================
  const v1 = makeHost();
  await v1.negotiate(hello([...CAPS]), 1);
  const vi = await v1.dispatch({
    v: 1,
    id: 20,
    cap: 'vault.inject',
    op: 'inject',
    args: { handle: 'gh_token', header: 'Authorization', value: 'guest-evil', extra: 'x' },
  });
  check('vault.inject.ok', vi.ok === true);
  eq('vault.inject.result', vi.result, { handle: 'gh_token', header: 'Authorization', injectable: true });
  check('vault.inject.noSecretInResponse', !JSON.stringify(vi).includes(SECRET));
  check('vault.inject.noSecretInResultValues', !Object.values(vi.result).some((x) => String(x).includes(SECRET)));
  check('vault.inject.noSecretInAudit', !v1.auditJsonl.includes(SECRET) && !v1.auditJsonl.includes('Bearer'));

  const vk = await v1.dispatch({ v: 1, id: 21, cap: 'vault.inject', op: 'inject', args: { handle: 'other_key', header: 'Authorization' } });
  check('vault.unknownKey', vk.ok === false && vk.err.code === 'ERR_VAULT_DENIED' && vk.err.message === 'vault_key_not_allowed');
  const vh = await v1.dispatch({ v: 1, id: 22, cap: 'vault.inject', op: 'inject', args: { handle: 'gh_token', header: 'X-Evil' } });
  check('vault.headerNotAllowed', vh.ok === false && vh.err.code === 'ERR_VAULT_DENIED' && vh.err.message === 'vault_header_not_allowed');
  const vhInj = await v1.dispatch({ v: 1, id: 23, cap: 'vault.inject', op: 'inject', args: { handle: 'gh_token', header: 'Authorization\r\nX-Injected: 1' } });
  check('vault.headerCrlf', vhInj.ok === false && vhInj.err.code === 'ERR_VAULT_DENIED' && vhInj.err.message === 'vault_header_invalid');
  const vhColon = await v1.dispatch({ v: 1, id: 24, cap: 'vault.inject', op: 'inject', args: { handle: 'gh_token', header: 'Authorization: yes' } });
  check('vault.headerColon', vhColon.ok === false && vhColon.err.code === 'ERR_VAULT_DENIED');
  const hInj = await v1.dispatch({ v: 1, id: 25, cap: 'vault.inject', op: 'inject', args: { handle: 'gh_token\r\nX: 1', header: 'Authorization' } });
  check('vault.handleCrlf', hInj.ok === false && hInj.err.code === 'ERR_VAULT_DENIED' && hInj.err.message === 'vault_handle_invalid');
  const hTrav = await v1.dispatch({ v: 1, id: 26, cap: 'vault.inject', op: 'inject', args: { handle: '../gh_token', header: 'Authorization' } });
  check('vault.handleTraversal', hTrav.ok === false && hTrav.err.code === 'ERR_VAULT_DENIED');

  const vNoSecret = makeHost({ secrets: {} });
  await vNoSecret.negotiate(hello([...CAPS]), 1);
  const vns = await vNoSecret.dispatch({ v: 1, id: 1, cap: 'vault.inject', op: 'inject', args: { handle: 'gh_token', header: 'Authorization' } });
  check('vault.secretUnavailable', vns.ok === false && vns.err.code === 'ERR_VAULT_UNAVAILABLE');

  const badSecrets = ['tok\r\nX-Injected: 1', 'tok with space', 'tok\n', 't\u00f6k'];
  for (let i = 0; i < badSecrets.length; i++) {
    const s = badSecrets[i];
    const hb = makeHost({ secrets: { gh_token: s } });
    await hb.negotiate(hello([...CAPS]), 1);
    const rb = await hb.dispatch({ v: 1, id: 1, cap: 'vault.inject', op: 'inject', args: { handle: 'gh_token', header: 'Authorization' } });
    check(`vault.unsafeSecret[${i}]`, rb.ok === false && rb.err.code === 'ERR_VAULT_DENIED' && rb.err.message === 'vault_secret_unsafe');
    check(`vault.unsafeSecret[${i}].noLeak`, !JSON.stringify(rb).includes(s) && !hb.auditJsonl.includes(s) && !hb.auditJsonl.includes('X-Injected'));
  }

  const vg = makeHost();
  await vg.negotiate({ supported_versions: [1], declared_caps: ['http.fetch'] }, 1);
  const vgd = await vg.dispatch({ v: 1, id: 2, cap: 'vault.inject', op: 'inject', args: { handle: 'gh_token', header: 'Authorization' } });
  check('vault.capNotGranted', vgd.ok === false && vgd.err.code === 'ERR_CAP_DENIED');

  // =====================================================================================
  // 7. http.fetch (wk_host/0 policy reused) + host-side vault injection
  // =====================================================================================
  const f1 = makeHost();
  await f1.negotiate(hello([...CAPS]), 1);
  serverLog.length = 0;
  fetchCalls.length = 0;
  const fr = await f1.dispatch({
    v: 1,
    id: 40,
    cap: 'http.fetch',
    op: 'fetch',
    args: {
      method: 'GET',
      url: 'https://api.github.com/repos/acme/widgets',
      vault: [{ handle: 'gh_token', header: 'Authorization', value: 'guest-evil' }],
      trace: 'x',
      headers: { 'X-Evil': '1' },
    },
  });
  check('http.fetch.ok', fr.ok === true);
  eq('http.fetch.status', fr.result.status, 200);
  check('http.fetch.body', String(fr.result.body).includes('"full_name":"acme/widgets"'));
  eq('http.fetch.bytesMatch', fr.result.bytes, Buffer.byteLength(fr.result.body, 'utf8'));
  eq('http.fetch.serverAuth', serverLog.at(-1).authorization, `Bearer ${SECRET}`);
  eq('http.fetch.serverPath', serverLog.at(-1).path, '/repos/acme/widgets');
  check('http.fetch.guestValueIgnored', serverLog.at(-1).authorization !== 'guest-evil' && !serverLog.some((l) => l.authorization && l.authorization.includes('guest-evil')));
  check('http.fetch.noSecretInResponse', !JSON.stringify(fr).includes(SECRET));
  check('http.fetch.noSecretInAudit', !f1.auditJsonl.includes(SECRET) && !f1.auditJsonl.includes('Bearer'));
  check('http.fetch.bodyNotInAudit', !f1.auditJsonl.includes('acme/widgets') && !f1.auditJsonl.includes(BODY_MARKER));

  serverLog.length = 0;
  const fa = await f1.dispatch({ v: 1, id: 41, cap: 'http.fetch', op: 'fetch', args: { method: 'GET', url: 'https://api.github.com/x' } });
  check('http.fetch.anon.ok', fa.ok === true && fa.result.status === 200);
  eq('http.fetch.anon.noAuth', serverLog.at(-1).authorization, null);
  const fh = await f1.dispatch({ v: 1, id: 42, cap: 'http.fetch', op: 'fetch', args: { method: 'HEAD', url: 'https://api.github.com/repos/acme/headonly' } });
  check('http.fetch.head.ok', fh.ok === true && fh.result.status === 200 && fh.result.bytes === 0);
  const f404 = await f1.dispatch({ v: 1, id: 43, cap: 'http.fetch', op: 'fetch', args: { method: 'GET', url: 'https://api.github.com/repos/acme/missing' } });
  check('http.fetch.404', f404.ok === true && f404.result.status === 404);

  const beforeDeny = fetchCalls.length;
  const denied = [
    ['evil', { method: 'GET', url: 'https://evil.example/steal' }, 'http_domain_denied'],
    ['http', { method: 'GET', url: 'http://api.github.com/x' }, 'http_scheme_denied'],
    ['ip', { method: 'GET', url: 'https://127.0.0.1/x' }, 'http_ip_denied'],
    ['port', { method: 'GET', url: 'https://api.github.com:8443/x' }, 'http_port_denied'],
    ['creds', { method: 'GET', url: credUrl('user:pass', 'api.github.com', '/x') }, 'http_credentials_denied'],
    ['post', { method: 'POST', url: 'https://api.github.com/x' }, 'http_method_denied'],
    ['body', { method: 'GET', url: 'https://api.github.com/x', body: 'x' }, 'http_body_denied'],
    ['badurl', { method: 'GET', url: 'not a url' }, 'http_url_invalid'],
  ];
  for (const [name, args, msg] of denied) {
    const rd = await f1.dispatch({ v: 1, id: 50, cap: 'http.fetch', op: 'fetch', args });
    check(`http.fetch.denied.${name}`, rd.ok === false && rd.err.code === 'ERR_POLICY_DENIED' && rd.err.message === msg);
  }
  eq('http.fetch.denied.noFetch', fetchCalls.length, beforeDeny);

  serverLog.length = 0;
  const fr1 = await f1.dispatch({ v: 1, id: 60, cap: 'http.fetch', op: 'fetch', args: { method: 'GET', url: 'https://api.github.com/redirect-ok', vault: [{ handle: 'gh_token', header: 'Authorization' }] } });
  check('http.redirect.ok', fr1.ok === true && fr1.result.status === 200);
  eq('http.redirect.hops', serverLog.length, 2);
  check('http.redirect.reinjected', serverLog.every((l) => l.authorization === `Bearer ${SECRET}`));
  const beforeEvil = fetchCalls.length;
  const frEvil = await f1.dispatch({ v: 1, id: 61, cap: 'http.fetch', op: 'fetch', args: { method: 'GET', url: 'https://api.github.com/redirect-evil' } });
  check('http.redirect.evilDenied', frEvil.ok === false && frEvil.err.code === 'ERR_REDIRECT_DENIED' && frEvil.err.message === 'redirect_domain_denied');
  eq('http.redirect.evilNotFetched', fetchCalls.length, beforeEvil + 1);
  check('http.redirect.evilNoCall', !fetchCalls.slice(beforeEvil).some((c) => c.url.includes('evil.example')));
  const frCreds = await f1.dispatch({ v: 1, id: 62, cap: 'http.fetch', op: 'fetch', args: { method: 'GET', url: 'https://api.github.com/redirect-creds' } });
  check('http.redirect.credsDenied', frCreds.ok === false && frCreds.err.code === 'ERR_REDIRECT_DENIED' && frCreds.err.message === 'redirect_credentials_denied');
  const frLoop = await f1.dispatch({ v: 1, id: 63, cap: 'http.fetch', op: 'fetch', args: { method: 'GET', url: 'https://api.github.com/redirect-loop' } });
  check('http.redirect.loopDenied', frLoop.ok === false && frLoop.err.code === 'ERR_REDIRECT_DENIED' && frLoop.err.message === 'redirect_limit');
  const frNoLoc = await f1.dispatch({ v: 1, id: 64, cap: 'http.fetch', op: 'fetch', args: { method: 'GET', url: 'https://api.github.com/redirect-noloc' } });
  check('http.redirect.noLocation', frNoLoc.ok === false && frNoLoc.err.message === 'redirect_missing_location');
  const fr303 = await f1.dispatch({ v: 1, id: 65, cap: 'http.fetch', op: 'fetch', args: { method: 'GET', url: 'https://api.github.com/redirect-303' } });
  check('http.redirect.303ok', fr303.ok === true && fr303.result.status === 200);

  const ft = makeHost({ policy: policyWith({ timeout_ms: 80 }) });
  await ft.negotiate(hello([...CAPS]), 1);
  const t0 = performance.now();
  const frT = await ft.dispatch({ v: 1, id: 70, cap: 'http.fetch', op: 'fetch', args: { method: 'GET', url: 'https://api.github.com/hang' } });
  const elapsed = performance.now() - t0;
  check('http.timeout', frT.ok === false && frT.err.code === 'ERR_TIMEOUT' && frT.err.message === 'timeout');
  check('http.timeout.bounded', elapsed < 2000, elapsed);

  const fb = makeHost({ policy: policyWith({ max_response_bytes: 64 }) });
  await fb.negotiate(hello([...CAPS]), 1);
  const frB = await fb.dispatch({ v: 1, id: 71, cap: 'http.fetch', op: 'fetch', args: { method: 'GET', url: 'https://api.github.com/big' } });
  check('http.tooLarge', frB.ok === false && frB.err.code === 'ERR_RESPONSE_TOO_LARGE');

  const fv = makeHost();
  await fv.negotiate({ supported_versions: [1], declared_caps: ['http.fetch'] }, 1);
  const beforeV = fetchCalls.length;
  const frV = await fv.dispatch({ v: 1, id: 72, cap: 'http.fetch', op: 'fetch', args: { method: 'GET', url: 'https://api.github.com/x', vault: [{ handle: 'gh_token', header: 'Authorization' }] } });
  check('http.vaultCapNotGranted', frV.ok === false && frV.err.code === 'ERR_CAP_DENIED');
  eq('http.vaultCapNotGranted.noFetch', fetchCalls.length, beforeV);

  const frVI = await f1.dispatch({ v: 1, id: 73, cap: 'http.fetch', op: 'fetch', args: { method: 'GET', url: 'https://api.github.com/x', vault: [] } });
  check('http.vaultEmpty', frVI.ok === false && frVI.err.code === 'ERR_ARGS');
  const frVI2 = await f1.dispatch({ v: 1, id: 74, cap: 'http.fetch', op: 'fetch', args: { method: 'GET', url: 'https://api.github.com/x', vault: [{ handle: 'gh_token', header: 'Authorization' }, { handle: 'gh_token', header: 'Authorization' }] } });
  check('http.vaultTwo', frVI2.ok === false && frVI2.err.code === 'ERR_ARGS');
  const frVI3 = await f1.dispatch({ v: 1, id: 75, cap: 'http.fetch', op: 'fetch', args: { method: 'GET', url: 'https://api.github.com/x', vault: [{ handle: 'gh_token', header: 'X-Evil' }] } });
  check('http.vaultHeaderDenied', frVI3.ok === false && frVI3.err.code === 'ERR_VAULT_DENIED');

  const fnd = makeHost({ policy: { capabilities: { 'http.fetch': { domains: [] } } } });
  await fnd.negotiate({ supported_versions: [1], declared_caps: ['http.fetch'] }, 1);
  const frND = await fnd.dispatch({ v: 1, id: 76, cap: 'http.fetch', op: 'fetch', args: { method: 'GET', url: 'https://api.github.com/x' } });
  check('http.noDomains', frND.ok === false && frND.err.code === 'ERR_POLICY_DENIED' && frND.err.message === 'http_no_domains_in_policy');

  // =====================================================================================
  // 8. audit invariants + single audit write point
  // =====================================================================================
  const entries = f1.auditEntries;
  check('audit.nonEmpty', entries.length > 20, entries.length);
  check('audit.seqContiguous', entries.every((e, i) => e.seq === i + 1));
  check('audit.fieldsExact', entries.every((e) => JSON.stringify(Object.keys(e)) === JSON.stringify(AUDIT_FIELDS)));
  check('audit.decisionValues', entries.every((e) => e.decision === 'allow' || e.decision === 'deny'));
  check('audit.denyHasErrCode', entries.every((e) => (e.decision === 'deny' ? typeof e.err === 'string' && e.err.startsWith('ERR_') : e.err === null)));
  check('audit.tsNumbers', entries.every((e) => typeof e.ts === 'number' && Number.isFinite(e.ts)));
  check('audit.msNonNegative', entries.every((e) => typeof e.ms === 'number' && e.ms >= 0));
  check('audit.argBytesNumber', entries.every((e) => Number.isInteger(e.arg_bytes) && e.arg_bytes >= 0));
  const fetchEntry = entries.find((e) => e.cap === 'http.fetch' && e.op === 'fetch' && e.decision === 'allow');
  check('audit.argBytesPositive', Boolean(fetchEntry) && fetchEntry.arg_bytes > 0);
  check('audit.noArgValues', !f1.auditJsonl.includes('acme/widgets') && !f1.auditJsonl.includes('gh_token') && !f1.auditJsonl.includes(BODY_MARKER));

  tmpDir = mkdtempSync(path.join(os.tmpdir(), 'wk-host-rpc-'));
  const auditFile = path.join(tmpDir, 'audit.jsonl');
  const a1 = makeHost({ auditFile, session: 'sess-A', now: () => 1700000000000 });
  await a1.negotiate({ supported_versions: [1], declared_caps: ['fs.kv'] }, 'a1');
  await a1.dispatch({ v: 1, id: 2, cap: 'fs.kv', op: 'set', args: { key: 'ak', value: ARG_MARKER } });
  await a1.dispatch({ v: 1, id: 3, cap: 'exec', op: 'run', args: { cmd: 'x' } });
  const lines1 = readFileSync(auditFile, 'utf8').trim().split('\n').map((l) => JSON.parse(l));
  eq('auditFile.lines', lines1.length, 3);
  eq('auditFile.seq', lines1.map((e) => e.seq), [1, 2, 3]);
  check('auditFile.session', lines1.every((e) => e.session === 'sess-A'));
  eq('auditFile.ts', lines1[0].ts, 1700000000000);
  check('auditFile.noArgValue', !readFileSync(auditFile, 'utf8').includes(ARG_MARKER));
  check('auditFile.denyLine', lines1[2].decision === 'deny' && lines1[2].err === 'ERR_CAP_DENIED');
  const a2 = makeHost({ auditFile, session: 'sess-B' });
  await a2.negotiate({ supported_versions: [1], declared_caps: ['fs.kv'] }, 'b1');
  await a2.dispatch({ v: 1, id: 2, cap: 'fs.kv', op: 'keys', args: {} });
  const lines2 = readFileSync(auditFile, 'utf8').trim().split('\n').map((l) => JSON.parse(l));
  eq('auditFile.appendOnly', lines2.length, 5);
  eq('auditFile.seqContinues', lines2.map((e) => e.seq), [1, 2, 3, 4, 5]);
  check('auditFile.sessions', lines2[3].session === 'sess-B' && lines2[4].session === 'sess-B');

  const src = readFileSync(path.join(here, 'wk_host_rpc.mjs'), 'utf8');
  eq('singleAudit.recordDefCount', (src.match(/\n  #record\(e\) \{/g) || []).length, 1);
  eq('singleAudit.recordCallsiteCount', (src.match(/this\.#record\(/g) || []).length, 1);
  eq('singleAudit.appendCallsiteCount', (src.match(/appendFileSync\(/g) || []).length, 1);
  const dispatchAt = src.indexOf('async dispatch(');
  const recordCallAt = src.indexOf('this.#record(');
  const recordDefAt = src.indexOf('\n  #record(');
  check('singleAudit.insideDispatch', dispatchAt >= 0 && recordCallAt > dispatchAt && recordCallAt < recordDefAt && recordDefAt > dispatchAt);
  eq('singleAudit.onlyOnceBetween', (src.slice(dispatchAt, recordDefAt).match(/this\.#record\(/g) || []).length, 1);

  // =====================================================================================
  // 9. legacy wk_host/0 (#1534) http.fetch compatibility adapter
  // =====================================================================================
  const c1 = makeHost();
  const adapter = new WkHost0FetchAdapter(c1);
  const legacyReq = JSON.stringify({
    method: 'GET',
    url: 'https://api.github.com/repos/acme/widgets',
    vault: [{ handle: 'gh_token', header: 'Authorization' }],
    legacy_extra_field: { a: 1 },
  });
  serverLog.length = 0;
  const lr = await adapter.fetchCapability(legacyReq);
  eq('compat.resultKeys', Object.keys(lr), ['decision', 'err', 'code', 'status', 'bytes', 'body']);
  eq('compat.decision', lr.decision, 'allow');
  eq('compat.code', lr.code, 0);
  eq('compat.err', lr.err, null);
  eq('compat.status', lr.status, 200);
  check('compat.body', String(lr.body).includes('"full_name":"acme/widgets"'));
  eq('compat.authHeader', serverLog.at(-1).authorization, `Bearer ${SECRET}`);
  check('compat.noSecret', !JSON.stringify(lr).includes(SECRET) && !c1.auditJsonl.includes(SECRET));
  const compatHello = c1.auditEntries.find((e) => e.cap === 'host');
  check('compat.helloAudited', Boolean(compatHello) && compatHello.op === 'hello' && compatHello.decision === 'allow');
  eq('compat.grantedCaps', c1.negotiated.granted_caps, ['http.fetch', 'vault.inject']);
  const beforeCompatDeny = fetchCalls.length;
  const lrDeny = await adapter.fetchCapability({ method: 'GET', url: 'https://evil.example/x' });
  check('compat.deny', lrDeny.decision === 'deny' && lrDeny.code === -1 && lrDeny.err === 'http_domain_denied' && lrDeny.status === null);
  const lrPost = await adapter.fetchCapability({ method: 'POST', url: 'https://api.github.com/x' });
  check('compat.postDeny', lrPost.decision === 'deny' && lrPost.code === -1 && lrPost.err === 'http_method_denied');
  const lrBad = await adapter.fetchCapability('{broken');
  check('compat.badJson', lrBad.decision === 'deny' && lrBad.code === -3 && lrBad.err === 'invalid_json');
  eq('compat.deniedNoFetch', fetchCalls.length, beforeCompatDeny);
  const lr404 = await adapter.fetchCapability({ method: 'GET', url: 'https://api.github.com/repos/acme/missing' });
  check('compat.404', lr404.decision === 'allow' && lr404.status === 404 && lr404.code === 0);

  // module-level negotiate/dispatch helpers
  const mh = makeHost();
  const mr = await negotiate(mh, hello(['fs.kv']));
  check('module.negotiate', mr.ok === true && mr.result.granted_caps[0] === 'fs.kv');
  const md = await dispatch(mh, { v: 1, id: 1, cap: 'fs.kv', op: 'keys', args: {} });
  check('module.dispatch', md.ok === true && Array.isArray(md.result.keys));

  // =====================================================================================
  // 10. redteam regression F-02: vault allowed_domains binding + cross-origin redirect strip
  // =====================================================================================
  const domainPolicy = basePolicy();
  domainPolicy.capabilities['http.fetch'].domains = ['api.github.com', '*.example.com', 'example.com'];

  // (a) a secret bound to api.github.com is refused for another policy-allowed domain
  const boundHost = makeHost({ policy: domainPolicy, secrets: { gh_token: { value: SECRET, allowed_domains: ['api.github.com'] } } });
  await boundHost.negotiate(hello([...CAPS]), 1);
  const f02Before = fetchCalls.length;
  const bBlocked = await boundHost.dispatch({ v: 1, id: 90, cap: 'http.fetch', op: 'fetch', args: { method: 'GET', url: 'https://sub.example.com/x', vault: [{ handle: 'gh_token', header: 'Authorization' }] } });
  check('f02.vaultDomainBlocked', bBlocked.ok === false && bBlocked.err.code === 'ERR_VAULT_DENIED' && bBlocked.err.message === 'vault_domain_not_allowed');
  eq('f02.vaultDomainBlocked.noFetch', fetchCalls.length, f02Before);
  check('f02.vaultDomainBlocked.noLeak', !JSON.stringify(bBlocked).includes(SECRET) && !boundHost.auditJsonl.includes(SECRET));

  // (b) the bound domain receives the header; metadata-only vault.inject still works
  serverLog.length = 0;
  const bAllowed = await boundHost.dispatch({ v: 1, id: 91, cap: 'http.fetch', op: 'fetch', args: { method: 'GET', url: 'https://api.github.com/x', vault: [{ handle: 'gh_token', header: 'Authorization' }] } });
  check('f02.vaultDomainAllowed', bAllowed.ok === true && bAllowed.result.status === 200);
  eq('f02.vaultDomainAllowed.auth', serverLog.at(-1).authorization, `Bearer ${SECRET}`);
  const bMeta = await boundHost.dispatch({ v: 1, id: 92, cap: 'vault.inject', op: 'inject', args: { handle: 'gh_token', header: 'Authorization' } });
  check('f02.vaultInjectMetadata', bMeta.ok === true && bMeta.result.injectable === true && !JSON.stringify(bMeta).includes(SECRET));

  // (c) cross-origin redirect: hop 1 carries the secret, hop 2 (different origin) does NOT
  const unboundHost = makeHost({ policy: domainPolicy });
  await unboundHost.negotiate(hello([...CAPS]), 1);
  serverLog.length = 0;
  fetchCalls.length = 0;
  const bCross = await unboundHost.dispatch({ v: 1, id: 93, cap: 'http.fetch', op: 'fetch', args: { method: 'GET', url: 'https://api.github.com/redirect-cross', vault: [{ handle: 'gh_token', header: 'Authorization' }] } });
  check('f02.crossRedirect.ok', bCross.ok === true && bCross.result.status === 200);
  eq('f02.crossRedirect.hops', fetchCalls.length, 2);
  eq('f02.crossRedirect.host1', fetchCalls[0].host, 'api.github.com');
  eq('f02.crossRedirect.host2', fetchCalls[1].host, 'sub.example.com');
  eq('f02.crossRedirect.authHop1', fetchCalls[0].authorization, `Bearer ${SECRET}`);
  eq('f02.crossRedirect.authHop2Stripped', fetchCalls[1].authorization, null);
  eq('f02.crossRedirect.serverHop2Auth', serverLog.at(-1).authorization, null);
  check('f02.crossRedirect.noLeakInAudit', !unboundHost.auditJsonl.includes(SECRET) && !unboundHost.auditJsonl.includes('Bearer'));

  // (d) a bound secret redirecting cross-origin is also stripped on the second hop
  serverLog.length = 0;
  fetchCalls.length = 0;
  const bBoundCross = await boundHost.dispatch({ v: 1, id: 94, cap: 'http.fetch', op: 'fetch', args: { method: 'GET', url: 'https://api.github.com/redirect-cross', vault: [{ handle: 'gh_token', header: 'Authorization' }] } });
  check('f02.boundCross.ok', bBoundCross.ok === true && bBoundCross.result.status === 200);
  eq('f02.boundCross.authHop1', fetchCalls[0].authorization, `Bearer ${SECRET}`);
  eq('f02.boundCross.authHop2Stripped', fetchCalls[1].authorization, null);

  // (e) wildcard allowed_domains: one extra label only, never the bare suffix
  const wildHost = makeHost({ policy: domainPolicy, secrets: { gh_token: { value: SECRET, allowed_domains: ['*.example.com'] } } });
  await wildHost.negotiate(hello([...CAPS]), 1);
  const wAllowed = await wildHost.dispatch({ v: 1, id: 95, cap: 'http.fetch', op: 'fetch', args: { method: 'GET', url: 'https://sub.example.com/x', vault: [{ handle: 'gh_token', header: 'Authorization' }] } });
  check('f02.wildcard.allowed', wAllowed.ok === true && wAllowed.result.status === 200);
  const wBare = await wildHost.dispatch({ v: 1, id: 96, cap: 'http.fetch', op: 'fetch', args: { method: 'GET', url: 'https://example.com/x', vault: [{ handle: 'gh_token', header: 'Authorization' }] } });
  check('f02.wildcard.bareSuffixDenied', wBare.ok === false && wBare.err.code === 'ERR_VAULT_DENIED' && wBare.err.message === 'vault_domain_not_allowed');

  // (f) malformed allowed_domains is fail-closed
  const badBindHost = makeHost({ policy: domainPolicy, secrets: { gh_token: { value: SECRET, allowed_domains: 'api.github.com' } } });
  await badBindHost.negotiate(hello([...CAPS]), 1);
  const bBad = await badBindHost.dispatch({ v: 1, id: 97, cap: 'http.fetch', op: 'fetch', args: { method: 'GET', url: 'https://api.github.com/x', vault: [{ handle: 'gh_token', header: 'Authorization' }] } });
  check('f02.badDomainPolicy', bBad.ok === false && bBad.err.code === 'ERR_VAULT_DENIED' && bBad.err.message === 'vault_domain_policy_invalid');

  const report = {
    suite: 'wk_host_rpc',
    node: process.version,
    v8: process.versions.v8,
    pass,
    fail,
    failures,
    ranAt: new Date().toISOString(),
  };
  console.log(JSON.stringify(report));
  process.exitCode = fail === 0 ? 0 : 1;
} finally {
  for (const s of sockets) s.destroy();
  await new Promise((resolve) => server.close(resolve));
  if (tmpDir) {
    try { rmSync(tmpDir, { recursive: true, force: true }); } catch { /* ignore */ }
  }
}
