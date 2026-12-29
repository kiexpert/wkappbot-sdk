// test_policy_backup.mjs — Node 24 contract + adversarial tests for wk_policy_backup/1.
// Run: node test_policy_backup.mjs          -> JSON summary, exit 0 when fail === 0
//      node test_policy_backup.mjs --json   -> pretty JSON summary
//
// No external dependency: node:assert, node:fs, node:os, node:path, node:crypto
// plus the sibling vfs_mount.mjs / policy_backup.mjs reference modules.

import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { createCipheriv, randomBytes, randomUUID } from 'node:crypto';
import { createMountTable, defaultMountSpecs } from './vfs_mount.mjs';
import {
  SCHEMA,
  POLICY_SCHEMA,
  ENVELOPE_SCHEMA,
  PAYLOAD_SCHEMA,
  TIER_A_MANIFEST_SCHEMA,
  AUDIT_SCHEMA,
  POLICY_APP_REL,
  POLICY_TEMPLATE_PATH,
  POLICY_LOGICAL_PATH,
  POLICY_FIELDS,
  MOUNT_SPEC_FIELDS,
  ENVELOPE_FIELDS,
  AUDIT_FIELDS,
  DEFAULT_MAX_GENERATIONS,
  AES_ALG,
  TIER,
  TIER_A_EXTS,
  TIER_B_EXTS,
  BLOCK_EXTS,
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
} from './policy_backup.mjs';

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
  checkIt(got instanceof PolicyBackupError && got.code === code, name);
}

function allowed(res, name) {
  checkIt(res && res.ok === true && res.decision === 'allow' && res.err === null, name);
}

function denied(res, code, name) {
  checkIt(res && res.ok === false && res.decision === 'deny' && res.err && res.err.code === code, name);
}

// ───────────────────────────────────── shared fixtures (runtime-only values)

const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'wk-pb-'));
process.on('exit', () => {
  try { fs.rmSync(tmpRoot, { recursive: true, force: true }); } catch { /* cleanup */ }
});

const appHome = path.join(tmpRoot, 'app', 'files');
fs.mkdirSync(path.join(appHome, 'policy'), { recursive: true });

const baseMounts = defaultMountSpecs({ home: appHome, netDomains: ['api.example.com'] });
const ownerDoc = createPolicyDocument(baseMounts, { home: appHome, revision: 3 });
const ownerText = serializePolicyDocument(ownerDoc);
const ownerSha = sha256Hex(ownerText);
const policyFileHost = path.join(appHome, 'policy', 'mounts.json');
fs.writeFileSync(policyFileHost, ownerText, 'utf8');

const roMounts = baseMounts.map((m) => (m.path === '/home' ? { ...m, perms: 'rl', ro: true } : m));
const roDoc = createPolicyDocument(roMounts, { home: appHome, revision: 2 });
const roText = serializePolicyDocument(roDoc);
const roPolicy = loadMountsPolicy(
  { text: roText, expectedSha256: sha256Hex(roText), writer: 'owner' },
  { home: appHome },
);

const opsText = serializePolicyDocument(createPolicyDocument([
  { path: '/x', root: null, perms: 'rw', caps: ['fs.home'], ops: ['read'] },
]));
const opsPolicy = loadMountsPolicy({ text: opsText, expectedSha256: sha256Hex(opsText) }, {});

function rehash(obj) {
  const text = canonicalJson(obj);
  return { text, expectedSha256: sha256Hex(text) };
}

const guestValidSpecs = [
  { path: '/home', perms: 'rl', caps: ['fs.home'] },
  { path: '/bin', perms: 'rx', caps: ['exec.bin'] },
  { path: '/vault', perms: 'i', ops: ['inject'], inject_only: true, caps: ['vault.inject'] },
  { path: '/bus/timer', perms: 'r', caps: ['bus.timer'] },
  { path: '/bus/trace', perms: 'r', caps: ['bus.trace'] },
];

const secretMarker = ['plain', randomUUID()].join('-');
const auditKey = randomBytes(32);
const keyHex = auditKey.toString('hex');
const keyB64 = auditKey.toString('base64');

// ───────────────────────────────────── 0. schema and constants

checkIt(SCHEMA === 'wk_policy_backup/1', '0.1 SCHEMA');
checkIt(POLICY_SCHEMA === 'wk_mounts_policy/1', '0.2 POLICY_SCHEMA');
checkIt(ENVELOPE_SCHEMA === 'wk_backup_envelope/1', '0.3 ENVELOPE_SCHEMA');
checkIt(PAYLOAD_SCHEMA === 'wk_backup_payload/1', '0.4 PAYLOAD_SCHEMA');
checkIt(TIER_A_MANIFEST_SCHEMA === 'wk_backup_tier_a/1', '0.5 TIER_A_MANIFEST_SCHEMA');
checkIt(AUDIT_SCHEMA === 'wk_policy_backup.audit/1', '0.6 AUDIT_SCHEMA');
checkIt(POLICY_APP_REL === 'files/policy/mounts.json', '0.7 policy path contract');
checkIt(POLICY_LOGICAL_PATH === '/home/policy/mounts.json', '0.8 logical policy path');
checkIt(POLICY_TEMPLATE_PATH === 'files/policy/mounts.template.json', '0.9 template path');
eq(POLICY_FIELDS, ['schema', 'revision', 'mounts'], '0.10 POLICY_FIELDS');
checkIt(MOUNT_SPEC_FIELDS.includes('perms') && MOUNT_SPEC_FIELDS.includes('root') && MOUNT_SPEC_FIELDS.includes('caps'), '0.11 MOUNT_SPEC_FIELDS');
eq(ENVELOPE_FIELDS, ['schema', 'generation', 'created_at', 'alg', 'key_handle', 'iv', 'tag', 'ciphertext'], '0.12 ENVELOPE_FIELDS (8, no key field)');
eq(AUDIT_FIELDS, ['seq', 'op', 'decision', 'tier', 'generation', 'key_handle', 'bytes', 'err'], '0.13 AUDIT_FIELDS (8, no value field)');
checkIt(DEFAULT_MAX_GENERATIONS >= 1 && Number.isInteger(DEFAULT_MAX_GENERATIONS), '0.14 DEFAULT_MAX_GENERATIONS');
checkIt(AES_ALG === 'AES-256-GCM', '0.15 AES_ALG');
eq(TIER, { A: 'A', B: 'B', BLOCK: 'block' }, '0.16 TIER constants');
checkIt(ERR_CODES.POLICY_HASH === 'ERR_PB_POLICY_HASH' && ERR_CODES.ENVELOPE_AUTH === 'ERR_PB_ENVELOPE_AUTH', '0.17 ERR_CODES stable');
checkIt(TIER_A_EXTS.includes('.md') && TIER_B_EXTS.includes('.db') && BLOCK_EXTS.includes('.key'), '0.18 classifier extension tables');
eq(canonicalJson({ b: 1, a: [2, { z: 1, y: 2 }] }), '{"a":[2,{"y":2,"z":1}],"b":1}', '0.19 canonicalJson deterministic');
checkIt(sha256Hex('abc') === 'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad', '0.20 sha256 known vector');
checkIt(sha256Hex('') === 'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855', '0.21 sha256 empty vector');
eq(scanSecretReasons('clean ordinary documentation text'), [], '0.22 clean text has no secret reason');

// ───────────────────────────────────── 1. policy document

checkIt(ownerDoc.schema === POLICY_SCHEMA, '1.1 owner doc schema');
eq(ownerDoc.revision, 3, '1.2 owner doc revision');
checkIt(Array.isArray(ownerDoc.mounts) && ownerDoc.mounts.length === 11, '1.3 owner doc has 11 mounts');
checkIt(ownerSha.length === 64 && /^[0-9a-f]{64}$/.test(ownerSha), '1.4 policy sha256 is 64 hex');

{
  const reversed = baseMounts.map((m) => Object.fromEntries(Object.entries(m).reverse()));
  const doc2 = createPolicyDocument(reversed, { home: appHome, revision: 3 });
  eq(serializePolicyDocument(doc2), ownerText, '1.5 canonical serialization independent of key order');
}

