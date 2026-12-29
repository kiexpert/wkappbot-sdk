// vfs_mount.mjs — wk_vfs_mount/1 reference prototype (Node 24 ESM, zero external deps).
//
// Plan 9 style logical mount table for Wisdom Kernel: a logical path maps to a
// Capability + permission bits (r/w/x/l/i).  One table unifies Node --permission,
// wk_host/1 caps, vault inject, kernel bus (#1576/#1571) and repo read-only cache.
//
// Invariants (fail-closed):
//   1. path normalization rejects `..` escape, NUL, control chars, zero-width/bidi,
//      lone surrogates, backslash, percent-encoded traversal and symlink escape.
//   2. default-deny: a path outside every mount is denied.
//   3. /vault (inject_only) denies read/list/write/stat/exec; only an issued
//      inject handle is accepted and no secret value ever reaches the audit log.
//   4. longest-prefix match, boundary safe (/home2 never matches /home).
//   5. monotonic attenuation: a child table can never widen a parent mount.
//   6. every decision is exactly one audit entry, 0 B of secrets.

import fs from 'node:fs';
import path from 'node:path';
import { randomBytes } from 'node:crypto';

export const SCHEMA = 'wk_vfs_mount/1';
export const AUDIT_SCHEMA = 'wk_vfs_mount.audit/1';

export const PERM_CHARS = Object.freeze(['r', 'w', 'x', 'l', 'i']);
export const PERM_BITS = Object.freeze({ r: 1, w: 2, x: 4, l: 8, i: 16 });
export const OPS = Object.freeze(['read', 'write', 'list', 'exec', 'inject', 'stat']);
export const OP_PERM = Object.freeze({ read: 'r', write: 'w', list: 'l', exec: 'x', inject: 'i' });
export const AUDIT_FIELDS = Object.freeze([
  'seq', 'decision', 'op', 'mount', 'path', 'perm', 'cap', 'err',
]);
export const MOUNT_FIELDS = Object.freeze([
  'path', 'root', 'perms', 'ro', 'inject_only', 'caps', 'ops', 'domains', 'opt_in', 'enabled', 'kind', 'label',
]);

export const BIN_TIERS = Object.freeze(['runtimes/bin', '$HOME/bin', '$HOME/.local/bin']);
export const DEFAULT_APP_ROOT = '/app';
export const NET_CAPS = Object.freeze(['http.fetch', 'ws']);
export const BUS_MOUNTS = Object.freeze([
  Object.freeze({ path: '/bus/audio', iface: 'audio.mix', caps: Object.freeze(['bus.audio']), perms: 'rw' }),
  Object.freeze({ path: '/bus/input', iface: 'input.bus', caps: Object.freeze(['bus.input']), perms: 'rw' }),
  Object.freeze({ path: '/bus/pty', iface: 'pty.session', caps: Object.freeze(['bus.pty']), perms: 'rw' }),
  Object.freeze({ path: '/bus/timer', iface: 'timer.watch', caps: Object.freeze(['bus.timer']), perms: 'r' }),
  Object.freeze({ path: '/bus/trace', iface: 'trace.span', caps: Object.freeze(['bus.trace']), perms: 'r' }),
]);

export const MAX_PATH_BYTES = 4096;
export const ZERO_WIDTH_CODEPOINTS = Object.freeze([
  0x0085, 0x00ad, 0x180e, 0x200b, 0x200c, 0x200d, 0x200e, 0x200f,
  0x2028, 0x2029, 0x202a, 0x202b, 0x202c, 0x202d, 0x202e, 0x2060,
  0x2066, 0x2067, 0x2068, 0x2069, 0xfeff,
]);

export const ERR_CODES = Object.freeze({
  ARG: 'ERR_VFS_ARG',
  TABLE: 'ERR_VFS_TABLE',
  PATH: 'ERR_VFS_PATH',
  TRAVERSAL: 'ERR_VFS_TRAVERSAL',
  CHAR: 'ERR_VFS_CHAR',
  TOO_LONG: 'ERR_VFS_TOO_LONG',
  NOT_MOUNTED: 'ERR_VFS_NOT_MOUNTED',
  OPTIN: 'ERR_VFS_OPTIN',
  SYMLINK: 'ERR_VFS_SYMLINK',
  VAULT: 'ERR_VFS_VAULT',
  READONLY: 'ERR_VFS_READONLY',
  PERM: 'ERR_VFS_PERM',
  CAP: 'ERR_VFS_CAP',
  DOMAIN: 'ERR_VFS_DOMAIN',
  OP: 'ERR_VFS_OP',
  ATTENUATE: 'ERR_VFS_ATTENUATE',
  DELIVER: 'ERR_VFS_DELIVER',
  NOT_FOUND: 'ERR_VFS_NOT_FOUND',
});

export class VfsError extends Error {
  constructor(code, message = '') {
    super(message || code);
    this.name = 'VfsError';
    this.code = code;
  }
}

const CAP_RE = /^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/;
const ALIAS_RE = /^[a-z0-9][a-z0-9._-]{0,63}$/;
const HOST_RE = /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*$/;
const BIN_NAME_RE = /^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/;
const PERCENT_TRAVERSAL_RE = /%2e|%2f|%5c|%00/i;
const TOKEN_RE = /^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/;

function errObj(code, message) {
  return Object.freeze({ code, message });
}

