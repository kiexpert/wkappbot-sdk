#!/usr/bin/env node
// wkpkg — atomic .wasm package manager for the AppBot `exec <name>` dispatcher.
//
// Pure Node 24, zero external dependencies. It manages `<root>/<name>.wasm` where the default
// root is `$HOME/bin` — the first folder ExecTool.bin() looks in for `exec <name>`.
//
// Every mutation is: verify sha256 -> write a temp file in the same directory -> fsync ->
// atomic rename. The previous verified version is archived under `<root>/.bak/` and recorded
// in `<root>/registry.json`. A hash mismatch, a bad name, or a symlink is refused before
// anything in the root is touched.
import { createHash, randomBytes } from 'node:crypto';
import {
  closeSync,
  constants as fsConstants,
  fstatSync,
  fsyncSync,
  lstatSync,
  mkdirSync,
  openSync,
  readFileSync,
  renameSync,
  unlinkSync,
  writeSync,
} from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

export const SCHEMA = 'wkpkg/1';
export const NAME_RE = /^[a-z][a-z0-9_-]{0,47}$/;
export const SHA256_RE = /^[0-9a-fA-F]{64}$/;
// Same upper bound as ExecTool.MAX_WASM_BYTES: a larger or empty file would install but
// `exec <name>` would refuse to run it.
export const MAX_WASM_BYTES = 16 * 1024 * 1024;

const REGISTRY = 'registry.json';
const BAK_DIR = '.bak';
const LOCK = '.wkpkg.lock';
const TMP_PREFIX = '.wkpkg-tmp-';
const VERSION = '1.0.0';

const USAGE = `wkpkg ${VERSION} — atomic .wasm package manager for \`exec <name>\`

usage:
  wkpkg install <name> <file.wasm> --sha256 <hex> [--root <dir>] [--json]
  wkpkg update <name> <file.wasm> --sha256 <hex> [--root <dir>] [--json]
  wkpkg rollback <name> [--root <dir>] [--json]
  wkpkg list [--root <dir>] [--json]
  wkpkg verify [<name>] [--root <dir>] [--json]

defaults:
  --root   $HOME/bin (the folder \`exec <name>\` looks in for <name>.wasm)
  name     ${NAME_RE.source}
  sha256   64 hex characters; checked before any file is touched`;

export class WkError extends Error {
  constructor(code, message, exitCode = 1) {
    super(message);
    this.name = 'WkError';
    this.code = code;
    this.exitCode = exitCode;
  }
}

const usageError = (message) => new WkError('usage', `${message}\n\n${USAGE}`, 2);
const short = (sha) => String(sha).slice(0, 12);
const hasOwn = (obj, key) => Object.prototype.hasOwnProperty.call(obj, key);
const lstatOrNull = (p) => {
  try {
    return lstatSync(p);
  } catch (e) {
    if (e && (e.code === 'ENOENT' || e.code === 'ENOTDIR')) return null;
    throw e;
  }
};
const sha256Hex = (bytes) => createHash('sha256').update(bytes).digest('hex');

// ---------------------------------------------------------------------------------------
// guarded file helpers
// ---------------------------------------------------------------------------------------

function symlinkRefused(p, label) {
  return new WkError('symlink_refused', `${label} is a symbolic link (refused): ${p}`, 1);
}

// Node's Permission Model (the phone's `exec node --permission`) disables fs.fsyncSync with
// ERR_ACCESS_DENIED. Only that exact code is downgraded to a skip + warning flag; every other
// I/O error propagates. Durability then rests on the atomic rename alone.
let fsyncSkipped = false;
let fsyncWarned = false;
function safeFsync(fd) {
  try {
    fsyncSync(fd);
    return true;
  } catch (e) {
    if (e && e.code === 'ERR_ACCESS_DENIED') {
      fsyncSkipped = true;
      return false;
    }
    throw e;
  }
}
function warnFsyncSkipped() {
  if (fsyncSkipped && !fsyncWarned) {
    fsyncWarned = true;
    process.stderr.write(
      'wkpkg: warning: fsync skipped (ERR_ACCESS_DENIED under the Node Permission Model); the atomic rename still applies but crash durability is weaker\n',
    );
  }
}

