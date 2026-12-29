// test_trace_ring.mjs — wk_host/1 trace.span / profile_mark / mandatory_span contract tests
// (Node 24, zero deps, ESM). usage: node test_trace_ring.mjs
//
// Secret hygiene: vault secrets and payload markers are generated at runtime (never a literal
// in this file) and no failure detail ever prints them.

import { readFileSync } from 'node:fs';
import { randomBytes } from 'node:crypto';
import http from 'node:http';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { threadId } from 'node:worker_threads';
import {
  TraceRing,
  TRACE_SCHEMA,
  SPAN_FIELDS,
  MANDATORY_SPANS,
  SPAN_STATUSES,
  DEFAULT_CAPACITY,
  MAX_CAPACITY,
  monotonicUs,
  isMandatorySpan,
  NOOP_HANDLE,
} from './trace_ring.mjs';
import { RpcHost, AUDIT_FIELDS } from '../wk-host-rpc-v1/wk_host_rpc.mjs';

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
const BODY_MARKER = 'WKBODYMARKER_' + randomBytes(6).toString('hex');

// Deterministic injected clock for exact durations.
let T = 0;
const clock = () => T;
function rec(ring, name, dur, status = 'ok', opts = {}) {
  const h = ring.startSpan(name, opts);
  T += dur;
  h.end(status);
  return h;
}

// ---- mock HTTP server (same approach as experiments/wk-host-rpc-v1/test_wk_host_rpc.mjs) --
const repoBody = JSON.stringify({ full_name: 'acme/widgets', marker: BODY_MARKER });
const serverLog = [];
const server = http.createServer((req, res) => {
  const u = new URL(req.url, 'http://127.0.0.1');
  serverLog.push({ path: u.pathname, method: req.method });
  if (u.pathname === '/repos/acme/widgets') {
    res.writeHead(200, { 'content-type': 'application/json' });
    res.end(repoBody);
    return;
  }
  res.writeHead(404);
  res.end('{"message":"Not Found"}');
});
const sockets = new Set();
server.on('connection', (s) => {
  sockets.add(s);
  s.on('close', () => sockets.delete(s));
});
await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
const port = server.address().port;

async function mockFetch(url, init) {
  const u = new URL(String(url));
  if (u.hostname !== 'api.github.com') return new Response('BLOCKED', { status: 200 });
  const target = new URL(u.pathname + u.search, `http://127.0.0.1:${port}`);
  return await fetch(target, {
    method: init.method,
    headers: new Headers(init.headers),
    redirect: 'manual',
    signal: init.signal,
  });
}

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