function freezeDecision(d) {
  return Object.freeze({
    ok: d.ok === true,
    decision: d.ok === true ? 'allow' : 'deny',
    op: d.op ?? null,
    path: d.path ?? null,
    mount: d.mount ?? null,
    perm: d.perm ?? null,
    cap: d.cap ?? null,
    host_path: d.host_path ?? null,
    err: d.ok === true ? null : (d.err ?? errObj(ERR_CODES.ARG, 'unknown')),
  });
}

function safeToken(value) {
  return typeof value === 'string' && TOKEN_RE.test(value) ? value : null;
}

function safeCap(value) {
  return typeof value === 'string' && CAP_RE.test(value) ? value : null;
}

// ───────────────────────────────────── path normalization (fail-closed)

/**
 * Normalize a logical POSIX path.  Any suspicious input is rejected, never repaired.
 * Returns { ok:true, path } or { ok:false, err }.
 */
export function normalizePath(raw) {
  if (typeof raw !== 'string') return { ok: false, err: errObj(ERR_CODES.ARG, 'path_not_string') };
  if (raw.length === 0) return { ok: false, err: errObj(ERR_CODES.PATH, 'empty_path') };
  if (raw.length > MAX_PATH_BYTES) return { ok: false, err: errObj(ERR_CODES.TOO_LONG, 'path_too_long') };

  for (let i = 0; i < raw.length; i += 1) {
    const c = raw.charCodeAt(i);
    if (c >= 0xd800 && c <= 0xdbff) {
      const next = raw.charCodeAt(i + 1);
      if (!(next >= 0xdc00 && next <= 0xdfff)) {
        return { ok: false, err: errObj(ERR_CODES.CHAR, 'lone_surrogate') };
      }
      i += 1;
      continue;
    }
    if (c >= 0xdc00 && c <= 0xdfff) return { ok: false, err: errObj(ERR_CODES.CHAR, 'lone_surrogate') };
    if (c === 0x00) return { ok: false, err: errObj(ERR_CODES.CHAR, 'nul') };
    if (c < 0x20 || c === 0x7f) return { ok: false, err: errObj(ERR_CODES.CHAR, 'control_char') };
    if (ZERO_WIDTH_CODEPOINTS.includes(c)) {
      return { ok: false, err: errObj(ERR_CODES.CHAR, 'zero_width_or_bidi') };
    }
    if (c === 0x5c) return { ok: false, err: errObj(ERR_CODES.TRAVERSAL, 'backslash') };
  }
  if (PERCENT_TRAVERSAL_RE.test(raw)) {
    return { ok: false, err: errObj(ERR_CODES.TRAVERSAL, 'percent_encoded_traversal') };
  }
  if (Buffer.byteLength(raw, 'utf8') > MAX_PATH_BYTES) {
    return { ok: false, err: errObj(ERR_CODES.TOO_LONG, 'path_too_long') };
  }
  if (raw[0] !== '/') return { ok: false, err: errObj(ERR_CODES.PATH, 'not_absolute') };

  const segments = [];
  for (const seg of raw.split('/')) {
    if (seg === '' || seg === '.') continue;
    if (seg === '..') return { ok: false, err: errObj(ERR_CODES.TRAVERSAL, 'dotdot') };
    segments.push(seg);
  }
  const norm = `/${segments.join('/')}`;
  if (norm.length > MAX_PATH_BYTES) return { ok: false, err: errObj(ERR_CODES.TOO_LONG, 'path_too_long') };
  return { ok: true, path: norm };
}

// ───────────────────────────────────── domains

function normalizeDomainPattern(input) {
  if (typeof input !== 'string') return null;
  const t = input.trim().toLowerCase();
  if (t.length === 0 || t.length > 253) return null;
  let wildcard = false;
  let d = t;
  if (d.startsWith('*.')) {
    wildcard = true;
    d = d.slice(2);
  }
  if (d.includes(':') || /^\d+\.\d+\.\d+\.\d+$/.test(d)) return null;
  if (!HOST_RE.test(d) || !d.includes('.')) return null;
  return wildcard ? `*.${d}` : d;
}

function normalizeHost(input) {
  if (typeof input !== 'string') return null;
  if (input !== input.trim()) return null;
  const h = input.toLowerCase();
  if (h.length === 0 || h.length > 253) return null;
  if (h.includes(':') || /^\d+\.\d+\.\d+\.\d+$/.test(h)) return null;
  if (!HOST_RE.test(h) || !h.includes('.')) return null;
  return h;
}

export function domainAllowed(domains, host) {
  if (!Array.isArray(domains)) return false;
  const h = normalizeHost(host);
  if (h === null) return false;
  for (const pattern of domains) {
    if (pattern === h) return true;
    if (pattern.startsWith('*.')) {
      const suffix = pattern.slice(2);
      if (h.endsWith(`.${suffix}`)) {
        const label = h.slice(0, -(suffix.length + 1));
        if (label.length > 0 && !label.includes('.')) return true;
      }
    }
  }
  return false;
}

// ───────────────────────────────────── permission bits

export function permBits(perms) {
  if (typeof perms !== 'string' || [...perms].some((c) => !PERM_CHARS.includes(c))) {
    throw new VfsError(ERR_CODES.ARG, 'bad_perms');
  }
  if (new Set([...perms]).size !== perms.length) throw new VfsError(ERR_CODES.ARG, 'duplicate_perm');
  let bits = 0;
  for (const c of perms) bits |= PERM_BITS[c];
  return bits;
}

export function bitsToPerms(bits) {
  if (!Number.isInteger(bits) || bits < 0 || bits > 31) throw new VfsError(ERR_CODES.ARG, 'bad_bits');
  return PERM_CHARS.filter((c) => (bits & PERM_BITS[c]) !== 0).join('');
}

