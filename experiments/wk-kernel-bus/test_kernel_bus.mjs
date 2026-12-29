// test_kernel_bus.mjs — Node 24 contract tests for wk-kernel-bus (schema wk_kernel.bus/1).
// Run: node test_kernel_bus.mjs          -> JSON summary, exit 0 when fail === 0
//      node test_kernel_bus.mjs --json   -> same (always JSON summary)

import assert from 'node:assert/strict';
import {
  SCHEMA,
  RECORD_SCHEMA,
  REPLAY_SCHEMA,
  BUS_NAMES,
  RECORD_FIELDS,
  INPUT_SOURCES,
  KernelBusError,
  canonicalJson,
  sha256Hex,
  createVirtualClock,
  createKernelBus,
  replayTimeline,
} from './kernel_bus.mjs';

let pass = 0;
let fail = 0;
const failures = [];

function check(cond, name) {
  if (cond) pass += 1;
  else {
    fail += 1;
    failures.push(name);
  }
}

function eq(actual, expected, name) {
  let ok = true;
  try {
    assert.deepStrictEqual(actual, expected);
  } catch {
    ok = false;
  }
  check(ok, name);
}

function throwsCode(fn, code, name) {
  let got = null;
  try {
    fn();
  } catch (err) {
    got = err;
  }
  check(got instanceof KernelBusError && got.code === code, name);
}

const HEX64 = /^[0-9a-f]{64}$/;
const OP_RE = /^[a-z][a-z0-9_.-]{0,31}$/;

// ───────────────────────────────────── 0. schema & exports
check(SCHEMA === 'wk_kernel.bus/1', '0.1 SCHEMA');
check(RECORD_SCHEMA === 'wk_kernel.bus.event/1', '0.2 RECORD_SCHEMA');
check(REPLAY_SCHEMA === 'wk_kernel.replay/1', '0.3 REPLAY_SCHEMA');
eq(BUS_NAMES, ['audio.mix', 'input.bus', 'pty.session', 'timer.watch'], '0.4 BUS_NAMES (4 buses)');
eq(RECORD_FIELDS, ['seq', 'tid', 'mono_us', 'bus', 'op', 'payload_hash', 'redacted'], '0.5 RECORD_FIELDS exact order');
eq(INPUT_SOURCES, ['keyboard', 'wkhush', 'wkweb'], '0.6 INPUT_SOURCES');
check(typeof createVirtualClock === 'function' && typeof createKernelBus === 'function' && typeof replayTimeline === 'function', '0.7 exports');
check(canonicalJson({ b: 1, a: [{ d: 2, c: 3 }] }) === '{"a":[{"c":3,"d":2}],"b":1}', '0.8 canonicalJson sorts keys');
check(sha256Hex('abc') === 'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad', '0.9 sha256Hex');

// ───────────────────────────────────── 1. virtual clock
{
  const clock = createVirtualClock();
  check(clock.nowUs() === 0, '1.1 clock starts at 0');
  const fired = [];
  clock.schedule(300, (t) => fired.push(['a', t]));
  clock.schedule(100, () => fired.push(['b', clock.nowUs()]));
  clock.schedule(300, () => fired.push(['c', clock.nowUs()]));
  check(clock.pending() === 3, '1.2 pending timers');
  throwsCode(() => clock.schedule(-1, () => {}), 'ERR_CLOCK_ARG', '1.3 negative due rejected');
  throwsCode(() => clock.advance(-1), 'ERR_CLOCK_ARG', '1.4 negative advance rejected');
  const r1 = clock.advance(200);
  check(r1.fired === 1 && r1.from_us === 0 && r1.to_us === 200, '1.5 advance fires only due timer');
  check(clock.nowUs() === 200, '1.6 clock now after advance');
  eq(fired, [['b', 100]], '1.7 first fire at due time');
  const r2 = clock.advance(100);
  check(r2.fired === 2 && clock.nowUs() === 300, '1.8 tie advance fires both');
  eq(fired.map((x) => x[0]), ['b', 'a', 'c'], '1.9 due order then registration order');
  eq(fired.slice(1).map((x) => x[1]), [300, 300], '1.10 clock.nowUs() === due inside callback');
  throwsCode(() => clock.schedule(200, () => {}), 'ERR_CLOCK_PAST', '1.11 timer in the past rejected');
  throwsCode(() => clock.advanceTo(299), 'ERR_CLOCK_BACKWARD', '1.12 advanceTo backward rejected');
  check(clock.pending() === 0, '1.13 pending drained');

  const c2 = createVirtualClock();
  const id = c2.schedule(10, () => fired.push(['never']));
  check(c2.cancel(id) === true, '1.14 cancel returns true');
  c2.advance(100);
  check(fired.length === 3, '1.15 cancelled timer never fires');

  const c3 = createVirtualClock();
  const inner = [];
  const t0 = c3.schedule(100, () => {
    c3.schedule(c3.nowUs(), () => inner.push(c3.nowUs()));
  });
  check(Number.isInteger(t0), '1.16 schedule returns id');
  c3.advance(200);
  eq(inner, [100], '1.17 timer scheduled inside callback fires at same instant');
  c3.seekTo(500);
  check(c3.nowUs() === 500, '1.18 seekTo moves without firing');
  throwsCode(() => c3.seekTo(400), 'ERR_CLOCK_BACKWARD', '1.19 seekTo backward rejected');
}

