// policy_backup.mjs — wk_policy_backup/1 reference prototype (Node 24 ESM, zero external deps).
//
// Follow-up to wk_vfs_mount/1: links the mount table to an app-owned policy file
// (files/policy/mounts.json) and defines a two-tier backup/rollback format.
//
// Invariants (fail-closed):
//   1. Policy source (mounts.json): dedicated app-owned path, guest writer refused,
//      sha256 + strict schema required, parse/hash/schema failure falls back to the
//      least-privilege guest table (inject-only /vault) or rejects.
//   2. Guest policy request: monotonically attenuated from the source table through
//      vfs_mount.attenuate(); wider perms/caps/ops/root/domains or a new mount is
//      rejected. The policy file path is never writable in a guest table (ro or hidden).
//   3. Tier A (non-secret, Git) export: only specs/skills/policy templates pass the
//      classifier; secret patterns, forbidden extensions, personal paths, binary and
//      raw audio refuse the whole export.
//   4. Tier B (sensitive/local, encrypted): AES-256-GCM envelope stores only a key
//      handle id (key plaintext 0 B), generations rotate (maxGenerations), tampered
//      snapshots fail the tag/sha256 check, restore is atomic with rollback, and the
//      restored bytes are identical to the sealed generation.
//   5. Audit trail has a fixed 8-field shape with no content or key field (0 B secret).

import {
  createCipheriv,
  createDecipheriv,
  createHash,
  randomBytes,
  timingSafeEqual,
} from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { attenuate as vfsAttenuate, createMountTable, VfsError } from './vfs_mount.mjs';

export const SCHEMA = 'wk_policy_backup/1';
export const POLICY_SCHEMA = 'wk_mounts_policy/1';
export const ENVELOPE_SCHEMA = 'wk_backup_envelope/1';
export const PAYLOAD_SCHEMA = 'wk_backup_payload/1';
export const TIER_A_MANIFEST_SCHEMA = 'wk_backup_tier_a/1';
export const AUDIT_SCHEMA = 'wk_policy_backup.audit/1';

export const POLICY_APP_REL = 'files/policy/mounts.json';
export const POLICY_TEMPLATE_PATH = 'files/policy/mounts.template.json';
export const POLICY_LOGICAL_PATH = '/home/policy/mounts.json';
export const POLICY_WRITERS = Object.freeze(['core', 'owner']);
export const POLICY_FIELDS = Object.freeze(['schema', 'revision', 'mounts']);
export const MOUNT_SPEC_FIELDS = Object.freeze([
  'path', 'root', 'perms', 'ro', 'inject_only', 'caps', 'ops', 'domains', 'opt_in', 'enabled', 'kind', 'label',
]);
export const MAX_POLICY_BYTES = 1024 * 1024;

export const DEFAULT_MAX_GENERATIONS = 5;
export const AES_ALG = 'AES-256-GCM';
export const KEY_BYTES = 32;
export const IV_BYTES = 12;
export const TAG_BYTES = 16;
export const ENVELOPE_FIELDS = Object.freeze([
  'schema', 'generation', 'created_at', 'alg', 'key_handle', 'iv', 'tag', 'ciphertext',
]);
export const AUDIT_FIELDS = Object.freeze([
  'seq', 'op', 'decision', 'tier', 'generation', 'key_handle', 'bytes', 'err',
]);

export const TIER = Object.freeze({ A: 'A', B: 'B', BLOCK: 'block' });

export const TIER_A_EXTS = Object.freeze(['.md', '.markdown', '.txt']);
export const TIER_B_EXTS = Object.freeze([
  '.db', '.sqlite', '.sqlite3', '.db-wal', '.db-shm', '.cache', '.log', '.state',
]);
export const BLOCK_EXTS = Object.freeze([
  '.env', '.key', '.pem', '.p12', '.pfx', '.jks', '.keystore', '.kdbx', '.secret',
  '.m4a', '.wav', '.opus', '.pcm', '.amr', '.mp3', '.ogg', '.flac', '.aac', '.3gp',
  '.bin', '.wasm',
]);
const LOCAL_STATE_NAMES = Object.freeze(['mounts.json', 'settings.json', 'prefs.json', 'state.json', 'local.json']);
const LOCAL_STATE_SEGMENTS = Object.freeze(['cache', 'databases', 'shared_prefs', 'state', 'local']);
const LOCAL_STATE_SUFFIX = '.local.json';

export const ERR_CODES = Object.freeze({
  ARG: 'ERR_PB_ARG',
  POLICY_PARSE: 'ERR_PB_POLICY_PARSE',
  POLICY_HASH: 'ERR_PB_POLICY_HASH',
  POLICY_SCHEMA: 'ERR_PB_POLICY_SCHEMA',
  POLICY_PATH: 'ERR_PB_POLICY_PATH',
  POLICY_WRITER: 'ERR_PB_POLICY_WRITER',
  POLICY_ATTENUATE: 'ERR_PB_POLICY_ATTENUATE',
  POLICY_GUEST_WRITE: 'ERR_PB_POLICY_GUEST_WRITE',
  EXPORT_REFUSED: 'ERR_PB_EXPORT_REFUSED',
  TIER_REFUSED: 'ERR_PB_TIER_REFUSED',
  ENVELOPE_SCHEMA: 'ERR_PB_ENVELOPE_SCHEMA',
  ENVELOPE_CORRUPT: 'ERR_PB_ENVELOPE_CORRUPT',
  ENVELOPE_AUTH: 'ERR_PB_ENVELOPE_AUTH',
  KEY_HANDLE: 'ERR_PB_KEY_HANDLE',
  KEY_INVALID: 'ERR_PB_KEY_INVALID',
  SNAPSHOT_HASH: 'ERR_PB_SNAPSHOT_HASH',
  SNAPSHOT_MISSING: 'ERR_PB_SNAPSHOT_MISSING',
  RESTORE_FAILED: 'ERR_PB_RESTORE_FAILED',
});

export class PolicyBackupError extends Error {
  constructor(code, message = '') {
    super(message || code);
    this.name = 'PolicyBackupError';
    this.code = code;
  }
}

const SHA256_RE = /^[0-9a-f]{64}$/;
const KEY_HANDLE_RE = /^[a-z0-9][a-z0-9._:-]{0,63}$/;
const B64_RE = /^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/;
const SAFE_TOKEN_RE = /^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$/;
const TEMPLATE_LOCAL_ROOT_RE = /"root"\s*:\s*"\//;
const AUDIO_OR_KEY_EXT_RE = /\.(?:env|key|pem|p12|pfx|jks|keystore|kdbx|secret|m4a|wav|opus|pcm|amr|mp3|ogg|flac|aac|3gp)$/i;