/** Reads a regular file without following a symlink. Returns null when the path does not exist. */
function readRegularFileNoFollow(p, label) {
  const st = lstatOrNull(p);
  if (!st) return null;
  if (st.isSymbolicLink()) throw symlinkRefused(p, label);
  if (!st.isFile()) throw new WkError('not_file', `${label} is not a regular file (refused): ${p}`, 1);
  let fd;
  try {
    fd = openSync(p, fsConstants.O_RDONLY | (fsConstants.O_NOFOLLOW || 0));
  } catch (e) {
    if (e && e.code === 'ELOOP') throw symlinkRefused(p, label);
    throw e;
  }
  try {
    const fst = fstatSync(fd);
    if (!fst.isFile()) throw new WkError('not_file', `${label} is not a regular file (refused): ${p}`, 1);
    return readFileSync(fd);
  } finally {
    closeSync(fd);
  }
}

function fsyncDir(dir) {
  let fd = null;
  try {
    fd = openSync(dir, 'r');
  } catch {
    // Opening a directory for fsync is not supported on every platform/filesystem.
    return;
  }
  try {
    safeFsync(fd); // still records the skip under the Permission Model
  } catch {
    // The rename has happened: a directory sync is best effort for every error. The file's own sync stays strict.
  } finally {
    if (fd !== null) {
      try {
        closeSync(fd);
      } catch {
        // ignore
      }
    }
  }
}

/** Writes bytes to a temp file in the destination directory, fsyncs it, then renames it over dest. */
function atomicWrite(dir, dest, bytes, mode = 0o644) {
  const tmp = path.join(dir, `${TMP_PREFIX}${process.pid}-${randomBytes(6).toString('hex')}`);
  let fd = null;
  try {
    fd = openSync(
      tmp,
      fsConstants.O_WRONLY | fsConstants.O_CREAT | fsConstants.O_EXCL | (fsConstants.O_NOFOLLOW || 0),
      mode,
    );
    let off = 0;
    while (off < bytes.length) off += writeSync(fd, bytes, off, bytes.length - off);
    safeFsync(fd);
    closeSync(fd);
    fd = null;
    renameSync(tmp, dest);
    fsyncDir(dir);
  } catch (e) {
    if (fd !== null) {
      try {
        closeSync(fd);
      } catch {
        // ignore
      }
    }
    try {
      unlinkSync(tmp);
    } catch {
      // ignore
    }
    throw e;
  }
}

function acquireLock(root) {
  const lockPath = path.join(root, LOCK);
  const st = lstatOrNull(lockPath);
  if (st) {
    if (st.isSymbolicLink()) throw symlinkRefused(lockPath, 'lock file');
    throw new WkError(
      'locked',
      `another wkpkg operation holds the lock (${lockPath}); remove it only if no wkpkg is running`,
      1,
    );
  }
  let fd;
  try {
    fd = openSync(
      lockPath,
      fsConstants.O_WRONLY | fsConstants.O_CREAT | fsConstants.O_EXCL | (fsConstants.O_NOFOLLOW || 0),
      0o600,
    );
  } catch (e) {
    if (e && e.code === 'EEXIST') {
      throw new WkError('locked', `another wkpkg operation holds the lock (${lockPath})`, 1);
    }
    throw e;
  }
  try {
    writeSync(fd, `${process.pid}\n`);
  } finally {
    closeSync(fd);
  }
  return () => {
    try {
      unlinkSync(lockPath);
    } catch {
      // ignore
    }
  };
}

// ---------------------------------------------------------------------------------------
// validation
// ---------------------------------------------------------------------------------------

function validateName(name) {
  if (typeof name !== 'string' || !NAME_RE.test(name)) {
    throw new WkError(
      'invalid_name',
      `invalid module name "${String(name)}": must match ${NAME_RE.source} (one flat name, no path)`,
      2,
    );
  }
  return name;
}

function validateSha(value) {
  if (typeof value !== 'string' || !SHA256_RE.test(value)) {
    throw usageError(`--sha256 must be 64 hex characters (got ${value === undefined ? 'nothing' : JSON.stringify(value)})`);
  }
  return value.toLowerCase();
}