throwsCode(() => createPolicyDocument('nope'), ERR_CODES.POLICY_SCHEMA, '1.6 non-array mounts rejected');
throwsCode(() => createPolicyDocument(baseMounts, { revision: 0 }), ERR_CODES.POLICY_SCHEMA, '1.7 revision 0 rejected');
throwsCode(() => createPolicyDocument(baseMounts, { revision: 'x' }), ERR_CODES.POLICY_SCHEMA, '1.8 string revision rejected');
throwsCode(() => createPolicyDocument([{ path: '/x', perms: 'r' }, { path: '/x', perms: 'r' }]), ERR_CODES.POLICY_SCHEMA, '1.9 duplicate mount path rejected');
throwsCode(() => createPolicyDocument([{ path: '/x', perms: 'r', extra: 1 }]), ERR_CODES.POLICY_SCHEMA, '1.10 unknown mount field rejected');
throwsCode(() => serializePolicyDocument({ schema: 'other' }), ERR_CODES.POLICY_SCHEMA, '1.11 serialize non-document rejected');

// ───────────────────────────────────── 2. policy load contract (path, writer, sha256, schema)

const ownerPolicy = loadMountsPolicy(
  { text: ownerText, expectedSha256: ownerSha, path: POLICY_APP_REL, writer: 'core' },
  { home: appHome },
);

checkIt(ownerPolicy.ok === true, '2.1 owner policy loads');
checkIt(ownerPolicy.sha256 === ownerSha, '2.2 loaded sha256 matches');
eq(ownerPolicy.revision, 3, '2.3 loaded revision');
checkIt(ownerPolicy.table.entries.length === 11, '2.4 source mount table has 11 entries');
eq(ownerPolicy.table.entry('/home').perms, 'rwl', '2.5 source /home rwl (owner write allowed in source)');
checkIt(ownerPolicy.home === path.resolve(appHome), '2.6 loaded policy carries home');

// path contract
throwsCode(() => loadMountsPolicy({ text: ownerText, expectedSha256: ownerSha, path: 'files/policy/mounts.json.tmp' }, { home: appHome }), ERR_CODES.POLICY_PATH, '2.7 path .tmp rejected');
throwsCode(() => loadMountsPolicy({ text: ownerText, expectedSha256: ownerSha, path: '/files/policy/mounts.json' }, { home: appHome }), ERR_CODES.POLICY_PATH, '2.8 absolute path rejected');
throwsCode(() => loadMountsPolicy({ text: ownerText, expectedSha256: ownerSha, path: 'files/policy/../policy/mounts.json' }, { home: appHome }), ERR_CODES.POLICY_PATH, '2.9 traversal path rejected');
throwsCode(() => loadMountsPolicy({ text: ownerText, expectedSha256: ownerSha, path: 'policy/mounts.json' }, { home: appHome }), ERR_CODES.POLICY_PATH, '2.10 short path rejected');

// writer contract
checkIt(authorizePolicyWrite('core') === true && authorizePolicyWrite('owner') === true, '2.11 core/owner may write policy');
throwsCode(() => authorizePolicyWrite('guest'), ERR_CODES.POLICY_WRITER, '2.12 guest writer refused');
throwsCode(() => authorizePolicyWrite('admin'), ERR_CODES.POLICY_WRITER, '2.13 unknown writer refused');
throwsCode(() => authorizePolicyWrite(123), ERR_CODES.POLICY_WRITER, '2.14 non-string writer refused');
throwsCode(() => loadMountsPolicy({ text: ownerText, expectedSha256: ownerSha, writer: 'guest' }, { home: appHome }), ERR_CODES.POLICY_WRITER, '2.15 load with guest writer refused');

// sha256 contract
throwsCode(() => loadMountsPolicy({ text: ownerText }, { home: appHome }), ERR_CODES.POLICY_HASH, '2.16 missing sha256 refused (fail-closed)');
throwsCode(() => loadMountsPolicy({ text: ownerText, expectedSha256: 'abc' }, { home: appHome }), ERR_CODES.POLICY_HASH, '2.17 short sha256 refused');
throwsCode(() => loadMountsPolicy({ text: ownerText, expectedSha256: 'z'.repeat(64) }, { home: appHome }), ERR_CODES.POLICY_HASH, '2.18 non-hex sha256 refused');
throwsCode(() => loadMountsPolicy({ text: ownerText, expectedSha256: (ownerSha[0] === '0' ? '1' : '0') + ownerSha.slice(1) }, { home: appHome }), ERR_CODES.POLICY_HASH, '2.19 sha256 mismatch refused');
checkIt(loadMountsPolicy({ text: ownerText, expectedSha256: ownerSha.toUpperCase() }, { home: appHome }).ok === true, '2.20 uppercase sha256 accepted');
{
  const tamperedText = ownerText.replace('"revision":3', '"revision":4');
  checkIt(tamperedText !== ownerText, '2.21 tamper text differs');
  throwsCode(() => loadMountsPolicy({ text: tamperedText, expectedSha256: ownerSha }, { home: appHome }), ERR_CODES.POLICY_HASH, '2.22 tampered policy text refused by sha256');
  const elevated = JSON.stringify({ ...JSON.parse(ownerText), revision: 4 });
  throwsCode(() => loadMountsPolicy({ text: elevated, expectedSha256: ownerSha }, { home: appHome }), ERR_CODES.POLICY_HASH, '2.23 re-serialized tamper refused');
}

// parse / schema contract (with matching sha so each error path is reached)
{
  const rawObj = JSON.parse(ownerText);
  throwsCode(() => loadMountsPolicy({ text: '{not json', expectedSha256: sha256Hex('{not json') }, { home: appHome }), ERR_CODES.POLICY_PARSE, '2.24 invalid json refused');
  throwsCode(() => loadMountsPolicy({ text: '', expectedSha256: sha256Hex('') }, { home: appHome }), ERR_CODES.POLICY_PARSE, '2.25 empty text refused');
  throwsCode(() => loadMountsPolicy({ text: 42, expectedSha256: ownerSha }, { home: appHome }), ERR_CODES.POLICY_PARSE, '2.26 non-string text refused');
  throwsCode(() => parsePolicyText('[1,2]'), ERR_CODES.POLICY_SCHEMA, '2.27 array root refused');

  const wrongSchema = rehash({ ...rawObj, schema: 'wrong/1' });
  throwsCode(() => loadMountsPolicy(wrongSchema, { home: appHome }), ERR_CODES.POLICY_SCHEMA, '2.28 wrong schema refused');

  const extraTop = rehash({ ...rawObj, extra: 1 });
  throwsCode(() => loadMountsPolicy(extraTop, { home: appHome }), ERR_CODES.POLICY_SCHEMA, '2.29 unknown top-level field refused');

  const badRevision = rehash({ ...rawObj, revision: 0 });
  throwsCode(() => loadMountsPolicy(badRevision, { home: appHome }), ERR_CODES.POLICY_SCHEMA, '2.30 revision 0 refused');

  const noMounts = rehash({ ...rawObj, mounts: 'nope' });
  throwsCode(() => loadMountsPolicy(noMounts, { home: appHome }), ERR_CODES.POLICY_SCHEMA, '2.31 mounts non-array refused');

  const badMountField = rehash({ ...rawObj, mounts: [{ ...rawObj.mounts[0], extra: true }, ...rawObj.mounts.slice(1)] });
  throwsCode(() => loadMountsPolicy(badMountField, { home: appHome }), ERR_CODES.POLICY_SCHEMA, '2.32 unknown mount field refused');

  const badMounts = rehash({ ...rawObj, mounts: [{ path: '/y', perms: 'q' }] });
  throwsCode(() => loadMountsPolicy(badMounts, { home: appHome }), ERR_CODES.POLICY_SCHEMA, '2.33 invalid mount perm refused');

  const tooBig = 'x'.repeat(1024 * 1024 + 1);
  throwsCode(() => loadMountsPolicy({ text: tooBig, expectedSha256: sha256Hex(tooBig) }, { home: appHome }), ERR_CODES.POLICY_PARSE, '2.34 oversized policy refused');
}

// ───────────────────────────────────── 3. guest attenuation (monotonic)

const guestPolicy = issueGuestTable(ownerPolicy, guestValidSpecs, { home: appHome });

checkIt(guestPolicy.ok === true, '3.1 valid guest subset issued');
checkIt(guestPolicy.table.entries.length === 5, '3.2 guest table has 5 mounts');
eq(guestPolicy.table.entry('/home').perms, 'rl', '3.3 guest /home rl');
checkIt(guestPolicy.sha256 === ownerSha, '3.4 guest result carries source sha256');