// ───────────────────────────────────── 2. audio.mix
{
  const clock = createVirtualClock();
  const bus = createKernelBus({ clock });
  const o = bus.audio.openInput({ source: 'mic', bogus_unknown_field: 1 });
  check(o.ok === true && o.source === 'mic', '2.1 audio.in opens once');
  const o2 = bus.audio.openInput();
  check(o2.ok === false && o2.err === 'audio_in_already_open', '2.2 second audio.in open rejected');

  const framesA = [];
  const framesB = [];
  const subA = bus.audio.subscribe('dictation', (f, meta) => framesA.push({ ...f, consumer: meta.consumer }));
  const subB = bus.audio.subscribe('monitor', (f) => framesB.push(f));
  check(subA.ok && subB.ok, '2.3 subscribe consumers');
  check(bus.audio.subscribe('dictation', () => {}).err === 'consumer_exists', '2.4 duplicate consumer rejected');
  check(bus.audio.subscribe('BAD CONSUMER', () => {}).err === 'bad_consumer', '2.5 bad consumer token rejected');

  const frame1 = new Int16Array([100, -200, 300]);
  const p1 = bus.audio.push(frame1);
  check(p1.ok === true && p1.delivered === 2 && p1.muted === false, '2.6 fanout to both consumers');
  eq(p1.consumers, ['dictation', 'monitor'], '2.7 fanout order = subscription order');
  check(framesA.length === 1 && framesB.length === 1, '2.8 each consumer called once');
  check(framesA[0].frame_seq === 1 && framesB[0].frame_seq === 1, '2.9 same frame_seq for all');
  check(framesA[0].data === frame1 && framesA[0].bytes === 6, '2.10 frame data and byte count');
  check(framesA[0].mono_us === clock.nowUs(), '2.11 frame mono_us from virtual clock');
  check(framesA[0].consumer === 'dictation', '2.12 consumer meta');

  const late = [];
  const subLate = bus.audio.subscribe('late', (f) => late.push(f));
  check(subLate.ok, '2.13 late subscriber');
  const p2 = bus.audio.push(new Int16Array([1, 2]));
  check(p2.delivered === 3 && late.length === 1 && late[0].frame_seq === 2, '2.14 late consumer gets later frames only');
  check(framesA.length === 2, '2.15 earlier consumers got second frame');

  const m = bus.audio.mute('user');
  check(m.ok && m.changed === true && bus.audio.muted === true, '2.16 mute kill switch');
  check(bus.audio.mute().changed === false, '2.17 mute idempotent');
  const beforeA = framesA.length;
  const beforeB = framesB.length;
  const pm = bus.audio.push(new Int16Array([9, 9, 9]));
  check(pm.ok && pm.delivered === 0 && pm.muted === true, '2.18 muted push delivers 0');
  check(framesA.length === beforeA && framesB.length === beforeB && late.length === 1, '2.19 no consumer called while muted');
  const um = bus.audio.unmute();
  check(um.ok && um.changed === true && bus.audio.muted === false, '2.20 unmute');
  const p3 = bus.audio.push(new Int16Array([4]));
  check(p3.delivered === 3, '2.21 single mute switch controls all consumers');

  const outA = [];
  const refA = [];
  const so = bus.audio.subscribeOutput('speaker', (s) => outA.push(s));
  const tr = bus.audio.tapReference('echo_ref', (r) => refA.push(r));
  check(so.ok && tr.ok, '2.22 output subscriber + reference tap');
  const sig = new Int16Array([7, 7, 7, 7]);
  const out = bus.audio.output(sig);
  check(out.ok === true && out.output_seq === 1 && out.delivered_out === 1 && out.delivered_ref === 1, '2.23 audio.out delivery + reference loopback');
  check(out.delay_us === 0 && refA[0].delay_us === 0, '2.24 reference loopback delay 0');
  check(outA.length === 1 && refA.length === 1, '2.25 output sink and reference tap called');
  check(refA[0].output_seq === outA[0].output_seq && refA[0].mono_us === outA[0].mono_us && outA[0].mono_us === clock.nowUs(), '2.26 reference and output share one mono instant');
  check(refA[0].data === sig, '2.27 reference carries the exact signal');

  check(bus.audio.push(null).err === 'bad_frame', '2.28 bad frame rejected');
  check(bus.audio.push(new Int16Array(0)).err === 'empty_frame', '2.29 empty frame rejected');
  check(bus.audio.closeInput().ok === true, '2.30 audio.in close');
  check(bus.audio.push(new Int16Array([1])).err === 'audio_in_not_open', '2.31 push after close rejected');
  check(bus.audio.openInput().source === 'mic', '2.32 reopen default source mic');

  // raw audio bytes never enter the journal
  const busRaw = createKernelBus({ clock: createVirtualClock() });
  busRaw.audio.openInput();
  busRaw.audio.subscribe('c1', () => {});
  const RAW_MARKER = 'AUDIO_RAW_MARKER_1234';
  busRaw.audio.push(RAW_MARKER);
  busRaw.audio.output('AUDIO_OUT_MARKER_5678');
  const rawJsonl = busRaw.jsonl();
  check(!rawJsonl.includes(RAW_MARKER) && !rawJsonl.includes('AUDIO_OUT_MARKER_5678'), '2.33 raw audio text absent from journal');
  check(rawJsonl.split('\n').every((l) => HEX64.test(JSON.parse(l).payload_hash)), '2.34 payload_hash is sha256 hex only');
  check(busRaw.audio.subscribe('c2', () => {}).ok && busRaw.audio.unsubscribe('c2').ok, '2.35 unsubscribe');
  check(busRaw.audio.unsubscribe('c2').err === 'no_such_consumer', '2.36 unsubscribe unknown');
}