function resolveRoot(opts) {
  if (opts.root !== null) return path.resolve(opts.root);
  const home = process.env.HOME && process.env.HOME.length > 0 ? process.env.HOME : os.homedir();
  return path.resolve(home, 'bin');
}

function inspectRoot(root) {
  const st = lstatOrNull(root);
  if (!st) return { exists: false };
  if (st.isSymbolicLink()) throw symlinkRefused(root, 'root');
  if (!st.isDirectory()) throw new WkError('root_not_dir', `root is not a directory: ${root}`, 1);
  return { exists: true };
}

function backupRelPattern(name) {
  const escaped = name.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  return new RegExp(`^\\.bak/${escaped}\\.[0-9a-f]{12}\\.wasm$`);
}

function validatePrevEntry(root, name, p) {
  if (!p || typeof p !== 'object' || Array.isArray(p)) {
    throw new WkError('registry_corrupt', `registry prev entry for "${name}" is not an object`, 1);
  }
  if (typeof p.sha256 !== 'string' || !SHA256_RE.test(p.sha256)) {
    throw new WkError('registry_corrupt', `registry prev entry for "${name}" has an invalid sha256`, 1);
  }
  p.sha256 = p.sha256.toLowerCase();
  if (!Number.isSafeInteger(p.size) || p.size <= 0 || p.size > MAX_WASM_BYTES) {
    throw new WkError('registry_corrupt', `registry prev entry for "${name}" has an invalid size`, 1);
  }
  if (typeof p.file !== 'string' || !backupRelPattern(name).test(p.file)) {
    throw new WkError('registry_corrupt', `registry prev entry for "${name}" has an invalid backup path`, 1);
  }
  const resolved = path.resolve(root, p.file);
  const bakRoot = path.join(root, BAK_DIR) + path.sep;
  if (!resolved.startsWith(bakRoot)) {
    throw new WkError('registry_corrupt', `registry prev entry for "${name}" escapes .bak`, 1);
  }
  return p;
}

function validateEntry(root, name, entry) {
  if (!NAME_RE.test(name)) {
    throw new WkError('registry_corrupt', `registry has an invalid module name "${name}"`, 1);
  }
  if (!entry || typeof entry !== 'object' || Array.isArray(entry)) {
    throw new WkError('registry_corrupt', `registry entry for "${name}" is not an object`, 1);
  }
  if (entry.name !== undefined && entry.name !== name) {
    throw new WkError('registry_corrupt', `registry entry name "${entry.name}" does not match its key "${name}"`, 1);
  }
  if (typeof entry.sha256 !== 'string' || !SHA256_RE.test(entry.sha256)) {
    throw new WkError('registry_corrupt', `registry entry for "${name}" has an invalid sha256`, 1);
  }
  entry.sha256 = entry.sha256.toLowerCase();
  if (!Number.isSafeInteger(entry.size) || entry.size <= 0 || entry.size > MAX_WASM_BYTES) {
    throw new WkError('registry_corrupt', `registry entry for "${name}" has an invalid size`, 1);
  }
  if (!Array.isArray(entry.prev)) {
    throw new WkError('registry_corrupt', `registry entry for "${name}" has no prev list`, 1);
  }
  entry.prev = entry.prev.map((p) => validatePrevEntry(root, name, p));
  return entry;
}

function emptyRegistry() {
  return { schema: SCHEMA, updatedAt: null, modules: {} };
}