// wider permission than source (source /home rl+ro) -> perm_expansion
throwsCode(() => issueGuestTable(roPolicy, [{ path: '/home', perms: 'rwl', caps: ['fs.home'] }], { home: appHome }), ERR_CODES.POLICY_ATTENUATE, '3.5 guest perm expansion refused');
// new mount not in source -> mount_not_covered
throwsCode(() => issueGuestTable(ownerPolicy, [{ path: '/data', perms: 'r' }], { home: appHome }), ERR_CODES.POLICY_ATTENUATE, '3.6 new mount refused');
// cap beyond parent
throwsCode(() => issueGuestTable(ownerPolicy, [{ path: '/home', perms: 'rl', caps: ['fs.home', 'vault.inject'] }], { home: appHome }), ERR_CODES.POLICY_ATTENUATE, '3.7 cap expansion refused');
// caps omitted on a capped parent -> unrestricted caps = expansion
throwsCode(() => issueGuestTable(ownerPolicy, [{ path: '/home', perms: 'rl' }], { home: appHome }), ERR_CODES.POLICY_ATTENUATE, '3.8 omitted caps refused');
// perms beyond /bin rx+ro
throwsCode(() => issueGuestTable(ownerPolicy, [{ path: '/bin', perms: 'rwx', caps: ['exec.bin'] }], { home: appHome }), ERR_CODES.POLICY_ATTENUATE, '3.9 /bin write expansion refused');
// inject_only relaxed
throwsCode(() => issueGuestTable(ownerPolicy, [{ path: '/vault', perms: 'i', inject_only: false, caps: ['vault.inject'] }], { home: appHome }), ERR_CODES.POLICY_ATTENUATE, '3.10 inject_only relaxation refused');
throwsCode(() => issueGuestTable(ownerPolicy, [{ path: '/vault', perms: 'ri', ops: ['inject'], inject_only: true, caps: ['vault.inject'] }], { home: appHome }), ERR_CODES.POLICY_ATTENUATE, '3.11 inject_only extra perm refused');
// root outside parent root
throwsCode(() => issueGuestTable(ownerPolicy, [{ path: '/home', perms: 'r', root: path.join(tmpRoot, 'elsewhere'), caps: ['fs.home'] }], { home: appHome }), ERR_CODES.POLICY_ATTENUATE, '3.12 root expansion refused');
// domain expansion on /net
throwsCode(() => issueGuestTable(ownerPolicy, [{ path: '/net', perms: 'x', ops: ['exec'], opt_in: true, caps: ['http.fetch'], domains: ['evil.example.org'] }], { home: appHome }), ERR_CODES.POLICY_ATTENUATE, '3.13 domain expansion refused');
// opt-in relaxation
throwsCode(() => issueGuestTable(ownerPolicy, [{ path: '/net', perms: 'x', ops: ['exec'], caps: ['http.fetch'], domains: ['api.example.com'] }], { home: appHome }), ERR_CODES.POLICY_ATTENUATE, '3.14 opt-in relaxation refused');
// op expansion via parent ops allowlist
throwsCode(() => issueGuestTable(opsPolicy, [{ path: '/x', perms: 'rw', caps: ['fs.home'] }], {}), ERR_CODES.POLICY_ATTENUATE, '3.15 op expansion refused');
// invalid guest spec shapes
throwsCode(() => issueGuestTable(ownerPolicy, [{ path: '/home', perms: 'rl', caps: ['fs.home'] }, null], { home: appHome }), ERR_CODES.POLICY_ATTENUATE, '3.16 null guest spec refused');
throwsCode(() => issueGuestTable(ownerPolicy, 'nope', { home: appHome }), ERR_CODES.ARG, '3.17 non-array guest specs refused');
throwsCode(() => issueGuestTable(null, guestValidSpecs, { home: appHome }), ERR_CODES.POLICY_SCHEMA, '3.18 unloaded policy refused');
// valid narrow ops subset still works
checkIt(issueGuestTable(opsPolicy, [{ path: '/x', perms: 'r', caps: ['fs.home'], ops: ['read'] }], {}).ok === true, '3.19 narrower ops subset accepted');

// ───────────────────────────────────── 4. guest mounts.json write protection

allowed(guestPolicy.table.check('read', POLICY_LOGICAL_PATH, { cap: 'fs.home' }), '4.1 guest read policy path allowed (ro)');
denied(guestPolicy.table.check('write', POLICY_LOGICAL_PATH, { cap: 'fs.home' }), 'ERR_VFS_PERM', '4.2 guest write policy path denied');
checkIt(guestPolicy.table.resolve(POLICY_LOGICAL_PATH).ok === true, '4.3 guest policy path resolves under ro /home');

const hiddenGuest = issueGuestTable(ownerPolicy, [
  { path: '/bin', perms: 'rx', caps: ['exec.bin'] },
  { path: '/vault', perms: 'i', ops: ['inject'], inject_only: true, caps: ['vault.inject'] },
], { home: appHome });
denied(hiddenGuest.table.check('read', POLICY_LOGICAL_PATH, { cap: 'fs.home' }), 'ERR_VFS_NOT_MOUNTED', '4.4 hidden policy path default-deny');
denied(hiddenGuest.table.resolve(POLICY_LOGICAL_PATH), 'ERR_VFS_NOT_MOUNTED', '4.5 hidden policy path not mounted');

throwsCode(() => issueGuestTable(ownerPolicy, [{ path: '/home', perms: 'rwl', caps: ['fs.home'] }], { home: appHome }), ERR_CODES.POLICY_GUEST_WRITE, '4.6 guest /home rwl refused (policy writable)');
throwsCode(() => issueGuestTable(ownerPolicy, [{ path: '/home/policy', perms: 'rw', caps: ['fs.home'] }], { home: appHome }), ERR_CODES.POLICY_GUEST_WRITE, '4.7 guest subclass mount /home/policy rw refused');
checkIt(assertPolicyPathReadOnly(guestPolicy.table, { home: appHome }) === true, '4.8 guest ro table passes policy read-only guard');

{
  const rwlTable = ownerPolicy.table;
  throwsCode(() => assertPolicyPathReadOnly(rwlTable, { home: appHome }), ERR_CODES.POLICY_GUEST_WRITE, '4.9 writable policy path table rejected');
  throwsCode(() => assertPolicyPathReadOnly({}, { home: appHome }), ERR_CODES.ARG, '4.10 non-table rejected');
}

// ───────────────────────────────────── 5. fail-closed fallback

{
  const trailFallback = createAuditTrail();
  const fallback = loadMountsPolicyWithFallback({ text: ownerText, expectedSha256: '0'.repeat(64) }, { home: appHome, trail: trailFallback });
  checkIt(fallback.ok === false && fallback.fallback === true, '5.1 hash failure returns minimal fallback');
  checkIt(fallback.reason === ERR_CODES.POLICY_HASH, '5.2 fallback reason is hash code');
  checkIt(fallback.sha256 === null, '5.3 fallback has no policy digest');
  checkIt(fallback.table.entries.length === 1 && fallback.table.entries[0].path === '/vault', '5.4 fallback only /vault');
  denied(fallback.table.check('read', '/home/policy/mounts.json', { cap: 'fs.home' }), 'ERR_VFS_NOT_MOUNTED', '5.5 fallback denies /home read');
  denied(fallback.table.check('write', '/home/policy/mounts.json', { cap: 'fs.home' }), 'ERR_VFS_NOT_MOUNTED', '5.6 fallback denies /home write');
  denied(fallback.table.check('read', '/vault/token', { cap: 'vault.inject' }), 'ERR_VFS_VAULT', '5.7 fallback /vault remains inject-only');
  checkIt(trailFallback.entries().some((e) => e.op === 'policy_load' && e.decision === 'deny' && e.err === ERR_CODES.POLICY_HASH), '5.8 fallback path audits load deny');
  checkIt(trailFallback.entries().some((e) => e.op === 'policy_fallback' && e.decision === 'allow' && e.err === ERR_CODES.POLICY_HASH), '5.9 fallback path audits fallback decision');

  const good = loadMountsPolicyWithFallback({ text: ownerText, expectedSha256: ownerSha }, { home: appHome });
  checkIt(good.ok === true && good.sha256 === ownerSha, '5.10 valid policy passes through fallback loader');

  const min = minimalGuestTable({ reason: ERR_CODES.POLICY_PARSE });
  checkIt(min.ok === false && min.fallback === true && min.table.entries.length === 1, '5.11 minimalGuestTable shape');
  checkIt(min.table.entry('/vault').inject_only === true, '5.12 minimal /vault inject_only');
}