// ───────────────────────────────────── 3. input.bus
{
  const bus = createKernelBus({ clock: createVirtualClock() });
  const c1 = [];
  const c2 = [];
  check(bus.input.subscribe('terminal', (e) => c1.push(e)).ok, '3.1 input subscribe terminal');
  check(bus.input.subscribe('logger', (e) => c2.push(e)).ok, '3.2 input subscribe logger');

  const k = bus.input.send({ source: 'keyboard', kind: 'key', key: 'a', bogus_field: 'ignored' });
  check(k.ok === true && k.masked === false && k.delivered === 2, '3.3 keyboard key single entry');
  check(c1.length === 1 && c1[0].key === 'a' && c1[0].source === 'keyboard' && c1[0].kind === 'key', '3.4 key delivered');
  check(c1[0].bogus_field === undefined, '3.5 unknown field ignored');
  check(c2[0].seq === c1[0].seq, '3.6 all subscribers share seq');

  const TRANSCRIPT = 'WHISPER_BODY_MARKER_XYZ';
  const w = bus.input.send({ source: 'wkhush', kind: 'text', text: TRANSCRIPT });
  check(w.ok === true && c1.length === 2 && c1[1].text === TRANSCRIPT && c1[1].source === 'wkhush', '3.7 wkhush whisper text through same entry');
  check(!bus.jsonl().includes(TRANSCRIPT), '3.8 transcript body 0 B in journal');

  const f = bus.input.send({ source: 'wkweb', kind: 'fill', target: '#email', value: 'user-fill-value' });
  check(f.ok === true && f.masked === false && c1[2].value === 'user-fill-value' && c1[2].target === '#email', '3.9 wkweb fill through same entry');

  const sinkCalls = [];
  bus.input.setVaultSink((meta, value) => sinkCalls.push({ meta, value }));
  const SECRET = 'VAULT_TOKEN_MARKER_99887766';
  const s1 = bus.input.send({ source: 'wkweb', kind: 'fill', target: '#pw', value: SECRET, secret: true });
  check(s1.ok === true && s1.masked === true, '3.10 secret fill marked masked');
  check(c1[3].value === '[redacted]' && c1[3].masked === true && c1[3].target === '#pw', '3.11 subscriber sees masked secret only');
  check(c2[3].value === '[redacted]', '3.12 every subscriber masked');
  check(sinkCalls.length === 1 && sinkCalls[0].value === SECRET && sinkCalls[0].meta.target === '#pw', '3.13 vault sink receives the raw secret once');
  const j1 = bus.jsonl();
  check(!j1.includes(SECRET) && !j1.includes('VAULT_TOKEN_MARKER'), '3.14 secret 0 B in journal');

  const rec1 = bus.record()[bus.record().length - 1];
  check(rec1.redacted === true && rec1.op === 'fill' && HEX64.test(rec1.payload_hash), '3.15 secret event redacted flag + hash');
  const SECRET2 = 'DIFFERENT_SECRET_VALUE_00001122';
  bus.input.send({ source: 'wkweb', kind: 'fill', target: '#pw', value: SECRET2, secret: true });
  const rec2 = bus.record()[bus.record().length - 1];
  check(rec2.payload_hash === rec1.payload_hash, '3.16 masked before hash: different secrets, same payload_hash');
  bus.input.send({ source: 'wkweb', kind: 'fill', target: '#pw', value: 'plain-text' });
  const rec3 = bus.record()[bus.record().length - 1];
  check(rec3.payload_hash !== rec1.payload_hash && rec3.redacted === false, '3.17 non-secret payload hashes differently, redacted false');

  const a = bus.input.send({ source: 'wkweb', kind: 'fill', target: '#tok', vault: 'APPBOT_MCP_TOKEN', value: 'ALIAS_SECRET_55555' });
  const aLast = c1[c1.length - 1];
  check(a.ok && a.masked && aLast.value === '[redacted]' && aLast.vault === 'APPBOT_MCP_TOKEN', '3.18 vault alias masked + alias kept');
  check(sinkCalls[sinkCalls.length - 1].meta.alias === 'APPBOT_MCP_TOKEN' && sinkCalls[sinkCalls.length - 1].value === 'ALIAS_SECRET_55555', '3.19 vault sink gets alias and value');
  check(!bus.jsonl().includes('ALIAS_SECRET_55555'), '3.20 alias secret 0 B in journal');

  const secretText = 'SECRET_TRANSCRIPT_BODY_777';
  bus.input.send({ source: 'wkhush', kind: 'text', text: secretText, secret: true });
  check(c1[c1.length - 1].text === '[redacted]' && !bus.jsonl().includes(secretText), '3.21 secret transcript masked');

  const before = c1.length;
  check(bus.input.send({ source: 'mouse', kind: 'key', key: 'a' }).err === 'bad_source', '3.22 unknown source rejected');
  check(bus.input.send({ source: 'keyboard', kind: 'scroll' }).err === 'bad_kind', '3.23 unknown kind rejected');
  check(bus.input.send({ source: 'keyboard', kind: 'key', key: 5 }).err === 'bad_field', '3.24 non-string field rejected');
  check(bus.input.send(null).err === 'bad_input', '3.25 null entry rejected');
  check(c1.length === before, '3.26 rejected inputs call 0 subscribers');

  check(bus.input.unsubscribe('logger').ok === true, '3.27 unsubscribe logger');
  const k2 = bus.input.send({ source: 'keyboard', kind: 'key', key: 'b' });
  check(k2.delivered === 1 && c2.length === before && c1.length === before + 1, '3.28 unsubscribed consumer not called');
}

// ───────────────────────────────────── 4. pty.session
{
  const clock = createVirtualClock();
  const bus = createKernelBus({ clock });
  check(bus.pty.spawn({ timeout_us: -1 }).err === 'bad_timeout', '4.1 bad timeout rejected');

  const sp = bus.pty.spawn({ cols: 20, rows: 4, unknown_opt: 'ignored' });
  check(sp.ok === true && sp.session_id === 1 && sp.cols === 20 && sp.rows === 4, '4.2 pty spawn');
  const sid = sp.session_id;
  const data = [];
  const exits = [];
  check(bus.pty.onData(sid, (chunk, meta) => data.push({ chunk, meta })).ok, '4.3 onData');
  check(bus.pty.onExit(sid, (info) => exits.push(info)).ok, '4.4 onExit');

  const chunk1 = '\x1b[31mred\x1b[0m\r\n\x1b[2;5HZ';
  const o1 = bus.pty.output(sid, chunk1);
  check(o1.ok === true && o1.chunk_seq === 1 && o1.delivered === 1, '4.5 pty output chunk 1');
  check(data.length === 1 && data[0].chunk === chunk1 && data[0].meta.chunk_seq === 1, '4.6 stream listener got chunk in order');
  const scr = bus.pty.screen(sid);
  check(scr.ok === true, '4.7 screen snapshot');
  eq(scr.lines, ['red', '    Z', '', ''], '4.8 ANSI SGR stripped, cursor move applied (1 screen)');
  check(scr.lines.every((l) => !l.includes('\x1b')), '4.9 no escape bytes in screen');
  eq(scr.cursor, { row: 1, col: 5 }, '4.10 cursor position');

  check(bus.pty.output(sid, 'x').chunk_seq === 2 && data.length === 2, '4.11 chunk order 2');

  // break the 30 s exec cap: a long-running session stays alive across 10 minutes
  clock.advance(600_000_000); // 600 s in µs
  check(bus.pty.session(sid).state === 'running', '4.12 still running after 600 s (> 30 s exec cap)');
  check(bus.pty.output(sid, 'still-alive').ok === true && data.length === 3, '4.13 long stream keeps emitting');

  // scroll + erase + clear
  const s2 = bus.pty.spawn({ cols: 4, rows: 2 });
  bus.pty.output(s2.session_id, '1234\r\n5678\r\n9');
  eq(bus.pty.screen(s2.session_id).lines, ['5678', '9'], '4.14 ANSI wrap + scroll one screen');
  bus.pty.output(s2.session_id, '\r\x1b[K');
  eq(bus.pty.screen(s2.session_id).lines, ['5678', ''], '4.15 erase in line');
  bus.pty.output(s2.session_id, '\x1b[2J\x1b[1;1HOK');
  eq(bus.pty.screen(s2.session_id).lines, ['OK', ''], '4.16 clear screen + cursor home');
  check(bus.pty.exit(s2.session_id, 0).ok === true, '4.17 exit s2');

  const w = bus.pty.write(sid, 'INPUT_SECRET_MARKER_XYZ');
  check(w.ok === true && w.bytes === 23, '4.18 pty write');
  check(!bus.jsonl().includes('INPUT_SECRET_MARKER_XYZ'), '4.19 pty input body 0 B in journal');
  check(!bus.jsonl().includes('file') && !bus.jsonl().includes('still-alive'), '4.20 pty output body 0 B in journal');

  const ex = bus.pty.exit(sid, 0);
  check(ex.ok === true && ex.state === 'exited' && ex.code === 0, '4.21 pty exit');
  check(exits.length === 1 && exits[0].reason === 'exit' && exits[0].code === 0 && exits[0].session_id === sid, '4.22 exit callback');
  check(bus.pty.session(sid).state === 'exited', '4.23 session state exited');
  check(bus.pty.screen(sid).ok === true, '4.24 screen retained for one-screen snapshot');
  const dlen = data.length;
  check(bus.pty.output(sid, 'late').err === 'session_not_running' && data.length === dlen, '4.25 output after exit rejected, 0 callbacks');
  check(bus.pty.write(sid, 'late').err === 'session_not_running', '4.26 write after exit rejected');

  // timeout -> safe reclamation
  const s3 = bus.pty.spawn({ cols: 10, rows: 2, timeout_us: 5000 });
  const d3 = [];
  const e3 = [];
  bus.pty.onData(s3.session_id, (c) => d3.push(c));
  bus.pty.onExit(s3.session_id, (i) => e3.push(i));
  clock.advance(4999);
  check(bus.pty.session(s3.session_id).state === 'running', '4.27 running just before timeout');
  check(bus.pty.output(s3.session_id, 'ok').ok === true && d3.length === 1, '4.28 output before timeout');
  clock.advance(1);
  check(e3.length === 1 && e3[0].reason === 'timeout' && e3[0].code === null, '4.29 timeout callback');
  check(bus.pty.session(s3.session_id).err === 'session_reclaimed', '4.30 session reclaimed after timeout');
  check(bus.pty.output(s3.session_id, 'no').err === 'session_reclaimed' && bus.pty.write(s3.session_id, 'no').err === 'session_reclaimed', '4.31 reclaimed session refuses output/write');
  check(bus.pty.screen(s3.session_id).err === 'session_reclaimed', '4.32 reclaimed screen freed');
  check(d3.length === 1 && clock.pending() === 0, '4.33 no callbacks after reclaim, timer released');

  // exit cancels the timeout timer
  const s4 = bus.pty.spawn({ timeout_us: 1000 });
  const e4 = [];
  bus.pty.onExit(s4.session_id, (i) => e4.push(i));
  bus.pty.exit(s4.session_id, 3);
  clock.advance(5000);
  check(e4.length === 1 && e4[0].code === 3 && e4[0].reason === 'exit', '4.34 exit cancels timeout timer');
  check(bus.pty.session(s4.session_id).state === 'exited', '4.35 exited session not timed out');

  const s5 = bus.pty.spawn();
  const e5 = [];
  bus.pty.onExit(s5.session_id, (i) => e5.push(i));
  check(bus.pty.kill(s5.session_id).state === 'killed' && e5[0].reason === 'killed', '4.36 kill -> reclaimed with reason killed');
  check(bus.pty.session(s5.session_id).err === 'session_reclaimed', '4.37 killed session reclaimed');
  check(bus.pty.session(999).err === 'no_such_session', '4.38 unknown session');
  check(bus.pty.output(undefined, 'x').err === 'no_such_session', '4.39 unknown session output');
}