function canonicalPerms(perms) {
  if (typeof perms !== 'string') throw new VfsError(ERR_CODES.TABLE, 'bad_perms');
  for (const c of perms) if (!PERM_CHARS.includes(c)) throw new VfsError(ERR_CODES.TABLE, 'bad_perms');
  if (new Set([...perms]).size !== perms.length) throw new VfsError(ERR_CODES.TABLE, 'bad_perms');
  return PERM_CHARS.filter((c) => perms.includes(c)).join('');
}

// ───────────────────────────────────── mount specs

function normalizeSpec(spec, opts = {}) {
  if (!spec || typeof spec !== 'object' || Array.isArray(spec)) {
    throw new VfsError(ERR_CODES.TABLE, 'spec_object_required');
  }
  const np = normalizePath(spec.path);
  if (!np.ok) throw new VfsError(ERR_CODES.TABLE, `mount_path_invalid:${np.err.message}`);
  const mountPath = np.path;

  const perms = spec.perms === undefined ? '' : canonicalPerms(spec.perms);
  const ro = spec.ro === true;
  if (ro && perms.includes('w')) throw new VfsError(ERR_CODES.TABLE, 'ro_with_write');
  const injectOnly = spec.inject_only === true;
  if (injectOnly && /[^i]/.test(perms)) throw new VfsError(ERR_CODES.TABLE, 'inject_only_extra_perms');

  let caps = null;
  if (spec.caps !== undefined && spec.caps !== null) {
    if (!Array.isArray(spec.caps)) throw new VfsError(ERR_CODES.TABLE, 'bad_caps');
    const acc = [];
    for (const c of spec.caps) {
      if (typeof c !== 'string' || !CAP_RE.test(c)) throw new VfsError(ERR_CODES.TABLE, 'bad_caps');
      if (!acc.includes(c)) acc.push(c);
    }
    caps = Object.freeze(acc);
  }

  let ops = null;
  if (spec.ops !== undefined && spec.ops !== null) {
    if (!Array.isArray(spec.ops)) throw new VfsError(ERR_CODES.TABLE, 'bad_ops');
    if (new Set(spec.ops).size !== spec.ops.length || spec.ops.some((op) => !OPS.includes(op))) {
      throw new VfsError(ERR_CODES.TABLE, 'bad_ops');
    }
    ops = Object.freeze(OPS.filter((op) => spec.ops.includes(op)));
  }

  let root = null;
  if (spec.root !== undefined && spec.root !== null) {
    if (typeof spec.root !== 'string' || spec.root.length === 0 || spec.root[0] !== '/') {
      throw new VfsError(ERR_CODES.TABLE, 'bad_root');
    }
    let expanded = spec.root;
    if (typeof opts.home === 'string') expanded = expanded.replaceAll('$HOME', opts.home);
    root = path.resolve(expanded);
  }

  let domains = null;
  if (spec.domains !== undefined && spec.domains !== null) {
    if (!Array.isArray(spec.domains)) throw new VfsError(ERR_CODES.TABLE, 'bad_domains');
    const acc = [];
    for (const d of spec.domains) {
      const nd = normalizeDomainPattern(d);
      if (nd === null) throw new VfsError(ERR_CODES.TABLE, 'bad_domain');
      if (!acc.includes(nd)) acc.push(nd);
    }
    domains = Object.freeze(acc);
  }

  return Object.freeze({
    path: mountPath,
    root,
    perms,
    ro,
    inject_only: injectOnly,
    caps,
    ops,
    domains,
    opt_in: spec.opt_in === true,
    enabled: spec.enabled !== false,
    kind: typeof spec.kind === 'string' ? spec.kind : null,
    label: typeof spec.label === 'string' ? spec.label : null,
  });
}

export function defaultMountSpecs(opts = {}) {
  const homeRoot = typeof opts.home === 'string' ? opts.home : null;
  const repoRoot = typeof opts.repoRoot === 'string' ? opts.repoRoot : null;
  const netDomains = Array.isArray(opts.netDomains) ? opts.netDomains : [];
  const specs = [
    {
      path: '/home', root: homeRoot, perms: 'rwl', caps: ['fs.home'], kind: 'host',
      label: 'app $HOME (r/w/l)',
    },
    {
      path: '/bin', root: null, perms: 'rx', ro: true, caps: ['exec.bin'], kind: 'bin',
      label: 'bin overlay: runtimes/bin > $HOME/bin > $HOME/.local/bin (4th=miss deny)',
    },
    {
      path: '/vault', root: null, perms: 'i', ops: ['inject'], inject_only: true,
      caps: ['vault.inject'], kind: 'vault', label: 'secret vault (inject only; no read/list/write/stat)',
    },
    {
      path: '/bus', root: null, perms: 'l', ops: ['list', 'stat'], caps: ['bus.list'], kind: 'bus',
      label: 'kernel bus namespace',
    },
    ...BUS_MOUNTS.map((b) => ({
      path: b.path, root: null, perms: b.perms, caps: [...b.caps], kind: 'bus', label: b.iface,
    })),
    {
      path: '/repo', root: repoRoot, perms: 'rl', ro: true, caps: ['repo.read'], kind: 'repo',
      label: 'read-only GitHub/sibling repo cache',
    },
    {
      path: '/net', root: null, perms: 'x', ops: ['exec'], opt_in: true, caps: [...NET_CAPS],
      domains: netDomains, kind: 'net', label: 'allowlist domain proxy (opt-in; http.fetch/ws only; no raw L2)',
    },
  ];
  return specs;
}

// ───────────────────────────────────── realpath containment