// ───────────────────────────────────── 6. classifier (Tier A / B / block)

eq(classifyForBackup('SPEC.md'), { tier: 'A', reason: 'spec_or_skill_doc' }, '6.1 SPEC.md -> A');
eq(classifyForBackup({ path: 'skills/alpha/SKILL.md', content: '# Skill\nNotes\n' }), { tier: 'A', reason: 'spec_or_skill_doc' }, '6.2 skill doc -> A');
eq(classifyForBackup({ path: 'docs/guide.txt', content: 'plain guide' }), { tier: 'A', reason: 'spec_or_skill_doc' }, '6.3 txt doc -> A');
eq(classifyForBackup({ path: 'files/policy/mounts.template.json', content: '{"schema":"wk_mounts_policy/1"}' }), { tier: 'A', reason: 'policy_template' }, '6.4 mount template -> A');
eq(classifyForBackup({ path: 'policy-templates/p.json', content: '{}' }), { tier: 'A', reason: 'policy_template' }, '6.5 policy-templates json -> A');

eq(classifyForBackup({ path: 'data/app.db', content: Buffer.from([1, 0, 2]) }).tier, 'B', '6.6 .db -> B');
eq(classifyForBackup('databases/x.sqlite3').tier, 'B', '6.7 sqlite -> B');
eq(classifyForBackup({ path: 'files/policy/mounts.json', content: ownerText }).tier, 'B', '6.8 live mounts.json -> B (never A)');
eq(classifyForBackup({ path: 'files/settings.json', content: '{}' }).tier, 'B', '6.9 settings.json -> B');
eq(classifyForBackup('state/app.local.json').tier, 'B', '6.10 *.local.json -> B');
eq(classifyForBackup('cache/blob.dat').tier, 'B', '6.11 cache segment -> B');
eq(classifyForBackup('logs/run.log').tier, 'B', '6.12 log -> B');
eq(classifyForBackup('shared_prefs/prefs.xml').tier, 'B', '6.13 shared_prefs -> B');

const blockCases = [
  ['env', { path: '.env', content: 'A=1' }, 'env_file'],
  ['env.local', { path: 'config/.env.local', content: 'A=1' }, 'env_file'],
  ['key ext', { path: 'keys/server.key', content: 'x' }, 'forbidden_ext:.key'],
  ['pem ext', { path: 'certs/a.pem', content: 'x' }, 'forbidden_ext:.pem'],
  ['keystore', { path: 'android/app.keystore', content: 'x' }, 'forbidden_ext:.keystore'],
  ['jks', { path: 'a.jks', content: 'x' }, 'forbidden_ext:.jks'],
  ['id_rsa', { path: 'keys/id_rsa' }, 'secret_file'],
  ['id_ed25519', { path: 'backup/id_ed25519' }, 'secret_file'],
  ['git dir', { path: '.git/config' }, 'forbidden_dir'],
  ['ssh dir', { path: '.ssh/known' }, 'forbidden_dir'],
  ['m4a', { path: 'rec/a.m4a' }, 'forbidden_ext:.m4a'],
  ['wav', { path: 'rec/b.wav' }, 'forbidden_ext:.wav'],
  ['opus', { path: 'rec/c.opus' }, 'forbidden_ext:.opus'],
  ['pcm', { path: 'rec/d.pcm' }, 'forbidden_ext:.pcm'],
  ['amr', { path: 'rec/e.amr' }, 'forbidden_ext:.amr'],
  ['mp3', { path: 'rec/f.mp3' }, 'forbidden_ext:.mp3'],
  ['wasm', { path: 'bin/app.wasm' }, 'forbidden_ext:.wasm'],
  ['unknown ext', { path: 'notes.xyz', content: 'x' }, 'unclassified_fail_closed'],
  ['abs path', { path: '/absolute/SPEC.md', content: 'x' }, 'invalid_path'],
  ['dotdot', { path: '../escape.md', content: 'x' }, 'invalid_path'],
  ['backslash', { path: 'dir\\file.md', content: 'x' }, 'invalid_path'],
  ['empty path', { path: '', content: 'x' }, 'invalid_path'],
];
for (const [label, input, reason] of blockCases) {
  const c = classifyForBackup(input);
  checkIt(c.tier === 'block' && c.reason === reason, `6.14 block: ${label}`);
}
checkIt(classifyForBackup(null).tier === 'block', '6.15 null input -> block');
checkIt(classifyForBackup(42).tier === 'block', '6.16 number input -> block');
checkIt(classifyForBackup({ path: 'docs/a.md', content: 7 }).tier === 'block', '6.17 bad content type -> block');

// content-based blocks (all samples built at runtime, never literal secrets)
const personalUsers = '/' + 'Users' + '/someone/private';
const personalHome = '/' + 'home' + '/someone/notes';
const pemFake = '-----BEGIN ' + 'RSA PRIVATE ' + 'KEY-----';
const ghFake = 'gh' + 'p_' + 'A'.repeat(36);
const cloudFake = 'AKIA' + 'B'.repeat(16);
const apiFake = 'sk-' + 'C'.repeat(24);
const credFake = ['api', 'key'].join('_') + '=' + randomUUID();
const bearerFake = 'Bearer ' + 'D'.repeat(30);
const rrnFake = '900101' + '-' + '1234567';
const contentCases = [
  ['personal users path', personalUsers, 'personal_path'],
  ['personal home path', personalHome, 'personal_path'],
  ['private key block', pemFake, 'private_key_block'],
  ['gh token', ghFake, 'gh_token'],
  ['cloud key', cloudFake, 'cloud_access_key'],
  ['api token', apiFake, 'api_token'],
  ['credential assignment', credFake, 'credential_assignment'],
  ['bearer token', bearerFake, 'bearer_token'],
  ['resident id shape', rrnFake, 'resident_id_like'],
];
for (const [label, text, reason] of contentCases) {
  checkIt(scanSecretReasons(text).includes(reason), `6.18 scan reason: ${label}`);
  const c = classifyForBackup({ path: 'docs/note.md', content: text });
  checkIt(c.tier === 'block' && c.reason === `content_secret:${reason}`, `6.19 block md with ${label}`);
}
checkIt(classifyForBackup({ path: 'docs/bin.md', content: Buffer.from([65, 0, 66]) }).reason === 'binary_content', '6.20 NUL binary in md -> block');
checkIt(classifyForBackup({ path: 'docs/note.md', content: 'A '.repeat(1000) }).tier === 'A', '6.21 clean long md -> A');

{
  const localRootTemplate = '{"' + 'root' + '":"/' + 'tmp/local-place"}';
  const c = classifyForBackup({ path: 'files/policy/mounts.template.json', content: localRootTemplate });
  checkIt(c.tier === 'block' && c.reason === 'local_root_in_template', '6.22 template with local root -> block');
}
{
  let allBlock = true;
  for (const ext of BLOCK_EXTS) {
    if (classifyForBackup({ path: `guard/x${ext}`, content: 'text' }).tier !== 'block') allBlock = false;
  }
  checkIt(allBlock, '6.23 every BLOCK_EXTS entry blocked');
  let allA = true;
  for (const ext of TIER_A_EXTS) {
    if (classifyForBackup({ path: `doc/x${ext}`, content: 'clean' }).tier !== 'A') allA = false;
  }
  checkIt(allA, '6.24 every TIER_A_EXTS entry allowed as A');
  let allB = true;
  for (const ext of TIER_B_EXTS) {
    if (classifyForBackup({ path: `data/x${ext}`, content: 'state' }).tier !== 'B') allB = false;
  }
  checkIt(allB, '6.25 every TIER_B_EXTS entry classified B');
}

// ───────────────────────────────────── 7. Tier A export (fail-closed)