// ───────────────────────────────────── 5. timer.watch
{
  const clock = createVirtualClock();
  const bus = createKernelBus({ clock });
  check(bus.timer.watch({}).err === 'bad_timer', '5.1 timer requires after_us');
  check(bus.timer.watch({ after_us: -1 }).err === 'bad_timer', '5.2 negative after_us rejected');
  check(bus.timer.watch({ after_us: 10, repeat_us: 0 }).err === 'bad_timer', '5.3 repeat_us must be > 0');

  const fired = [];
  const r = bus.timer.watch({ after_us: 1000, id: 'deadline', ignored_field: true }, (ctx) => {
    fired.push([ctx.id, ctx.attempt, ctx.mono_us, ctx.due_us]);
  });
  check(r.ok === true && r.id === 'deadline' && r.due_us === 1000, '5.4 watch registers deadline');
  check(bus.timer.watch({ after_us: 10, id: 'deadline' }).err === 'timer_exists', '5.5 duplicate id rejected');
  clock.advance(500);
  check(fired.length === 0, '5.6 not fired early');
  clock.advance(500);
  eq(fired, [['deadline', 1, 1000, 1000]], '5.7 fires exactly at deadline mono_us');
  check(bus.timer.stats().active === 0 && bus.timer.stats().dones === 1, '5.8 one-shot completes (done)');
  clock.advance(1000);
  check(fired.length === 1, '5.9 one-shot fires once');

  const order = [];
  bus.timer.watch({ after_us: 3000, id: 'c' }, () => order.push('c'));
  bus.timer.watch({ after_us: 1000, id: 'a' }, () => order.push('a'));
  bus.timer.watch({ after_us: 2000, id: 'b' }, () => order.push('b'));
  bus.timer.watch({ after_us: 3000, id: 'd' }, () => order.push('d'));
  // now = 2000 -> due: a@3000, b@4000, c@5000, d@5000
  clock.advance(3000);
  eq(order, ['a', 'b', 'c', 'd'], '5.10 virtual clock fires strictly in due order (ties by registration)');

  const nowBeforePoll = clock.nowUs();
  const rep = [];
  bus.timer.watch({ after_us: 100, repeat_us: 100, id: 'poll' }, (ctx) => rep.push(ctx.mono_us));
  clock.advance(250);
  eq(rep, [nowBeforePoll + 100, nowBeforePoll + 200], '5.11 repeat/poll fires at every period');
  check(bus.timer.cancel('poll').ok === true, '5.12 cancel repeating watcher');
  clock.advance(500);
  check(rep.length === 2, '5.13 cancelled watcher never fires again');
  check(bus.timer.cancel('poll').err === 'no_such_timer', '5.14 cancel unknown');

  const nowBeforeRetry = clock.nowUs();
  const RET = [];
  bus.timer.watch({ after_us: 100, retries: 2, backoff_us: 50, id: 'retry' }, (ctx) => {
    RET.push([ctx.attempt, ctx.mono_us]);
    return ctx.attempt < 3 ? 'retry' : 'stop';
  });
  clock.advance(100);
  clock.advance(50);
  clock.advance(100);
  eq(RET, [
    [1, nowBeforeRetry + 100],
    [2, nowBeforeRetry + 150],
    [3, nowBeforeRetry + 250],
  ], '5.15 retry chain: exponential backoff 50, 100');
  check(bus.timer.stats().active === 0, '5.16 retry chain finished');
  clock.advance(1000);
  check(RET.length === 3, '5.17 no fire after retries exhausted');

  let deniedCalls = 0;
  const gbus = createKernelBus({ clock: createVirtualClock(), gate: (ctx) => !(ctx.bus === 'timer.watch' && ctx.op === 'watch') });
  const denied = gbus.timer.watch({ after_us: 10, id: 'blocked' }, () => { deniedCalls += 1; });
  check(denied.ok === false && denied.err === 'gate_denied', '5.18 gate denies watch');
  gbus.clock.advance(1000);
  check(deniedCalls === 0 && gbus.timer.stats().watches === 0 && gbus.recordCount === 0, '5.19 denied timer: 0 calls, 0 records');
}

