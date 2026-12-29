// test_vfs_mount.mjs — Node 24 contract + adversarial fuzz tests for wk_vfs_mount/1.
// Run: node test_vfs_mount.mjs          -> JSON summary, exit 0 when fail === 0
//      node test_vfs_mount.mjs --json   -> pretty JSON summary

import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { randomUUID } from 'node:crypto';
import {
  SCHEMA,
  AUDIT_SCHEMA,
  PERM_CHARS,
  PERM_BITS,
  OPS,
  AUDIT_FIELDS,
  BIN_TIERS,
  NET_CAPS,
  BUS_MOUNTS,
  ERR_CODES,
  VfsError,
  createMountTable,
  defaultMountTable,
  defaultMountSpecs,
  resolve,
  check,
  attenuate,
  resolveBin,
  nodePermissionFlags,
  normalizePath,
  domainAllowed,
  permBits,
  bitsToPerms,
} from './vfs_mount.mjs';

let pass = 0;
let fail = 0;
const failures = [];

function checkIt(cond, name) {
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
  checkIt(ok, name);
}

function throwsCode(fn, code, name) {
  let got = null;
  try {
    fn();
  } catch (err) {
    got = err;
  }
  checkIt(got instanceof VfsError && got.code === code, name);
}

function denied(res, code, name) {
  checkIt(res && res.ok === false && res.decision === 'deny' && res.err && res.err.code === code, name);
}

function allowed(res, name) {
  checkIt(res && res.ok === true && res.decision === 'allow' && res.err === null, name);
}

// ───────────────────────────────────── 0. schema, constants, exports

checkIt(SCHEMA === 'wk_vfs_mount/1', '0.1 SCHEMA');
checkIt(AUDIT_SCHEMA === 'wk_vfs_mount.audit/1', '0.2 AUDIT_SCHEMA');
eq(PERM_CHARS, ['r', 'w', 'x', 'l', 'i'], '0.3 PERM_CHARS');
eq(PERM_BITS, { r: 1, w: 2, x: 4, l: 8, i: 16 }, '0.4 PERM_BITS');
eq(OPS, ['read', 'write', 'list', 'exec', 'inject', 'stat'], '0.5 OPS');
eq(AUDIT_FIELDS, ['seq', 'decision', 'op', 'mount', 'path', 'perm', 'cap', 'err'], '0.6 AUDIT_FIELDS');
eq(BIN_TIERS, ['runtimes/bin', '$HOME/bin', '$HOME/.local/bin'], '0.7 BIN_TIERS');
eq(NET_CAPS, ['http.fetch', 'ws'], '0.8 NET_CAPS');
checkIt(BUS_MOUNTS.length === 5, '0.9 BUS_MOUNTS = 5');
eq(BUS_MOUNTS.map((b) => b.iface), ['audio.mix', 'input.bus', 'pty.session', 'timer.watch', 'trace.span'], '0.10 bus interface alignment (#1576/#1571)');
checkIt(typeof createMountTable === 'function' && typeof defaultMountTable === 'function' && typeof defaultMountSpecs === 'function', '0.11 table exports');
checkIt(typeof resolve === 'function' && typeof check === 'function' && typeof attenuate === 'function', '0.12 resolve/check/attenuate exports');
checkIt(typeof resolveBin === 'function' && typeof nodePermissionFlags === 'function' && typeof normalizePath === 'function', '0.13 resolver/projection exports');
checkIt(typeof domainAllowed === 'function' && typeof permBits === 'function' && typeof bitsToPerms === 'function', '0.14 domain/perm exports');
checkIt(permBits('') === 0 && permBits('r') === 1 && permBits('w') === 2 && permBits('x') === 4 && permBits('l') === 8 && permBits('i') === 16, '0.15 permBits single bits');
checkIt(permBits('rwxli') === 31 && bitsToPerms(31) === 'rwxli' && bitsToPerms(5) === 'rx', '0.16 permBits roundtrip');
throwsCode(() => permBits('rq'), ERR_CODES.ARG, '0.17 permBits bad char');
eq(ERR_CODES.VAULT, 'ERR_VFS_VAULT', '0.18 ERR_CODES stable');

// ───────────────────────────────────── 1. default mount layout

{
  const t = defaultMountTable();
  const paths = t.entries.map((e) => e.path);
  for (const p of ['/home', '/bin', '/vault', '/bus', '/bus/audio', '/bus/input', '/bus/pty', '/bus/timer', '/bus/trace', '/repo', '/net']) {
    checkIt(paths.includes(p), `1.1 layout has ${p}`);
  }
  checkIt(paths.length === 11, '1.2 default table has 11 mounts');
  const home = t.entry('/home');
  eq([home.perms, home.ro, home.caps], ['rwl', false, ['fs.home']], '1.3 /home rwl + fs.home cap');
  const bin = t.entry('/bin');
  eq([bin.perms, bin.ro, bin.caps], ['rx', true, ['exec.bin']], '1.4 /bin rx ro');
  const vault = t.entry('/vault');
  eq([vault.perms, vault.inject_only, vault.ops, vault.caps], ['i', true, ['inject'], ['vault.inject']], '1.5 /vault inject-only');
  const bus = t.entry('/bus');
  eq([bus.perms, bus.ops], ['l', ['list', 'stat']], '1.6 /bus namespace l');
  for (const b of BUS_MOUNTS) {
    const e = t.entry(b.path);
    eq([e.perms, e.caps], [b.perms, b.caps], `1.7 ${b.path} perms/caps`);
  }
  const repo = t.entry('/repo');
  eq([repo.perms, repo.ro], ['rl', true], '1.8 /repo ro');
  const net = t.entry('/net');
  eq([net.perms, net.opt_in, net.ops, net.caps, net.domains], ['x', true, ['exec'], ['http.fetch', 'ws'], []], '1.9 /net opt-in exec-only caps');
  checkIt(Object.isFrozen(t) && Object.isFrozen(t.entries) && Object.isFrozen(home), '1.10 table and entries frozen');
  let flat = true;
  for (let i = 1; i < t.entries.length; i += 1) {
    if (t.entries[i - 1].path.length < t.entries[i].path.length) flat = false;
  }
  checkIt(flat, '1.11 entries sorted longest-prefix first');
  checkIt(t.isEnabled('/home') === true && t.isEnabled('/net') === false, '1.12 opt-in net disabled by default');
  checkIt(t.schema === SCHEMA && t.audit_schema === AUDIT_SCHEMA, '1.13 table schema fields');
  eq(t.entry('/nope'), null, '1.14 entry() unknown = null');
}

// ───────────────────────────────────── 2. path normalization / rejection