const template = toMountsTemplate(ownerPolicy);
checkIt(template.ok === true && template.path === POLICY_TEMPLATE_PATH, '7.1 template path');
checkIt(template.content.includes('"root"') === false, '7.2 template strips host root');
checkIt(template.content.includes(appHome) === false, '7.3 template contains no local home path');
checkIt(template.sha256 === sha256Hex(template.content), '7.4 template sha256 matches');
checkIt(classifyForBackup({ path: template.path, content: template.content }).tier === 'A', '7.5 template classifies A');
{
  const loadedTemplate = loadMountsPolicy({ text: template.content, expectedSha256: template.sha256 }, {});
  checkIt(loadedTemplate.ok === true && loadedTemplate.table.entries.length === 11, '7.6 template is loadable as policy document');
}

{
  const trailExport = createAuditTrail();
  const specDoc = '# wk_vfs_mount follow-up\nPolicy template documentation.\n';
  const res = exportTierA([
    { path: 'specs/SPEC.md', content: specDoc },
    { path: template.path, content: template.content },
  ], { trail: trailExport });
  checkIt(res.ok === true && res.tier === 'A' && res.schema === TIER_A_MANIFEST_SCHEMA, '7.7 Tier A export ok');
  eq(res.files.map((f) => f.path), ['files/policy/mounts.template.json', 'specs/SPEC.md'], '7.8 export files sorted');
  eq(res.manifest.files.length, 2, '7.9 manifest has 2 files');
  checkIt(res.manifest_sha256.length === 64 && res.manifest_sha256 === sha256Hex(canonicalJson(res.manifest)), '7.10 manifest sha256');
  checkIt(res.files.every((f) => f.sha256 === sha256Hex(f.content) && f.bytes === Buffer.byteLength(f.content, 'utf8')), '7.11 per-file sha/bytes');
  eq(res.bytes, Buffer.byteLength(specDoc) + template.bytes, '7.12 total bytes');
  checkIt(trailExport.entries().some((e) => e.op === 'export' && e.decision === 'allow' && e.tier === 'A'), '7.13 export audited allow');
}

function exportRefused(input, name) {
  throwsCode(() => exportTierA(input), ERR_CODES.EXPORT_REFUSED, name);
}
exportRefused([{ path: 'keys/app.key', content: 'x' }], '7.14 export refuses .key');
exportRefused([{ path: 'data/state.db', content: 'SQL' }], '7.15 export refuses .db (Tier B only)');
exportRefused([{ path: '.env', content: 'A=1' }], '7.16 export refuses .env');
exportRefused([{ path: 'files/policy/mounts.json', content: ownerText }], '7.17 export refuses live mounts.json');
exportRefused([{ path: 'docs/note.md', content: personalUsers }], '7.18 export refuses personal path content');
exportRefused([{ path: 'docs/note.md', content: pemFake }], '7.19 export refuses private key content');
exportRefused([{ path: 'docs/note.md', content: credFake }], '7.20 export refuses credential content');
exportRefused([{ path: 'rec/call.m4a', content: 'RIFF' }], '7.21 export refuses raw audio');
exportRefused([{ path: 'notes.xyz', content: 'x' }], '7.22 export refuses unknown extension');
exportRefused([{ path: 'docs/empty.md', content: '' }], '7.23 export refuses empty content');
exportRefused([{ path: '../escape.md', content: 'x' }], '7.24 export refuses path escape');
exportRefused([
  { path: 'docs/ok.md', content: '# fine\n' },
  { path: 'keys/leak.key', content: 'x' },
], '7.25 mixed export refused as a whole');
throwsCode(() => exportTierA('nope'), ERR_CODES.ARG, '7.26 non-array export refused');
throwsCode(() => exportTierA([]), ERR_CODES.ARG, '7.27 empty export refused');
throwsCode(() => exportTierA([{ path: 'docs/a.md', content: '# a' }, { path: 'docs/a.md', content: '# b' }]), ERR_CODES.ARG, '7.28 duplicate path refused');
throwsCode(() => exportTierA([{ path: 'docs/a.md' }]), ERR_CODES.EXPORT_REFUSED, '7.29 missing content refused');
throwsCode(() => exportTierA([null]), ERR_CODES.ARG, '7.30 null entry refused');
{
  let allRefused = true;
  for (const ext of BLOCK_EXTS) {
    try {
      exportTierA([{ path: `guard/x${ext}`, content: 'text' }]);
      allRefused = false;
    } catch (e) {
      if (!(e instanceof PolicyBackupError) || e.code !== ERR_CODES.EXPORT_REFUSED) allRefused = false;
    }
  }
  checkIt(allRefused, '7.31 every BLOCK_EXTS extension refused by exportTierA');
}

// ───────────────────────────────────── 8. Tier B AES-256-GCM envelope

const key = auditKey;
const keyHandle = 'kh_test_0001';
const createdAt = '2026-12-29T10:00:00.000Z';
const dbBytes = Buffer.concat([Buffer.from('SQLite format 3\u0000', 'utf8'), randomBytes(48)]);
const settingsBytes = Buffer.from(JSON.stringify({ v: 1, note: secretMarker, local_only: true }), 'utf8');
const tierBEntries = [
  { path: 'data/app.db', content: dbBytes },
  { path: 'state/settings.json', content: settingsBytes },
];

const env1 = sealSnapshot(tierBEntries, key, { keyHandle, generation: 1, createdAt });
const env2 = sealSnapshot(tierBEntries, key, { keyHandle, generation: 1, createdAt });

eq(Object.keys(env1), ENVELOPE_FIELDS, '8.1 envelope has exactly the 8 fixed fields');
checkIt(env1.schema === ENVELOPE_SCHEMA && env1.alg === AES_ALG && env1.key_handle === keyHandle && env1.generation === 1, '8.2 envelope metadata');
checkIt(env1.created_at === createdAt, '8.3 envelope created_at');
checkIt(Buffer.from(env1.iv, 'base64').length === 12, '8.4 iv 12 bytes');
checkIt(Buffer.from(env1.tag, 'base64').length === 16, '8.5 tag 16 bytes');
checkIt(env1.ciphertext.length > 0 && Buffer.from(env1.ciphertext, 'base64').length > 0, '8.6 ciphertext present');
{
  const serialized = JSON.stringify(env1);
  checkIt(serialized.includes(keyHex) === false && serialized.includes(keyB64) === false, '8.7 envelope contains no key bytes');
  checkIt(serialized.includes(secretMarker) === false && serialized.includes('SQLite format 3') === false, '8.8 envelope contains no plaintext');
}
checkIt(env1.iv !== env2.iv && env1.ciphertext !== env2.ciphertext, '8.9 random IV makes ciphertext differ');

const open1 = openSnapshot(env1, key);
checkIt(open1.ok === true && open1.schema === PAYLOAD_SCHEMA && open1.generation === 1, '8.10 open returns payload metadata');
eq(open1.entries.map((e) => e.path), ['data/app.db', 'state/settings.json'], '8.11 restored entries sorted by path');
checkIt(Buffer.compare(open1.entries[0].content, dbBytes) === 0, '8.12 db bytes identical after decrypt');
checkIt(Buffer.compare(open1.entries[1].content, settingsBytes) === 0, '8.13 settings bytes identical after decrypt');
checkIt(/^[0-9a-f]{64}$/.test(open1.content_sha256) && open1.content_sha256.length === 64, '8.14 content_sha256 present');

function tamperCiphertext(env) {
  const buf = Buffer.from(env.ciphertext, 'base64');
  buf[buf.length - 1] ^= 0x01;
  return { ...env, ciphertext: buf.toString('base64') };
}
function tamperTag(env) {
  const buf = Buffer.from(env.tag, 'base64');
  buf[0] ^= 0x01;
  return { ...env, tag: buf.toString('base64') };
}
function tamperIv(env) {
  const buf = Buffer.from(env.iv, 'base64');
  buf[0] ^= 0x01;
  return { ...env, iv: buf.toString('base64') };
}