// ───────────────────────────────────── 6. gate (permission boundary)
{
  const gateCalls = [];
  const clock = createVirtualClock();
  const gate = (ctx) => {
    gateCalls.push(ctx);
    if (ctx.bus === 'audio.mix' && ctx.op === 'frame') return false;
    if (ctx.bus === 'input.bus' && ctx.op === 'text') return false;
    if (ctx.bus === 'pty.session' && ctx.op === 'spawn') return false;
    return true;
  };
  const bus = createKernelBus({ clock, gate });
  check(bus.audio.openInput().ok === true, '6.1 gate allows audio open');
  const got = [];
  bus.audio.subscribe('c', (f) => got.push(f));
  const seqBefore = bus.seq;
  const deniedFrame = bus.audio.push(new Int16Array([1, 2]));
  check(deniedFrame.ok === false && deniedFrame.err === 'gate_denied', '6.2 gate denies frame');
  check(got.length === 0 && bus.seq === seqBefore, '6.3 denied frame: 0 consumer calls, 0 records');

  const inCalls = [];
  bus.input.subscribe('term', (e) => inCalls.push(e));
  const seqBeforeInput = bus.seq;
  check(bus.input.send({ source: 'wkhush', kind: 'text', text: 'blocked' }).err === 'gate_denied', '6.4 gate denies input text');
  check(inCalls.length === 0 && bus.seq === seqBeforeInput, '6.5 denied input: 0 subscribers, 0 records');
  check(bus.input.send({ source: 'keyboard', kind: 'key', key: 'a' }).ok === true && inCalls.length === 1, '6.6 allowed input still flows');

  check(bus.pty.spawn().err === 'gate_denied', '6.7 gate denies pty spawn');
  check(bus.pty.stats().opened === 0, '6.8 denied spawn allocates no session');
  check(bus.audio.output(new Int16Array([1])).ok === true, '6.9 non-denied ops still allowed');

  const SECRET = 'GATE_SECRET_424242';
  bus.input.send({ source: 'wkweb', kind: 'fill', target: '#x', value: SECRET, secret: true });
  check(!JSON.stringify(gateCalls).includes(SECRET), '6.10 gate never receives secret value');
  check(gateCalls.length >= 6, '6.11 gate was consulted for every op');
  check(gateCalls.every((c) => Object.keys(c).join(',') === 'bus,op,tid,meta' && c.tid === 0), '6.12 gate ctx keys bus,op,tid,meta');

  const tbus = createKernelBus({ clock: createVirtualClock(), gate: () => { throw new Error('boom'); } });
  check(tbus.audio.openInput().err === 'gate_denied', '6.13 throwing gate fails closed');

  const abus = createKernelBus({ clock: createVirtualClock(), gate: () => ({ allow: true }) });
  check(abus.audio.openInput().ok === true, '6.14 gate object {allow:true} allows');
}

function eqKeys(a, b) {
  return a.length === b.length && a.every((k, i) => k === b[i]);
}

// ───────────────────────────────────── 7. record hygiene
{
  const clock = createVirtualClock();
  const bus = createKernelBus({ clock });
  bus.audio.openInput();
  bus.audio.subscribe('a', () => {});
  bus.audio.push(new Int16Array([1]));
  bus.audio.mute();
  bus.audio.push(new Int16Array([2]));
  bus.audio.unmute();
  bus.audio.output(new Int16Array([3]));
  bus.input.subscribe('i', () => {});
  bus.input.send({ source: 'keyboard', kind: 'key', key: 'k' });
  const p = bus.pty.spawn({ cols: 8, rows: 2 });
  bus.pty.output(p.session_id, 'hi');
  bus.pty.exit(p.session_id, 0);
  bus.timer.watch({ after_us: 10, id: 't' }, () => {});
  clock.advance(10);

  const recs = bus.record();
  check(recs.length > 8, '7.1 records present');
  check(recs.every((r) => eqKeys(Object.keys(r), RECORD_FIELDS)), '7.2 every record has the 7 fields in order');
  check(recs.every((r, i) => r.seq === i + 1), '7.3 seq contiguous 1..N');
  check(recs.every((r, i) => i === 0 || r.mono_us >= recs[i - 1].mono_us), '7.4 mono_us non-decreasing');
  check(recs.every((r) => BUS_NAMES.includes(r.bus) && OP_RE.test(r.op) && HEX64.test(r.payload_hash) && typeof r.redacted === 'boolean' && Number.isInteger(r.tid)), '7.5 field domains valid');
  check(bus.jsonl().split('\n').length === recs.length, '7.6 jsonl line count');

  const snap = bus.record();
  snap[0].seq = 999;
  snap.push({});
  check(bus.record()[0].seq === 1 && bus.record().length === recs.length, '7.7 record() returns copies');

  const small = createKernelBus({ clock: createVirtualClock(), record_capacity: 5 });
  small.audio.openInput();
  small.audio.subscribe('a', () => {});
  small.audio.push(new Int16Array([1]));
  small.audio.mute();
  small.audio.unmute();
  small.audio.mute();
  small.audio.unmute();
  const srec = small.record();
  check(srec.length === 5 && small.droppedRecords === 2 && srec[0].seq === 3 && srec[4].seq === 7, '7.8 record_capacity drops oldest, seq monotonic');
  check(small.seq === 7 && small.recordCount === 5, '7.9 getters');

  const tbus = createKernelBus({ tid: 7 });
  tbus.audio.openInput();
  check(tbus.record()[0].tid === 7, '7.10 tid option recorded');
  const nbus = createKernelBus({ tid: -3 });
  nbus.audio.openInput();
  check(nbus.record()[0].tid === 0, '7.11 invalid tid falls back to 0');
  check(nbus.clock && typeof nbus.clock.advance === 'function', '7.12 default clock auto-created');
  const c = createVirtualClock();
  check(createKernelBus({ clock: c }).clock === c, '7.13 injected clock used');
}