function readRegistry(root) {
  const p = path.join(root, REGISTRY);
  const st = lstatOrNull(p);
  if (!st) return emptyRegistry();
  if (st.isSymbolicLink()) throw symlinkRefused(p, 'registry.json');
  if (!st.isFile()) throw new WkError('registry_corrupt', `registry.json is not a regular file: ${p}`, 1);
  const raw = readRegularFileNoFollow(p, 'registry.json');
  let reg;
  try {
    reg = JSON.parse(raw.toString('utf8'));
  } catch (e) {
    throw new WkError('registry_corrupt', `registry.json is not valid JSON (${e.message}): ${p}`, 1);
  }
  if (!reg || typeof reg !== 'object' || Array.isArray(reg)) {
    throw new WkError('registry_corrupt', `registry.json is not an object: ${p}`, 1);
  }
  if (reg.schema !== SCHEMA) {
    throw new WkError('registry_corrupt', `registry.json has an unsupported schema ${JSON.stringify(reg.schema)}`, 1);
  }
  if (!reg.modules || typeof reg.modules !== 'object' || Array.isArray(reg.modules)) {
    throw new WkError('registry_corrupt', `registry.json has no modules object`, 1);
  }
  const normalized = emptyRegistry();
  normalized.updatedAt = typeof reg.updatedAt === 'string' ? reg.updatedAt : null;
  for (const name of Object.keys(reg.modules).sort()) {
    normalized.modules[name] = validateEntry(root, name, reg.modules[name]);
  }
  return normalized;
}

function writeRegistry(root, reg) {
  const p = path.join(root, REGISTRY);
  const st = lstatOrNull(p);
  if (st) {
    if (st.isSymbolicLink()) throw symlinkRefused(p, 'registry.json');
    if (!st.isFile()) throw new WkError('registry_corrupt', `registry.json is not a regular file: ${p}`, 1);
  }
  const modules = {};
  for (const name of Object.keys(reg.modules).sort()) modules[name] = reg.modules[name];
  const out = { schema: SCHEMA, updatedAt: new Date().toISOString(), modules };
  atomicWrite(root, p, Buffer.from(JSON.stringify(out, null, 2) + '\n', 'utf8'), 0o644);
}

// ---------------------------------------------------------------------------------------
// source / archive helpers
// ---------------------------------------------------------------------------------------

function loadSource(file) {
  const src = path.resolve(file);
  const st = lstatOrNull(src);
  if (!st) throw new WkError('source_missing', `source file not found: ${file}`, 1);
  if (st.isSymbolicLink()) throw symlinkRefused(src, 'source file');
  if (!st.isFile()) throw new WkError('source_not_file', `source is not a regular file: ${file}`, 1);
  if (st.size === 0) {
    throw new WkError('source_empty', `source is empty (exec <name> refuses an empty .wasm): ${file}`, 1);
  }
  if (st.size > MAX_WASM_BYTES) {
    throw new WkError(
      'source_too_large',
      `source is ${st.size} bytes; the exec limit is ${MAX_WASM_BYTES} bytes (16 MiB): ${file}`,
      1,
    );
  }
  const bytes = readRegularFileNoFollow(src, 'source file');
  if (!bytes || bytes.length === 0) {
    throw new WkError('source_empty', `source is empty (exec <name> refuses an empty .wasm): ${file}`, 1);
  }
  if (bytes.length > MAX_WASM_BYTES) {
    throw new WkError(
      'source_too_large',
      `source is ${bytes.length} bytes; the exec limit is ${MAX_WASM_BYTES} bytes (16 MiB): ${file}`,
      1,
    );
  }
  return { bytes, sha256: sha256Hex(bytes), size: bytes.length };
}

/** Inspects `<root>/<name>.wasm`. Throws on a symlink or non-regular file. */
function inspectInstalled(root, name, entry) {
  const target = path.join(root, `${name}.wasm`);
  const st = lstatOrNull(target);
  if (!st) return { target, exists: false, state: 'missing' };
  if (st.isSymbolicLink()) throw symlinkRefused(target, 'installed module');
  if (!st.isFile()) throw new WkError('not_file', `installed path is not a regular file (refused): ${target}`, 1);
  const bytes = readRegularFileNoFollow(target, 'installed module');
  const actual = sha256Hex(bytes);
  if (!entry) return { target, exists: true, state: 'untracked', bytes, actual, size: bytes.length };
  if (actual === entry.sha256 && bytes.length === entry.size) {
    return { target, exists: true, state: 'match', bytes, actual, size: bytes.length };
  }
  return { target, exists: true, state: 'tampered', bytes, actual, size: bytes.length };
}

function ensureBakDir(root) {
  const bak = path.join(root, BAK_DIR);
  const st = lstatOrNull(bak);
  if (st) {
    if (st.isSymbolicLink()) throw symlinkRefused(bak, '.bak directory');
    if (!st.isDirectory()) throw new WkError('bak_not_dir', `.bak is not a directory: ${bak}`, 1);
  } else {
    mkdirSync(bak, { mode: 0o700 });
  }
  return bak;
}