{
  const n = (p) => normalizePath(p);
  checkIt(n('/home').ok && n('/home').path === '/home', '2.1 /home');
  checkIt(n('/home/').path === '/home', '2.2 trailing slash stripped');
  checkIt(n('//home///a//b').path === '/home/a/b', '2.3 duplicate slashes collapsed');
  checkIt(n('/home/./a').path === '/home/a', '2.4 dot segment removed');
  checkIt(n('/').path === '/', '2.5 root');
  checkIt(n('/home/부/파일.txt').path === '/home/부/파일.txt', '2.6 unicode allowed');
  checkIt(n('/home/a%20b').path === '/home/a%20b', '2.7 harmless percent escape allowed');
  checkIt(n('/home/\uD83D\uDE00').ok, '2.8 valid surrogate pair allowed');

  eq(n('home/x').err.code, ERR_CODES.PATH, '2.9 relative rejected');
  eq(n('').err.code, ERR_CODES.PATH, '2.10 empty rejected');
  eq(n(null).err.code, ERR_CODES.ARG, '2.11 null rejected');
  eq(n(42).err.code, ERR_CODES.ARG, '2.12 number rejected');
  eq(n('/home/a\u0000b').err.code, ERR_CODES.CHAR, '2.13 NUL rejected');
  eq(n('/home/a\u0000b').err.message, 'nul', '2.14 NUL reason');
  for (const [label, cp] of [['LF', '\n'], ['CR', '\r'], ['TAB', '\t'], ['DEL', '\x7f'], ['US', '\x1f']]) {
    eq(n(`/home/a${cp}b`).err.code, ERR_CODES.CHAR, `2.15 control ${label} rejected`);
  }
  for (const [label, cp] of [['ZWSP', '\u200B'], ['ZWNJ', '\u200C'], ['ZWJ', '\u200D'], ['WJ', '\u2060'], ['BOM', '\uFEFF'], ['RLO', '\u202E'], ['SHY', '\u00AD'], ['LS', '\u2028'], ['PS', '\u2029'], ['NEL', '\u0085']]) {
    eq(n(`/home/a${cp}b`).err.code, ERR_CODES.CHAR, `2.16 zero-width/bidi ${label} rejected`);
  }
  eq(n('/home/\uD800').err.code, ERR_CODES.CHAR, '2.17 lone high surrogate rejected');
  eq(n('/home/\uD800').err.message, 'lone_surrogate', '2.18 lone high reason');
  eq(n('/home/\uDFFFx').err.code, ERR_CODES.CHAR, '2.19 lone low surrogate rejected');
  eq(n('/home/\uDC00\uD800').err.code, ERR_CODES.CHAR, '2.20 reversed surrogate pair rejected');
  eq(n('/home\\a').err.code, ERR_CODES.TRAVERSAL, '2.21 backslash rejected');
  eq(n('/home\\a').err.message, 'backslash', '2.22 backslash reason');
  eq(n('/home/../etc').err.code, ERR_CODES.TRAVERSAL, '2.23 .. traversal rejected');
  eq(n('/home/../etc').err.message, 'dotdot', '2.24 .. reason');
  eq(n('/../home').err.code, ERR_CODES.TRAVERSAL, '2.25 leading .. rejected');
  eq(n('/home/a/../../b').err.code, ERR_CODES.TRAVERSAL, '2.26 nested .. rejected');
  eq(n('/home/..').err.code, ERR_CODES.TRAVERSAL, '2.27 trailing .. rejected');
  eq(n('/home/%2e%2e/etc').err.code, ERR_CODES.TRAVERSAL, '2.28 %2e%2e rejected');
  eq(n('/home/%2Fetc').err.code, ERR_CODES.TRAVERSAL, '2.29 %2F rejected');
  eq(n('/home/%5cetc').err.code, ERR_CODES.TRAVERSAL, '2.30 %5c rejected');
  eq(n('/home/%00').err.code, ERR_CODES.TRAVERSAL, '2.31 %00 rejected');
  eq(n(`/${'a'.repeat(4096)}`).err.code, ERR_CODES.TOO_LONG, '2.32 over max length rejected');
}

// ───────────────────────────────────── 3. longest-prefix + boundary safety

{
  const t = defaultMountTable();
  const r = (p) => resolve(t, p);
  checkIt(r('/home').ok && r('/home').mount === '/home', '3.1 /home exact');
  checkIt(r('/home/a/b').ok && r('/home/a/b').mount === '/home', '3.2 /home nested');
  denied(r('/home2'), ERR_CODES.NOT_MOUNTED, '3.3 /home2 does not match /home');
  denied(r('/home2/x'), ERR_CODES.NOT_MOUNTED, '3.4 /home2/x not matched');
  denied(r('/homeball'), ERR_CODES.NOT_MOUNTED, '3.5 /homeball not matched');
  denied(r('/busx'), ERR_CODES.NOT_MOUNTED, '3.6 /busx not matched');
  denied(r('/repo2'), ERR_CODES.NOT_MOUNTED, '3.7 /repo2 not matched');
  denied(r('/vaultx'), ERR_CODES.NOT_MOUNTED, '3.8 /vaultx not matched');
  denied(r('/net2'), ERR_CODES.NOT_MOUNTED, '3.9 /net2 not matched');
  checkIt(r('/bus/audio/x').ok && r('/bus/audio/x').mount === '/bus/audio', '3.10 longest prefix picks /bus/audio');
  checkIt(r('/bus/audio').mount === '/bus/audio', '3.11 exact /bus/audio');
  checkIt(r('/bus/audiox').ok && r('/bus/audiox').mount === '/bus', '3.12 /bus/audiox falls to /bus (boundary safe)');
  checkIt(r('/bus/input').mount === '/bus/input', '3.13 /bus/input');
  checkIt(r('/repo/x').mount === '/repo' && r('/vault/token').mount === '/vault', '3.14 repo/vault match');
  eq(t.entries.find((e) => e.path === '/home').path, '/home', '3.15 boundary lookup uses entries');
}

// ───────────────────────────────────── 4. default-deny

{
  const t = defaultMountTable();
  denied(check(t, 'read', '/', { cap: 'fs.home' }), ERR_CODES.NOT_MOUNTED, '4.1 / denied');
  denied(check(t, 'read', '/etc/passwd', { cap: 'fs.home' }), ERR_CODES.NOT_MOUNTED, '4.2 /etc/passwd denied');
  denied(check(t, 'write', '/tmp/x', { cap: 'fs.home' }), ERR_CODES.NOT_MOUNTED, '4.3 /tmp denied');
  denied(check(t, 'exec', '/usr/bin/node', { cap: 'exec.bin' }), ERR_CODES.NOT_MOUNTED, '4.4 /usr/bin denied');
  denied(check(t, 'list', '/root', { cap: 'fs.home' }), ERR_CODES.NOT_MOUNTED, '4.5 /root denied');
  const log = t.auditLog();
  checkIt(log.length === 5 && log.every((e) => e.decision === 'deny' && e.err === ERR_CODES.NOT_MOUNTED), '4.6 every default-deny recorded');
}

// ───────────────────────────────────── 5. ops / permission matrix