throwsCode(() => openSnapshot(tamperCiphertext(env1), key), ERR_CODES.ENVELOPE_AUTH, '8.15 tampered ciphertext fails tag');
throwsCode(() => openSnapshot(tamperTag(env1), key), ERR_CODES.ENVELOPE_AUTH, '8.16 tampered tag fails');
throwsCode(() => openSnapshot(tamperIv(env1), key), ERR_CODES.ENVELOPE_AUTH, '8.17 tampered iv fails');
throwsCode(() => openSnapshot({ ...env1, generation: 2 }, key), ERR_CODES.ENVELOPE_AUTH, '8.18 tampered generation fails AAD');
throwsCode(() => openSnapshot({ ...env1, key_handle: 'kh_other_0002' }, key), ERR_CODES.ENVELOPE_AUTH, '8.19 tampered key_handle fails AAD');
throwsCode(() => openSnapshot({ ...env1, created_at: '2026-12-30T00:00:00.000Z' }, key), ERR_CODES.ENVELOPE_AUTH, '8.20 tampered created_at fails AAD');
throwsCode(() => openSnapshot(env1, randomBytes(32)), ERR_CODES.ENVELOPE_AUTH, '8.21 wrong key fails');

{
  const missing = { ...env1 };
  delete missing.tag;
  throwsCode(() => openSnapshot(missing, key), ERR_CODES.ENVELOPE_CORRUPT, '8.22 missing field corrupt');
  throwsCode(() => openSnapshot({ ...env1, extra: 1 }, key), ERR_CODES.ENVELOPE_CORRUPT, '8.23 extra field corrupt');
  throwsCode(() => openSnapshot({ ...env1, schema: 'other/1' }, key), ERR_CODES.ENVELOPE_SCHEMA, '8.24 wrong schema');
  throwsCode(() => openSnapshot({ ...env1, alg: 'AES-128-GCM' }, key), ERR_CODES.ENVELOPE_SCHEMA, '8.25 wrong alg');
  throwsCode(() => openSnapshot({ ...env1, iv: randomBytes(8).toString('base64') }, key), ERR_CODES.ENVELOPE_CORRUPT, '8.26 iv wrong length');
  throwsCode(() => openSnapshot({ ...env1, tag: randomBytes(8).toString('base64') }, key), ERR_CODES.ENVELOPE_CORRUPT, '8.27 tag wrong length');
  throwsCode(() => openSnapshot({ ...env1, ciphertext: '!!!' }, key), ERR_CODES.ENVELOPE_CORRUPT, '8.28 invalid base64');
  throwsCode(() => openSnapshot({ ...env1, ciphertext: '' }, key), ERR_CODES.ENVELOPE_CORRUPT, '8.29 empty ciphertext');
  throwsCode(() => openSnapshot({ ...env1, key_handle: 'BAD HANDLE' }, key), ERR_CODES.ENVELOPE_CORRUPT, '8.30 malformed key_handle in envelope');
  throwsCode(() => openSnapshot(null, key), ERR_CODES.ENVELOPE_SCHEMA, '8.31 null envelope');
  throwsCode(() => openSnapshot(env1, randomBytes(16)), ERR_CODES.KEY_INVALID, '8.32 short key refused');
  throwsCode(() => openSnapshot(env1, 'not-a-key'), ERR_CODES.KEY_INVALID, '8.33 string key refused');
}

throwsCode(() => sealSnapshot(tierBEntries, randomBytes(16), { keyHandle, generation: 1 }), ERR_CODES.KEY_INVALID, '8.34 seal short key refused');
throwsCode(() => sealSnapshot(tierBEntries, key, { keyHandle: 'BAD HANDLE', generation: 1 }), ERR_CODES.KEY_HANDLE, '8.35 seal bad key handle refused');
throwsCode(() => sealSnapshot(tierBEntries, key, { keyHandle, generation: 0 }), ERR_CODES.ARG, '8.36 seal generation 0 refused');
throwsCode(() => sealSnapshot(tierBEntries, key, { keyHandle, generation: 1, createdAt: '' }), ERR_CODES.ARG, '8.37 seal empty created_at refused');
throwsCode(() => sealSnapshot([], key, { keyHandle, generation: 1 }), ERR_CODES.ARG, '8.38 seal empty entries refused');
throwsCode(() => sealSnapshot([{ path: 'data/a.db', content: 'x' }, { path: 'data/a.db', content: 'y' }], key, { keyHandle, generation: 1 }), ERR_CODES.ARG, '8.39 seal duplicate path refused');
throwsCode(() => sealSnapshot([{ path: 'SPEC.md', content: '# doc' }], key, { keyHandle, generation: 1 }), ERR_CODES.TIER_REFUSED, '8.40 Tier B refuses Tier A doc');
throwsCode(() => sealSnapshot([{ path: 'keys/a.key', content: 'x' }], key, { keyHandle, generation: 1 }), ERR_CODES.TIER_REFUSED, '8.41 Tier B refuses key material');
throwsCode(() => sealSnapshot([{ path: 'notes.xyz', content: 'x' }], key, { keyHandle, generation: 1 }), ERR_CODES.TIER_REFUSED, '8.42 Tier B refuses unclassified');
checkIt(sealSnapshot([{ path: 'files/policy/mounts.json', content: ownerText }, { path: 'state/settings.json', content: '{}' }], key, { keyHandle, generation: 1 }).schema === ENVELOPE_SCHEMA, '8.43 Tier B accepts live mounts.json + settings');

// payload content sha256 mismatch (valid GCM tag, wrong digest inside payload)
{
  const badPayload = canonicalJson({
    schema: PAYLOAD_SCHEMA,
    generation: 1,
    created_at: createdAt,
    content_sha256: '0'.repeat(64),
    manifest: [{ path: 'data/app.db', bytes: 1, sha256: sha256Hex('x') }],
    entries: [{ path: 'data/app.db', bytes_b64: Buffer.from('x').toString('base64') }],
  });
  const iv = randomBytes(12);
  const cipher = createCipheriv(AES_ALG, key, iv, { authTagLength: 16 });
  cipher.setAAD(Buffer.from(canonicalJson({
    schema: ENVELOPE_SCHEMA, generation: 1, created_at: createdAt, alg: AES_ALG, key_handle: keyHandle,
  }), 'utf8'));
  const ct = Buffer.concat([cipher.update(Buffer.from(badPayload, 'utf8')), cipher.final()]);
  const tag = cipher.getAuthTag();
  const badEnv = {
    schema: ENVELOPE_SCHEMA, generation: 1, created_at: createdAt, alg: AES_ALG, key_handle: keyHandle,
    iv: iv.toString('base64'), tag: tag.toString('base64'), ciphertext: ct.toString('base64'),
  };
  throwsCode(() => openSnapshot(badEnv, key), ERR_CODES.SNAPSHOT_HASH, '8.44 payload sha256 mismatch refused');
}

// ───────────────────────────────────── 9. generation store (rotation, import, restore)

const trailStore = createAuditTrail();
let clockTick = 0;
const fixedClock = () => {
  clockTick += 1;
  return `2026-12-29T10:00:0${clockTick % 10}.000Z`;
};
const store = createSnapshotStore({ key, keyHandle, maxGenerations: 2, trail: trailStore, clock: fixedClock });

const gen1Entries = [
  { path: 'data/app.db', content: Buffer.from(['gen-one', randomUUID()].join('-'), 'utf8') },
  { path: 'state/settings.json', content: Buffer.from(JSON.stringify({ v: 1, marker: secretMarker }), 'utf8') },
];
const gen2Entries = [
  { path: 'data/app.db', content: Buffer.from(['gen-two', randomUUID()].join('-'), 'utf8') },
  { path: 'state/settings.json', content: Buffer.from(JSON.stringify({ v: 2 }), 'utf8') },
];
const gen3Entries = [
  { path: 'data/app.db', content: Buffer.from(['gen-three', randomUUID()].join('-'), 'utf8') },
  { path: 'state/settings.json', content: Buffer.from(JSON.stringify({ v: 3 }), 'utf8') },
];

const meta1 = store.save(gen1Entries);
const meta2 = store.save(gen2Entries);
checkIt(meta1.generation === 1 && meta2.generation === 2, '9.1 generations increment 1,2');
checkIt(meta1.key_handle === keyHandle && meta1.bytes > 0 && typeof meta1.created_at === 'string', '9.2 save metadata');
eq(store.generations().map((g) => g.generation), [1, 2], '9.3 store holds [1,2]');

const meta3 = store.save(gen3Entries);
checkIt(meta3.generation === 3, '9.4 third save generation 3');
eq(store.generations().map((g) => g.generation), [2, 3], '9.5 rotation drops oldest beyond maxGenerations=2');
checkIt(store.count() === 2, '9.6 store count equals maxGenerations');