/** Archives bytes as `.bak/<name>.<sha12>.wasm` (atomic write, never follows symlinks). */
function archiveExisting(root, name, bytes, sha) {
  const bak = ensureBakDir(root);
  const rel = `${BAK_DIR}/${name}.${sha.slice(0, 12)}.wasm`;
  const dest = path.join(root, rel);
  const st = lstatOrNull(dest);
  if (st) {
    if (st.isSymbolicLink()) throw symlinkRefused(dest, 'backup path');
    if (!st.isFile()) throw new WkError('bak_not_file', `backup path is not a regular file: ${dest}`, 1);
    const existing = readRegularFileNoFollow(dest, 'backup file');
    if (sha256Hex(existing) !== sha || existing.length !== bytes.length) {
      throw new WkError(
        'backup_collision',
        `backup ${rel} already exists with different content; refusing to overwrite`,
        1,
      );
    }
  } else {
    atomicWrite(bak, dest, bytes, 0o644);
  }
  return { sha256: sha, size: bytes.length, file: rel, installedAt: null, archivedAt: new Date().toISOString() };
}

function dedupePrev(list) {
  const seen = new Set();
  const out = [];
  for (const p of list) {
    if (!p || seen.has(p.sha256)) continue;
    seen.add(p.sha256);
    out.push(p);
  }
  return out;
}

// ---------------------------------------------------------------------------------------
// commands
// ---------------------------------------------------------------------------------------

function emit(opts, text, json) {
  if (opts.json) {
    const out = fsyncSkipped ? { ...json, warnings: ['fsync_skipped'] } : json;
    process.stdout.write(JSON.stringify(out) + '\n');
  } else process.stdout.write(text.endsWith('\n') ? text : `${text}\n`);
}

function notInstalled(name, hint) {
  return new WkError(
    'not_installed',
    `module "${name}" is not installed${hint ? ` (${hint})` : ''}; run \`wkpkg install ${name} <file.wasm> --sha256 <hex>\` first`,
    1,
  );
}

function cmdInstallOrUpdate(command, pos, opts) {
  if (pos.length !== 3) throw usageError(`${command} needs <name> <file.wasm> --sha256 <hex>`);
  const name = validateName(pos[1]);
  if (opts.sha256 === null) throw usageError(`${command} needs --sha256 <hex>`);
  const expected = validateSha(opts.sha256);
  const file = pos[2];

  // Verify the source completely before creating or touching anything in the root.
  const source = loadSource(file);
  if (source.sha256 !== expected) {
    throw new WkError(
      'sha256_mismatch',
      `sha256 mismatch for ${file}: expected ${short(expected)}, got ${short(source.sha256)}; nothing was written`,
      1,
    );
  }

  const root = resolveRoot(opts);
  const rootState = inspectRoot(root);
  if (!rootState.exists) {
    if (command === 'update') throw notInstalled(name, 'update needs an installed module; use install for a new one');
    mkdirSync(root, { recursive: true, mode: 0o755 });
    inspectRoot(root);
  }

  const release = acquireLock(root);
  try {
    const reg = readRegistry(root);
    const entry = hasOwn(reg.modules, name) ? reg.modules[name] : null;
    if (command === 'update' && !entry) {
      throw notInstalled(name, 'update needs an installed module; use install for a new one');
    }
    const inst = inspectInstalled(root, name, entry);

    let archived = null;
    let note = 'ok';
    let newPrev;

    if (inst.exists && inst.actual === source.sha256) {
      // Same bytes are already in place: rewrite atomically (idempotent / repair) and keep the stack.
      note = entry && inst.state === 'match' ? 'unchanged' : 'adopted';
      newPrev = entry ? entry.prev.filter((p) => p.sha256 !== source.sha256) : [];
    } else if (inst.state === 'match' || inst.state === 'untracked') {
      // A verified (or not yet tracked) older file: archive it before replacing it.
      archived = archiveExisting(root, name, inst.bytes, inst.actual);
      newPrev = command === 'install' ? [archived] : dedupePrev([archived, ...entry.prev]);
    } else {
      // missing, or the installed file was tampered: never archive unverified bytes.
      if (inst.state === 'tampered') note = 'tampered-current';
      newPrev = entry ? entry.prev : [];
    }

    const now = new Date().toISOString();
    atomicWrite(root, inst.target, source.bytes, 0o644);
    const newEntry = {
      name,
      sha256: source.sha256,
      size: source.size,
      installedAt: entry && typeof entry.installedAt === 'string' ? entry.installedAt : now,
      updatedAt: now,
      prev: newPrev,
    };
    reg.modules[name] = newEntry;
    writeRegistry(root, reg);

    const lines = [];
    if (note === 'unchanged') {
      lines.push(`unchanged ${name} ${short(source.sha256)} (${source.size} bytes; file rewritten atomically)`);
    } else if (note === 'adopted') {
      lines.push(`installed ${name} ${short(source.sha256)} (${source.size} bytes; already matched the source)`);
    } else {
      lines.push(`${command === 'install' ? 'installed' : 'updated'} ${name} ${short(source.sha256)} (${source.size} bytes)`);
    }
    if (archived) lines.push(`archived previous ${short(archived.sha256)} -> ${archived.file}`);
    if (note === 'tampered-current') {
      lines.push(`warning: current ${name}.wasm did not match the registry; it was not archived`);
    }
    emit(opts, lines.join('\n'), {
      ok: true,
      command,
      name,
      root,
      sha256: source.sha256,
      sha12: short(source.sha256),
      size: source.size,
      note,
      archived: archived
        ? { sha256: archived.sha256, sha12: short(archived.sha256), size: archived.size, file: archived.file }
        : null,
      prev: newPrev.map((p) => ({ sha256: p.sha256, sha12: short(p.sha256), size: p.size, file: p.file })),
    });
    return 0;
  } finally {
    release();
  }
}