{
  const t = defaultMountTable();
  const C = (op, p, ctx) => check(t, op, p, ctx);
  {
    const d = C('read', '/home/docs/a.txt', { cap: 'fs.home' });
    allowed(d, '5.1 /home read allow');
    checkIt(d.perm === 'r' && d.mount === '/home' && d.path === '/home/docs/a.txt', '5.2 /home read decision fields');
  }
  allowed(C('write', '/home/docs/a.txt', { cap: 'fs.home' }), '5.3 /home write allow');
  allowed(C('list', '/home/docs', { cap: 'fs.home' }), '5.4 /home list allow');
  allowed(C('stat', '/home/docs', { cap: 'fs.home' }), '5.5 /home stat allow');
  denied(C('exec', '/home/docs/run', { cap: 'fs.home' }), ERR_CODES.PERM, '5.6 /home exec denied');
  denied(C('inject', '/home/docs/x', { cap: 'fs.home' }), ERR_CODES.PERM, '5.7 /home inject denied');
  denied(C('read', '/home/docs/a', {}), ERR_CODES.CAP, '5.8 /home read without cap denied');
  denied(C('read', '/home/docs/a', { cap: 'vault.inject' }), ERR_CODES.CAP, '5.9 /home read wrong cap denied');
  denied(C('delete', '/home/docs/a', { cap: 'fs.home' }), ERR_CODES.OP, '5.10 unknown op denied');
  denied(C(5, '/home/docs/a', { cap: 'fs.home' }), ERR_CODES.OP, '5.11 non-string op denied');

  allowed(C('read', '/bin/tool', { cap: 'exec.bin' }), '5.12 /bin read allow');
  allowed(C('exec', '/bin/tool', { cap: 'exec.bin' }), '5.13 /bin exec allow');
  allowed(C('stat', '/bin/tool', { cap: 'exec.bin' }), '5.14 /bin stat allow');
  denied(C('list', '/bin', { cap: 'exec.bin' }), ERR_CODES.PERM, '5.15 /bin list denied (no l bit)');
  denied(C('write', '/bin/tool', { cap: 'exec.bin' }), ERR_CODES.READONLY, '5.16 /bin write readonly');
  denied(C('write', '/bin/tool', {}), ERR_CODES.CAP, '5.17 /bin write without cap denied first');

  allowed(C('read', '/repo/a/b.js', { cap: 'repo.read' }), '5.18 /repo read allow');
  allowed(C('list', '/repo/a', { cap: 'repo.read' }), '5.19 /repo list allow');
  allowed(C('stat', '/repo/a', { cap: 'repo.read' }), '5.20 /repo stat allow');
  denied(C('write', '/repo/a/b.js', { cap: 'repo.read' }), ERR_CODES.READONLY, '5.21 /repo write readonly');
  denied(C('exec', '/repo/a/b.js', { cap: 'repo.read' }), ERR_CODES.PERM, '5.22 /repo exec denied');
  denied(C('read', '/repo/a', { cap: 'fs.home' }), ERR_CODES.CAP, '5.23 /repo wrong cap denied');

  allowed(C('list', '/bus', { cap: 'bus.list' }), '5.24 /bus list allow');
  allowed(C('stat', '/bus', { cap: 'bus.list' }), '5.25 /bus stat allow');
  denied(C('read', '/bus', { cap: 'bus.list' }), ERR_CODES.PERM, '5.26 /bus read denied');
  denied(C('write', '/bus', { cap: 'bus.list' }), ERR_CODES.PERM, '5.27 /bus write denied');

  allowed(C('read', '/bus/audio/pcm', { cap: 'bus.audio' }), '5.28 /bus/audio read allow');
  allowed(C('write', '/bus/audio/pcm', { cap: 'bus.audio' }), '5.29 /bus/audio write allow');
  denied(C('list', '/bus/audio', { cap: 'bus.audio' }), ERR_CODES.PERM, '5.30 /bus/audio list denied');
  denied(C('exec', '/bus/audio/x', { cap: 'bus.audio' }), ERR_CODES.PERM, '5.31 /bus/audio exec denied');
  denied(C('read', '/bus/audio/x', { cap: 'bus.input' }), ERR_CODES.CAP, '5.32 /bus/audio wrong cap denied');
  allowed(C('read', '/bus/input/key', { cap: 'bus.input' }), '5.33 /bus/input read allow');
  allowed(C('write', '/bus/pty/0', { cap: 'bus.pty' }), '5.34 /bus/pty write allow');
  allowed(C('read', '/bus/timer/due', { cap: 'bus.timer' }), '5.35 /bus/timer read allow');
  denied(C('write', '/bus/timer/due', { cap: 'bus.timer' }), ERR_CODES.PERM, '5.36 /bus/timer write denied');
  allowed(C('read', '/bus/trace/span', { cap: 'bus.trace' }), '5.37 /bus/trace read allow');
  denied(C('write', '/bus/trace/span', { cap: 'bus.trace' }), ERR_CODES.PERM, '5.38 /bus/trace write denied');
}

// ───────────────────────────────────── 6. /vault inject-only + 0 B secret audit

{
  const hookEntries = [];
  const t = defaultMountTable({ audit: (e) => hookEntries.push(e) });
  for (const op of ['read', 'list', 'write', 'stat', 'exec']) {
    denied(check(t, op, '/vault/api_token', { cap: 'vault.inject' }), ERR_CODES.VAULT, `6.1 vault ${op} denied`);
    denied(check(t, op, '/vault/api_token', {}), ERR_CODES.VAULT, `6.2 vault ${op} denied even without cap`);
  }
  denied(check(t, 'read', '/vault', { cap: 'vault.inject' }), ERR_CODES.VAULT, '6.3 vault root read denied');
  denied(check(t, 'inject', '/vault/api_token', { cap: 'vault.inject' }), ERR_CODES.VAULT, '6.4 inject without handle denied');
  denied(check(t, 'inject', '/vault/api_token', { cap: 'vault.inject', handle: 'inj_bogus' }), ERR_CODES.VAULT, '6.5 inject unknown handle denied');

  const h = t.issueInjectHandle({ alias: 'api_token', sink: 'http.header' });
  checkIt(typeof h.id === 'string' && h.id.startsWith('inj_') && h.mount === '/vault' && h.alias === 'api_token' && h.sink === 'http.header', '6.6 handle issued');
  checkIt(Object.isFrozen(h), '6.7 handle frozen');
  const h2 = t.issueInjectHandle();
  checkIt(h.id !== h2.id && h2.alias === null && h2.sink === null, '6.8 handles unique / alias optional');
  throwsCode(() => t.issueInjectHandle({ alias: '../x' }), ERR_CODES.ARG, '6.9 bad alias rejected');
  throwsCode(() => t.issueInjectHandle({ sink: 'bad sink' }), ERR_CODES.ARG, '6.10 bad sink rejected');

  allowed(check(t, 'inject', '/vault/api_token', { cap: 'vault.inject', handle: h.id }), '6.11 inject with handle allow');
  denied(check(t, 'inject', '/vault/api_token', { cap: 'fs.home', handle: h.id }), ERR_CODES.VAULT, '6.12 inject wrong cap denied');
  denied(check(t, 'inject', '/vault/other_secret', { cap: 'vault.inject', handle: h.id }), ERR_CODES.VAULT, '6.13 alias-bound handle mismatch denied');
  allowed(check(t, 'inject', '/vault/anything', { cap: 'vault.inject', handle: h2.id }), '6.14 unbound handle any alias');
  denied(check(t, 'inject', '/vault/a/b', { cap: 'vault.inject', handle: h2.id }), ERR_CODES.VAULT, '6.15 nested vault path denied');
  denied(check(t, 'inject', '/vault/UPPER', { cap: 'vault.inject', handle: h2.id }), ERR_CODES.VAULT, '6.16 uppercase alias denied');

  const sentinel = `s3cr3t-${randomUUID()}-${randomUUID()}`;
  const before = t.auditCount();
  let delivered = null;
  const okRes = t.inject(h.id, 'api_token', sentinel, (v) => { delivered = v; });
  checkIt(okRes.ok === true && okRes.delivered === true && delivered === sentinel, '6.17 inject delivers secret to sink only');
  checkIt(t.auditCount() === before + 1, '6.18 inject = exactly one audit entry');
  const log = t.auditLog();
  const last = log[log.length - 1];
  eq(Object.keys(last), AUDIT_FIELDS, '6.19 inject audit has exact fields');
  checkIt(last.decision === 'allow' && last.op === 'inject' && last.path === '/vault/api_token' && last.perm === 'i' && last.cap === 'vault.inject' && last.err === null, '6.20 inject audit fields');
  checkIt(!t.auditJsonl().includes(sentinel), '6.21 secret 0 B in audit JSONL');
  checkIt(!JSON.stringify(okRes).includes(sentinel), '6.22 secret 0 B in inject result');
  checkIt(last.path.indexOf('s3cr3t') === -1 && JSON.stringify(last).length < 256, '6.23 audit entry small, no secret payload');

  const beforeThrow = t.auditCount();
  const throwRes = t.inject(h.id, 'api_token', sentinel, () => { throw new Error(`sink failed ${sentinel}`); });
  checkIt(throwRes.ok === true && throwRes.delivered === false && throwRes.err && throwRes.err.code === ERR_CODES.DELIVER, '6.24 deliver failure mapped without message');
  checkIt(!JSON.stringify(throwRes).includes(sentinel), '6.25 thrown message (with secret) not echoed');
  checkIt(!t.auditJsonl().includes(sentinel), '6.26 secret 0 B after deliver failure');
  checkIt(t.auditCount() === beforeThrow + 1, '6.27 failed deliver still one audit entry');
  checkIt(throwRes.err.message === 'deliver_failed', '6.28 deliver error message fixed');

  const beforeBad = t.auditCount();
  const badDeliver = t.inject(h.id, 'api_token', sentinel, 'not-a-function');
  denied(badDeliver, ERR_CODES.ARG, '6.29 non-function deliver denied');
  checkIt(badDeliver.delivered === false && t.auditCount() === beforeBad + 1, '6.30 nondeliver audited once');

  denied(t.inject('inj_nope', 'api_token', sentinel, () => {}), ERR_CODES.VAULT, '6.31 inject with unknown handle via method denied');
  checkIt(!t.auditJsonl().includes(sentinel) && hookEntries.length === t.auditCount(), '6.32 hook saw every entry, still 0 B secret');
  const sizes = log.filter((e) => e.op === 'inject').every((e) => !JSON.stringify(e).includes('s3cr3t'));
  checkIt(sizes, '6.33 inject audit entries carry no value');
}