try {
  // =====================================================================================
  // 0. ABI surface: schema name, span fields, mandatory set, exports
  // =====================================================================================
  eq('abi.schema', TRACE_SCHEMA, 'wk_host.trace.span/1');
  eq('abi.fields', [...SPAN_FIELDS], [
    'seq', 'tid', 'span_id', 'parent_id', 'name', 'start_us', 'dur_us', 'status', 'mandatory',
  ]);
  eq('abi.mandatorySpans', [...MANDATORY_SPANS], ['gate.check', 'asr.decode', 'vault.inject', 'http.fetch']);
  check('abi.mandatoryFrozen', Object.isFrozen(MANDATORY_SPANS) && Object.isFrozen(SPAN_FIELDS));
  check('abi.statuses', SPAN_STATUSES.includes('ok') && SPAN_STATUSES.includes('error')
    && SPAN_STATUSES.includes('denied') && SPAN_STATUSES.includes('cancelled'));
  check('abi.isMandatorySpan', isMandatorySpan('gate.check') && isMandatorySpan('http.fetch')
    && !isMandatorySpan('ui.tick') && !isMandatorySpan(null));
  check('abi.exports', typeof TraceRing === 'function' && typeof monotonicUs === 'function'
    && typeof NOOP_HANDLE === 'object' && Object.isFrozen(NOOP_HANDLE));

  // =====================================================================================
  // 1. Fixed-size ring: wrap-around, dropped_spans, monotonic seq, snapshot isolation
  // =====================================================================================
  T = 0;
  const ring = new TraceRing({ capacity: 4, clock });
  eq('ring.capacity', ring.capacity, 4);
  eq('ring.allocationsFixed', ring.allocations, 4);
  rec(ring, 'a', 10);
  rec(ring, 'b', 20);
  rec(ring, 'c', 30);
  eq('ring.under.count', ring.count, 3);
  eq('ring.under.dropped', ring.dropped_spans, 0);
  eq('ring.under.seqs', ring.snapshot().map((s) => s.seq), [1, 2, 3]);
  rec(ring, 'd', 40);
  eq('ring.full.count', ring.count, 4);
  eq('ring.full.dropped', ring.dropped_spans, 0);
  eq('ring.full.seqs', ring.snapshot().map((s) => s.seq), [1, 2, 3, 4]);
  rec(ring, 'e', 50);
  eq('ring.wrap.count', ring.count, 4);
  eq('ring.wrap.dropped', ring.dropped_spans, 1);
  eq('ring.wrap.seqs', ring.snapshot().map((s) => s.seq), [2, 3, 4, 5]);
  eq('ring.wrap.names', ring.snapshot().map((s) => s.name), ['b', 'c', 'd', 'e']);
  for (const nm of ['f', 'g', 'h', 'i', 'j']) rec(ring, nm, 5);
  eq('ring.wrap10.count', ring.count, 4);
  eq('ring.wrap10.dropped', ring.dropped_spans, 6);
  eq('ring.wrap10.total', ring.total_spans, 10);
  eq('ring.wrap10.seqs', ring.snapshot().map((s) => s.seq), [7, 8, 9, 10]);
  eq('ring.wrap10.names', ring.snapshot().map((s) => s.name), ['g', 'h', 'i', 'j']);
  check('ring.countersSum', ring.count + ring.dropped_spans === ring.total_spans);
  eq('ring.seqGetter', ring.seq, 10);
  eq('ring.allocationsStillFixed', ring.allocations, 4);
  const snapA = ring.snapshot();
  snapA[0].name = 'mutated';
  eq('ring.snapshotIsolated', ring.snapshot()[0].name, 'g');
  eq('ring.snapshotFields', Object.keys(ring.snapshot()[0]), [...SPAN_FIELDS]);
  eq('ring.invalidCapacityZero', new TraceRing({ capacity: 0 }).capacity, DEFAULT_CAPACITY);
  eq('ring.invalidCapacityBig', new TraceRing({ capacity: MAX_CAPACITY + 1 }).capacity, DEFAULT_CAPACITY);
  eq('ring.invalidCapacityFloat', new TraceRing({ capacity: 2.5 }).capacity, DEFAULT_CAPACITY);
  eq('ring.smallCapacity', new TraceRing({ capacity: 1 }).capacity, 1);

  // =====================================================================================
  // 2. OFF: ordinary spans skipped O(1) (shared frozen no-op) vs mandatory spans recorded
  // =====================================================================================
  T = 0;
  const off = new TraceRing({ capacity: 16, enabled: false, clock });
  eq('off.defaultEnabledFalse', off.enabled, false);
  const noop = off.startSpan('ordinary.work');
  check('off.ordinaryReturnsSharedNoop', noop === NOOP_HANDLE && Object.isFrozen(noop));
  eq('off.noopEnd', noop.end('ok'), false);
  eq('off.ordinarySkipped', off.count, 0);
  eq('off.ordinarySkippedSeq', off.seq, 0);
  const syncVal = off.spanSync('ordinary.work', () => { T += 5; return 42; });
  check('off.spanSyncStillRuns', syncVal === 42 && off.count === 0);
  const asyncVal = await off.span('ordinary.async', async () => { T += 3; return 'ok'; });
  check('off.spanAsyncStillRuns', asyncVal === 'ok' && off.count === 0);
  eq('off.ordinaryMarkSkipped', off.mark('ui.tick'), null);
  eq('off.markSkippedCount', off.count, 0);

  T = 0;
  for (let i = 0; i < MANDATORY_SPANS.length; i++) rec(off, MANDATORY_SPANS[i], 10 + i);
  eq('off.mandatoryCount', off.count, 4);
  eq('off.mandatoryNames', off.snapshot().map((s) => s.name), [...MANDATORY_SPANS]);
  check('off.mandatoryAllFlagged', off.snapshot().every((s) => s.mandatory === true));
  eq('off.mandatoryDurations', off.snapshot().map((s) => s.dur_us), [10, 11, 12, 13]);

  rec(off, 'custom.forced', 7, 'ok', { mandatory: true });
  eq('off.explicitMandatoryRecorded', off.count, 5);
  eq('off.explicitMandatoryFlag', off.snapshot().at(-1).mandatory, true);
  rec(off, 'ordinary.work', 3);
  eq('off.ordinaryStillSkipped', off.count, 5);
  const mid = off.mark('http.fetch');
  check('off.markMandatoryRecorded', Number.isInteger(mid) && off.count === 6
    && off.snapshot().at(-1).dur_us === 0 && off.snapshot().at(-1).name === 'http.fetch');
  eq('off.markOrdinarySkippedAgain', off.mark('ui.tick'), null);

  eq('off.configureOn', off.configure({ enabled: true }), true);
  rec(off, 'ordinary.work', 4);
  eq('on.ordinaryRecorded', off.snapshot().at(-1).name, 'ordinary.work');
  eq('on.ordinaryMandatoryFalse', off.snapshot().at(-1).mandatory, false);
  eq('off.configureOff', off.configure({ enabled: false }), false);
  const beforeOffCount = off.count;
  rec(off, 'ordinary.work', 4);
  eq('off.ordinarySkippedAfterToggle', off.count, beforeOffCount);
  rec(off, 'gate.check', 2);
  eq('off.mandatoryRecordedAfterToggle', off.count, beforeOffCount + 1);
  const offSeqs = off.snapshot().map((s) => s.seq);
  check('off.seqMonotonicAcrossToggle', offSeqs.every((s, i) => i === 0 || s > offSeqs[i - 1]));

  // Begun while ON, turned OFF before end: ordinary span is not stored.
  T = 0;
  const flip = new TraceRing({ capacity: 4, clock });
  const lateH = flip.startSpan('late.ordinary');
  flip.enabled = false;
  T += 9;
  lateH.end('ok');
  eq('flip.ordinaryDroppedWhenOffAtEnd', flip.count, 0);

  // profile_mark on an enabled ring: zero-duration span under the currently open span.
  T = 0;
  const mr = new TraceRing({ capacity: 8, clock });
  const outer = mr.beginSpan('outer.span');
  check('mark.beginSpanAlias', outer.span_id > 0 && outer.name === 'outer.span');
  T += 5;
  const markId = mr.mark('profile.mark');
  check('mark.zeroDur', Number.isInteger(markId) && mr.snapshot().at(-1).name === 'profile.mark'
    && mr.snapshot().at(-1).dur_us === 0);
  eq('mark.parentIsOpenSpan', mr.snapshot().at(-1).parent_id, outer.span_id);
  T += 5;
  outer.end('ok');
  const dt = new TraceRing({ capacity: 2 });
  const dh = dt.startSpan('default.tid');
  dh.end('ok');
  eq('default.tidIsThreadId', dt.snapshot()[0].tid, threadId);
  off.spanSync('asr.decode', () => 'x');
  eq('off.spanSyncMandatoryRecorded', off.snapshot().at(-1).name, 'asr.decode');
  eq('off.spanSyncMandatoryStatus', off.snapshot().at(-1).status, 'ok');

  // =====================================================================================
  // 3. Privacy: no secret / payload / argument body can enter a span (0 B)
  // =====================================================================================
  T = 0;
  const priv = new TraceRing({ capacity: 8, clock });
  const secretNameH = priv.startSpan(SECRET, {
    args: { body: BODY_MARKER, secret: SECRET },
    payload: BODY_MARKER,
    value: SECRET,
    header: SECRET,
  });
  T += 10;
  secretNameH.end(SECRET); // invalid status is normalized, never stored raw
  const privSnap = priv.snapshot();
  eq('privacy.invalidNameSanitized', privSnap[0].name, 'invalid');
  eq('privacy.statusNormalized', privSnap[0].status, 'ok');
  eq('privacy.fieldsOnly', Object.keys(privSnap[0]), [...SPAN_FIELDS]);
  check('privacy.noSecretInJsonl', !priv.toJsonl().includes(SECRET));
  check('privacy.noBodyInJsonl', !priv.toJsonl().includes(BODY_MARKER));
  check('privacy.noPayloadKeys', !/"(args|payload|value|secret|header|body)"/.test(priv.toJsonl()));
  rec(priv, 'http.fetch', 5);
  eq('privacy.validNameKept', priv.snapshot().at(-1).name, 'http.fetch');

  // =====================================================================================
  // 4. Nesting (parent_id), tid isolation, statuses, error propagation
  // =====================================================================================
  T = 0;
  const nest = new TraceRing({ capacity: 32, clock });
  const A = nest.startSpan('root.a', { tid: 1 });
  T += 10;
  const B = nest.startSpan('child.b', { tid: 1 });
  T += 5;
  const C = nest.startSpan('grand.c', { tid: 1 });
  T += 2;
  C.end('ok');
  T += 3;
  B.end('ok');
  T += 1;
  const D = nest.startSpan('sib.d', { tid: 1 });
  T += 4;
  D.end('cancelled');
  A.end('ok');
  const E = nest.startSpan('other.tid', { tid: 2 });
  T += 7;
  const F = nest.startSpan('other.child', { tid: 2 });
  T += 3;
  F.end('ok');
  E.end('ok');
  const byName = Object.fromEntries(nest.snapshot().map((s) => [s.name, s]));
  eq('nest.rootParentNull', byName['root.a'].parent_id, null);
  eq('nest.childParentRoot', byName['child.b'].parent_id, A.span_id);
  eq('nest.grandParentChild', byName['grand.c'].parent_id, B.span_id);
  eq('nest.siblingParentRoot', byName['sib.d'].parent_id, A.span_id);
  check('nest.idsIncrease', A.span_id < B.span_id && B.span_id < C.span_id && C.span_id < D.span_id);
  eq('nest.otherTidRootParent', byName['other.tid'].parent_id, null);
  eq('nest.otherTidChildParent', byName['other.child'].parent_id, E.span_id);
  eq('nest.otherTidValue', byName['other.tid'].tid, 2);
  eq('nest.rootTidValue', byName['root.a'].tid, 1);
  eq('nest.cancelledStatus', byName['sib.d'].status, 'cancelled');
  eq('nest.durations', [byName['root.a'].dur_us, byName['child.b'].dur_us, byName['grand.c'].dur_us], [25, 10, 2]);
  eq('nest.childStartAfterParent', byName['child.b'].start_us >= byName['root.a'].start_us, true);
  eq('nest.childEndsBeforeParent', byName['child.b'].start_us + byName['child.b'].dur_us <= byName['root.a'].start_us + byName['root.a'].dur_us, true);

  // double end is idempotent
  const dbl = nest.startSpan('double.end', { tid: 3 });
  T += 1;
  eq('nest.firstEnd', dbl.end('ok'), true);
  eq('nest.secondEnd', dbl.end('error'), false);
  eq('nest.doubleEndCount', nest.snapshot().filter((s) => s.name === 'double.end').length, 1);

  // explicit parent_id and tid override
  const ex = nest.startSpan('explicit.parent', { tid: 9, parent_id: null });
  T += 1;
  ex.end('ok');
  const exChild = nest.startSpan('explicit.child', { tid: 9, parent_id: 777 });
  T += 1;
  exChild.end('ok');
  eq('nest.explicitNotNull', nest.snapshot().find((s) => s.name === 'explicit.child').parent_id, 777);
  eq('nest.explicitTid', nest.snapshot().find((s) => s.name === 'explicit.child').tid, 9);

  // async span helper: nesting, error rethrow, error status
  await nest.span('async.parent', async () => {
    await nest.span('async.child', async () => { T += 2; return 'inner'; });
    T += 1;
    return 'outer';
  });
  const asyncParent = nest.snapshot().find((s) => s.name === 'async.parent');
  const asyncChild = nest.snapshot().find((s) => s.name === 'async.child');
  eq('nest.asyncParentOk', asyncParent.status, 'ok');
  eq('nest.asyncChildParent', asyncChild.parent_id, asyncParent.span_id);
  eq('nest.asyncParentDur', asyncParent.dur_us, 3);
  let caught = null;
  try {
    await nest.span('async.fail', async () => { T += 1; throw new Error('boom'); });
  } catch (e) {
    caught = e;
  }
  check('nest.errorRethrown', caught instanceof Error && caught.message === 'boom');
  eq('nest.errorStatus', nest.snapshot().find((s) => s.name === 'async.fail').status, 'error');
  let syncCaught = null;
  try {
    nest.spanSync('sync.fail', () => { T += 1; throw new Error('sync-boom'); });
  } catch (e) {
    syncCaught = e;
  }
  check('nest.syncErrorRethrown', syncCaught instanceof Error && syncCaught.message === 'sync-boom');
  eq('nest.syncErrorStatus', nest.snapshot().find((s) => s.name === 'sync.fail').status, 'error');

  // =====================================================================================
  // 5. Single monotonic time axis (microseconds)
  // =====================================================================================
  const mono = new TraceRing({ capacity: 8 });
  const m1 = mono.startSpan('m.one');
  const m2 = mono.startSpan('m.two');
  m2.end('ok');
  m1.end('ok');
  const mSnap = mono.snapshot();
  const M1 = mSnap.find((s) => s.name === 'm.one');
  const M2 = mSnap.find((s) => s.name === 'm.two');
  check('axis.startUsInteger', mSnap.every((s) => Number.isInteger(s.start_us) && s.start_us >= 0));
  check('axis.durUsInteger', mSnap.every((s) => Number.isInteger(s.dur_us) && s.dur_us >= 0));
  check('axis.monotonicStart', M2.start_us >= M1.start_us);
  eq('axis.childParentLinked', M2.parent_id, M1.span_id);
  check('axis.childWithinParentWindow', M2.start_us >= M1.start_us
    && M2.start_us + M2.dur_us <= M1.start_us + M1.dur_us);
  const mono2 = new TraceRing({ capacity: 4 });
  const mm = mono2.startSpan('m.thread2', { tid: 7 });
  mm.end('ok');
  check('axis.sameAxisAcrossThreads', mono2.snapshot()[0].start_us >= M1.start_us
    && mono2.snapshot()[0].tid === 7);
  check('axis.monotonicUsFunction', Number.isInteger(monotonicUs()) && monotonicUs() >= 0);

  // =====================================================================================
  // 6. Per-thread summary view: count / total_us / max_us / avg_us
  // =====================================================================================
  T = 0;
  const sum = new TraceRing({ capacity: 16, clock });
  rec(sum, 's1', 100, 'ok', { tid: 1 });
  rec(sum, 's2', 300, 'ok', { tid: 1 });
  rec(sum, 's3', 50, 'ok', { tid: 2 });
  rec(sum, 's4', 1, 'ok', { tid: 3 });
  rec(sum, 's5', 2, 'ok', { tid: 3 });
  const sb = sum.summarizeByThread();
  eq('summary.tid1', sb['1'], { tid: 1, count: 2, total_us: 400, max_us: 300, avg_us: 200 });
  eq('summary.tid2', sb['2'], { tid: 2, count: 1, total_us: 50, max_us: 50, avg_us: 50 });
  eq('summary.tid3Rounding', sb['3'], { tid: 3, count: 2, total_us: 3, max_us: 2, avg_us: 1.5 });
  eq('summary.keysOrder', Object.keys(sb['1']), ['tid', 'count', 'total_us', 'max_us', 'avg_us']);
  eq('summary.keyOrder', Object.keys(sb), ['1', '2', '3']);
  eq('summary.empty', new TraceRing({ capacity: 2 }).summarizeByThread(), {});

  T = 0;
  const sumWrap = new TraceRing({ capacity: 3, clock });
  for (let i = 0; i < 5; i++) rec(sumWrap, 'w' + i, 10, 'ok', { tid: 10 });
  eq('summary.wrapCount', sumWrap.count, 3);
  eq('summary.wrapView', sumWrap.summarizeByThread()['10'], { tid: 10, count: 3, total_us: 30, max_us: 10, avg_us: 10 });

  // =====================================================================================
  // 7. wk_host_rpc.mjs optional { trace } wiring (mandatory spans, audit untouched)
  // =====================================================================================
  // 7a. No trace option: baseline behavior, audit seq 1..N.
  serverLog.length = 0;
  const h0 = new RpcHost({ policy: basePolicy(), secrets: { gh_token: SECRET }, fetchImpl: mockFetch });
  const neg0 = await h0.negotiate({ supported_versions: [1], declared_caps: ['http.fetch', 'vault.inject'] }, 1);
  const r0 = await h0.dispatch({
    v: 1, id: 2, cap: 'http.fetch', op: 'fetch',
    args: { method: 'GET', url: 'https://api.github.com/repos/acme/widgets' },
  });
  check('rpc.noTrace.ok', neg0.ok === true && r0.ok === true && r0.result.status === 200);
  eq('rpc.noTrace.auditSeq', h0.auditEntries.map((e) => e.seq), [1, 2]);
  eq('rpc.noTrace.auditFields', Object.keys(h0.auditEntries[0]), [...AUDIT_FIELDS]);

  // 7b. With trace: gate.check / vault.inject / http.fetch auto-recorded as mandatory spans.
  const tr = new TraceRing({ capacity: 64 });
  const h1 = new RpcHost({ policy: basePolicy(), secrets: { gh_token: SECRET }, fetchImpl: mockFetch, trace: tr });
  await h1.negotiate({ supported_versions: [1], declared_caps: ['http.fetch', 'vault.inject'] }, 1);
  eq('rpc.handshakeNoSpan', tr.count, 0);
  const rv = await h1.dispatch({
    v: 1, id: 2, cap: 'vault.inject', op: 'inject', args: { handle: 'gh_token', header: 'Authorization' },
  });
  const rf = await h1.dispatch({
    v: 1, id: 3, cap: 'http.fetch', op: 'fetch',
    args: {
      method: 'GET',
      url: 'https://api.github.com/repos/acme/widgets',
      vault: [{ handle: 'gh_token', header: 'Authorization' }],
    },
  });
  const rd = await h1.dispatch({ v: 1, id: 4, cap: 'exec', op: 'run', args: { cmd: 'hi' } });
  check('rpc.withTrace.callsOk', rv.ok === true && rf.ok === true && rd.ok === false && rd.err.code === 'ERR_CAP_DENIED');
  eq('rpc.withTrace.status', rf.result.status, 200);
  const tspans = tr.snapshot();
  eq('rpc.withTrace.spanNames', tspans.map((s) => s.name), [
    'gate.check', 'vault.inject', 'gate.check', 'http.fetch', 'gate.check',
  ]);
  eq('rpc.withTrace.spanStatuses', tspans.map((s) => s.status), ['ok', 'ok', 'ok', 'ok', 'denied']);
  check('rpc.withTrace.allMandatory', tspans.every((s) => s.mandatory === true));
  check('rpc.withTrace.parentsNull', tspans.every((s) => s.parent_id === null));
  check('rpc.withTrace.durInteger', tspans.every((s) => Number.isInteger(s.dur_us) && s.dur_us >= 0));
  eq('rpc.withTrace.traceSeq', tr.snapshot().map((s) => s.seq), [1, 2, 3, 4, 5]);
  eq('rpc.withTrace.auditSeqIntact', h1.auditEntries.map((e) => e.seq), [1, 2, 3, 4]);
  eq('rpc.withTrace.auditFieldsIntact', Object.keys(h1.auditEntries.at(-1)), [...AUDIT_FIELDS]);
  check('rpc.withTrace.auditNotInTrace', !tr.toJsonl().includes('decision') && !tr.toJsonl().includes('arg_bytes'));
  check('rpc.withTrace.noSecretInTrace', !tr.toJsonl().includes(SECRET) && !tr.toJsonl().includes('Bearer'));
  check('rpc.withTrace.noBodyInTrace', !tr.toJsonl().includes(BODY_MARKER) && !tr.toJsonl().includes('acme/widgets'));
  check('rpc.withTrace.noHandleInTrace', !tr.toJsonl().includes('gh_token'));
  check('rpc.withTrace.noSecretInAudit', !h1.auditJsonl.includes(SECRET) && !h1.auditJsonl.includes(BODY_MARKER));
  eq('rpc.withTrace.serverAuth', serverLog.at(-1).path, '/repos/acme/widgets');

  // 7c. Guest asks enabled:false — mandatory spans are still recorded by the RPC host.
  const trOff = new TraceRing({ capacity: 16, enabled: false });
  const h2 = new RpcHost({ policy: basePolicy(), secrets: { gh_token: SECRET }, fetchImpl: mockFetch, trace: trOff });
  await h2.negotiate({ supported_versions: [1], declared_caps: ['http.fetch', 'vault.inject'] }, 1);
  const rv2 = await h2.dispatch({
    v: 1, id: 2, cap: 'vault.inject', op: 'inject', args: { handle: 'gh_token', header: 'Authorization' },
  });
  const rf2 = await h2.dispatch({
    v: 1, id: 3, cap: 'http.fetch', op: 'fetch',
    args: { method: 'GET', url: 'https://api.github.com/repos/acme/widgets' },
  });
  check('rpc.off.callsOk', rv2.ok === true && rf2.ok === true && rf2.result.status === 200);
  eq('rpc.off.mandatoryNames', trOff.snapshot().map((s) => s.name), [
    'gate.check', 'vault.inject', 'gate.check', 'http.fetch',
  ]);
  check('rpc.off.allMandatory', trOff.snapshot().every((s) => s.mandatory === true));
  eq('rpc.off.ordinaryStillNoop', trOff.startSpan('guest.ordinary'), NOOP_HANDLE);
  const offCountBefore = trOff.count;
  trOff.startSpan('guest.ordinary').end('ok');
  eq('rpc.off.ordinarySkipped', trOff.count, offCountBefore);

  // 7d. Invalid trace option is ignored (behavior unchanged, no crash).
  const h3 = new RpcHost({ policy: basePolicy(), trace: {} });
  await h3.negotiate({ supported_versions: [1], declared_caps: ['fs.kv'] }, 1);
  const kv = await h3.dispatch({ v: 1, id: 2, cap: 'fs.kv', op: 'set', args: { key: 'k', value: 'v' } });
  check('rpc.invalidTraceIgnored', kv.ok === true && kv.result.stored === true);
  eq('rpc.invalidTraceAuditSeq', h3.auditEntries.map((e) => e.seq), [1, 2]);

  // 7e. Handler error mapping is unchanged with trace (ERR_INTERNAL, one audit line).
  const trErr = new TraceRing({ capacity: 16 });
  const h4 = new RpcHost({
    policy: basePolicy(),
    handlers: { 'exec.run': async () => { throw new Error('boom'); } },
    trace: trErr,
  });
  await h4.negotiate({ supported_versions: [1], declared_caps: ['exec'] }, 1);
  const re = await h4.dispatch({ v: 1, id: 2, cap: 'exec', op: 'run', args: { cmd: 'x' } });
  check('rpc.handlerErrorMapped', re.ok === false && re.err.code === 'ERR_INTERNAL');
  eq('rpc.handlerErrorTrace', trErr.snapshot().map((s) => [s.name, s.status]), [['gate.check', 'ok']]);
  eq('rpc.handlerErrorAuditSeq', h4.auditEntries.map((e) => e.seq), [1, 2]);
  eq('rpc.handlerErrorAuditDecision', h4.auditEntries.at(-1).decision, 'deny');

  // 7f. Static invariants: one audit write point preserved in wk_host_rpc.mjs.
  const rpcSrc = readFileSync(path.join(here, '..', 'wk-host-rpc-v1', 'wk_host_rpc.mjs'), 'utf8');
  eq('static.recordCallsiteOnce', (rpcSrc.match(/this\.#record\(/g) || []).length, 1);
  eq('static.appendCallsiteOnce', (rpcSrc.match(/appendFileSync\(/g) || []).length, 1);
  eq('static.traceBeginSpanGate', (rpcSrc.match(/beginSpan\('gate\.check'\)/g) || []).length, 1);
  const traceSrc = readFileSync(path.join(here, 'trace_ring.mjs'), 'utf8');
  check('static.ringNoPushToSlots', !traceSrc.includes('this.#slots.push') && !traceSrc.includes('#slots = []'));
} finally {
  await new Promise((resolve) => server.close(resolve));
  for (const s of sockets) s.destroy();
}

console.log(JSON.stringify({
  suite: 'wk_host_trace_ring',
  node: process.version,
  v8: process.versions.v8,
  schema: TRACE_SCHEMA,
  pass,
  fail,
  failures,
}));
process.exitCode = fail === 0 ? 0 : 1;