function realResolve(p, depth, seen) {
  if (depth > 40) throw new VfsError(ERR_CODES.SYMLINK, 'symlink_loop');
  if (seen.has(p)) throw new VfsError(ERR_CODES.SYMLINK, 'symlink_loop');
  seen.add(p);
  try {
    return fs.realpathSync(p);
  } catch (err) {
    if (err && err.code === 'ELOOP') throw new VfsError(ERR_CODES.SYMLINK, 'symlink_loop');
    if (!err || (err.code !== 'ENOENT' && err.code !== 'ENOTDIR')) {
      throw new VfsError(ERR_CODES.SYMLINK, 'realpath_failed');
    }
  }
  // Deepest existing ancestor; a dangling symlink on the way is followed manually
  // so a link pointing outside the root can never be hidden by ENOENT.
  let cur = p;
  const suffix = [];
  for (;;) {
    try {
      const st = fs.lstatSync(cur);
      if (st.isSymbolicLink()) {
        const target = fs.readlinkSync(cur);
        const absTarget = path.resolve(path.dirname(cur), target);
        const resolved = realResolve(absTarget, depth + 1, seen);
        return suffix.length ? path.join(resolved, ...suffix) : resolved;
      }
      const realBase = fs.realpathSync(cur);
      return suffix.length ? path.join(realBase, ...suffix) : realBase;
    } catch (e) {
      if (e instanceof VfsError) throw e;
      if (e && e.code === 'ELOOP') throw new VfsError(ERR_CODES.SYMLINK, 'symlink_loop');
      const parent = path.dirname(cur);
      if (parent === cur) return suffix.length ? path.join(cur, ...suffix) : cur;
      suffix.unshift(path.basename(cur));
      cur = parent;
    }
  }
}

function defaultRealpath(p) {
  return realResolve(p, 0, new Set());
}

function containReal(table, mount, logicalPath) {
  const it = internalsOf(table);
  if (mount.root === null || it.realpathFn === null) return { ok: true, host_path: null };

  let stat;
  try {
    stat = fs.statSync(mount.root);
  } catch {
    return { ok: false, err: errObj(ERR_CODES.SYMLINK, 'root_missing') };
  }
  if (!stat.isDirectory()) return { ok: false, err: errObj(ERR_CODES.SYMLINK, 'root_not_directory') };

  let rootReal;
  try {
    rootReal = it.realpathFn(mount.root);
  } catch (e) {
    return { ok: false, err: errObj(ERR_CODES.SYMLINK, e instanceof VfsError ? e.message : 'realpath_failed') };
  }
  if (typeof rootReal !== 'string' || rootReal[0] !== '/') {
    return { ok: false, err: errObj(ERR_CODES.SYMLINK, 'root_unresolved') };
  }

  const rel = mount.path === '/'
    ? logicalPath.replace(/^\/+/, '')
    : logicalPath.slice(mount.path.length).replace(/^\/+/, '');
  const candidate = rel.length ? path.join(mount.root, rel) : mount.root;

  const rootResolved = path.resolve(mount.root);
  const candResolved = path.resolve(candidate);
  if (!(candResolved === rootResolved || candResolved.startsWith(rootResolved + path.sep))) {
    return { ok: false, err: errObj(ERR_CODES.SYMLINK, 'lexical_escape') };
  }

  let candReal;
  try {
    candReal = it.realpathFn(candidate);
  } catch (e) {
    return { ok: false, err: errObj(ERR_CODES.SYMLINK, e instanceof VfsError ? e.message : 'realpath_failed') };
  }
  if (typeof candReal !== 'string' || candReal[0] !== '/') {
    return { ok: false, err: errObj(ERR_CODES.SYMLINK, 'unresolved') };
  }
  const contained = rootReal === path.sep
    ? candReal.startsWith('/')
    : (candReal === rootReal || candReal.startsWith(rootReal + path.sep));
  if (!contained) return { ok: false, err: errObj(ERR_CODES.SYMLINK, 'outside_root') };
  // A link inside the root must not reach, under this mount's rights, what a nested mount covers.
  const under = path.relative(rootReal, candReal);
  const realLogical = under === '' ? mount.path : `${mount.path === '/' ? '' : mount.path}/${under}`;
  if (findMount(it.entries, realLogical) !== mount) {
    return { ok: false, err: errObj(ERR_CODES.SYMLINK, 'crosses_mount') };
  }
  return { ok: true, host_path: candReal };
}

// ───────────────────────────────────── mount table internals

const TABLE_INTERNALS = new WeakMap();

function internalsOf(table) {
  const it = TABLE_INTERNALS.get(table);
  if (!it) throw new VfsError(ERR_CODES.ARG, 'not_a_mount_table');
  return it;
}

function matchesPrefix(mountPath, p) {
  if (mountPath === '/') return true;
  return p === mountPath || p.startsWith(`${mountPath}/`);
}

function findMount(entries, p) {
  for (const m of entries) {
    if (matchesPrefix(m.path, p)) return m;
  }
  return null;
}

function resolveInternal(table, raw) {
  const it = internalsOf(table);
  const np = normalizePath(raw);
  if (!np.ok) return { ok: false, path: null, mount: null, err: np.err };
  const p = np.path;
  const mount = findMount(it.entries, p);
  if (!mount) {
    return { ok: false, path: p, mount: null, err: errObj(ERR_CODES.NOT_MOUNTED, 'default_deny') };
  }
  if (!it.enabledPaths.has(mount.path)) {
    return { ok: false, path: p, mount: mount.path, err: errObj(ERR_CODES.OPTIN, 'mount_opt_in_required') };
  }
  const cr = containReal(table, mount, p);
  if (!cr.ok) return { ok: false, path: p, mount: mount.path, err: cr.err };
  return { ok: true, path: p, mount, host_path: cr.host_path };
}