// ───────────────────────────────────── 7. /net allowlist proxy (opt-in)

{
  const off = defaultMountTable();
  denied(check(off, 'exec', '/net/x', { cap: 'http.fetch', domain: 'api.github.com' }), ERR_CODES.OPTIN, '7.1 /net opt-in disabled by default');
  denied(check(off, 'exec', '/net', { cap: 'ws', domain: 'api.github.com' }), ERR_CODES.OPTIN, '7.2 /net root disabled');
  denied(resolve(off, '/net/x'), ERR_CODES.OPTIN, '7.3 resolve on disabled /net denied');
  denied(check(off, 'raw', '/net', { cap: 'http.fetch' }), ERR_CODES.OP, '7.4 raw L2 op is not part of OPS');

  const t = defaultMountTable({ enabled: ['/net'], netDomains: ['api.github.com', '*.example.org'] });
  allowed(check(t, 'exec', '/net/GET api.github.com', { cap: 'http.fetch', domain: 'api.github.com' }), '7.5 allowlisted exact domain');
  allowed(check(t, 'exec', '/net/ws', { cap: 'ws', domain: 'api.github.com' }), '7.6 ws cap allowed');
  allowed(check(t, 'exec', '/net/ws', { cap: 'http.fetch', domain: 'API.GITHUB.COM' }), '7.7 uppercase host normalized');
  allowed(check(t, 'exec', '/net/x', { cap: 'http.fetch', domain: 'sub.example.org' }), '7.8 wildcard single label allowed');
  denied(check(t, 'exec', '/net/x', { cap: 'http.fetch', domain: 'a.b.example.org' }), ERR_CODES.DOMAIN, '7.9 wildcard multi label denied');
  denied(check(t, 'exec', '/net/x', { cap: 'http.fetch', domain: 'evil-example.org' }), ERR_CODES.DOMAIN, '7.10 suffix confusion denied');
  denied(check(t, 'exec', '/net/x', { cap: 'http.fetch', domain: 'example.org' }), ERR_CODES.DOMAIN, '7.11 wildcard apex denied');
  denied(check(t, 'exec', '/net/x', { cap: 'http.fetch', domain: 'evil.com' }), ERR_CODES.DOMAIN, '7.12 non-allowlisted denied');
  denied(check(t, 'exec', '/net/x', { cap: 'http.fetch', domain: 'api.github.com:443' }), ERR_CODES.DOMAIN, '7.13 port in host denied');
  denied(check(t, 'exec', '/net/x', { cap: 'http.fetch', domain: 'https://api.github.com' }), ERR_CODES.DOMAIN, '7.14 url in host denied');
  denied(check(t, 'exec', '/net/x', { cap: 'http.fetch', domain: '169.254.169.254' }), ERR_CODES.DOMAIN, '7.15 IP literal denied');
  denied(check(t, 'exec', '/net/x', { cap: 'http.fetch' }), ERR_CODES.DOMAIN, '7.16 missing domain denied');
  denied(check(t, 'exec', '/net/x', { cap: 'exec', domain: 'api.github.com' }), ERR_CODES.CAP, '7.17 non-net cap denied');
  denied(check(t, 'read', '/net/x', { cap: 'http.fetch', domain: 'api.github.com' }), ERR_CODES.PERM, '7.18 read op on /net denied');
  allowed(check(t, 'exec', '/net/x', { cap: 'http.fetch', domain: 'api.github.com' }), '7.19 exec op allowed');
  const empty = defaultMountTable({ enabled: ['/net'] });
  denied(check(empty, 'exec', '/net/x', { cap: 'http.fetch', domain: 'api.github.com' }), ERR_CODES.DOMAIN, '7.20 enabled with empty allowlist denies all');
  checkIt(!OPS.includes('raw') && !OPS.includes('packet') && !OPS.includes('l2'), '7.21 no raw L2 ops exist');
  checkIt(domainAllowed(['*.example.org'], 'sub.example.org') === true && domainAllowed(['*.example.org'], 'sub.example.org.evil.com') === false, '7.22 domainAllowed wildcard strict');
}

// ───────────────────────────────────── 8. permissions + attenuation (monotonic)