// ───────────────────────────────────── 8. deterministic replay
{
  // One scenario exercising all four buses with masks, mutes, timeouts and retries.
  const sc = createKernelBus({ clock: createVirtualClock() });
  const seen = { dictation: 0, monitor: 0, out: 0, refs: 0, sink: 0, pty: 0 };
  sc.audio.openInput({ source: 'mic' });
  sc.audio.subscribe('dictation', () => { seen.dictation += 1; });
  sc.audio.subscribe('monitor', () => { seen.monitor += 1; });
  sc.audio.subscribeOutput('speaker', () => { seen.out += 1; });
  sc.audio.tapReference('ref', (r) => { if (r.delay_us === 0) seen.refs += 1; });
  sc.audio.push(new Int16Array([1, 2, 3, 4]));
  sc.audio.mute('user');
  sc.audio.push(new Int16Array([5, 6]));
  sc.audio.unmute();
  sc.audio.push(new Int16Array([7, 8]));
  sc.audio.output(new Int16Array([9, 9]));
  sc.audio.unsubscribe('monitor');
  sc.audio.push(new Int16Array([10]));

  sc.input.setVaultSink(() => { seen.sink += 1; });
  sc.input.subscribe('terminal', () => {});
  sc.input.subscribe('logger', () => {});
  sc.input.send({ source: 'keyboard', kind: 'key', key: 'a' });
  sc.input.send({ source: 'wkhush', kind: 'text', text: 'hello transcript body' });
  sc.input.send({ source: 'wkweb', kind: 'fill', target: '#pw', value: 'SCENARIO_SECRET_ABC', secret: true });
  sc.input.unsubscribe('logger');

  const p1 = sc.pty.spawn({ cols: 20, rows: 4, timeout_us: 5000 });
  sc.pty.onData(p1.session_id, () => { seen.pty += 1; });
  sc.pty.onExit(p1.session_id, () => {});
  sc.pty.output(p1.session_id, 'hi\r\n');
  sc.pty.write(p1.session_id, 'ls\r');
  sc.pty.output(p1.session_id, 'file.txt\r\n');
  sc.pty.exit(p1.session_id, 0);
  const p2 = sc.pty.spawn({ cols: 20, rows: 4, timeout_us: 5000 });
  sc.pty.output(p2.session_id, 'running...');
  sc.clock.advance(5000); // p2 timeout
  const p3 = sc.pty.spawn({ cols: 10, rows: 2 });
  sc.pty.kill(p3.session_id);

  sc.timer.watch({ after_us: 100, retries: 1, backoff_us: 50, id: 'r1' }, (ctx) => (ctx.attempt === 1 ? 'retry' : 'stop'));
  sc.timer.watch({ after_us: 100, repeat_us: 100, id: 'poll' }, () => {});
  sc.clock.advance(250);
  sc.timer.cancel('poll');
  sc.clock.advance(1000);

  const events = sc.record();
  check(events.length > 30, '8.1 scenario recorded > 30 events');
  const j = sc.jsonl();
  check(!j.includes('SCENARIO_SECRET_ABC') && !j.includes('hello transcript body') && !j.includes('file.txt') && !j.includes('running...'), '8.2 secret/transcript/terminal bodies 0 B in scenario journal');
  check(seen.sink === 1 && seen.dictation === 3 && seen.monitor === 2 && seen.refs === 1 && seen.pty === 2, '8.3 scenario callbacks fired as designed');

  // Reducer: re-derives the live operational state from the event stream alone.
  const summaryReducer = (ev, ctx) => {
    if (!ctx.state.app) {
      ctx.state.app = {
        seq: 0,
        audio: { input_open: false, muted: false, subscribers: 0, out_subscribers: 0, ref_taps: 0, frames: 0, delivered_total: 0, outputs: 0, refs: 0 },
        input: { subscribers: 0, key: 0, text: 0, fill: 0, masked: 0, delivered_total: 0 },
        pty: { active: 0, opened: 0, writes: 0, chunks: 0, exits: 0, timeouts: 0, kills: 0 },
        timer: { active: 0, watches: 0, fires: 0, cancels: 0, dones: 0 },
      };
    }
    const app = ctx.state.app;
    app.seq = ev.seq;
    if (ev.bus === 'audio.mix') {
      const a = app.audio;
      switch (ev.op) {
        case 'open': a.input_open = true; break;
        case 'close': a.input_open = false; break;
        case 'subscribe': a.subscribers += 1; break;
        case 'unsubscribe': a.subscribers -= 1; break;
        case 'subscribe_out': a.out_subscribers += 1; break;
        case 'unsubscribe_out': a.out_subscribers -= 1; break;
        case 'tap_ref': a.ref_taps += 1; break;
        case 'untap_ref': a.ref_taps -= 1; break;
        case 'mute': a.muted = true; break;
        case 'unmute': a.muted = false; break;
        case 'frame':
          a.frames += 1;
          if (a.input_open && !a.muted) a.delivered_total += a.subscribers;
          break;
        case 'output':
          a.outputs += 1;
          a.refs += a.ref_taps;
          break;
        default: break;
      }
    } else if (ev.bus === 'input.bus') {
      const i = app.input;
      if (ev.op === 'subscribe') i.subscribers += 1;
      else if (ev.op === 'unsubscribe') i.subscribers -= 1;
      else if (ev.op === 'key' || ev.op === 'text' || ev.op === 'fill') {
        i[ev.op] += 1;
        if (ev.redacted) i.masked += 1;
        i.delivered_total += i.subscribers;
      }
    } else if (ev.bus === 'pty.session') {
      const p = app.pty;
      switch (ev.op) {
        case 'spawn': p.opened += 1; p.active += 1; break;
        case 'write': p.writes += 1; break;
        case 'output': p.chunks += 1; break;
        case 'exit': p.exits += 1; p.active -= 1; break;
        case 'timeout': p.timeouts += 1; p.active -= 1; break;
        case 'kill': p.kills += 1; p.active -= 1; break;
        default: break;
      }
    } else if (ev.bus === 'timer.watch') {
      const t = app.timer;
      switch (ev.op) {
        case 'watch': t.watches += 1; t.active += 1; break;
        case 'fire': t.fires += 1; break;
        case 'cancel': t.cancels += 1; t.active -= 1; break;
        case 'done': t.dones += 1; t.active -= 1; break;
        default: break;
      }
    }
    return `${ev.seq}:${ev.bus}:${ev.op}`;
  };

  const before = JSON.stringify(events);
  const r1 = replayTimeline(events, summaryReducer);
  const r2 = replayTimeline(events, summaryReducer);
  check(JSON.stringify(r1) === JSON.stringify(r2), '8.4 two replays are byte-identical');
  check(r1.state_hash === r2.state_hash && r1.events_hash === r2.events_hash && JSON.stringify(r1.outputs) === JSON.stringify(r2.outputs), '8.5 hashes and outputs identical');
  check(r1.state_hash === sha256Hex(canonicalJson(r1.state)), '8.6 state_hash = sha256(canonical state)');
  check(canonicalJson(r1.state.app) === canonicalJson(sc.summary()), '8.7 replay-derived state === live bus summary at bug moment');
  check(r1.steps === events.length && r1.from_seq === 1 && r1.to_seq === events.length, '8.8 replay covers every event in seq order');
  check(r1.clock_end_us === events[events.length - 1].mono_us, '8.9 virtual clock ended at last mono_us');
  check(r1.outputs.length === events.length && r1.outputs[0] === `1:${events[0].bus}:${events[0].op}`, '8.10 handler outputs recorded in order');
  check(r1.state.counts['audio.mix.frame'] === sc.summary().audio.frames, '8.11 default counts folded');
  check(JSON.stringify(events) === before, '8.12 replay did not mutate the input events');

  // bus.replay mirror
  const rb = sc.replay(events, summaryReducer);
  check(JSON.stringify(rb) === JSON.stringify(r1), '8.13 bus.replay === replayTimeline');

  // seek / step boundaries (virtual clock timeline)
  const seekFrom = events[10].seq;
  const rSeek = replayTimeline(events, summaryReducer, { from_seq: seekFrom });
  check(rSeek.steps === events.length - 10 && rSeek.from_seq === seekFrom && rSeek.outputs.length === rSeek.steps, '8.14 seek from_seq');
  const rStep = replayTimeline(events, summaryReducer, { to_seq: 5 });
  check(rStep.steps === 5 && rStep.to_seq === 5 && rStep.clock_end_us === events[4].mono_us, '8.15 step to_seq boundary');
  const rBoth = replayTimeline(events, summaryReducer, { from_seq: 3, to_seq: 7 });
  check(rBoth.steps === 5 && rBoth.from_seq === 3 && rBoth.to_seq === 7, '8.16 seek + step window');
  check(JSON.stringify(replayTimeline(events, summaryReducer, { from_seq: 3, to_seq: 7 })) === JSON.stringify(rBoth), '8.17 windowed replay deterministic');

  // handler map form
  const mapOut = replayTimeline(events, { 'audio.mix': (ev) => ev.op });
  const audioCount = events.filter((e) => e.bus === 'audio.mix').length;
  check(mapOut.outputs.length === audioCount && mapOut.steps === events.length, '8.18 per-bus handler map');

  // invalid timelines fail loudly
  const H1 = 'a'.repeat(64);
  const H2 = 'b'.repeat(64);
  const okEvents = [
    { seq: 1, tid: 0, mono_us: 10, bus: 'audio.mix', op: 'open', payload_hash: H1, redacted: false },
    { seq: 2, tid: 0, mono_us: 20, bus: 'audio.mix', op: 'close', payload_hash: H2, redacted: false },
  ];
  check(replayTimeline(okEvents).steps === 2, '8.19 minimal valid replay');
  const extraField = okEvents.map((e) => ({ ...e, extra_unknown: 'ignored' }));
  check(replayTimeline(extraField).events_hash === replayTimeline(okEvents).events_hash, '8.20 unknown event fields ignored in hash/replay');
  throwsCode(() => replayTimeline([okEvents[0], okEvents[1], { ...okEvents[1], seq: 4 }]), 'ERR_REPLAY_SEQ', '8.21 seq gap rejected');
  throwsCode(() => replayTimeline([okEvents[0], { ...okEvents[1], mono_us: 5 }]), 'ERR_REPLAY_CLOCK', '8.22 mono_us backward rejected');
  throwsCode(() => replayTimeline([{ ...okEvents[0], bus: 'nope' }]), 'ERR_REPLAY_EVENT', '8.23 unknown bus rejected');
  throwsCode(() => replayTimeline([{ ...okEvents[0], payload_hash: 'zz' }]), 'ERR_REPLAY_EVENT', '8.24 bad payload_hash rejected');
  throwsCode(() => replayTimeline([{ seq: 1 }]), 'ERR_REPLAY_EVENT', '8.25 missing fields rejected');
  throwsCode(() => replayTimeline('nope'), 'ERR_REPLAY_EVENTS', '8.26 non-array rejected');
  const frozen = Object.freeze(okEvents.map((e) => Object.freeze({ ...e })));
  check(replayTimeline(frozen).steps === 2, '8.27 frozen events replay without mutation');
  check(replayTimeline(okEvents, (ev, ctx) => { ctx.state.seen = (ctx.state.seen || 0) + 1; return ctx.clock.nowUs(); }).outputs.join(',') === '10,20', '8.28 handler sees virtual clock seeked to each mono_us');
}