function requiredPerm(op) {
  if (op === 'stat') return 'stat';
  return OP_PERM[op] ?? null;
}

function aliasOfVaultPath(mountPath, p) {
  if (p === mountPath) return '';
  if (!p.startsWith(`${mountPath}/`)) return null;
  return p.slice(mountPath.length + 1);
}

function deny(op, pathValue, mount, perm, cap, err) {
  return freezeDecision({
    ok: false, op, path: pathValue, mount, perm, cap, host_path: null, err,
  });
}

function allow(op, pathValue, mount, perm, cap, hostPath) {
  return freezeDecision({
    ok: true, op, path: pathValue, mount, perm, cap, host_path: hostPath, err: null,
  });
}

/**
 * An attenuated table also needs its parent's consent for the same host file (or the same
 * virtual path): a child that leaves out a narrower nested mount, or binds a root that a link
 * moves elsewhere, still cannot do more than the parent could.
 */
function parentAllows(it, d, op, ctx) {
  if (it.parent === null) return true;
  const pit = internalsOf(it.parent);
  const own = findMount(it.entries, d.path);
  if (own.inject_only) {
    const pm = findMount(pit.entries, d.path); // the handle is the child's own
    return pm !== null && pm.inject_only && pm.perms.includes('i') && pit.enabledPaths.has(pm.path);
  }
  let logical = d.path;
  if (d.host_path !== null) {
    const anchor = findMount(pit.entries, own.path);
    let anchorReal;
    try {
      anchorReal = pit.realpathFn(anchor.root);
    } catch {
      return false;
    }
    const under = path.relative(anchorReal, d.host_path);
    if (under === '..' || under.startsWith(`..${path.sep}`)) return false;
    logical = under === '' ? anchor.path : `${anchor.path === '/' ? '' : anchor.path}/${under}`;
  }
  const above = decide(it.parent, op, logical, ctx);
  return above.ok && above.host_path === d.host_path;
}

function decide(table, op, raw, ctx) {
  const d = decideOwn(table, op, raw, ctx);
  if (!d.ok || parentAllows(internalsOf(table), d, op, ctx)) return d;
  return deny(op, d.path, d.mount, d.perm, d.cap, errObj(ERR_CODES.ATTENUATE, 'parent_denies'));
}

function decideOwn(table, op, raw, ctx) {
  const it = internalsOf(table);
  const c = ctx && typeof ctx === 'object' ? ctx : {};

  if (typeof op !== 'string' || !OPS.includes(op)) {
    return deny(safeToken(op), null, null, null, safeCap(c.cap), errObj(ERR_CODES.OP, 'unknown_op'));
  }
  const cap = safeCap(c.cap);

  const r = resolveInternal(table, raw);
  if (!r.ok) return deny(op, r.path, r.mount, requiredPerm(op), cap, r.err);
  const mount = r.mount;

  // 3. vault: inject-only, everything else denied immediately (incl. stat).
  if (mount.inject_only) {
    if (op !== 'inject') {
      return deny(op, r.path, mount.path, requiredPerm(op), cap, errObj(ERR_CODES.VAULT, 'vault_inject_only'));
    }
    if (mount.caps !== null && (typeof c.cap !== 'string' || !mount.caps.includes(c.cap))) {
      return deny(op, r.path, mount.path, 'i', cap, errObj(ERR_CODES.VAULT, 'cap_not_allowed'));
    }
    if (!mount.perms.includes('i')) {
      return deny(op, r.path, mount.path, 'i', cap, errObj(ERR_CODES.VAULT, 'inject_bit_missing'));
    }
    const alias = aliasOfVaultPath(mount.path, r.path);
    if (alias === null || alias.length === 0 || alias.includes('/') || !ALIAS_RE.test(alias)) {
      return deny(op, r.path, mount.path, 'i', cap, errObj(ERR_CODES.VAULT, 'vault_alias_invalid'));
    }
    const handle = typeof c.handle === 'string' ? it.injectHandles.get(c.handle) : null;
    if (!handle) {
      return deny(op, r.path, mount.path, 'i', cap, errObj(ERR_CODES.VAULT, 'inject_handle_required'));
    }
    if (handle.mount !== mount.path) {
      return deny(op, r.path, mount.path, 'i', cap, errObj(ERR_CODES.VAULT, 'inject_handle_mount_mismatch'));
    }
    if (handle.alias !== null && handle.alias !== alias) {
      return deny(op, r.path, mount.path, 'i', cap, errObj(ERR_CODES.VAULT, 'inject_handle_alias_mismatch'));
    }
    return allow(op, r.path, mount.path, 'i', cap, r.host_path);
  }

  // 4. capability gate
  if (mount.caps !== null) {
    if (typeof c.cap !== 'string' || !mount.caps.includes(c.cap)) {
      return deny(op, r.path, mount.path, requiredPerm(op), cap, errObj(ERR_CODES.CAP, 'cap_not_allowed'));
    }
  }

  // ops allow-list (e.g. /net only exec)
  if (mount.ops !== null && !mount.ops.includes(op)) {
    return deny(op, r.path, mount.path, requiredPerm(op), cap, errObj(ERR_CODES.PERM, 'op_not_mounted'));
  }

  // /net: allowlist domain proxy (http.fetch/ws only, opt-in).  The gate is the
  // domains allowlist itself, not the metadata kind (attenuated tables keep it).
  if (mount.domains !== null) {
    if (!NET_CAPS.includes(c.cap)) {
      return deny(op, r.path, mount.path, requiredPerm(op), cap, errObj(ERR_CODES.CAP, 'net_cap_not_allowed'));
    }
    if (!domainAllowed(mount.domains, c.domain)) {
      return deny(op, r.path, mount.path, requiredPerm(op), cap, errObj(ERR_CODES.DOMAIN, 'domain_not_allowlisted'));
    }
  }

  // permission bits
  let perm;
  if (op === 'stat') {
    perm = 'stat';
    const meta = ['r', 'l', 'x'].some((ch) => mount.perms.includes(ch));
    if (!meta) return deny(op, r.path, mount.path, perm, cap, errObj(ERR_CODES.PERM, 'stat_denied'));
  } else {
    perm = requiredPerm(op);
    if (op === 'write' && mount.ro) {
      return deny(op, r.path, mount.path, perm, cap, errObj(ERR_CODES.READONLY, 'read_only_mount'));
    }
    if (!mount.perms.includes(perm)) {
      return deny(op, r.path, mount.path, perm, cap, errObj(ERR_CODES.PERM, 'perm_bit_missing'));
    }
  }

  return allow(op, r.path, mount.path, perm, cap, r.host_path);
}