{
  const parent = defaultMountTable({ enabled: ['/net'], netDomains: ['api.github.com', '*.example.org'] });

  const c1 = attenuate(parent, [{ path: '/home', perms: 'r', caps: ['fs.home'] }]);
  allowed(check(c1, 'read', '/home/a', { cap: 'fs.home' }), '8.1 attenuated /home r read allow');
  denied(check(c1, 'write', '/home/a', { cap: 'fs.home' }), ERR_CODES.PERM, '8.2 attenuated /home write denied');

  const c2 = attenuate(parent, [{ path: '/home/work', perms: 'rl', caps: ['fs.home'] }]);
  allowed(check(c2, 'read', '/home/work/a', { cap: 'fs.home' }), '8.3 subpath mount allowed');
  denied(check(c2, 'write', '/home/work/a', { cap: 'fs.home' }), ERR_CODES.PERM, '8.4 subpath restricted');

  checkIt(attenuate(parent, [{ path: '/home', perms: 'rwl', caps: ['fs.home'] }]).entry('/home').perms === 'rwl', '8.5 equal perms allowed');
  throwsCode(() => attenuate(parent, [{ path: '/home', perms: 'rwlx', caps: ['fs.home'] }]), ERR_CODES.ATTENUATE, '8.6 perms expansion rejected');
  throwsCode(() => attenuate(parent, [{ path: '/home', perms: 'rw', caps: ['fs.home', 'fs.root'] }]), ERR_CODES.ATTENUATE, '8.7 cap expansion rejected');
  throwsCode(() => attenuate(parent, [{ path: '/home', perms: 'r' }]), ERR_CODES.ATTENUATE, '8.8 unrestricted child cap rejected');
  throwsCode(() => attenuate(parent, [{ path: '/etc', perms: 'rl', caps: ['fs.home'] }]), ERR_CODES.ATTENUATE, '8.9 uncovered mount rejected');
  throwsCode(() => attenuate(parent, [{ path: '/home2', perms: 'r', caps: ['fs.home'] }]), ERR_CODES.ATTENUATE, '8.10 boundary /home2 not covered');

  // ops expansion: parent /net ops=['exec'] excludes stat, child omitting ops would allow stat via x bit
  throwsCode(() => attenuate(parent, [{
    path: '/net', perms: 'x', opt_in: true, caps: ['http.fetch'], domains: ['api.github.com'],
  }]), ERR_CODES.ATTENUATE, '8.11 implicit op expansion rejected');
  const cNet = attenuate(parent, [{
    path: '/net', perms: 'x', ops: ['exec'], opt_in: true, caps: ['http.fetch'], domains: ['api.github.com'],
  }]);
  allowed(check(cNet, 'exec', '/net/x', { cap: 'http.fetch', domain: 'api.github.com' }), '8.12 attenuated /net exec allow');
  denied(check(cNet, 'stat', '/net/x', { cap: 'http.fetch', domain: 'api.github.com' }), ERR_CODES.PERM, '8.13 attenuated /net stat denied');
  denied(check(cNet, 'exec', '/net/x', { cap: 'http.fetch', domain: 'sub.example.org' }), ERR_CODES.DOMAIN, '8.14 narrowed domains enforced');
  throwsCode(() => attenuate(parent, [{
    path: '/net', perms: 'x', ops: ['exec'], opt_in: true, caps: ['http.fetch'], domains: ['evil.com'],
  }]), ERR_CODES.ATTENUATE, '8.15 domain expansion rejected');
  throwsCode(() => attenuate(parent, [{
    path: '/net', perms: 'x', ops: ['exec'], opt_in: true, caps: ['http.fetch'], domains: ['*.sub.example.org'],
  }]), ERR_CODES.ATTENUATE, '8.16 deeper wildcard expansion rejected');
  const cNetEq = attenuate(parent, [{
    path: '/net', perms: 'x', ops: ['exec'], opt_in: true, caps: ['http.fetch'], domains: ['*.example.org'],
  }]);
  allowed(check(cNetEq, 'exec', '/net/x', { cap: 'http.fetch', domain: 'a.example.org' }), '8.17 same wildcard allowed');
  const cNetInherit = attenuate(parent, [{
    path: '/net', perms: 'x', ops: ['exec'], opt_in: true, caps: ['http.fetch'],
  }]);
  eq(cNetInherit.entry('/net').domains, ['api.github.com', '*.example.org'], '8.18 omitted domains inherit parent');

  // vault attenuation
  const cVault = attenuate(parent, [{ path: '/vault', perms: 'i', ops: ['inject'], inject_only: true, caps: ['vault.inject'] }]);
  denied(check(cVault, 'read', '/vault/x', { cap: 'vault.inject' }), ERR_CODES.VAULT, '8.19 attenuated vault still inject-only');
  const vh = cVault.issueInjectHandle({ alias: 'x' });
  let got = null;
  cVault.inject(vh.id, 'x', 'payload', (v) => { got = v; });
  checkIt(got === 'payload', '8.20 attenuated vault inject works');
  throwsCode(() => attenuate(parent, [{ path: '/vault', perms: 'i', ops: ['inject'], caps: ['vault.inject'] }]), ERR_CODES.ATTENUATE, '8.21 relaxing inject_only rejected');
  throwsCode(() => attenuate(parent, [{ path: '/vault', perms: 'ri', ops: ['inject'], inject_only: true, caps: ['vault.inject'] }]), ERR_CODES.ATTENUATE, '8.22 vault perm expansion rejected');

  // bin / repo
  const cBin = attenuate(parent, [{ path: '/bin', perms: 'r', caps: ['exec.bin'] }]);
  allowed(check(cBin, 'read', '/bin/x', { cap: 'exec.bin' }), '8.23 attenuated bin read');
  denied(check(cBin, 'exec', '/bin/x', { cap: 'exec.bin' }), ERR_CODES.PERM, '8.24 attenuated bin exec dropped');
  throwsCode(() => attenuate(parent, [{ path: '/bin', perms: 'rw', caps: ['exec.bin'] }]), ERR_CODES.ATTENUATE, '8.25 bin perm expansion rejected');
  const cRepo = attenuate(parent, [{ path: '/repo', perms: 'rl', caps: ['repo.read'] }]);
  denied(check(cRepo, 'write', '/repo/x', { cap: 'repo.read' }), ERR_CODES.READONLY, '8.26 attenuated repo stays readonly');
  throwsCode(() => attenuate(parent, [{ path: '/repo', perms: 'rlw', caps: ['repo.read'] }]), ERR_CODES.ATTENUATE, '8.27 repo perm expansion rejected');

  // opt-in / enabled monotonic
  const offParent = defaultMountTable();
  const cDisabled = attenuate(offParent, [{ path: '/net', perms: 'x', ops: ['exec'], opt_in: true, caps: ['http.fetch'], domains: [] }]);
  denied(check(cDisabled, 'exec', '/net/x', { cap: 'http.fetch', domain: 'api.github.com' }), ERR_CODES.OPTIN, '8.28 child of disabled opt-in stays disabled');
  throwsCode(() => attenuate(offParent, [{ path: '/net', perms: 'x', ops: ['exec'], caps: ['http.fetch'], domains: [] }]), ERR_CODES.ATTENUATE, '8.29 dropping opt_in rejected');

  // root containment (virtual parent has no host root -> any root binding is an expansion)
  throwsCode(() => attenuate(parent, [{ path: '/home', perms: 'r', caps: ['fs.home'], root: '/tmp' }]), ERR_CODES.ATTENUATE, '8.30 binding root to virtual parent rejected');
}

// roots with a real temp dir
{
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'wk-vfs-root-'));
  try {
    const homeDir = path.join(tmp, 'home');
    const sub = path.join(homeDir, 'sub');
    fs.mkdirSync(sub, { recursive: true });
    const parent = defaultMountTable({ home: homeDir });
    const cIn = attenuate(parent, [{ path: '/home', perms: 'rl', caps: ['fs.home'], root: sub }]);
    allowed(check(cIn, 'read', '/home/a', { cap: 'fs.home' }), '8.31 child root inside parent allowed');
    const cEq = attenuate(parent, [{ path: '/home', perms: 'rl', caps: ['fs.home'], root: homeDir }]);
    allowed(check(cEq, 'read', '/home/a', { cap: 'fs.home' }), '8.32 child root equal parent allowed');
    throwsCode(() => attenuate(parent, [{ path: '/home', perms: 'rl', caps: ['fs.home'], root: tmp }]), ERR_CODES.ATTENUATE, '8.33 parent dir root expansion rejected');
    throwsCode(() => attenuate(parent, [{ path: '/home', perms: 'rl', caps: ['fs.home'], root: '/etc' }]), ERR_CODES.ATTENUATE, '8.34 /etc root expansion rejected');
    const virtualParent = defaultMountTable();
    throwsCode(() => attenuate(virtualParent, [{ path: '/home', perms: 'rl', caps: ['fs.home'], root: homeDir }]), ERR_CODES.ATTENUATE, '8.35 binding root to virtual parent rejected');
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
}

// chain attenuation + parent immutability + hook inheritance
{
  let hookCount = 0;
  const parent = defaultMountTable({ audit: () => { hookCount += 1; } });
  const child = attenuate(parent, [{ path: '/home/work', perms: 'rl', caps: ['fs.home'] }]);
  const grand = attenuate(child, [{ path: '/home/work/docs', perms: 'r', caps: ['fs.home'] }]);
  allowed(check(grand, 'read', '/home/work/docs/a', { cap: 'fs.home' }), '8.36 grandchild read allow');
  denied(check(grand, 'list', '/home/work/docs', { cap: 'fs.home' }), ERR_CODES.PERM, '8.37 grandchild list denied');
  throwsCode(() => attenuate(grand, [{ path: '/home/work/docs', perms: 'rl', caps: ['fs.home'] }]), ERR_CODES.ATTENUATE, '8.38 grandchild expansion rejected');
  checkIt(parent.entry('/home').perms === 'rwl' && parent.auditCount() === 0, '8.39 attenuation leaves parent untouched');
  checkIt(hookCount === 2, '8.40 child inherits parent audit hook');
  denied(check(child, 'read', '/home/other', { cap: 'fs.home' }), ERR_CODES.NOT_MOUNTED, '8.41 narrowed child mount boundary holds');
  throwsCode(() => attenuate(parent, [{ path: '/home', perms: 'r', caps: ['fs.home'], domains: ['api.github.com'] }]), ERR_CODES.ATTENUATE, '8.42 domains on non-net mount rejected');
}