function cmdRollback(pos, opts) {
  if (pos.length !== 2) throw usageError('rollback needs <name>');
  const name = validateName(pos[1]);
  const root = resolveRoot(opts);
  const rootState = inspectRoot(root);
  if (!rootState.exists) throw notInstalled(name);

  const release = acquireLock(root);
  try {
    const reg = readRegistry(root);
    const entry = hasOwn(reg.modules, name) ? reg.modules[name] : null;
    if (!entry) throw notInstalled(name);
    if (entry.prev.length === 0) {
      throw new WkError('no_previous', `module "${name}" has no previous version to roll back to`, 1);
    }
    const top = entry.prev[0];
    const backupPath = path.resolve(root, top.file);
    const bytes = readRegularFileNoFollow(backupPath, 'backup file');
    if (!bytes) {
      throw new WkError('backup_missing', `previous version file is missing (${top.file}); nothing changed`, 1);
    }
    const actual = sha256Hex(bytes);
    if (actual !== top.sha256 || bytes.length !== top.size) {
      throw new WkError(
        'backup_tampered',
        `previous version in ${top.file} does not match the registry (expected ${short(top.sha256)}, got ${short(actual)}); nothing changed`,
        1,
      );
    }

    const target = path.join(root, `${name}.wasm`);
    const st = lstatOrNull(target);
    if (st) {
      if (st.isSymbolicLink()) throw symlinkRefused(target, 'installed module');
      if (!st.isFile()) throw new WkError('not_file', `installed path is not a regular file (refused): ${target}`, 1);
    }

    const fromSha = entry.sha256;
    const now = new Date().toISOString();
    atomicWrite(root, target, bytes, 0o644);
    entry.sha256 = top.sha256;
    entry.size = top.size;
    entry.updatedAt = now;
    entry.prev = entry.prev.slice(1);
    reg.modules[name] = entry;
    writeRegistry(root, reg);

    // The rollback target is now the installed file; drop its consumed backup when unused.
    if (!entry.prev.some((p) => p.file === top.file)) {
      try {
        unlinkSync(backupPath);
      } catch {
        // best effort cleanup
      }
    }

    emit(
      opts,
      `rolled back ${name}: ${short(fromSha)} -> ${short(top.sha256)} (${top.size} bytes)`,
      {
        ok: true,
        command: 'rollback',
        name,
        root,
        from: fromSha,
        fromSha12: short(fromSha),
        sha256: top.sha256,
        sha12: short(top.sha256),
        size: top.size,
        prev: entry.prev.map((p) => ({ sha256: p.sha256, sha12: short(p.sha256), size: p.size, file: p.file })),
      },
    );
    return 0;
  } finally {
    release();
  }
}