function recordAudit(table, d) {
  const it = internalsOf(table);
  const entry = Object.freeze({
    seq: it.nextSeq,
    decision: d.decision,
    op: d.op,
    mount: d.mount,
    path: d.path,
    perm: d.perm,
    cap: d.cap,
    err: d.ok ? null : d.err.code,
  });
  it.nextSeq += 1;
  it.audit.push(entry);
  if (it.auditHook) it.auditHook(entry);
  return entry;
}

// ───────────────────────────────────── createMountTable

export function createMountTable(specs = undefined, opts = {}) {
  const options = opts && typeof opts === 'object' ? opts : {};
  const list = specs === undefined ? defaultMountSpecs(options) : specs;
  if (!Array.isArray(list)) throw new VfsError(ERR_CODES.TABLE, 'specs_array_required');

  const normalized = list.map((spec) => normalizeSpec(spec, { home: options.home }));
  const seen = new Set();
  for (const m of normalized) {
    if (seen.has(m.path)) throw new VfsError(ERR_CODES.TABLE, 'duplicate_mount');
    seen.add(m.path);
  }
  const entries = Object.freeze(
    normalized.slice().sort((a, b) => (b.path.length - a.path.length) || (a.path < b.path ? -1 : a.path > b.path ? 1 : 0)),
  );

  const enabledPaths = new Set();
  const optInRequested = Array.isArray(options.enabled) ? new Set(options.enabled) : new Set();
  for (const m of normalized) {
    if (m.opt_in) {
      if (m.enabled && optInRequested.has(m.path)) enabledPaths.add(m.path);
    } else if (m.enabled) {
      enabledPaths.add(m.path);
    }
  }

  let realpathFn = null;
  let realpathOption;
  if (options.realpath === undefined || options.realpath === true) {
    realpathFn = defaultRealpath;
    realpathOption = true;
  } else if (typeof options.realpath === 'function') {
    realpathFn = options.realpath;
    realpathOption = options.realpath;
  } else {
    realpathFn = null;
    realpathOption = false;
  }

  let auditHook = null;
  if (options.audit !== undefined) {
    if (typeof options.audit !== 'function') throw new VfsError(ERR_CODES.TABLE, 'audit_hook_not_function');
    auditHook = options.audit;
  }

  const it = {
    entries,
    enabledPaths,
    realpathFn,
    realpathOption,
    auditHook,
    injectHandles: new Map(),
    parent: null, // set by attenuate()
    nextSeq: 1,
    audit: [],
    home: typeof options.home === 'string' ? options.home : null,
  };

  const table = Object.freeze({
    schema: SCHEMA,
    audit_schema: AUDIT_SCHEMA,
    entries,

    entry(mountPath) {
      return entries.find((m) => m.path === mountPath) ?? null;
    },

    isEnabled(mountPath) {
      return enabledPaths.has(mountPath);
    },

    resolve(rawPath) {
      const r = resolveInternal(table, rawPath);
      const d = r.ok
        ? freezeDecision({
          ok: true, op: 'resolve', path: r.path, mount: r.mount.path, perm: null, cap: null,
          host_path: r.host_path, err: null,
        })
        : freezeDecision({
          ok: false, op: 'resolve', path: r.path, mount: r.mount, perm: null, cap: null,
          host_path: null, err: r.err,
        });
      recordAudit(table, d);
      if (!r.ok) {
        return Object.freeze({
          ok: false, decision: 'deny', path: r.path, mount: r.mount, host_path: null, err: r.err,
        });
      }
      return Object.freeze({
        ok: true,
        decision: 'allow',
        path: r.path,
        mount: r.mount.path,
        perms: r.mount.perms,
        caps: r.mount.caps,
        host_path: r.host_path,
      });
    },

    check(op, rawPath, ctx = {}) {
      const d = decide(table, op, rawPath, ctx);
      recordAudit(table, d);
      return d;
    },

    issueInjectHandle(spec = {}) {
      const s = spec && typeof spec === 'object' ? spec : {};
      let alias = null;
      if (s.alias !== undefined && s.alias !== null) {
        if (typeof s.alias !== 'string' || !ALIAS_RE.test(s.alias)) {
          throw new VfsError(ERR_CODES.ARG, 'bad_alias');
        }
        alias = s.alias;
      }
      let sink = null;
      if (s.sink !== undefined && s.sink !== null) {
        if (typeof s.sink !== 'string' || !TOKEN_RE.test(s.sink)) {
          throw new VfsError(ERR_CODES.ARG, 'bad_sink');
        }
        sink = s.sink;
      }
      const id = `inj_${randomBytes(12).toString('hex')}`;
      const handle = Object.freeze({ id, mount: '/vault', alias, sink });
      it.injectHandles.set(id, handle);
      return handle;
    },

    // Deliver a secret into a sink.  The value never enters the audit log or the
    // returned decision — only the opaque handle id does.
    inject(handleId, alias, value, deliver) {
      if (typeof deliver !== 'function') {
        const d = deny('inject', null, '/vault', 'i', 'vault.inject', errObj(ERR_CODES.ARG, 'deliver_function_required'));
        recordAudit(table, d);
        return Object.freeze({ ...d, delivered: false });
      }
      const aliasText = typeof alias === 'string' ? alias : '';
      const d = decide(table, 'inject', `/vault/${aliasText}`, { handle: handleId, cap: 'vault.inject' });
      recordAudit(table, d);
      if (!d.ok) return Object.freeze({ ...d, delivered: false });
      try {
        const pending = deliver(value);
        if (pending && typeof pending.then === 'function') {
          // An async sink would report later, with the value possibly in its message: swallow and refuse.
          pending.then(() => {}, () => {});
          return Object.freeze({ ...d, delivered: false, err: errObj(ERR_CODES.DELIVER, 'async_sink_unsupported') });
        }
      } catch {
        // Never echo the thrown message: it might carry the secret value.
        return Object.freeze({ ...d, delivered: false, err: errObj(ERR_CODES.DELIVER, 'deliver_failed') });
      }
      return Object.freeze({ ...d, delivered: true });
    },

    auditLog() {
      return Object.freeze(it.audit.slice());
    },

    auditJsonl() {
      return it.audit.map((e) => JSON.stringify(e)).join('\n');
    },

    auditCount() {
      return it.audit.length;
    },
  });

  TABLE_INTERNALS.set(table, it);
  return table;
}