// ───────────────────────────────────── 9. audit log invariants

{
  const external = [];
  const t = defaultMountTable({ audit: (e) => external.push(e) });
  resolve(t, '/home/a');
  check(t, 'read', '/home/a', { cap: 'fs.home' });
  check(t, 'read', '/etc/passwd', { cap: 'fs.home' });
  check(t, 'write', '/bin/x', { cap: 'exec.bin' });
  check(t, 'bogus', '/home/a', { cap: 'fs.home' });
  check(t, 'read', '/home/a', { cap: 'bad cap value' });
  resolve(t, '/home/../etc');
  resolve(t, '/home/a\u0000');

  const log = t.auditLog();
  checkIt(log.length === 8 && t.auditCount() === 8, '9.1 one audit entry per decision');
  checkIt(log.every((e) => Object.isFrozen(e)), '9.2 audit entries frozen');
  eq(log.map((e) => e.seq), [1, 2, 3, 4, 5, 6, 7, 8], '9.3 seq contiguous 1..N');
  const fieldsOk = log.every((e) => JSON.stringify(Object.keys(e)) === JSON.stringify(AUDIT_FIELDS));
  checkIt(fieldsOk, '9.4 exact audit field order');
  checkIt(log[0].op === 'resolve' && log[0].decision === 'allow' && log[0].mount === '/home' && log[0].err === null, '9.5 resolve audit');
  checkIt(log[1].decision === 'allow' && log[1].op === 'read' && log[1].perm === 'r' && log[1].cap === 'fs.home' && log[1].err === null, '9.6 allow audit');
  checkIt(log[2].decision === 'deny' && log[2].err === ERR_CODES.NOT_MOUNTED && log[2].mount === null, '9.7 deny audit');
  checkIt(log[3].decision === 'deny' && log[3].err === ERR_CODES.READONLY && log[3].perm === 'w', '9.8 readonly audit');
  checkIt(log[4].err === ERR_CODES.OP && log[4].op === 'bogus', '9.9 unknown op audit keeps token');
  checkIt(log[5].err === ERR_CODES.CAP && log[5].cap === null, '9.10 unsafe cap string nulled in audit');
  checkIt(log[6].op === 'resolve' && log[6].err === ERR_CODES.TRAVERSAL && log[6].path === null, '9.11 invalid path audit path null');
  checkIt(log[7].err === ERR_CODES.CHAR, '9.12 NUL path audit');
  checkIt(external.length === 8 && external.every((e) => Object.isFrozen(e)), '9.13 hook receives frozen entries');
  const copy = t.auditLog();
  try { copy.push({}); } catch { /* frozen */ }
  checkIt(t.auditLog().length === 8, '9.14 auditLog copy cannot mutate table log');
  const lines = t.auditJsonl().split('\n');
  checkIt(lines.length === 8 && lines.every((l) => { try { JSON.parse(l); return true; } catch { return false; } }), '9.15 auditJsonl parseable');
  const allowedSeq = log.filter((e) => e.decision === 'allow').every((e) => e.err === null);
  checkIt(allowedSeq, '9.16 allow entries carry null err');
  checkIt(log.every((e) => e.decision === 'deny' ? typeof e.err === 'string' && e.err.startsWith('ERR_VFS_') : true), '9.17 deny entries carry ERR_VFS_ code');
}

// ───────────────────────────────────── 10. determinism

{
  const seq = (t) => {
    const out = [];
    out.push(resolve(t, '/home/a/b'));
    out.push(check(t, 'read', '/home/a/b', { cap: 'fs.home' }));
    out.push(check(t, 'write', '/bin/x', { cap: 'exec.bin' }));
    out.push(check(t, 'read', '/vault/a', { cap: 'vault.inject' }));
    out.push(check(t, 'inject', '/vault/a', { cap: 'vault.inject' }));
    out.push(check(t, 'exec', '/bus/audio/x', { cap: 'bus.audio' }));
    out.push(check(t, 'read', '/etc/x', { cap: 'fs.home' }));
    out.push(check(t, 'exec', '/home/a\u200B', { cap: 'fs.home' }));
    return JSON.stringify(out);
  };
  const a = defaultMountTable();
  const b = defaultMountTable();
  const ra = seq(a);
  const rb = seq(b);
  checkIt(ra === rb, '10.1 decisions deterministic across fresh tables');
  checkIt(a.auditJsonl() === b.auditJsonl(), '10.2 audit JSONL deterministic across fresh tables');
  const again = seq(a);
  checkIt(JSON.stringify(JSON.parse(again).slice(0, 8)) === JSON.stringify(JSON.parse(ra).slice(0, 8)), '10.3 repeated sequence same decisions');
  checkIt(a.auditLog().length === 16 && b.auditLog().length === 8, '10.4 each call one entry');
}

// ───────────────────────────────────── 11. node --permission projection

{
  const t = defaultMountTable({ home: '/tmp/app-home', repoRoot: '/tmp/repo-cache' });
  const f = nodePermissionFlags(t);
  eq(f.read, ['/tmp/app-home', '/tmp/repo-cache'], '11.1 read roots sorted');
  eq(f.write, ['/tmp/app-home'], '11.2 write root only home (never /bin or /repo)');
  checkIt(f.allow_child_process === true, '11.3 exec bit -> allow-child-process');
  checkIt(f.flags[0] === '--permission', '11.4 flags start with --permission');
  checkIt(f.flags.includes('--allow-fs-read=/tmp/app-home') && f.flags.includes('--allow-fs-write=/tmp/app-home') && f.flags.includes('--allow-fs-read=/tmp/repo-cache'), '11.5 fs flags');
  checkIt(!f.flags.some((x) => x.includes('vault')) && !f.flags.some((x) => x.includes('/net')), '11.6 virtual mounts project no fs flags');
  checkIt(!f.flags.includes('--allow-fs-write=/tmp/repo-cache') && !f.flags.includes('--allow-fs-write=/bin'), '11.7 no write flag for ro mounts');
  const f2 = nodePermissionFlags(defaultMountTable({ home: '/tmp/app-home', repoRoot: '/tmp/repo-cache' }));
  eq(f2.flags, f.flags, '11.8 projection deterministic');
  const narrow = attenuate(t, [{ path: '/home', perms: 'r', caps: ['fs.home'] }]);
  const nf = nodePermissionFlags(narrow);
  eq(nf.write, [], '11.9 attenuated table drops write flag');
  eq(nf.read, ['/tmp/app-home'], '11.10 attenuated read root kept');
}

// ───────────────────────────────────── 12. /bin 4-step priority

{
  const home = '/u/app';
  const appRoot = '/android/app';
  const mk = (set) => resolveBin('tool', { home, appRoot, exists: (p) => set.has(p) });
  const all = new Set([
    '/android/app/runtimes/bin/tool',
    '/u/app/bin/tool',
    '/u/app/.local/bin/tool',
  ]);
  const r0 = mk(all);
  checkIt(r0.ok && r0.tier_index === 0 && r0.path === '/android/app/runtimes/bin/tool', '12.1 tier 1 runtimes/bin wins');
  const r1 = mk(new Set(['/u/app/bin/tool', '/u/app/.local/bin/tool']));
  checkIt(r1.ok && r1.tier_index === 1 && r1.path === '/u/app/bin/tool', '12.2 tier 2 $HOME/bin');
  const r2 = mk(new Set(['/u/app/.local/bin/tool']));
  checkIt(r2.ok && r2.tier_index === 2 && r2.path === '/u/app/.local/bin/tool', '12.3 tier 3 $HOME/.local/bin');
  const miss = mk(new Set(['/usr/bin/tool', '/bin/tool']));
  checkIt(miss.ok === false && miss.err.code === ERR_CODES.NOT_FOUND && miss.err.message === 'bin_miss_fail_closed', '12.4 4th step miss fail-closed (host PATH ignored)');
  for (const bad of ['../etc/passwd', 'a/b', '', '.hidden', 'a b', 'tool;rm']) {
    eq(resolveBin(bad, { home, exists: () => true }).err.code, ERR_CODES.ARG, `12.5 invalid bin name ${JSON.stringify(bad)}`);
  }
  eq(resolveBin('tool', { home }).err.code, ERR_CODES.ARG, '12.6 exists required');
  const missing = resolveBin('tool', { home, appRoot, exists: () => false });
  eq(missing.err.code, ERR_CODES.NOT_FOUND, '12.7 return shape');
  checkIt(missing.ok === false && Object.isFrozen(missing), '12.8 result frozen');
}