throwsCode(() => store.restore(1), ERR_CODES.SNAPSHOT_MISSING, '9.7 rotated generation missing');
throwsCode(() => store.restore(99), ERR_CODES.SNAPSHOT_MISSING, '9.8 unknown generation missing');

{
  const r2 = store.restore(2);
  checkIt(Buffer.compare(r2.entries[0].content, gen2Entries[0].content) === 0, '9.9 restore(2) db bytes identical');
  checkIt(Buffer.compare(r2.entries[1].content, gen2Entries[1].content) === 0, '9.10 restore(2) settings bytes identical');
  const r3 = store.restore(3);
  checkIt(Buffer.compare(r3.entries[0].content, gen3Entries[0].content) === 0, '9.11 restore(3) db bytes identical');
  checkIt(r3.content_sha256 === sha256Hex(canonicalJson([
    { path: 'data/app.db', bytes: gen3Entries[0].content.length, sha256: sha256Hex(gen3Entries[0].content) },
    { path: 'state/settings.json', bytes: gen3Entries[1].content.length, sha256: sha256Hex(gen3Entries[1].content) },
  ])), '9.12 restore content_sha256 reproducible');
}

checkIt(store.envelope(2) !== null && Object.keys(store.envelope(2)).join(',') === ENVELOPE_FIELDS.join(','), '9.13 envelope(generation) returns 8-field copy');
checkIt(store.envelope(1) === null, '9.14 rotated envelope unavailable');
checkIt(JSON.stringify(store.generations()).includes(keyHex) === false && JSON.stringify(store.generations()).includes(keyB64) === false, '9.15 generations metadata no key bytes');
checkIt(JSON.stringify(store.envelope(3)).includes(secretMarker) === false, '9.16 stored envelope no plaintext marker');

// import (tampered auto-reject, valid accepted)
{
  const store2 = createSnapshotStore({ key, keyHandle, maxGenerations: 3, trail: createAuditTrail() });
  const tampered = tamperCiphertext(store.envelope(3));
  throwsCode(() => store2.importEnvelope(tampered), ERR_CODES.ENVELOPE_AUTH, '9.17 tampered envelope rejected on import');
  checkIt(store2.count() === 0, '9.18 tampered import leaves store empty');
  const accepted = store2.importEnvelope(store.envelope(3));
  checkIt(accepted.generation === 3 && store2.count() === 1, '9.19 valid envelope imported');
  throwsCode(() => store2.importEnvelope(store.envelope(3)), ERR_CODES.ARG, '9.20 duplicate generation import refused');
  checkIt(store2.restore(3).entries.length === 2, '9.21 imported generation restorable');
  checkIt(store2.save(gen1Entries).generation === 4, '9.22 next generation continues after import');
}

throwsCode(() => createSnapshotStore({ key: randomBytes(16), keyHandle }), ERR_CODES.KEY_INVALID, '9.23 store bad key refused');
throwsCode(() => createSnapshotStore({ key, keyHandle: 'BAD HANDLE' }), ERR_CODES.KEY_HANDLE, '9.24 store bad key handle refused');
throwsCode(() => createSnapshotStore({ key, keyHandle, maxGenerations: 0 }), ERR_CODES.ARG, '9.25 maxGenerations 0 refused');
throwsCode(() => createSnapshotStore({ key, keyHandle, maxGenerations: 65 }), ERR_CODES.ARG, '9.26 maxGenerations 65 refused');
throwsCode(() => createSnapshotStore({ key, keyHandle, maxGenerations: 'x' }), ERR_CODES.ARG, '9.27 maxGenerations non-int refused');

// ───────────────────────────────────── 10. atomic restore / rollback

{
  const targetDir = path.join(tmpRoot, 'restore-target');
  const v1Entries = [
    { path: 'data/app.db', content: Buffer.from('restore-v1-db', 'utf8') },
    { path: 'state/settings.json', content: Buffer.from('{"v":1}', 'utf8') },
  ];
  const v2Entries = [
    { path: 'data/app.db', content: Buffer.from('restore-v2-db', 'utf8') },
    { path: 'state/settings.json', content: Buffer.from('{"v":2}', 'utf8') },
  ];
  fs.mkdirSync(path.join(targetDir, 'data'), { recursive: true });
  fs.mkdirSync(path.join(targetDir, 'state'), { recursive: true });
  fs.writeFileSync(path.join(targetDir, 'data', 'app.db'), v1Entries[0].content);
  fs.writeFileSync(path.join(targetDir, 'state', 'settings.json'), v1Entries[1].content);

  const trailAtomic = createAuditTrail();
  const storeA = createSnapshotStore({ key, keyHandle, maxGenerations: 3, trail: trailAtomic, clock: fixedClock });
  storeA.save(v1Entries);
  storeA.save(v2Entries);

  const r1 = storeA.restoreToDir(1, targetDir);
  checkIt(r1.ok === true && r1.generation === 1, '10.1 restoreToDir(1) ok');
  checkIt(Buffer.compare(fs.readFileSync(path.join(targetDir, 'data', 'app.db')), v1Entries[0].content) === 0, '10.2 rollback to gen1 db byte-identical');
  checkIt(Buffer.compare(fs.readFileSync(path.join(targetDir, 'state', 'settings.json')), v1Entries[1].content) === 0, '10.3 rollback to gen1 settings byte-identical');
  checkIt(r1.files.join(',') === 'data/app.db,state/settings.json', '10.4 restored file list');

  const r2 = storeA.restoreToDir(2, targetDir);
  checkIt(r2.ok === true && r2.generation === 2, '10.5 restoreToDir(2) ok');
  checkIt(Buffer.compare(fs.readFileSync(path.join(targetDir, 'data', 'app.db')), v2Entries[0].content) === 0, '10.6 restore gen2 db byte-identical');
  checkIt(Buffer.compare(fs.readFileSync(path.join(targetDir, 'state', 'settings.json')), v2Entries[1].content) === 0, '10.7 restore gen2 settings byte-identical');

  const before = fs.readFileSync(path.join(targetDir, 'data', 'app.db'));
  throwsCode(() => storeA.restoreToDir(99, targetDir), ERR_CODES.SNAPSHOT_MISSING, '10.8 unknown generation restore refused');
  checkIt(Buffer.compare(fs.readFileSync(path.join(targetDir, 'data', 'app.db')), before) === 0, '10.9 failed restore leaves target unchanged');
  checkIt(trailAtomic.entries().some((e) => e.op === 'restore_atomic' && e.decision === 'deny' && e.err === ERR_CODES.SNAPSHOT_MISSING), '10.10 failed atomic restore audited');

  // failure before swap: parent path is a regular file -> restore fails, existing data intact
  const blocker = path.join(tmpRoot, 'not-a-dir');
  fs.writeFileSync(blocker, 'blocker-content', 'utf8');
  throwsCode(() => storeA.restoreToDir(2, path.join(blocker, 'target')), ERR_CODES.RESTORE_FAILED, '10.11 restore to invalid parent fails');
  checkIt(fs.readFileSync(blocker, 'utf8') === 'blocker-content', '10.12 invalid-parent failure leaves file untouched');
  checkIt(Buffer.compare(fs.readFileSync(path.join(targetDir, 'data', 'app.db')), v2Entries[0].content) === 0, '10.13 invalid-parent failure leaves prior target intact');
  throwsCode(() => storeA.restoreToDir(2, ''), ERR_CODES.ARG, '10.14 empty target dir refused');
}

// ───────────────────────────────────── 11. audit trail 0 B secrets / plaintext