export function defaultMountTable(opts = {}) {
  return createMountTable(defaultMountSpecs(opts), opts);
}

export function resolve(table, rawPath) {
  internalsOf(table);
  return table.resolve(rawPath);
}

export function check(table, op, rawPath, ctx = {}) {
  internalsOf(table);
  return table.check(op, rawPath, ctx);
}

// ───────────────────────────────────── attenuation

function effectiveAllowedOps(m) {
  if (m.inject_only) return m.perms.includes('i') ? ['inject'] : [];
  return OPS.filter((op) => {
    if (m.ops !== null && !m.ops.includes(op)) return false;
    if (op === 'stat') return ['r', 'l', 'x'].some((ch) => m.perms.includes(ch));
    const bit = OP_PERM[op];
    if (!bit || !m.perms.includes(bit)) return false;
    if (op === 'write' && m.ro) return false;
    return true;
  });
}

/**
 * Build a child mount table that can only narrow its parent's grants.
 * Any widening attempt throws VfsError(ERR_VFS_ATTENUATE, reason).
 */
export function attenuate(parent, childSpecs) {
  const pit = internalsOf(parent);
  if (!Array.isArray(childSpecs)) throw new VfsError(ERR_CODES.ATTENUATE, 'child_specs_array_required');

  const childNorm = [];
  const childEnabled = [];

  for (const rawSpec of childSpecs) {
    let c;
    try {
      c = normalizeSpec(rawSpec, { home: pit.home });
    } catch (e) {
      if (e instanceof VfsError) throw new VfsError(ERR_CODES.ATTENUATE, `invalid_child_spec:${e.message}`);
      throw e;
    }
    const pm = findMount(pit.entries, c.path);
    if (!pm) throw new VfsError(ERR_CODES.ATTENUATE, 'mount_not_covered');

    // perms subset
    for (const ch of c.perms) {
      if (!pm.perms.includes(ch)) throw new VfsError(ERR_CODES.ATTENUATE, 'perm_expansion');
    }

    // caps subset
    if (pm.caps !== null) {
      if (c.caps === null) throw new VfsError(ERR_CODES.ATTENUATE, 'cap_expansion');
      for (const cap of c.caps) {
        if (!pm.caps.includes(cap)) throw new VfsError(ERR_CODES.ATTENUATE, 'cap_expansion');
      }
    }

    // ops subset (effective allowed op set of child ⊆ parent)
    const cOps = effectiveAllowedOps(c);
    const pOps = effectiveAllowedOps(pm);
    for (const op of cOps) {
      if (!pOps.includes(op)) throw new VfsError(ERR_CODES.ATTENUATE, 'op_expansion');
    }

    // inject_only must stay inject_only
    if (pm.inject_only && !c.inject_only) {
      throw new VfsError(ERR_CODES.ATTENUATE, 'inject_only_relaxed');
    }

    // host root containment: omitted root inherits the parent's host binding,
    // an explicit root must be equal to or inside the parent root.
    let childRoot = c.root;
    if (childRoot === null) {
      // The same files the parent shows at this path, not the parent root moved down.
      childRoot = pm.root === null ? null : path.join(pm.root, path.relative(pm.path, c.path));
    } else {
      if (pm.root === null) throw new VfsError(ERR_CODES.ATTENUATE, 'root_expansion');
      const pr = path.resolve(pm.root);
      const cr = path.resolve(childRoot);
      if (!(cr === pr || cr.startsWith(pr + path.sep))) {
        throw new VfsError(ERR_CODES.ATTENUATE, 'root_expansion');
      }
    }

    // opt-in mounts stay opt-in and can only be enabled if the parent is enabled
    let enabled = c.enabled !== false;
    if (pm.opt_in) {
      if (!c.opt_in) throw new VfsError(ERR_CODES.ATTENUATE, 'optin_expansion');
      const parentEnabled = pit.enabledPaths.has(pm.path);
      if (!parentEnabled) enabled = false;
    }

    // allowlist domains can only narrow
    let domains = c.domains;
    if (pm.domains !== null) {
      if (domains === null) {
        domains = pm.domains;
      } else {
        for (const d of domains) {
          const ok = d.startsWith('*.')
            ? pm.domains.includes(d)
            : domainAllowed(pm.domains, d);
          if (!ok) throw new VfsError(ERR_CODES.ATTENUATE, 'domain_expansion');
        }
      }
    } else if (domains !== null) {
      // domains only make sense on a net-capability mount (http.fetch/ws)
      const netMount = pm.caps !== null && pm.caps.length > 0 && pm.caps.every((cap) => NET_CAPS.includes(cap));
      if (!netMount) throw new VfsError(ERR_CODES.ATTENUATE, 'domain_on_non_net_mount');
    }

    // ro can only tighten, never relax an ro parent (perms subset already blocks w;
    // if the parent is ro and the child declares ro:false, the child still has no w bit)
    const childSpec = {
      path: c.path,
      root: childRoot,
      perms: c.perms,
      ro: c.ro || pm.ro,
      inject_only: c.inject_only,
      caps: c.caps === null ? null : [...c.caps],
      ops: c.ops === null ? null : [...c.ops],
      domains: domains === null ? null : [...domains],
      opt_in: c.opt_in,
      enabled,
      kind: c.kind ?? pm.kind,
      label: c.label ?? pm.label,
    };
    childNorm.push(childSpec);
    if (enabled && (!c.opt_in || pit.enabledPaths.has(pm.path))) childEnabled.push(c.path);
  }

  const child = createMountTable(childNorm, {
    home: pit.home,
    realpath: pit.realpathOption,
    audit: pit.auditHook ?? undefined,
    enabled: childEnabled,
  });
  internalsOf(child).parent = parent;
  return child;
}