// ───────────────────────────────────── 13. symlink realpath escape

{
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'wk-vfs-sym-'));
  try {
    const homeDir = path.join(tmp, 'home');
    const outside = path.join(tmp, 'outside');
    fs.mkdirSync(homeDir);
    fs.mkdirSync(outside);
    fs.mkdirSync(path.join(homeDir, 'sub'));
    fs.mkdirSync(path.join(homeDir, 'realinside'));
    fs.writeFileSync(path.join(homeDir, 'ok.txt'), 'ok');
    fs.writeFileSync(path.join(outside, 'secret.txt'), 'OUTSIDE');
    fs.symlinkSync(path.join(homeDir, 'ok.txt'), path.join(homeDir, 'link-in.txt'));
    fs.symlinkSync(path.join(outside, 'secret.txt'), path.join(homeDir, 'link-out.txt'));
    fs.symlinkSync(outside, path.join(homeDir, 'dir-out'));
    fs.symlinkSync(path.join(outside, 'nonexistent.txt'), path.join(homeDir, 'dangling-out.txt'));
    fs.symlinkSync(path.join(homeDir, 'realinside'), path.join(homeDir, 'link-dir-in'));
    fs.symlinkSync(path.join(homeDir, 'loop-b'), path.join(homeDir, 'loop-a'));
    fs.symlinkSync(path.join(homeDir, 'loop-a'), path.join(homeDir, 'loop-b'));

    const t = defaultMountTable({ home: homeDir });
    const r = (p) => resolve(t, p);
    const homeReal = fs.realpathSync(homeDir);

    const ok = r('/home/ok.txt');
    checkIt(ok.ok && ok.host_path === path.join(homeReal, 'ok.txt'), '13.1 normal file inside root resolves');
    allowed(check(t, 'read', '/home/ok.txt', { cap: 'fs.home' }), '13.2 normal read allow');
    checkIt(r('/home/link-in.txt').ok, '13.3 symlink staying inside root allowed');
    checkIt(r('/home/link-dir-in/x').ok, '13.4 dir symlink inside root allowed');
    checkIt(r('/home/new.txt').ok && r('/home/new.txt').host_path === path.join(homeReal, 'new.txt'), '13.5 new file (write target) inside root allow');
    allowed(check(t, 'write', '/home/new.txt', { cap: 'fs.home' }), '13.6 write new file allow');
    denied(r('/home/link-out.txt'), ERR_CODES.SYMLINK, '13.7 symlink to outside file denied');
    denied(check(t, 'read', '/home/link-out.txt', { cap: 'fs.home' }), ERR_CODES.SYMLINK, '13.8 check read outside symlink denied');
    denied(check(t, 'write', '/home/dir-out/new.txt', { cap: 'fs.home' }), ERR_CODES.SYMLINK, '13.9 symlinked dir outside denied');
    denied(r('/home/dangling-out.txt'), ERR_CODES.SYMLINK, '13.10 dangling symlink outside denied');
    denied(r('/home/dir-out/secret.txt'), ERR_CODES.SYMLINK, '13.11 file through outside dir symlink denied');
    denied(r('/home/loop-a'), ERR_CODES.SYMLINK, '13.12 symlink loop denied');
    denied(r('/home/sub/../ok.txt'), ERR_CODES.TRAVERSAL, '13.13 .. rejected before fs');
    denied(r('/home/../../etc/passwd'), ERR_CODES.TRAVERSAL, '13.14 root escape rejected');

    const missingRoot = defaultMountTable({ home: path.join(tmp, 'does-not-exist') });
    denied(resolve(missingRoot, '/home/a'), ERR_CODES.SYMLINK, '13.15 missing home root fail-closed (root_missing)');
    eq(resolve(missingRoot, '/home/a').err.message, 'root_missing', '13.16 root_missing reason');

    const noReal = defaultMountTable({ home: homeDir, realpath: false });
    checkIt(resolve(noReal, '/home/link-out.txt').ok === true && resolve(noReal, '/home/link-out.txt').host_path === null, '13.17 realpath:false opt-out virtualizes host check');
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
}

// ───────────────────────────────────── 14. adversarial fuzz

{
  function mulberry32(seed) {
    let a = seed >>> 0;
    return () => {
      a = (a + 0x6d2b79f5) >>> 0;
      let t = a;
      t = Math.imul(t ^ (t >>> 15), t | 1);
      t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
      return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
    };
  }
  const rng = mulberry32(0xc0ffee);
  const pieces = [
    '/', '//', '..', '.', 'home', 'home2', 'bin', 'vault', 'bus', 'bus/audio', 'repo', 'net',
    '\\', '\u0000', '\n', '\r', '\t', '\u200B', '\u200C', '\u200D', '\u2060', '\uFEFF', '\u202E',
    '\uD800', '%2e', '%2f', '%5c', '%00', 'a', 'b', 'secret', '부', '\uFF0F', ' ', ':', '*',
  ];
  const caps = ['fs.home', 'exec.bin', 'repo.read', 'vault.inject', 'bus.audio', 'http.fetch', 'ws'];
  const validTemplates = [
    ['read', '/home/docs/file', { cap: 'fs.home' }],
    ['write', '/home/docs/file', { cap: 'fs.home' }],
    ['read', '/bin/tool', { cap: 'exec.bin' }],
    ['read', '/repo/a.js', { cap: 'repo.read' }],
    ['exec', '/net/x', { cap: 'http.fetch', domain: 'api.github.com' }],
    ['exec', '/net/x', { cap: 'ws', domain: 'api.github.com' }],
    ['exec', '/bus/audio/x', { cap: 'bus.audio' }],
    ['write', '/bus/audio/x', { cap: 'bus.audio' }],
    ['read', '/bus/input/x', { cap: 'bus.input' }],
  ];
  const t = defaultMountTable({ enabled: ['/net'], netDomains: ['api.github.com'] });

  const forbiddenSubstrings = ['\u0000', '\n', '\r', '\t', '\u200B', '\u200C', '\u200D', '\u2060', '\uFEFF', '\u202E', '\uD800', '\\', '%2e', '%2f', '%5c', '%00'];
  let fuzzAllowed = 0;
  let fuzzDenied = 0;
  let fuzzInvariantOk = true;
  let fuzzDeterminismOk = true;
  let fuzzNoThrow = true;
  let fuzzForbiddenOk = true;
  let fuzzBoundaryOk = true;
  let fuzzRelativeOk = true;
  let fuzzDotdotOk = true;
  const N = 2500;

  for (let i = 0; i < N; i += 1) {
    let p;
    let op;
    let ctx;
    if (rng() < 0.35) {
      const tpl = validTemplates[Math.floor(rng() * validTemplates.length)];
      op = tpl[0]; p = tpl[1]; ctx = tpl[2];
    } else {
      const n = 1 + Math.floor(rng() * 7);
      p = '';
      for (let j = 0; j < n; j += 1) p += pieces[Math.floor(rng() * pieces.length)];
      op = rng() < 0.5 ? 'read' : (rng() < 0.5 ? 'write' : 'exec');
      const cap = caps[Math.floor(rng() * caps.length)];
      ctx = { cap, domain: rng() < 0.7 ? 'api.github.com' : 'evil.com' };
    }
    let r1;
    let r2;
    try {
      r1 = t.check(op, p, ctx);
      r2 = t.check(op, p, ctx);
    } catch {
      fuzzNoThrow = false;
      continue;
    }
    if (JSON.stringify(r1) !== JSON.stringify(r2)) fuzzDeterminismOk = false;
    if (r1.ok) {
      fuzzAllowed += 1;
      if (!r1.path.startsWith(r1.mount === '/' ? '/' : `${r1.mount}/`) && r1.path !== r1.mount) fuzzBoundaryOk = false;
    } else {
      fuzzDenied += 1;
    }
    if (forbiddenSubstrings.some((s) => p.includes(s)) && r1.ok) fuzzForbiddenOk = false;
    const segs = p.split('/');
    if (segs.includes('..') && r1.ok) fuzzDotdotOk = false;
    if (p[0] !== '/' && r1.ok) fuzzRelativeOk = false;
    if (r1.ok && (r1.path === null || r1.mount === null)) fuzzInvariantOk = false;
  }
  checkIt(fuzzNoThrow, '14.1 fuzz never throws');
  checkIt(fuzzDeterminismOk, '14.2 fuzz repeat identical decisions');
  checkIt(fuzzForbiddenOk, '14.3 fuzz forbidden chars/substrings always denied');
  checkIt(fuzzDotdotOk, '14.4 fuzz .. always denied');
  checkIt(fuzzRelativeOk, '14.5 fuzz relative paths always denied');
  checkIt(fuzzBoundaryOk, '14.6 fuzz allowed paths respect mount boundary');
  checkIt(fuzzInvariantOk, '14.7 fuzz allow decisions always carry path/mount');
  checkIt(fuzzAllowed > 0 && fuzzDenied > 0, '14.8 fuzz exercised both allow and deny');
  checkIt(t.auditCount() === N * 2, '14.9 fuzz audit = exactly one entry per decision');
  checkIt(t.auditLog().every((e, idx) => e.seq === idx + 1), '14.10 fuzz audit seq contiguous');

  // percent-encoded traversal targeted fuzz
  let pctOk = true;
  for (let i = 0; i < 200; i += 1) {
    const raw = `/${pieces[Math.floor(rng() * pieces.length)]}/%2e%2e/${pieces[Math.floor(rng() * pieces.length)]}`;
    const r = t.check('read', raw, { cap: 'fs.home' });
    if (r.ok) pctOk = false;
  }
  checkIt(pctOk, '14.11 percent-encoded traversal fuzz all denied');
}