function listModules(root) {
  const rootState = inspectRoot(root);
  if (!rootState.exists) return [];
  const reg = readRegistry(root);
  return Object.keys(reg.modules)
    .sort()
    .map((name) => reg.modules[name]);
}

function cmdList(opts) {
  const root = resolveRoot(opts);
  const modules = listModules(root);
  const rows = modules.map((m) => [
    m.name,
    short(m.sha256),
    String(m.size),
    m.prev.length > 0 ? `yes (${m.prev.length})` : 'no',
  ]);
  const header = ['NAME', 'SHA256', 'SIZE', 'PREV'];
  const widths = header.map((h, i) => Math.max(h.length, ...rows.map((r) => r[i].length)));
  const table = [header, ...rows].map((r) =>
    r
      .map((c, i) => {
        if (i === r.length - 1) return c;
        return i === 2 ? c.padStart(widths[i]) : c.padEnd(widths[i]);
      })
      .join('  ')
      .trimEnd(),
  );
  const text = modules.length === 0 ? '(no modules installed)' : table.join('\n');
  emit(opts, text, {
    ok: true,
    schema: SCHEMA,
    root,
    count: modules.length,
    modules: modules.map((m) => ({
      name: m.name,
      sha256: m.sha256,
      sha12: short(m.sha256),
      size: m.size,
      prev: m.prev.map((p) => ({ sha256: p.sha256, sha12: short(p.sha256), size: p.size, file: p.file })),
      hasPrev: m.prev.length > 0,
      installedAt: m.installedAt ?? null,
      updatedAt: m.updatedAt ?? null,
    })),
  });
  return 0;
}

function cmdVerify(pos, opts) {
  if (pos.length > 2) throw usageError('verify takes at most one module name');
  const wanted = pos.length === 2 ? validateName(pos[1]) : null;
  const root = resolveRoot(opts);
  const rootState = inspectRoot(root);
  if (!rootState.exists) {
    if (wanted) throw notInstalled(wanted);
    emit(opts, 'verify: 0 modules checked, 0 failures', {
      ok: true,
      schema: SCHEMA,
      root,
      checked: 0,
      failures: [],
      modules: [],
    });
    return 0;
  }
  const reg = readRegistry(root);
  let names;
  if (wanted) {
    if (!hasOwn(reg.modules, wanted)) throw notInstalled(wanted);
    names = [wanted];
  } else {
    names = Object.keys(reg.modules).sort();
  }

  const failures = [];
  const lines = [];
  const modules = [];

  const checkOne = (name, file, expected, expectedSize, kindPrefix) => {
    const p = path.join(root, file);
    const st = lstatOrNull(p);
    if (!st) {
      failures.push({ name, file, kind: `${kindPrefix}missing`, expected });
      return `MISSING ${file} expected=${short(expected)}`;
    }
    if (st.isSymbolicLink()) {
      failures.push({ name, file, kind: `${kindPrefix}symlink`, expected });
      return `SYMLINK ${file} expected=${short(expected)}`;
    }
    if (!st.isFile()) {
      failures.push({ name, file, kind: `${kindPrefix}not_file`, expected });
      return `NOT_A_FILE ${file} expected=${short(expected)}`;
    }
    const bytes = readRegularFileNoFollow(p, 'module file');
    const actual = sha256Hex(bytes);
    if (actual !== expected || bytes.length !== expectedSize) {
      failures.push({
        name,
        file,
        kind: `${kindPrefix}tampered`,
        expected,
        actual,
        expectedSize,
        actualSize: bytes.length,
      });
      return `TAMPER ${file} expected=${short(expected)} actual=${short(actual)} (size ${bytes.length}, expected ${expectedSize})`;
    }
    return null;
  };

  for (const name of names) {
    const entry = reg.modules[name];
    const moduleLines = [];
    let ok = true;
    const current = checkOne(name, `${name}.wasm`, entry.sha256, entry.size, '');
    if (current) {
      ok = false;
      moduleLines.push(current);
    }
    for (const p of entry.prev) {
      const prevResult = checkOne(name, p.file, p.sha256, p.size, 'prev_');
      if (prevResult) {
        ok = false;
        moduleLines.push(`PREV_${prevResult}`);
      }
    }
    if (ok) {
      lines.push(`OK ${name} ${short(entry.sha256)} (${entry.size} bytes, prev ${entry.prev.length})`);
    } else {
      lines.push(...moduleLines);
    }
    modules.push({
      name,
      sha256: entry.sha256,
      sha12: short(entry.sha256),
      size: entry.size,
      prevCount: entry.prev.length,
      ok,
    });
  }

  const ok = failures.length === 0;
  const summary = `verify: ${names.length} module(s) checked, ${failures.length} failure(s)`;
  emit(opts, [...lines, summary].join('\n'), {
    ok,
    schema: SCHEMA,
    root,
    checked: names.length,
    failures,
    modules,
  });
  return ok ? 0 : 1;
}