// ───────────────────────────────────── 9. unknown fields ignored everywhere
{
  const bus = createKernelBus({ clock: createVirtualClock() });
  check(bus.audio.openInput({ source: 'mic', unknown: 1 }).ok === true, '9.1 openInput ignores unknown field');
  check(bus.audio.subscribe('c', () => {}).ok === true, '9.2 subscribe ok');
  check(bus.audio.push(new Int16Array([1]), { unknown: 2 }).ok === true, '9.3 push ignores unknown opts');
  const sp = bus.pty.spawn({ cols: 10, rows: 2, extra: { a: 1 } });
  check(sp.ok === true, '9.4 spawn ignores unknown opts');
  check(bus.timer.watch({ after_us: 5, weird_field: 'x' }, () => {}).ok === true, '9.5 watch ignores unknown field');
  const s = bus.input.send({ source: 'keyboard', kind: 'key', key: 'z', extra_ctx: 1 });
  check(s.ok === true, '9.6 input.send ignores unknown field');
  const recs = bus.record();
  check(recs.every((r) => eqKeys(Object.keys(r), RECORD_FIELDS)), '9.7 unknown fields never enter records');
}

// ───────────────────────────────────── 10. regressions (adversarial review)
{
  const mk = (o = {}) => {
    const clock = createVirtualClock();
    return { clock, bus: createKernelBus({ clock, ...o }) };
  };
  const sent = (extra) => {
    const { bus } = mk();
    let got = null;
    bus.input.subscribe('a', (e) => { got = e; });
    bus.input.send({ source: 'wkweb', kind: 'fill', value: 'S3CRET', ...extra });
    return JSON.stringify(got);
  };
  check(!sent({ vault: ['prod'] }).includes('S3CRET'), '10.1 non-string vault still masks (fail closed)');
  check(!sent({ secret: 'true' }).includes('S3CRET'), '10.2 truthy non-boolean secret still masks');
  {
    let reads = 0;
    const { bus } = mk();
    let got = null;
    bus.input.subscribe('a', (e) => { got = e; });
    bus.input.send({ source: 'wkweb', kind: 'fill', secret: true, value: 'S3CRET', get vault() { return reads++ < 2 ? 'alias' : 'S3CRET'; } });
    check(!JSON.stringify(got).includes('S3CRET'), '10.3 entry getters are read once');
  }
  {
    const { bus } = mk();
    let handled = false;
    bus.input.setVaultSink(() => ({ then: (_ok, fail) => { handled = typeof fail === 'function'; } }));
    bus.input.send({ source: 'wkweb', kind: 'fill', secret: true, value: 'S3CRET' });
    check(handled, '10.4 rejecting async vault sink is handled');
  }
  {
    const { bus } = mk();
    const late = [];
    bus.audio.openInput();
    bus.audio.subscribe('a', () => { bus.audio.subscribe('b', () => late.push('frame')); });
    bus.input.subscribe('a', () => { bus.input.subscribe('b', () => late.push('input')); });
    bus.audio.subscribeOutput('a', () => { bus.audio.tapReference('b', () => late.push('ref')); });
    bus.audio.push('x');
    bus.input.send({ source: 'keyboard', kind: 'key', key: 'k' });
    bus.audio.output('y');
    eq(late, [], '10.5 consumers added during fanout get only later events');
  }
  const screenOf = (chunks) => {
    const { bus } = mk();
    const id = bus.pty.spawn({ cols: 20, rows: 2 }).session_id;
    for (const c of chunks) bus.pty.output(id, c);
    return bus.pty.screen(id).lines;
  };
  eq(screenOf(['\x1b[3', '1mred', '\x1b', '[0m!']), ['red!', ''], '10.6 CSI split across chunks');
  eq(screenOf(['\x1b]0;ti', 'tle\x07a\x1b]8;;u\x1b\\b\x1bPq\x1b\\c']), ['abc', ''], '10.7 OSC/DCS strings not printed');
  eq(screenOf(['\x1b(Bhi']), ['hi', ''], '10.8 charset designation not printed');
  eq(screenOf(['\x1b[;5Hx']), ['    x', ''], '10.9 empty CSI parameter keeps its position');
  eq(screenOf(['abc\x1b[>1u\x1b[ AZ']), ['abcZ', ''], '10.10 private/intermediate CSI do not move the cursor');
  {
    const b = Buffer.from('한');
    eq(screenOf([b.subarray(0, 1), b.subarray(1)]), ['한', ''], '10.11 UTF-8 split across byte chunks');
  }
  eq(screenOf([`ab\x1b[${'9;'.repeat(5000)}Hc`]), ['abc', ''], '10.12 oversized CSI is dropped, not buffered');
  {
    const { bus, clock } = mk();
    bus.timer.watch({ id: 'a', after_us: 1, repeat_us: 10 }, () => { bus.timer.cancel('a'); });
    clock.advance(1);
    check(clock.pending() === 0 && bus.summary().timer.dones === 0, '10.13 cancel inside handler really cancels');
  }
  {
    const { bus, clock } = mk();
    bus.timer.watch({ after_us: 1 }, () => { throw new Error('x'); });
    try { clock.advance(1); } catch { /* old behaviour */ }
    check(bus.summary().timer.active === 0, '10.14 throwing handler leaves no zombie timer');
  }
  {
    const { bus, clock } = mk();
    let n = 0;
    bus.timer.watch({ after_us: 0, retries: 2000 }, () => { n += 1; return 'retry'; });
    try { clock.advance(0); } catch { /* old behaviour */ }
    check(n === 2001, '10.15 zero backoff never becomes NaN');
  }
  {
    const { bus } = mk();
    const r = bus.timer.watch({ after_us: 0, repeat_us: 2 ** 60 });
    const clock = createVirtualClock({ start_us: 2 ** 53 });
    check(r.ok === false && clock.nowUs() === 0, '10.16 unsafe integers rejected (repeat cannot stall time)');
  }
  {
    const { bus, clock } = mk();
    bus.timer.watch({ after_us: 1 }, () => { clock.advance(100); });
    clock.advance(5);
    check(clock.nowUs() === 101, '10.17 clock never goes backward after re-entrant advance');
  }
  {
    const { bus } = mk();
    bus.timer.watch({ id: 't2', after_us: 1 });
    check(bus.timer.watch({ after_us: 1 }).ok === true, '10.18 auto timer id skips a taken id');
  }
  {
    let locked = false;
    const { bus } = mk({ gate: () => !locked });
    bus.audio.subscribe('a', () => {});
    bus.audio.subscribeOutput('a', () => {});
    bus.audio.tapReference('a', () => {});
    bus.input.subscribe('a', () => {});
    bus.timer.watch({ id: 'a', after_us: 1 });
    const id = bus.pty.spawn().session_id;
    locked = true;
    const res = [
      bus.audio.unsubscribe('a'), bus.audio.unsubscribeOutput('a'), bus.audio.untapReference('a'),
      bus.input.unsubscribe('a'), bus.timer.cancel('a'), bus.pty.onData(id, () => {}), bus.pty.screen(id),
    ];
    eq(res.map((r) => r.err), Array(7).fill('gate_denied'), '10.19 gate covers removal, cancel and pty readers');
  }
  {
    const { bus } = mk();
    for (let i = 0; i < 2; i += 1) { bus.audio.openInput(); bus.audio.closeInput(); }
    const e = bus.record();
    throwsCode(() => replayTimeline([e[0], e[1], { ...e[3], seq: 9 }, e[2]], null, { to_seq: 3 }), 'ERR_REPLAY_SEQ', '10.20 order is verified outside the window too');
    check(replayTimeline(e, (ev) => { ev.op = 'zz'; }).events_hash === replayTimeline(e).events_hash, '10.21 handler cannot alter events_hash');
  }
}

// pty keys arrive one at a time: the ledger must not let them be read back from hashes
{
  const run = (text) => {
    const bus = createKernelBus({ clock: createVirtualClock() });
    const sid = bus.pty.spawn({}).session_id;
    for (const ch of text) {
      bus.pty.write(sid, ch);
      bus.pty.output(sid, ch);
    }
    return bus.record().filter((e) => e.op === 'write' || e.op === 'output').map((e) => e.payload_hash);
  };
  check(JSON.stringify(run('p4ss')) === JSON.stringify(run('zzzz')), '10.90 pty write and output hashes do not depend on the typed bytes');
}

// ───────────────────────────────────── summary
const summary = {
  suite: 'wk_kernel_bus',
  node: process.version,
  v8: process.versions.v8,
  schema: SCHEMA,
  record_schema: RECORD_SCHEMA,
  replay_schema: REPLAY_SCHEMA,
  pass,
  fail,
  failures,
};
console.log(JSON.stringify(summary, null, process.argv.includes('--json') ? 2 : 0));
process.exit(fail === 0 ? 0 : 1);