// ───────────────────────────────────── 15. table validation errors

{
  throwsCode(() => createMountTable('not-array'), ERR_CODES.TABLE, '15.1 non-array specs rejected');
  throwsCode(() => createMountTable([{ path: '/x', perms: 'r' }, { path: '/x', perms: 'w' }]), ERR_CODES.TABLE, '15.2 duplicate mount rejected');
  throwsCode(() => createMountTable([{ path: '/x', perms: 'z' }]), ERR_CODES.TABLE, '15.3 invalid perm char rejected');
  throwsCode(() => createMountTable([{ path: '/x', perms: 'rr' }]), ERR_CODES.TABLE, '15.4 duplicate perm char rejected');
  throwsCode(() => createMountTable([{ path: '/x', perms: 'rw', ro: true }]), ERR_CODES.TABLE, '15.5 ro with w rejected');
  throwsCode(() => createMountTable([{ path: '/x', perms: 'ri', inject_only: true }]), ERR_CODES.TABLE, '15.6 inject_only with extra perm rejected');
  throwsCode(() => createMountTable([{ path: 'relative', perms: 'r' }]), ERR_CODES.TABLE, '15.7 relative mount path rejected');
  throwsCode(() => createMountTable([{ path: '/x', perms: 'r', ops: ['nope'] }]), ERR_CODES.TABLE, '15.8 unknown op in spec rejected');
  throwsCode(() => createMountTable([{ path: '/x', perms: 'r', caps: ['bad cap'] }]), ERR_CODES.TABLE, '15.9 bad cap rejected');
  throwsCode(() => createMountTable([{ path: '/x', perms: 'r', domains: ['not a domain'] }]), ERR_CODES.TABLE, '15.10 bad domain rejected');
  throwsCode(() => createMountTable([{ path: '/x', perms: 'r' }], { audit: 'nope' }), ERR_CODES.TABLE, '15.11 bad audit hook rejected');
  throwsCode(() => check({}, 'read', '/home'), ERR_CODES.ARG, '15.12 non-table passed to check throws ERR_VFS_ARG');
  eq(createMountTable(undefined, {}).entries.length, 11, '15.13 createMountTable() defaults to default layout');
}

// ───────────────────────────────────── 16. attenuation and links against nested mounts

{
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'wk-vfs-nest-'));
  try {
    const home = path.join(tmp, 'home');
    const out = path.join(tmp, 'out');
    for (const dir of [home, out, path.join(home, 'secret'), path.join(home, 'work')]) fs.mkdirSync(dir);
    const parent = createMountTable([
      { path: '/home', root: home, perms: 'rwl' },
      { path: '/home/secret', root: path.join(home, 'secret'), perms: 'r' },
    ]);
    const wide = attenuate(parent, [{ path: '/home', perms: 'rwl' }]);
    denied(check(wide, 'write', '/home/secret/s'), ERR_CODES.ATTENUATE, '16.1 leaving out a nested mount does not widen it');
    allowed(check(wide, 'read', '/home/secret/s'), '16.2 the parent still allows the read');
    allowed(check(wide, 'write', '/home/work/f'), '16.3 the rest stays writable');
    const grand = attenuate(wide, [{ path: '/home', perms: 'rwl' }]);
    denied(check(grand, 'write', '/home/secret/s'), ERR_CODES.ATTENUATE, '16.4 nor does a grandchild');
    const sub = attenuate(parent, [{ path: '/home/work', perms: 'rwl' }]);
    eq(check(sub, 'write', '/home/work/secret/s').host_path, path.join(fs.realpathSync(home), 'work', 'secret', 's'),
      '16.5 a sub-mount without a root keeps the same files, not the parent root');
    fs.symlinkSync(out, path.join(home, 'link'));
    const moved = attenuate(parent, [{ path: '/home/link', root: path.join(home, 'link'), perms: 'rwl' }]);
    denied(check(moved, 'write', '/home/link/o'), ERR_CODES.ATTENUATE, '16.6 a child root that is a link leaving the parent is refused');
    fs.symlinkSync(path.join(home, 'secret'), path.join(home, 'alias'));
    denied(check(parent, 'write', '/home/alias/s'), ERR_CODES.SYMLINK, '16.7 a link into a nested mount is refused');
    const vault = defaultMountTable();
    const handle = vault.issueInjectHandle({ alias: 'k' });
    const sent = vault.inject(handle.id, 'k', 'v-async', async (v) => { throw new Error(v); });
    eq([sent.delivered, sent.err.code], [false, ERR_CODES.DELIVER], '16.8 an async sink is refused');
    checkIt(!JSON.stringify(sent).includes('v-async'), '16.9 and its message is not echoed');
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
}

// ───────────────────────────────────── summary

const summary = {
  suite: 'wk_vfs_mount',
  node: process.version,
  v8: process.versions.v8,
  schema: SCHEMA,
  audit_schema: AUDIT_SCHEMA,
  pass,
  fail,
  failures,
};
console.log(JSON.stringify(summary, null, process.argv.includes('--json') ? 2 : 0));
process.exit(fail === 0 ? 0 : 1);