const SECRET_PATTERNS = Object.freeze([
  ['private_key_block', /-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----/],
  ['cloud_access_key', /\b(?:AKIA|ASIA)[0-9A-Z]{16}\b/],
  ['gh_token', /\bgh[pousr]_[A-Za-z0-9]{20,}\b/],
  ['api_token', /\b(?:sk|pk|rk)-[A-Za-z0-9_-]{20,}\b/],
  ['credential_assignment', /\b(?:password|passwd|secret|api[_-]?key|access[_-]?token|refresh[_-]?token|client[_-]?secret)\b\s*[:=]\s*['"]?[^\s'"]{6,}/i],
  ['bearer_token', /\bBearer\s+[A-Za-z0-9._-]{20,}/],
  ['personal_path', /(?:\/Users\/[A-Za-z0-9._-]+\/|\/home\/[A-Za-z0-9._-]+\/|[A-Za-z]:\\Users\\[^\\\s]+\\|\/data\/user\/0\/[A-Za-z0-9._]+|\/storage\/emulated\/0\/)/],
  ['resident_id_like', /\b\d{6}-[1-9]\d{6}\b/],
]);

function errCode(e) {
  return e && typeof e.code === 'string' ? e.code : ERR_CODES.ARG;
}

function toBuffer(content) {
  if (Buffer.isBuffer(content)) return Buffer.from(content);
  if (content instanceof Uint8Array) return Buffer.from(content);
  if (typeof content === 'string') return Buffer.from(content, 'utf8');
  return null;
}

// ───────────────────────────────────── canonical JSON + hashing

/**
 * Deterministic JSON: object keys sorted, arrays kept in order, no whitespace.
 */
export function canonicalJson(value) {
  if (value === null || value === undefined) return 'null';
  const t = typeof value;
  if (t === 'string' || t === 'boolean') return JSON.stringify(value);
  if (t === 'number') {
    if (!Number.isFinite(value)) throw new PolicyBackupError(ERR_CODES.ARG, 'non_finite_number');
    return JSON.stringify(value);
  }
  if (Array.isArray(value)) {
    return `[${value.map((v) => (v === undefined ? 'null' : canonicalJson(v))).join(',')}]`;
  }
  if (t === 'object') {
    const keys = Object.keys(value).filter((k) => value[k] !== undefined).sort();
    return `{${keys.map((k) => `${JSON.stringify(k)}:${canonicalJson(value[k])}`).join(',')}}`;
  }
  throw new PolicyBackupError(ERR_CODES.ARG, 'not_json_value');
}

export function sha256Hex(input) {
  const buf = typeof input === 'string' ? Buffer.from(input, 'utf8') : toBuffer(input);
  if (buf === null) throw new PolicyBackupError(ERR_CODES.ARG, 'sha256_input_invalid');
  return createHash('sha256').update(buf).digest('hex');
}

// ───────────────────────────────────── audit trail

/**
 * Fixed 8-field audit entry: { seq, op, decision, tier, generation, key_handle, bytes, err }.
 * There is no field for file content, plaintext or key material.
 */
export function createAuditTrail(hook = null) {
  if (hook !== null && typeof hook !== 'function') {
    throw new PolicyBackupError(ERR_CODES.ARG, 'trail_hook_not_function');
  }
  const entries = [];
  let seq = 1;
  function record(op, decision, fields = {}) {
    const f = fields && typeof fields === 'object' ? fields : {};
    const opToken = typeof op === 'string' && SAFE_TOKEN_RE.test(op) ? op : 'unknown';
    const entry = Object.freeze({
      seq,
      op: opToken,
      decision: decision === 'allow' ? 'allow' : 'deny',
      tier: typeof f.tier === 'string' && (f.tier === 'A' || f.tier === 'B') ? f.tier : null,
      generation: Number.isInteger(f.generation) ? f.generation : null,
      key_handle: typeof f.key_handle === 'string' && KEY_HANDLE_RE.test(f.key_handle) ? f.key_handle : null,
      bytes: Number.isInteger(f.bytes) ? f.bytes : null,
      err: typeof f.err === 'string' && SAFE_TOKEN_RE.test(f.err) ? f.err : null,
    });
    seq += 1;
    entries.push(entry);
    if (hook) hook(entry);
    return entry;
  }
  return Object.freeze({
    schema: AUDIT_SCHEMA,
    record,
    entries: () => Object.freeze(entries.slice()),
    count: () => entries.length,
    jsonl: () => entries.map((e) => JSON.stringify(e)).join('\n'),
  });
}

// ───────────────────────────────────── policy document (mounts.json)

function validateMountSpecShape(spec) {
  if (!spec || typeof spec !== 'object' || Array.isArray(spec)) {
    throw new PolicyBackupError(ERR_CODES.POLICY_SCHEMA, 'mount_spec_object_required');
  }
  for (const k of Object.keys(spec)) {
    if (!MOUNT_SPEC_FIELDS.includes(k)) {
      throw new PolicyBackupError(ERR_CODES.POLICY_SCHEMA, `unknown_mount_field:${k}`);
    }
  }
  if (typeof spec.path !== 'string') throw new PolicyBackupError(ERR_CODES.POLICY_SCHEMA, 'mount_path_required');
  // "ro": "true" or "enabled": "false" would otherwise be read as the wider default.
  for (const k of ['ro', 'inject_only', 'opt_in', 'enabled']) {
    if (spec[k] !== undefined && typeof spec[k] !== 'boolean') {
      throw new PolicyBackupError(ERR_CODES.POLICY_SCHEMA, `boolean_required:${k}`);
    }
  }
}

/** JSON.parse keeps the last of two equal keys, so a reader of the file may see another policy: refuse them. */
function hasDuplicateKey(text) {
  const open = []; // one Set of keys per open object, null per open array
  for (const [token, string, colon] of text.matchAll(/("(?:[^"\\]|\\.)*")(\s*:)?|[{}[\]]/g)) {
    if (string === undefined) {
      if (token === '{') open.push(new Set());
      else if (token === '[') open.push(null);
      else open.pop();
    } else if (colon !== undefined) {
      const key = JSON.parse(string);
      const keys = open[open.length - 1];
      if (keys.has(key)) return true;
      keys.add(key);
    }
  }
  return false;
}

export function createPolicyDocument(mounts, opts = {}) {
  if (!Array.isArray(mounts)) throw new PolicyBackupError(ERR_CODES.POLICY_SCHEMA, 'mounts_array_required');
  const revision = opts.revision === undefined ? 1 : opts.revision;
  if (!Number.isInteger(revision) || revision < 1) throw new PolicyBackupError(ERR_CODES.POLICY_SCHEMA, 'bad_revision');
  for (const m of mounts) validateMountSpecShape(m);
  const plain = { schema: POLICY_SCHEMA, revision, mounts };
  let doc;
  try {
    doc = JSON.parse(canonicalJson(plain));
  } catch {
    throw new PolicyBackupError(ERR_CODES.POLICY_SCHEMA, 'policy_not_json');
  }
  try {
    createMountTable(doc.mounts, opts.home === undefined ? {} : { home: opts.home });
  } catch (e) {
    if (e instanceof VfsError) throw new PolicyBackupError(ERR_CODES.POLICY_SCHEMA, `mounts_invalid:${e.message}`);
    throw e;
  }
  return Object.freeze(doc);
}

export function serializePolicyDocument(doc) {
  if (!doc || typeof doc !== 'object' || Array.isArray(doc) || doc.schema !== POLICY_SCHEMA) {
    throw new PolicyBackupError(ERR_CODES.POLICY_SCHEMA, 'policy_document_required');
  }
  return canonicalJson(doc);
}

function validatePolicyObject(raw, opts = {}) {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) {
    throw new PolicyBackupError(ERR_CODES.POLICY_SCHEMA, 'policy_object_required');
  }
  for (const k of Object.keys(raw)) {
    if (!POLICY_FIELDS.includes(k)) throw new PolicyBackupError(ERR_CODES.POLICY_SCHEMA, `unknown_field:${k}`);
  }
  if (raw.schema !== POLICY_SCHEMA) throw new PolicyBackupError(ERR_CODES.POLICY_SCHEMA, 'policy_schema_mismatch');
  if (!Number.isInteger(raw.revision) || raw.revision < 1) {
    throw new PolicyBackupError(ERR_CODES.POLICY_SCHEMA, 'bad_revision');
  }
  if (!Array.isArray(raw.mounts)) throw new PolicyBackupError(ERR_CODES.POLICY_SCHEMA, 'mounts_array_required');
  for (const m of raw.mounts) validateMountSpecShape(m);
  let doc;
  try {
    doc = JSON.parse(canonicalJson({ schema: raw.schema, revision: raw.revision, mounts: raw.mounts }));
  } catch {
    throw new PolicyBackupError(ERR_CODES.POLICY_SCHEMA, 'policy_not_json');
  }
  try {
    createMountTable(doc.mounts, opts.home === undefined ? {} : { home: opts.home });
  } catch (e) {
    if (e instanceof VfsError) throw new PolicyBackupError(ERR_CODES.POLICY_SCHEMA, `mounts_invalid:${e.message}`);
    throw e;
  }
  return Object.freeze(doc);
}

export function parsePolicyText(text, opts = {}) {
  if (typeof text !== 'string' || text.length === 0) {
    throw new PolicyBackupError(ERR_CODES.POLICY_PARSE, 'policy_text_required');
  }
  let raw;
  try {
    raw = JSON.parse(text);
  } catch {
    throw new PolicyBackupError(ERR_CODES.POLICY_PARSE, 'json_parse_failed');
  }
  if (hasDuplicateKey(text)) throw new PolicyBackupError(ERR_CODES.POLICY_SCHEMA, 'duplicate_key');
  return validatePolicyObject(raw, opts);
}

/**
 * Only the owner and the core may modify the policy source.
 */
export function authorizePolicyWrite(writer) {
  if (writer === 'core' || writer === 'owner') return true;
  const tag = typeof writer === 'string' && SAFE_TOKEN_RE.test(writer) ? writer : 'unknown';
  throw new PolicyBackupError(ERR_CODES.POLICY_WRITER, `policy_writer_not_allowed:${tag}`);
}

/**
 * Load the app-owned policy source (files/policy/mounts.json) with strict contract:
 * path, writer (if given), required sha256, canonical schema, mount table build.
 */
export function loadMountsPolicy(source, opts = {}) {
  const options = opts && typeof opts === 'object' ? opts : {};
  const trail = options.trail ?? null;
  try {
    if (!source || typeof source !== 'object' || Array.isArray(source)) {
      throw new PolicyBackupError(ERR_CODES.ARG, 'source_object_required');
    }
    const relPath = source.path === undefined ? POLICY_APP_REL : source.path;
    if (relPath !== POLICY_APP_REL) {
      throw new PolicyBackupError(ERR_CODES.POLICY_PATH, 'policy_path_contract_violation');
    }
    if (source.writer !== undefined) authorizePolicyWrite(source.writer);
    const text = source.text;
    if (typeof text !== 'string' || text.length === 0) {
      throw new PolicyBackupError(ERR_CODES.POLICY_PARSE, 'policy_text_required');
    }
    if (Buffer.byteLength(text, 'utf8') > MAX_POLICY_BYTES) {
      throw new PolicyBackupError(ERR_CODES.POLICY_PARSE, 'policy_too_large');
    }
    const expected = typeof source.expectedSha256 === 'string' ? source.expectedSha256.toLowerCase() : null;
    if (expected === null || !SHA256_RE.test(expected)) {
      throw new PolicyBackupError(ERR_CODES.POLICY_HASH, 'sha256_required_or_malformed');
    }
    const actual = sha256Hex(text);
    if (!timingSafeEqual(Buffer.from(actual, 'utf8'), Buffer.from(expected, 'utf8'))) {
      throw new PolicyBackupError(ERR_CODES.POLICY_HASH, 'sha256_mismatch');
    }
    const doc = parsePolicyText(text, { home: options.home });
    let table;
    try {
      table = createMountTable(doc.mounts, {
        home: options.home,
        enabled: options.enabled,
        realpath: options.realpath,
        audit: options.vfsAudit,
      });
    } catch (e) {
      if (e instanceof PolicyBackupError) throw e;
      throw new PolicyBackupError(ERR_CODES.POLICY_SCHEMA, e instanceof VfsError ? `mounts_invalid:${e.message}` : 'mounts_invalid');
    }
    const result = Object.freeze({
      ok: true,
      schema: POLICY_SCHEMA,
      revision: doc.revision,
      sha256: actual,
      bytes: Buffer.byteLength(text, 'utf8'),
      doc,
      table,
      home: typeof options.home === 'string' ? path.resolve(options.home) : null,
    });
    if (trail) trail.record('policy_load', 'allow', { bytes: result.bytes });
    return result;
  } catch (e) {
    if (trail) trail.record('policy_load', 'deny', { err: errCode(e) });
    throw e;
  }
}

/**
 * Fail-closed fallback: only the inject-only /vault mount remains; every other path
 * is default-deny.
 */
export function minimalGuestTable(opts = {}) {
  const options = opts && typeof opts === 'object' ? opts : {};
  const table = createMountTable([
    {
      path: '/vault', root: null, perms: 'i', ops: ['inject'], inject_only: true,
      caps: ['vault.inject'], kind: 'vault', label: 'fail-closed minimal guest table',
    },
  ], { home: options.home, realpath: options.realpath });
  return Object.freeze({
    ok: false,
    fallback: true,
    table,
    sha256: null,
    reason: typeof options.reason === 'string' ? options.reason : ERR_CODES.POLICY_SCHEMA,
    home: typeof options.home === 'string' ? path.resolve(options.home) : null,
  });
}

export function loadMountsPolicyWithFallback(source, opts = {}) {
  const options = opts && typeof opts === 'object' ? opts : {};
  try {
    return loadMountsPolicy(source, options);
  } catch (e) {
    const reason = errCode(e);
    if (options.trail) {
      options.trail.record('policy_fallback', 'allow', { bytes: 0, err: reason });
    }
    return minimalGuestTable({ home: options.home, realpath: options.realpath, reason });
  }
}

// ───────────────────────────────────── guest attenuation + policy write guard

function mountGrantsWrite(m) {
  if (!m || typeof m.perms !== 'string' || !m.perms.includes('w')) return false;
  if (m.ro === true) return false;
  if (Array.isArray(m.ops) && !m.ops.includes('write')) return false;
  return true;
}

/**
 * A guest table may read the policy file (ro) or hide it (default-deny), but any
 * effective write on the policy path is refused.
 */
export function assertPolicyPathReadOnly(table, opts = {}) {
  if (!table || !Array.isArray(table.entries) || typeof table.isEnabled !== 'function') {
    throw new PolicyBackupError(ERR_CODES.ARG, 'mount_table_required');
  }
  const logicalPath = typeof opts.policyLogicalPath === 'string' ? opts.policyLogicalPath : POLICY_LOGICAL_PATH;
  const covering = table.entries.find((m) => logicalPath === m.path || logicalPath.startsWith(`${m.path}/`));
  if (covering && table.isEnabled(covering.path) && mountGrantsWrite(covering)) {
    throw new PolicyBackupError(ERR_CODES.POLICY_GUEST_WRITE, 'guest_policy_write_denied');
  }
  if (typeof opts.home === 'string' && opts.home.length > 0) {
    const real = (p) => {
      try {
        return fs.realpathSync(p);
      } catch {
        return path.resolve(p);
      }
    };
    const policyDir = path.join(real(opts.home), 'policy');
    for (const m of table.entries) {
      if (m.root === null || !table.isEnabled(m.path)) continue;
      const root = real(m.root);
      const covers = policyDir === root || policyDir.startsWith(root + path.sep)
        || root.startsWith(policyDir + path.sep);
      if (covers && mountGrantsWrite(m)) {
        throw new PolicyBackupError(ERR_CODES.POLICY_GUEST_WRITE, 'guest_policy_write_denied_host_root');
      }
    }
  }
  return true;
}

/**
 * Build a guest table from the loaded policy source: the request must be a
 * monotonic attenuation of the source table, and the policy path must stay ro.
 */
export function issueGuestTable(policy, guestSpecs, opts = {}) {
  const options = opts && typeof opts === 'object' ? opts : {};
  const trail = options.trail ?? null;
  try {
    if (!policy || policy.ok !== true || !policy.table) {
      throw new PolicyBackupError(ERR_CODES.POLICY_SCHEMA, 'policy_not_loaded');
    }
    if (!Array.isArray(guestSpecs)) throw new PolicyBackupError(ERR_CODES.ARG, 'guest_specs_array_required');
    let child;
    try {
      child = vfsAttenuate(policy.table, guestSpecs);
    } catch (e) {
      if (e instanceof VfsError && e.code === 'ERR_VFS_ATTENUATE') {
        throw new PolicyBackupError(ERR_CODES.POLICY_ATTENUATE, `guest_escalation:${e.message}`);
      }
      if (e instanceof VfsError) throw new PolicyBackupError(ERR_CODES.POLICY_SCHEMA, `guest_spec_invalid:${e.message}`);
      throw e;
    }
    const home = options.home !== undefined ? options.home : policy.home;
    assertPolicyPathReadOnly(child, { home, policyLogicalPath: options.policyLogicalPath });
    if (trail) trail.record('guest_policy', 'allow', { bytes: 0 });
    return Object.freeze({ ok: true, table: child, sha256: policy.sha256, home });
  } catch (e) {
    if (trail) trail.record('guest_policy', 'deny', { err: errCode(e) });
    throw e;
  }
}

// ───────────────────────────────────── backup classifier (fail-closed)

function normalizeRelPath(p) {
  if (typeof p !== 'string' || p.length === 0 || p.length > 1024) return null;
  if (p.includes('\u0000') || p.includes('\\')) return null;
  if (p[0] === '/') return null;
  if (/[\u0000-\u001f\u007f]/.test(p)) return null;
  const segs = p.split('/');
  for (const s of segs) {
    if (s === '' || s === '.' || s === '..') return null;
  }
  return segs.join('/');
}

/**
 * Return secret-content reason tags only (never the matched text or value).
 */
export function scanSecretReasons(text) {
  if (typeof text !== 'string') return Object.freeze(['bad_text']);
  const out = [];
  for (const [name, re] of SECRET_PATTERNS) {
    if (re.test(text)) out.push(name);
  }
  return Object.freeze(out);
}

function block(reason) {
  return Object.freeze({ tier: TIER.BLOCK, reason });
}

/**
 * Classify a backup candidate.
 *   A     — non-secret, Git-versionable (spec/skill docs, sanitized policy templates)
 *   B     — sensitive/local state (DB, settings, caches) → encrypted snapshot only
 *   block — never exported anywhere (secret key material, .env, raw audio, personal data)
 *
 * Anything not positively recognized as A or B is blocked (fail-closed).
 * Live mounts.json is local state (B), never a Tier A template.
 */
export function classifyForBackup(input) {
  let rawPath;
  let content = null;
  if (typeof input === 'string') {
    rawPath = input;
  } else if (input && typeof input === 'object' && !Array.isArray(input)) {
    rawPath = input.path;
    content = input.content === undefined ? null : input.content;
  } else {
    return block('invalid_input');
  }
  const rel = normalizeRelPath(rawPath);
  if (rel === null) return block('invalid_path');

  const lower = rel.toLowerCase();
  const segs = lower.split('/');
  const base = segs[segs.length - 1];
  const dot = base.lastIndexOf('.');
  const ext = dot > 0 ? base.slice(dot) : '';

  if (segs.includes('.git') || segs.includes('.ssh')) return block('forbidden_dir');
  if (base === '.env' || base.startsWith('.env.')) return block('env_file');
  if (AUDIO_OR_KEY_EXT_RE.test(base) || BLOCK_EXTS.includes(ext)) return block(`forbidden_ext:${ext || base}`);
  if (/^id_(?:rsa|dsa|ecdsa|ed25519)/.test(base) || base.endsWith('.secret')) return block('secret_file');

  let bytes = null;
  if (content !== null && content !== undefined) {
    bytes = toBuffer(content);
    if (bytes === null) return block('bad_content_type');
  }

  // Live mounts.json: local policy state, never a Git template.
  if (base === 'mounts.json') return Object.freeze({ tier: TIER.B, reason: 'live_mounts_json' });

  // Tier B: local DB / settings / cache state.
  const dirSegs = segs.slice(0, -1);
  const localState = TIER_B_EXTS.includes(ext)
    || LOCAL_STATE_NAMES.includes(base)
    || base.endsWith(LOCAL_STATE_SUFFIX)
    || dirSegs.some((s) => LOCAL_STATE_SEGMENTS.includes(s));
  if (localState) return Object.freeze({ tier: TIER.B, reason: 'local_state' });

  // Tier A candidates: docs and sanitized policy templates only.
  const isDoc = TIER_A_EXTS.includes(ext);
  const isTemplate = base.endsWith('.template.json')
    || /(^|[._-])template(?:\.json)?$/.test(base)
    || (segs[0] === 'policy-templates' && ext === '.json');
  if (!isDoc && !isTemplate) return block('unclassified_fail_closed');
  if (isTemplate && TEMPLATE_LOCAL_ROOT_RE.test(content !== null && bytes ? bytes.toString('utf8') : '')) {
    return block('local_root_in_template');
  }
  if (bytes !== null) {
    if (bytes.includes(0)) return block('binary_content');
    const text = bytes.toString('utf8');
    const hits = scanSecretReasons(text);
    if (hits.length > 0) return block(`content_secret:${hits[0]}`);
  }
  return Object.freeze({ tier: TIER.A, reason: isTemplate ? 'policy_template' : 'spec_or_skill_doc' });
}

/**
 * Tier A export (non-secret, Git-versioned). The whole export is refused when any
 * entry classifies as anything other than A.
 */
export function exportTierA(entries, opts = {}) {
  const options = opts && typeof opts === 'object' ? opts : {};
  const trail = options.trail ?? null;
  try {
    if (!Array.isArray(entries) || entries.length === 0) {
      throw new PolicyBackupError(ERR_CODES.ARG, 'entries_required');
    }
    const seen = new Set();
    const files = [];
    let totalBytes = 0;
    for (const e of entries) {
      if (!e || typeof e !== 'object' || Array.isArray(e)) {
        throw new PolicyBackupError(ERR_CODES.ARG, 'entry_object_required');
      }
      const rel = normalizeRelPath(e.path);
      if (rel === null) throw new PolicyBackupError(ERR_CODES.EXPORT_REFUSED, 'tier_a_refused:invalid_path');
      if (seen.has(rel)) throw new PolicyBackupError(ERR_CODES.ARG, 'duplicate_entry_path');
      seen.add(rel);
      const buf = toBuffer(e.content);
      if (buf === null || buf.length === 0) {
        throw new PolicyBackupError(ERR_CODES.EXPORT_REFUSED, 'tier_a_refused:empty_or_bad_content');
      }
      const cls = classifyForBackup({ path: rel, content: buf });
      if (cls.tier !== TIER.A) {
        throw new PolicyBackupError(ERR_CODES.EXPORT_REFUSED, `tier_a_refused:${cls.reason}`);
      }
      files.push(Object.freeze({
        path: rel,
        content: buf.toString('utf8'),
        bytes: buf.length,
        sha256: sha256Hex(buf),
      }));
      totalBytes += buf.length;
    }
    files.sort((a, b) => (a.path < b.path ? -1 : a.path > b.path ? 1 : 0));
    const manifest = Object.freeze({
      schema: TIER_A_MANIFEST_SCHEMA,
      files: Object.freeze(files.map((f) => Object.freeze({ path: f.path, bytes: f.bytes, sha256: f.sha256 }))),
    });
    const manifestSha = sha256Hex(canonicalJson(manifest));
    if (trail) trail.record('export', 'allow', { tier: 'A', bytes: totalBytes });
    return Object.freeze({
      ok: true,
      schema: TIER_A_MANIFEST_SCHEMA,
      tier: TIER.A,
      files: Object.freeze(files),
      manifest,
      manifest_sha256: manifestSha,
      bytes: totalBytes,
    });
  } catch (e) {
    if (trail) trail.record('export', 'deny', { tier: 'A', bytes: 0, err: errCode(e) });
    throw e;
  }
}

/**
 * Strip host bindings from a policy document to make the Tier A template
 * (files/policy/mounts.template.json). Returns null if the result would not
 * classify as Tier A.
 */
export function toMountsTemplate(doc) {
  const d = doc && typeof doc === 'object' && doc.doc ? doc.doc : doc;
  if (!d || typeof d !== 'object' || Array.isArray(d) || d.schema !== POLICY_SCHEMA || !Array.isArray(d.mounts)) {
    throw new PolicyBackupError(ERR_CODES.POLICY_SCHEMA, 'policy_document_required');
  }
  const mounts = d.mounts.map((m) => {
    const copy = { ...m };
    delete copy.root;
    return copy;
  });
  const template = { schema: POLICY_SCHEMA, revision: d.revision, mounts };
  try {
    createMountTable(template.mounts);
  } catch (e) {
    if (e instanceof VfsError) throw new PolicyBackupError(ERR_CODES.POLICY_SCHEMA, `template_mounts_invalid:${e.message}`);
    throw e;
  }
  const content = canonicalJson(template);
  const cls = classifyForBackup({ path: POLICY_TEMPLATE_PATH, content });
  if (cls.tier !== TIER.A) {
    throw new PolicyBackupError(ERR_CODES.EXPORT_REFUSED, `template_not_tier_a:${cls.reason}`);
  }
  return Object.freeze({
    ok: true,
    path: POLICY_TEMPLATE_PATH,
    content,
    bytes: Buffer.byteLength(content, 'utf8'),
    sha256: sha256Hex(content),
  });
}

// ───────────────────────────────────── Tier B: AES-256-GCM envelope

function assertKey(key) {
  const buf = toBuffer(key);
  if (buf === null || buf.length !== KEY_BYTES) {
    throw new PolicyBackupError(ERR_CODES.KEY_INVALID, 'aes256_key_32_bytes_required');
  }
  return Buffer.from(buf);
}

function assertKeyHandle(handle, code = ERR_CODES.KEY_HANDLE) {
  if (typeof handle !== 'string' || !KEY_HANDLE_RE.test(handle)) {
    throw new PolicyBackupError(code, 'key_handle_invalid');
  }
  return handle;
}

function envelopeAad({ generation, created_at: createdAt, key_handle: keyHandle }) {
  return Buffer.from(canonicalJson({
    schema: ENVELOPE_SCHEMA,
    generation,
    created_at: createdAt,
    alg: AES_ALG,
    key_handle: keyHandle,
  }), 'utf8');
}

function decodeB64Strict(value, name) {
  if (typeof value !== 'string' || value.length === 0 || value.length % 4 !== 0 || !B64_RE.test(value)) {
    throw new PolicyBackupError(ERR_CODES.ENVELOPE_CORRUPT, `bad_base64:${name}`);
  }
  return Buffer.from(value, 'base64');
}

function validateEnvelopeShape(env) {
  if (!env || typeof env !== 'object' || Array.isArray(env)) {
    throw new PolicyBackupError(ERR_CODES.ENVELOPE_SCHEMA, 'envelope_object_required');
  }
  const keys = Object.keys(env);
  if (keys.length !== ENVELOPE_FIELDS.length || ENVELOPE_FIELDS.some((k) => !Object.prototype.hasOwnProperty.call(env, k))) {
    throw new PolicyBackupError(ERR_CODES.ENVELOPE_CORRUPT, 'envelope_fields_mismatch');
  }
  if (env.schema !== ENVELOPE_SCHEMA || env.alg !== AES_ALG) {
    throw new PolicyBackupError(ERR_CODES.ENVELOPE_SCHEMA, 'envelope_schema_or_alg');
  }
  if (!Number.isInteger(env.generation) || env.generation < 1) {
    throw new PolicyBackupError(ERR_CODES.ENVELOPE_CORRUPT, 'bad_generation');
  }
  if (typeof env.created_at !== 'string' || env.created_at.length === 0 || env.created_at.length > 64) {
    throw new PolicyBackupError(ERR_CODES.ENVELOPE_CORRUPT, 'bad_created_at');
  }
  assertKeyHandle(env.key_handle, ERR_CODES.ENVELOPE_CORRUPT);
  const iv = decodeB64Strict(env.iv, 'iv');
  if (iv.length !== IV_BYTES) throw new PolicyBackupError(ERR_CODES.ENVELOPE_CORRUPT, 'bad_iv');
  const tag = decodeB64Strict(env.tag, 'tag');
  if (tag.length !== TAG_BYTES) throw new PolicyBackupError(ERR_CODES.ENVELOPE_CORRUPT, 'bad_tag');
  const ct = decodeB64Strict(env.ciphertext, 'ciphertext');
  if (ct.length === 0) throw new PolicyBackupError(ERR_CODES.ENVELOPE_CORRUPT, 'empty_ciphertext');
  return { iv, tag, ct };
}

/**
 * Seal Tier B entries (local DB/settings/cache state) into an AES-256-GCM envelope.
 * Only the key handle id is stored; the key bytes never enter the envelope.
 */
export function sealSnapshot(entries, key, opts = {}) {
  const keyBuf = assertKey(key);
  const o = opts && typeof opts === 'object' ? opts : {};
  const keyHandle = assertKeyHandle(o.keyHandle);
  if (!Number.isInteger(o.generation) || o.generation < 1) {
    throw new PolicyBackupError(ERR_CODES.ARG, 'generation_required');
  }
  const createdAt = o.createdAt === undefined ? new Date().toISOString() : o.createdAt;
  if (typeof createdAt !== 'string' || createdAt.length === 0 || createdAt.length > 64) {
    throw new PolicyBackupError(ERR_CODES.ARG, 'created_at_invalid');
  }
  if (!Array.isArray(entries) || entries.length === 0) {
    throw new PolicyBackupError(ERR_CODES.ARG, 'entries_required');
  }
  const recs = [];
  const seen = new Set();
  for (const e of entries) {
    if (!e || typeof e !== 'object' || Array.isArray(e)) {
      throw new PolicyBackupError(ERR_CODES.ARG, 'entry_object_required');
    }
    const rel = normalizeRelPath(e.path);
    if (rel === null) throw new PolicyBackupError(ERR_CODES.ARG, 'entry_path_invalid');
    if (seen.has(rel)) throw new PolicyBackupError(ERR_CODES.ARG, 'duplicate_entry_path');
    seen.add(rel);
    const buf = toBuffer(e.content);
    if (buf === null) throw new PolicyBackupError(ERR_CODES.ARG, 'entry_content_invalid');
    const cls = classifyForBackup({ path: rel, content: buf });
    if (cls.tier !== TIER.B) {
      throw new PolicyBackupError(ERR_CODES.TIER_REFUSED, `tier_b_refused:${cls.reason}`);
    }
    recs.push({ path: rel, buf });
  }
  recs.sort((a, b) => (a.path < b.path ? -1 : a.path > b.path ? 1 : 0));

  const manifest = recs.map((r) => ({ path: r.path, bytes: r.buf.length, sha256: sha256Hex(r.buf) }));
  const contentSha = sha256Hex(canonicalJson(manifest));
  const payload = {
    schema: PAYLOAD_SCHEMA,
    generation: o.generation,
    created_at: createdAt,
    content_sha256: contentSha,
    manifest,
    entries: recs.map((r) => ({ path: r.path, bytes_b64: r.buf.toString('base64') })),
  };
  const plaintext = Buffer.from(canonicalJson(payload), 'utf8');
  const iv = randomBytes(IV_BYTES);
  const cipher = createCipheriv(AES_ALG, keyBuf, iv, { authTagLength: TAG_BYTES });
  cipher.setAAD(envelopeAad({ generation: o.generation, created_at: createdAt, key_handle: keyHandle }));
  const ciphertext = Buffer.concat([cipher.update(plaintext), cipher.final()]);
  const tag = cipher.getAuthTag();
  return Object.freeze({
    schema: ENVELOPE_SCHEMA,
    generation: o.generation,
    created_at: createdAt,
    alg: AES_ALG,
    key_handle: keyHandle,
    iv: iv.toString('base64'),
    tag: tag.toString('base64'),
    ciphertext: ciphertext.toString('base64'),
  });
}

/**
 * Authenticate and open an envelope. A tampered tag/ciphertext/metadata fails the
 * GCM tag; a plaintext digest mismatch fails the sha256 check.
 */
export function openSnapshot(envelope, key) {
  const keyBuf = assertKey(key);
  const { iv, tag, ct } = validateEnvelopeShape(envelope);
  const decipher = createDecipheriv(AES_ALG, keyBuf, iv, { authTagLength: TAG_BYTES });
  decipher.setAAD(envelopeAad({
    generation: envelope.generation,
    created_at: envelope.created_at,
    key_handle: envelope.key_handle,
  }));
  decipher.setAuthTag(tag);
  let plaintext;
  try {
    plaintext = Buffer.concat([decipher.update(ct), decipher.final()]);
  } catch {
    throw new PolicyBackupError(ERR_CODES.ENVELOPE_AUTH, 'aead_tag_mismatch');
  }
  let payload;
  try {
    payload = JSON.parse(plaintext.toString('utf8'));
  } catch {
    throw new PolicyBackupError(ERR_CODES.ENVELOPE_CORRUPT, 'payload_parse_failed');
  }
  if (!payload || typeof payload !== 'object' || Array.isArray(payload) || payload.schema !== PAYLOAD_SCHEMA) {
    throw new PolicyBackupError(ERR_CODES.ENVELOPE_CORRUPT, 'payload_schema_mismatch');
  }
  if (payload.generation !== envelope.generation) {
    throw new PolicyBackupError(ERR_CODES.ENVELOPE_AUTH, 'generation_mismatch');
  }
  if (payload.created_at !== envelope.created_at) {
    throw new PolicyBackupError(ERR_CODES.ENVELOPE_AUTH, 'created_at_mismatch');
  }
  if (!Array.isArray(payload.entries)) {
    throw new PolicyBackupError(ERR_CODES.ENVELOPE_CORRUPT, 'payload_entries_missing');
  }
  const entries = [];
  for (const e of payload.entries) {
    if (!e || typeof e !== 'object' || Array.isArray(e)) {
      throw new PolicyBackupError(ERR_CODES.ENVELOPE_CORRUPT, 'payload_entry_invalid');
    }
    const rel = normalizeRelPath(e.path);
    if (rel === null) throw new PolicyBackupError(ERR_CODES.ENVELOPE_CORRUPT, 'payload_path_invalid');
    const content = decodeB64Strict(e.bytes_b64, 'entry');
    entries.push({ path: rel, content });
  }
  entries.sort((a, b) => (a.path < b.path ? -1 : a.path > b.path ? 1 : 0));
  const manifest = entries.map((e) => ({ path: e.path, bytes: e.content.length, sha256: sha256Hex(e.content) }));
  const contentSha = sha256Hex(canonicalJson(manifest));
  if (typeof payload.content_sha256 !== 'string' || contentSha !== payload.content_sha256) {
    throw new PolicyBackupError(ERR_CODES.SNAPSHOT_HASH, 'content_sha256_mismatch');
  }
  return Object.freeze({
    ok: true,
    schema: PAYLOAD_SCHEMA,
    generation: payload.generation,
    created_at: payload.created_at,
    content_sha256: contentSha,
    bytes: plaintext.length,
    entries: Object.freeze(entries.map((e) => Object.freeze({ path: e.path, content: Buffer.from(e.content) }))),
  });
}

// ───────────────────────────────────── Tier B generation store

function envelopeMeta(env) {
  return Object.freeze({
    generation: env.generation,
    created_at: env.created_at,
    key_handle: env.key_handle,
    bytes: Buffer.from(env.ciphertext, 'base64').length,
  });
}

/**
 * In-memory generation store for encrypted snapshots.
 * Rotation keeps at most maxGenerations (oldest dropped); restore verifies the
 * envelope; restoreToDir swaps a fully written temp directory into place and
 * rolls back to the previous directory on failure.
 */
export function createSnapshotStore(opts = {}) {
  const options = opts && typeof opts === 'object' ? opts : {};
  const key = assertKey(options.key);
  const keyHandle = assertKeyHandle(options.keyHandle);
  const maxGenerations = options.maxGenerations === undefined ? DEFAULT_MAX_GENERATIONS : options.maxGenerations;
  if (!Number.isInteger(maxGenerations) || maxGenerations < 1 || maxGenerations > 64) {
    throw new PolicyBackupError(ERR_CODES.ARG, 'bad_max_generations');
  }
  const trail = options.trail ?? null;
  const clock = typeof options.clock === 'function' ? options.clock : () => new Date().toISOString();

  const envelopes = [];
  let nextGeneration = 1;

  function copyEnvelope(env) {
    return Object.freeze({ ...env });
  }

  function save(entries) {
    const generation = nextGeneration;
    try {
      const createdAt = clock();
      if (typeof createdAt !== 'string' || createdAt.length === 0) {
        throw new PolicyBackupError(ERR_CODES.ARG, 'clock_must_return_string');
      }
      const envelope = sealSnapshot(entries, key, { keyHandle, generation, createdAt });
      envelopes.push(envelope);
      envelopes.sort((a, b) => a.generation - b.generation);
      nextGeneration = generation + 1;
      const dropped = [];
      while (envelopes.length > maxGenerations) dropped.push(envelopes.shift());
      if (trail) {
        trail.record('seal', 'allow', {
          tier: 'B', generation, key_handle: keyHandle,
          bytes: Buffer.from(envelope.ciphertext, 'base64').length,
        });
        for (const d of dropped) {
          trail.record('rotate', 'allow', {
            tier: 'B', generation: d.generation, key_handle: keyHandle, bytes: 0,
          });
        }
      }
      return envelopeMeta(envelope);
    } catch (e) {
      if (trail) {
        trail.record('seal', 'deny', {
          tier: 'B', generation, key_handle: keyHandle, bytes: 0, err: errCode(e),
        });
      }
      throw e;
    }
  }

  function restore(generation) {
    const gen = Number.isInteger(generation) ? generation : null;
    try {
      const env = envelopes.find((e) => e.generation === generation);
      if (!env) {
        throw new PolicyBackupError(ERR_CODES.SNAPSHOT_MISSING, `generation_missing:${gen === null ? 'bad' : gen}`);
      }
      const res = openSnapshot(env, key);
      if (trail) trail.record('restore', 'allow', {
        tier: 'B', generation, key_handle: keyHandle, bytes: res.bytes,
      });
      return res;
    } catch (e) {
      if (trail) trail.record('restore', 'deny', {
        tier: 'B', generation: gen, key_handle: keyHandle, bytes: 0, err: errCode(e),
      });
      throw e;
    }
  }

  function restoreToDir(generation, targetDir) {
    let tempDir = null;
    let rollbackDir = null;
    let target = null;
    let movedTarget = false;
    try {
      if (typeof targetDir !== 'string' || targetDir.length === 0 || targetDir.includes('\u0000')) {
        throw new PolicyBackupError(ERR_CODES.ARG, 'target_dir_required');
      }
      const res = restore(generation);
      target = path.resolve(targetDir);
      let existing = null;
      try { existing = fs.lstatSync(target); } catch { /* a new target */ }
      if (existing && !existing.isDirectory()) {
        throw new PolicyBackupError(ERR_CODES.ARG, 'target_not_a_directory'); // a symlink included
      }
      const parent = path.dirname(target);
      fs.mkdirSync(parent, { recursive: true });
      tempDir = `${target}.restore-${randomBytes(6).toString('hex')}`;
      fs.mkdirSync(tempDir, { recursive: false, mode: 0o700 });
      for (const entry of res.entries) {
        const dest = path.resolve(tempDir, entry.path);
        if (!dest.startsWith(tempDir + path.sep)) {
          throw new PolicyBackupError(ERR_CODES.ARG, 'restore_path_escape');
        }
        fs.mkdirSync(path.dirname(dest), { recursive: true, mode: 0o700 });
        fs.writeFileSync(dest, entry.content, { mode: 0o600 });
      }
      rollbackDir = `${target}.rollback-${randomBytes(6).toString('hex')}`;
      const hadTarget = fs.existsSync(target);
      if (hadTarget) {
        fs.renameSync(target, rollbackDir);
        movedTarget = true;
      }
      try {
        fs.renameSync(tempDir, target);
        tempDir = null;
      } catch (e) {
        if (movedTarget) {
          fs.renameSync(rollbackDir, target);
          movedTarget = false;
        }
        throw e;
      }
      if (movedTarget) {
        fs.rmSync(rollbackDir, { recursive: true, force: true });
        rollbackDir = null;
        movedTarget = false;
      }
      if (trail) trail.record('restore_atomic', 'allow', {
        tier: 'B', generation, key_handle: keyHandle, bytes: res.bytes,
      });
      return Object.freeze({
        ok: true,
        generation,
        target,
        files: Object.freeze(res.entries.map((e) => e.path)),
        bytes: res.bytes,
        sha256: res.content_sha256,
      });
    } catch (e) {
      try { if (tempDir) fs.rmSync(tempDir, { recursive: true, force: true }); } catch { /* cleanup */ }
      try {
        if (movedTarget && rollbackDir && target && fs.existsSync(rollbackDir) && !fs.existsSync(target)) {
          fs.renameSync(rollbackDir, target);
        }
      } catch { /* best-effort rollback restore */ }
      if (trail) trail.record('restore_atomic', 'deny', {
        tier: 'B', generation: Number.isInteger(generation) ? generation : null,
        key_handle: keyHandle, bytes: 0, err: errCode(e),
      });
      if (e instanceof PolicyBackupError) throw e;
      throw new PolicyBackupError(ERR_CODES.RESTORE_FAILED, 'atomic_restore_failed');
    }
  }

  function importEnvelope(envelope) {
    const gen = envelope && Number.isInteger(envelope.generation) ? envelope.generation : null;
    try {
      const res = openSnapshot(envelope, key);
      if (envelope.key_handle !== keyHandle) {
        throw new PolicyBackupError(ERR_CODES.KEY_HANDLE, 'key_handle_mismatch');
      }
      if (envelopes.some((e) => e.generation === envelope.generation)) {
        throw new PolicyBackupError(ERR_CODES.ARG, 'generation_already_present');
      }
      const frozen = Object.freeze({ ...envelope });
      envelopes.push(frozen);
      envelopes.sort((a, b) => a.generation - b.generation);
      while (envelopes.length > maxGenerations) envelopes.shift();
      if (envelope.generation >= nextGeneration) nextGeneration = envelope.generation + 1;
      if (trail) trail.record('import', 'allow', {
        tier: 'B', generation: envelope.generation, key_handle: keyHandle, bytes: res.bytes,
      });
      return envelopeMeta(frozen);
    } catch (e) {
      if (trail) trail.record('import', 'deny', {
        tier: 'B', generation: gen, key_handle: keyHandle, bytes: 0, err: errCode(e),
      });
      throw e;
    }
  }

  return Object.freeze({
    schema: SCHEMA,
    max_generations: maxGenerations,
    save,
    restore,
    restoreToDir,
    importEnvelope,
    envelope(generation) {
      const env = envelopes.find((e) => e.generation === generation);
      return env ? copyEnvelope(env) : null;
    },
    generations() {
      return Object.freeze(envelopes.map(envelopeMeta));
    },
    count() {
      return envelopes.length;
    },
  });
}

export default {
  SCHEMA,
  POLICY_SCHEMA,
  ENVELOPE_SCHEMA,
  PAYLOAD_SCHEMA,
  TIER_A_MANIFEST_SCHEMA,
  AUDIT_SCHEMA,
  POLICY_APP_REL,
  POLICY_TEMPLATE_PATH,
  POLICY_LOGICAL_PATH,
  ENVELOPE_FIELDS,
  AUDIT_FIELDS,
  ERR_CODES,
  PolicyBackupError,
  canonicalJson,
  sha256Hex,
  createAuditTrail,
  createPolicyDocument,
  serializePolicyDocument,
  parsePolicyText,
  authorizePolicyWrite,
  loadMountsPolicy,
  loadMountsPolicyWithFallback,
  minimalGuestTable,
  assertPolicyPathReadOnly,
  issueGuestTable,
  scanSecretReasons,
  classifyForBackup,
  exportTierA,
  toMountsTemplate,
  sealSnapshot,
  openSnapshot,
  createSnapshotStore,
};