// ───────────────────────────────────── host-permission projection

/**
 * Project the mount table onto Node's --permission flags (one table -> one policy).
 */
export function nodePermissionFlags(table) {
  const it = internalsOf(table);
  const read = new Set();
  const write = new Set();
  let childProcess = false;
  for (const m of it.entries) {
    if (!it.enabledPaths.has(m.path)) continue;
    if (m.root !== null && (m.perms.includes('r') || m.perms.includes('l'))) read.add(m.root);
    if (m.root !== null && m.perms.includes('w') && !m.ro) write.add(m.root);
    if (m.perms.includes('x')) childProcess = true;
  }
  const readArr = [...read].sort();
  const writeArr = [...write].sort();
  const flags = ['--permission'];
  for (const r of readArr) flags.push(`--allow-fs-read=${r}`);
  for (const w of writeArr) flags.push(`--allow-fs-write=${w}`);
  if (childProcess) flags.push('--allow-child-process');
  return Object.freeze({
    read: Object.freeze(readArr),
    write: Object.freeze(writeArr),
    allow_child_process: childProcess,
    flags: Object.freeze(flags),
  });
}

// ───────────────────────────────────── /bin overlay (4-step fail-closed)

/**
 * Resolve a bare executable name through the 3 ordered tiers
 * (runtimes/bin > $HOME/bin > $HOME/.local/bin).  The 4th step is a
 * fail-closed miss: the host PATH / /usr/bin is never consulted.
 */
export function resolveBin(name, opts = {}) {
  const o = opts && typeof opts === 'object' ? opts : {};
  const tiers = Array.isArray(o.tiers) ? o.tiers : BIN_TIERS;
  const home = typeof o.home === 'string' ? o.home : '$HOME';
  const appRoot = typeof o.appRoot === 'string' && o.appRoot[0] === '/' ? o.appRoot : DEFAULT_APP_ROOT;
  const exists = o.exists;
  if (typeof name !== 'string' || !BIN_NAME_RE.test(name)) {
    return Object.freeze({ ok: false, name: typeof name === 'string' ? name : null, err: errObj(ERR_CODES.ARG, 'invalid_bin_name') });
  }
  if (typeof exists !== 'function') {
    return Object.freeze({ ok: false, name, err: errObj(ERR_CODES.ARG, 'exists_required') });
  }
  for (let i = 0; i < tiers.length; i += 1) {
    let tier = typeof tiers[i] === 'string' ? tiers[i].replaceAll('$HOME', home).replaceAll('$APP', appRoot) : '';
    if (tier.length === 0) continue;
    if (tier[0] !== '/') tier = `${appRoot.replace(/\/+$/, '')}/${tier.replace(/^\/+/, '')}`;
    const dir = tier.replace(/\/+$/, '');
    const candidate = `${dir}/${name}`;
    if (exists(candidate)) {
      return Object.freeze({ ok: true, name, tier, tier_index: i, path: candidate });
    }
  }
  return Object.freeze({ ok: false, name, err: errObj(ERR_CODES.NOT_FOUND, 'bin_miss_fail_closed') });
}

export default {
  SCHEMA,
  AUDIT_SCHEMA,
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
  VfsError,
};