{
  const hookSeen = [];
  const trail = createAuditTrail((entry) => hookSeen.push(entry));
  const storeB = createSnapshotStore({ key, keyHandle, maxGenerations: 2, trail, clock: fixedClock });
  storeB.save(tierBEntries);
  storeB.restore(1);
  const dir = path.join(tmpRoot, 'audit-restore-target');
  storeB.restoreToDir(1, dir);
  storeB.save(tierBEntries);
  storeB.save(tierBEntries);
  throwsCode(() => storeB.restore(1), ERR_CODES.SNAPSHOT_MISSING, '11.1 audit flow missing generation');
  trail.record('export', 'deny', { tier: 'A', bytes: 0, err: ERR_CODES.EXPORT_REFUSED });
  trail.record('guest_policy', 'deny', { err: ERR_CODES.POLICY_GUEST_WRITE });

  const entries = trail.entries();
  checkIt(entries.length >= 5, '11.2 trail has entries');
  checkIt(entries.every((e) => Object.keys(e).join(',') === AUDIT_FIELDS.join(',')), '11.3 every audit entry has fixed 8 fields');
  checkIt(entries.every((e) => e.seq === entries.indexOf(e) + 1), '11.4 seq is continuous 1..N');
  checkIt(entries.every((e) => e.decision === 'allow' || e.decision === 'deny'), '11.5 decision values only allow/deny');
  checkIt(entries.every((e) => !('content' in e) && !('plaintext' in e) && !('key' in e) && !('value' in e)), '11.6 no content/key/value field');
  checkIt(entries.every((e) => Object.isFrozen(e)), '11.7 entries frozen');
  checkIt(hookSeen.length === entries.length && hookSeen.every((e) => Object.isFrozen(e)), '11.8 hook sees each frozen entry');
  checkIt(entries.some((e) => e.decision === 'allow') && entries.some((e) => e.decision === 'deny'), '11.9 mixed decisions recorded');
  checkIt(entries.filter((e) => e.decision === 'allow').every((e) => e.err === null), '11.10 allow entries have null err');
  checkIt(entries.filter((e) => e.decision === 'deny').every((e) => typeof e.err === 'string'), '11.11 deny entries carry err code');
  checkIt(entries.some((e) => e.op === 'rotate'), '11.12 rotation audited');

  const jsonl = trail.jsonl();
  checkIt(jsonl.includes(secretMarker) === false, '11.13 audit has 0 B plaintext marker');
  checkIt(jsonl.includes('SQLite format 3') === false, '11.14 audit has no db plaintext');
  checkIt(jsonl.includes(keyHex) === false && jsonl.includes(keyB64) === false, '11.15 audit has no key bytes');
  checkIt(jsonl.includes('plain-') === false, '11.16 audit has no plaintext prefix');
  checkIt(trail.schema === AUDIT_SCHEMA, '11.17 trail schema id');
  throwsCode(() => createAuditTrail('nope'), ERR_CODES.ARG, '11.18 bad trail hook refused');
}

// ───────────────────────────────────── 12. determinism + adversarial tamper fuzz

{
  checkIt(sha256Hex(serializePolicyDocument(createPolicyDocument(baseMounts, { home: appHome, revision: 3 }))) === ownerSha, '12.1 policy serialization deterministic');

  let allAuthFail = true;
  for (let i = 0; i < 32; i += 1) {
    const buf = Buffer.from(env1.ciphertext, 'base64');
    const idx = Math.floor(Math.random() * buf.length);
    buf[idx] ^= 0x80;
    try {
      openSnapshot({ ...env1, ciphertext: buf.toString('base64') }, key);
      allAuthFail = false;
    } catch (e) {
      if (!(e instanceof PolicyBackupError) || e.code !== ERR_CODES.ENVELOPE_AUTH) allAuthFail = false;
    }
  }
  checkIt(allAuthFail, '12.2 32 random ciphertext bit flips all fail auth');

  let allTagFail = true;
  for (let i = 0; i < 16; i += 1) {
    const buf = Buffer.from(env1.tag, 'base64');
    buf[Math.floor(Math.random() * buf.length)] ^= 0x01;
    try {
      openSnapshot({ ...env1, tag: buf.toString('base64') }, key);
      allTagFail = false;
    } catch (e) {
      if (!(e instanceof PolicyBackupError) || e.code !== ERR_CODES.ENVELOPE_AUTH) allTagFail = false;
    }
  }
  checkIt(allTagFail, '12.3 16 random tag bit flips all fail auth');

  const alphabet = 'abcdefghijklmnopqrstuvwxyz0123456789';
  let neverA = true;
  for (let i = 0; i < 100; i += 1) {
    let ext = '';
    const len = 1 + Math.floor(Math.random() * 5);
    for (let j = 0; j < len; j += 1) ext += alphabet[Math.floor(Math.random() * alphabet.length)];
    const c = classifyForBackup({ path: `random/file.${ext}`, content: 'clean text' });
    if (c.tier === 'A') neverA = false;
  }
  checkIt(neverA, '12.4 100 random unknown extensions never tier A (fail-closed)');

  let guestNeverEscalates = true;
  for (let i = 0; i < 50; i += 1) {
    const perms = Array.from({ length: 1 + Math.floor(Math.random() * 5) }, () => 'rwxli'[Math.floor(Math.random() * 5)]).join('');
    try {
      const g = issueGuestTable(ownerPolicy, [{ path: `/rand${i}`, perms }], { home: appHome });
      if (g.ok) guestNeverEscalates = false;
    } catch (e) {
      if (!(e instanceof PolicyBackupError) || e.code !== ERR_CODES.POLICY_ATTENUATE) guestNeverEscalates = false;
    }
  }
  checkIt(guestNeverEscalates, '12.5 50 random new mounts never accepted');
}

// ───────────────────────────────────── 13. duplicate keys, loose types, rollback, targets

{
  const load = (text) => loadMountsPolicy({ text, expectedSha256: sha256Hex(text) }, { home: appHome });
  const one = '{"path":"/x","perms":"r","caps":["fs.home"]}';
  const doc = (mounts) => `{"schema":"wk_mounts_policy/1","revision":1,"mounts":[${mounts}]}`;
  eq(load(doc(one)).revision, 1, '13.1 a plain policy loads');
  for (const [text, name] of [
    [doc('{"path":"/x","perms":"r","perms":"rwl"}'), '13.2 duplicate mount key'],
    [`{"schema":"wk_mounts_policy/1","revision":1,"mounts":[],"mounts":[${one}]}`, '13.3 duplicate top key'],
    [doc('{"path":"/x","perms":"r","perm\\u0073":"rwl"}'), '13.4 duplicate key spelled with an escape'],
    [doc('{"path":"/x","perms":"rw","ro":"true"}'), '13.5 string instead of boolean'],
  ]) throwsCode(() => load(text), ERR_CODES.POLICY_SCHEMA, name);
  eq(load(doc(`${one},{"path":"/y","perms":"r","label":"{\\"path\\":1}"}`)).revision, 1, '13.6 braces and keys inside a string are text');

  const store = createSnapshotStore({ key: Buffer.alloc(32, 7), keyHandle: 'k1' });
  store.save([{ path: 'state.json', content: 'new' }]);
  const real = path.join(tmpRoot, 'real-target');
  const link = path.join(tmpRoot, 'link-target');
  fs.mkdirSync(real);
  fs.writeFileSync(path.join(real, 'state.json'), 'old');
  fs.symlinkSync(real, link);
  throwsCode(() => store.restoreToDir(1, link), ERR_CODES.ARG, '13.7 a symlink target is refused');
  eq(fs.readFileSync(path.join(real, 'state.json'), 'utf8'), 'old', '13.8 what it pointed at is untouched');

  const rename = fs.renameSync;
  let calls = 0;
  fs.renameSync = (from, to) => {
    calls += 1;
    if (calls === 2) throw new Error('interrupted');
    rename(from, to);
  };
  try {
    throwsCode(() => store.restoreToDir(1, real), ERR_CODES.RESTORE_FAILED, '13.9 a failed swap is reported');
  } finally {
    fs.renameSync = rename;
  }
  eq(fs.readFileSync(path.join(real, 'state.json'), 'utf8'), 'old', '13.10 and the previous content is back');
  eq(fs.readdirSync(tmpRoot).filter((n) => n.includes('.restore-') || n.includes('.rollback-')), [], '13.11 no leftovers');

  const via = path.join(appHome, 'via');
  fs.symlinkSync(path.join(appHome, 'policy'), via);
  const table = createMountTable([{ path: '/home/via', root: via, perms: 'rw', caps: ['fs.home'] }]);
  throwsCode(() => assertPolicyPathReadOnly(table, { home: appHome }), ERR_CODES.POLICY_GUEST_WRITE,
    '13.12 a writable root that links to the policy folder is refused');
}

// ───────────────────────────────────── summary

const summary = {
  suite: 'wk_policy_backup',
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