// ---------------------------------------------------------------------------------------
// CLI
// ---------------------------------------------------------------------------------------

function parseArgs(argv) {
  const opts = { json: false, root: null, sha256: null, help: false, version: false };
  const pos = [];
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--json') opts.json = true;
    else if (a === '--help' || a === '-h') opts.help = true;
    else if (a === '--version') opts.version = true;
    else if (a === '--root') {
      if (i + 1 >= argv.length) throw usageError('--root needs a directory');
      opts.root = argv[++i];
    } else if (a.startsWith('--root=')) {
      opts.root = a.slice('--root='.length);
      if (opts.root.length === 0) throw usageError('--root needs a directory');
    } else if (a === '--sha256') {
      if (i + 1 >= argv.length) throw usageError('--sha256 needs 64 hex characters');
      opts.sha256 = argv[++i];
    } else if (a.startsWith('--sha256=')) {
      opts.sha256 = a.slice('--sha256='.length);
    } else if (a.startsWith('-')) {
      throw usageError(`unknown option: ${a}`);
    } else {
      pos.push(a);
    }
  }
  return { opts, pos };
}

export function run(argv) {
  const wantJson = argv.includes('--json');
  fsyncSkipped = false;
  fsyncWarned = false;
  try {
    const { opts, pos } = parseArgs(argv);
    if (opts.help) {
      process.stdout.write(`${USAGE}\n`);
      return 0;
    }
    if (opts.version) {
      process.stdout.write(`wkpkg ${VERSION}\n`);
      return 0;
    }
    if (pos.length === 0) throw usageError('no command given');
    const command = pos[0];
    const rest = pos.slice(1);
    let code;
    switch (command) {
      case 'install':
      case 'update':
        code = cmdInstallOrUpdate(command, pos, opts);
        break;
      case 'rollback':
        code = cmdRollback(pos, opts);
        break;
      case 'list':
        if (rest.length !== 0) throw usageError('list takes no arguments');
        code = cmdList(opts);
        break;
      case 'verify':
        code = cmdVerify(pos, opts);
        break;
      default:
        throw usageError(`unknown command: ${command}`);
    }
    warnFsyncSkipped();
    return code;
  } catch (e) {
    const isWk = e instanceof WkError;
    const code = isWk ? e.code : 'internal_error';
    const message = isWk ? e.message : `internal error: ${e && e.stack ? e.stack : e}`;
    const exitCode = isWk ? e.exitCode : 1;
    if (wantJson) {
      process.stdout.write(JSON.stringify({ ok: false, error: { code, message } }) + '\n');
    } else {
      process.stderr.write(`wkpkg: ${message}\n`);
    }
    return exitCode;
  }
}

const isMain = process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);
if (isMain) {
  process.exitCode = run(process.argv.slice(2));
}

export const __internal = {
  atomicWrite,
  safeFsync,
  sha256Hex,
  loadSource,
  backupRelPattern,
  MAX_WASM_BYTES,
};
