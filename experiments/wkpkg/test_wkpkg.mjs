// test_wkpkg.mjs — contract tests for wkpkg (Node 24, zero external dependencies).
// usage: node test_wkpkg.mjs
//
// Every test drives the real CLI in an isolated --root (or a fake $HOME for the default
// root) under a fresh temporary directory. The last group checks that the managed path is
// exactly the path the AppBot `exec <name>` dispatcher reads ($HOME/bin/<name>.wasm).
import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import {
  appendFileSync,
  existsSync,
  lstatSync,
  mkdirSync,
  mkdtempSync,
  readdirSync,
  readFileSync,
  realpathSync,
  rmSync,
  symlinkSync,
  unlinkSync,
  writeFileSync,
} from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { run as runWkpkg } from './wkpkg.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));
const PERMISSION_MODEL = typeof process.permission === 'object' && process.permission !== null && typeof process.permission.has === 'function';
// Under the Node Permission Model without --allow-child-process we cannot spawn child node
// processes (the phone's node-boot also lacks spawnSync), so drive the real CLI in-process.
let useInProcess = !(typeof spawnSync === 'function' && (!PERMISSION_MODEL || process.permission.has('child')));
const CLI = path.join(here, 'wkpkg.mjs');
const SCHEMA = 'wkpkg/1';
const NAME_RE = /^[a-z][a-z0-9_-]{0,47}$/;
const EXEC_BIN_NAME_RE = /^[A-Za-z0-9._-]+$/; // ExecTool.BIN_NAME
const EXEC_MAX_WASM_BYTES = 16 * 1024 * 1024; // ExecTool.MAX_WASM_BYTES
const SHA_RE = /^[0-9a-f]{64}$/;

// ---------------------------------------------------------------------------------------
// tiny test harness
// ---------------------------------------------------------------------------------------
class SkipError extends Error {}
function skipTest(reason) {
  throw new SkipError(reason);
}
const results = [];
function test(name, fn) {
  const index = results.length + 1;
  try {
    fn();
    results.push({ name, ok: true });
    console.log(`ok ${index} - ${name}`);
  } catch (e) {
    if (e instanceof SkipError) {
      results.push({ name, ok: true, skipped: true });
      console.log(`ok ${index} - ${name} # SKIP ${e.message}`);
      return;
    }
    results.push({ name, ok: false, error: e.message });
    console.log(`not ok ${index} - ${name}: ${e.message}`);
  }
}
function assert(cond, msg) {
  if (!cond) throw new Error(msg || 'assertion failed');
}
function eq(got, want, msg) {
  if (got !== want) {
    throw new Error(`${msg || 'not equal'}: got ${JSON.stringify(got)}, want ${JSON.stringify(want)}`);
  }
}
function okExit(r, msg) {
  if (r.code !== 0) {
    throw new Error(`${msg || 'expected exit 0'}: code=${r.code} stdout=${r.stdout.trim()} stderr=${r.stderr.trim()}`);
  }
}
function failExit(r, msg) {
  if (r.code === 0) throw new Error(`${msg || 'expected nonzero exit'}: stdout=${r.stdout.trim()}`);
}

// ---------------------------------------------------------------------------------------
// fixtures
// ---------------------------------------------------------------------------------------
const temps = [];
function tempDir(prefix = 'wkpkg-test-') {
  const d = mkdtempSync(path.join(os.tmpdir(), prefix));
  temps.push(d);
  return d;
}
function cleanupTemps() {
  for (const d of temps) {
    try {
      rmSync(d, { recursive: true, force: true });
    } catch {
      // ignore
    }
  }
}

const sha = (buf) => createHash('sha256').update(buf).digest('hex');
/** Minimal wasm header (magic + version 1) followed by a deterministic payload. */
function wasm(tag) {
  return Buffer.concat([
    Buffer.from([0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00]),
    Buffer.from(` wkpkg-contract:${tag}`, 'utf8'),
  ]);
}
let srcSeq = 0;
function srcFile(dir, buf) {
  const p = path.join(dir, `src-${++srcSeq}.wasm`);
  writeFileSync(p, buf);
  return p;
}
function runCliInProcess(args, env) {
  const savedEnv = {};
  if (env) {
    for (const [k, v] of Object.entries(env)) {
      savedEnv[k] = process.env[k];
      process.env[k] = v;
    }
  }
  const origOut = process.stdout.write;
  const origErr = process.stderr.write;
  let stdout = '';
  let stderr = '';
  process.stdout.write = (chunk) => {
    stdout += typeof chunk === 'string' ? chunk : Buffer.from(chunk).toString('utf8');
    return true;
  };
  process.stderr.write = (chunk) => {
    stderr += typeof chunk === 'string' ? chunk : Buffer.from(chunk).toString('utf8');
    return true;
  };
  try {
    const code = runWkpkg(args);
    return { code, stdout, stderr };
  } finally {
    process.stdout.write = origOut;
    process.stderr.write = origErr;
    if (env) {
      for (const k of Object.keys(env)) {
        if (savedEnv[k] === undefined) delete process.env[k];
        else process.env[k] = savedEnv[k];
      }
    }
  }
}
function runCli(args, { env } = {}) {
  if (useInProcess) return runCliInProcess(args, env);
  const r = spawnSync(process.execPath, [CLI, ...args], {
    encoding: 'utf8',
    env: env ? { ...process.env, ...env } : process.env,
    cwd: here,
  });
  if (r.error) {
    if (r.error.code === 'ERR_ACCESS_DENIED' || r.error.code === 'EPERM') {
      useInProcess = true;
      return runCliInProcess(args, env);
    }
    throw r.error;
  }
  return { code: r.status, stdout: r.stdout || '', stderr: r.stderr || '' };
}
/** Runs the real CLI in a child node that always has the Node Permission Model enabled. */
function runCliWithPermission(args, writeRoot) {
  if (useInProcess) return runCli(args);
  const flags = ['--permission', '--allow-fs-read=*', `--allow-fs-write=${writeRoot}/*`, '--allow-fs-write=/dev/null'];
  const r = spawnSync(process.execPath, [...flags, CLI, ...args], { encoding: 'utf8', cwd: here });
  if (r.error) throw r.error;
  return { code: r.status, stdout: r.stdout || '', stderr: r.stderr || '' };
}
/** Creates a symlink fixture; under the Permission Model fs.symlink is denied, so skip cleanly. */
function mustSymlink(target, linkPath) {
  try {
    symlinkSync(target, linkPath);
  } catch (e) {
    if (e && e.code === 'ERR_ACCESS_DENIED') {
      skipTest('fs.symlink requires full fs.read/fs.write permissions under the Node Permission Model');
    }
    throw e;
  }
}
function readReg(root) {
  return JSON.parse(readFileSync(path.join(root, 'registry.json'), 'utf8'));
}
function regText(root) {
  return readFileSync(path.join(root, 'registry.json'), 'utf8');
}
function makeBase() {
  const base = tempDir();
  const root = path.join(base, 'bin');
  const srcDir = path.join(base, 'src');
  mkdirSync(srcDir);
  return { base, root, srcDir };
}
function installModule(root, name, buf, srcDir, extra = []) {
  const p = srcFile(srcDir, buf);
  return runCli(['install', name, p, '--sha256', sha(buf), '--root', root, ...extra]);
}
function updateModule(root, name, buf, srcDir, extra = []) {
  const p = srcFile(srcDir, buf);
  return runCli(['update', name, p, '--sha256', sha(buf), '--root', root, ...extra]);
}
function snapshot(root) {
  return {
    target: readFileSync(path.join(root, 'wkhush.wasm')),
    registry: regText(root),
    entries: readdirSync(root).sort(),
  };
}
function assertSameSnapshot(root, snap) {
  assert(readFileSync(path.join(root, 'wkhush.wasm')).equals(snap.target), 'installed bytes changed');
  eq(regText(root), snap.registry, 'registry.json changed');
  eq(readdirSync(root).sort().join(','), snap.entries.join(','), 'root directory entries changed');
}

// ---------------------------------------------------------------------------------------
// install / list / verify
// ---------------------------------------------------------------------------------------
test('install writes the module atomically into --root and records it in registry.json', () => {
  const { root, srcDir } = makeBase();
  const v1 = wasm('v1');
  const h1 = sha(v1);
  const r = installModule(root, 'wkhush', v1, srcDir);
  okExit(r);
  const target = path.join(root, 'wkhush.wasm');
  assert(existsSync(target), 'target exists');
  const st = lstatSync(target);
  assert(st.isFile() && !st.isSymbolicLink(), 'target is a regular file');
  assert(readFileSync(target).equals(v1), 'installed bytes equal source');
  const reg = readReg(root);
  eq(reg.schema, SCHEMA, 'schema');
  eq(reg.modules.wkhush.name, 'wkhush', 'name');
  eq(reg.modules.wkhush.sha256, h1, 'sha256');
  eq(reg.modules.wkhush.size, v1.length, 'size');
  eq(reg.modules.wkhush.prev.length, 0, 'prev empty');
  assert(r.stdout.includes('installed wkhush'), 'stdout says installed');
  assert(r.stdout.includes(h1.slice(0, 12)), 'stdout shows sha256 prefix 12');
  eq(r.stdout.trim().split('\n').length, 1, 'single concise line');
});

test('install leaves no temp or lock files behind', () => {
  const { root, srcDir } = makeBase();
  okExit(installModule(root, 'wkhush', wasm('clean'), srcDir));
  eq(readdirSync(root).sort().join(','), 'registry.json,wkhush.wasm', 'only module + registry');
});

test('list prints a table with name, sha256 prefix (12), size and prev presence', () => {
  const { root, srcDir } = makeBase();
  const v1 = wasm('table');
  okExit(installModule(root, 'wkhush', v1, srcDir));
  const r = runCli(['list', '--root', root]);
  okExit(r);
  const lines = r.stdout.trim().split('\n');
  assert(lines.length === 2, `two lines (header + row): ${JSON.stringify(lines)}`);
  assert(lines[0].includes('NAME') && lines[0].includes('SHA256') && lines[0].includes('SIZE') && lines[0].includes('PREV'), 'header');
  assert(lines[1].includes('wkhush'), 'row name');
  assert(lines[1].includes(sha(v1).slice(0, 12)), 'row sha12');
  assert(lines[1].includes(String(v1.length)), 'row size');
  assert(/\bno\b/.test(lines[1]), 'row prev no');
});

test('list --json returns parseable JSON with the module contract fields', () => {
  const { root, srcDir } = makeBase();
  const v1 = wasm('json');
  const h1 = sha(v1);
  okExit(installModule(root, 'wkhush', v1, srcDir));
  const r = runCli(['list', '--root', root, '--json']);
  okExit(r);
  let j;
  try {
    j = JSON.parse(r.stdout);
  } catch (e) {
    throw new Error(`stdout is not JSON: ${r.stdout.slice(0, 120)}`);
  }
  eq(j.ok, true, 'ok');
  eq(j.schema, SCHEMA, 'schema');
  eq(j.count, 1, 'count');
  assert(Array.isArray(j.modules) && j.modules.length === 1, 'modules array');
  const m = j.modules[0];
  eq(m.name, 'wkhush', 'name');
  assert(SHA_RE.test(m.sha256), 'sha256 64 hex');
  eq(m.sha256, h1, 'sha256 value');
  eq(m.sha12, h1.slice(0, 12), 'sha12');
  eq(m.size, v1.length, 'size');
  assert(Array.isArray(m.prev) && m.prev.length === 0, 'prev array');
  eq(m.hasPrev, false, 'hasPrev');
});

test('list --json on a root with no installs is valid JSON with count 0', () => {
  const { base } = makeBase();
  const root = path.join(base, 'never-created');
  const rj = runCli(['list', '--root', root, '--json']);
  okExit(rj);
  const j = JSON.parse(rj.stdout);
  eq(j.ok, true, 'ok');
  eq(j.count, 0, 'count');
  eq(j.modules.length, 0, 'modules');
  assert(!existsSync(root), 'list did not create the root');
  const rt = runCli(['list', '--root', root]);
  okExit(rt);
  assert(rt.stdout.includes('no modules'), 'text says no modules');
});

test('verify returns 0 for a clean install (all modules and one named module)', () => {
  const { root, srcDir } = makeBase();
  const v1 = wasm('verify-ok');
  okExit(installModule(root, 'wkhush', v1, srcDir));
  const all = runCli(['verify', '--root', root]);
  okExit(all);
  assert(all.stdout.includes('OK wkhush'), 'OK line');
  assert(all.stdout.includes(sha(v1).slice(0, 12)), 'OK line sha12');
  const one = runCli(['verify', 'wkhush', '--root', root]);
  okExit(one);
  assert(one.stdout.includes('0 failure'), 'zero failures');
});

test('verify fails for an unknown module name', () => {
  const { root, srcDir } = makeBase();
  okExit(installModule(root, 'wkhush', wasm('known'), srcDir));
  const r = runCli(['verify', 'missing-mod', '--root', root]);
  failExit(r);
  const rj = runCli(['verify', 'missing-mod', '--root', root, '--json']);
  failExit(rj);
  const j = JSON.parse(rj.stdout);
  eq(j.ok, false, 'json ok false');
  eq(j.error.code, 'not_installed', 'error code');
});

test('verify detects a tampered installed file (exit != 0, text and --json)', () => {
  const { root, srcDir } = makeBase();
  const v1 = wasm('tamper');
  const h1 = sha(v1);
  okExit(installModule(root, 'wkhush', v1, srcDir));
  appendFileSync(path.join(root, 'wkhush.wasm'), Buffer.from('tampered'));
  const r = runCli(['verify', '--root', root]);
  failExit(r);
  assert(r.stdout.includes('TAMPER') && r.stdout.includes('wkhush.wasm'), `tamper reported: ${r.stdout}`);
  const rj = runCli(['verify', '--root', root, '--json']);
  failExit(rj);
  const j = JSON.parse(rj.stdout);
  eq(j.ok, false, 'json ok false');
  eq(j.failures.length, 1, 'one failure');
  eq(j.failures[0].name, 'wkhush', 'failure name');
  eq(j.failures[0].kind, 'tampered', 'failure kind');
  eq(j.failures[0].expected, h1, 'expected sha');
  eq(j.failures[0].actual, sha(readFileSync(path.join(root, 'wkhush.wasm'))), 'actual sha');
});

test('verify detects a missing installed file', () => {
  const { root, srcDir } = makeBase();
  okExit(installModule(root, 'wkhush', wasm('missing-file'), srcDir));
  unlinkSync(path.join(root, 'wkhush.wasm'));
  const r = runCli(['verify', '--root', root]);
  failExit(r);
  assert(r.stdout.includes('MISSING') && r.stdout.includes('wkhush.wasm'), `missing reported: ${r.stdout}`);
});

// ---------------------------------------------------------------------------------------
// hash guards
// ---------------------------------------------------------------------------------------
test('sha256 mismatch rejects a new install before creating anything', () => {
  const { base, srcDir } = makeBase();
  const root = path.join(base, 'bin-not-created');
  const v = wasm('mismatch-new');
  const p = srcFile(srcDir, v);
  const wrong = sha(Buffer.from('a different file'));
  const r = runCli(['install', 'ghost', p, '--sha256', wrong, '--root', root]);
  failExit(r);
  assert((r.stderr + r.stdout).toLowerCase().includes('mismatch'), `mentions mismatch: ${r.stderr}`);
  assert(!existsSync(root), 'root was not even created');
  assert(!existsSync(path.join(base, 'ghost.wasm')), 'no file outside root');
});

test('sha256 mismatch on reinstall leaves the existing module and registry byte-for-byte intact', () => {
  const { root, srcDir } = makeBase();
  const v1 = wasm('keep-v1');
  okExit(installModule(root, 'wkhush', v1, srcDir));
  const snap = snapshot(root);
  const v2 = wasm('v2-with-wrong-hash');
  const p = srcFile(srcDir, v2);
  const r = runCli(['install', 'wkhush', p, '--sha256', sha(Buffer.from('not-v2')), '--root', root]);
  failExit(r);
  assertSameSnapshot(root, snap);
  assert(!existsSync(path.join(root, '.bak')), 'no .bak created by rejected install');
});

test('malformed sha256 is rejected as a usage error without writes', () => {
  const { base, srcDir } = makeBase();
  const root = path.join(base, 'bin');
  const v = wasm('bad-sha');
  const p = srcFile(srcDir, v);
  const r = runCli(['install', 'wkhush', p, '--sha256', 'abc123', '--root', root]);
  failExit(r);
  eq(r.code, 2, 'usage exit code');
  assert(!existsSync(root), 'root untouched');
});

test('missing --sha256 is a usage error without writes', () => {
  const { base, srcDir } = makeBase();
  const root = path.join(base, 'bin');
  const p = srcFile(srcDir, wasm('no-sha'));
  const r = runCli(['install', 'wkhush', p, '--root', root]);
  failExit(r);
  eq(r.code, 2, 'usage exit code');
  assert(!existsSync(root), 'root untouched');
});

test('empty source and oversize source are rejected (exec limits: 1 byte .. 16 MiB)', () => {
  const { base, srcDir } = makeBase();
  const root = path.join(base, 'bin');
  mkdirSync(root);
  const empty = path.join(srcDir, 'empty.wasm');
  writeFileSync(empty, Buffer.alloc(0));
  const rEmpty = runCli(['install', 'foo', empty, '--sha256', sha(Buffer.alloc(0)), '--root', root]);
  failExit(rEmpty);
  assert(/empty/i.test(rEmpty.stderr), `mentions empty: ${rEmpty.stderr}`);
  const big = path.join(srcDir, 'big.wasm');
  writeFileSync(big, Buffer.alloc(EXEC_MAX_WASM_BYTES + 1, 0x61));
  const rBig = runCli(['install', 'big', big, '--sha256', sha(readFileSync(big)), '--root', root]);
  failExit(rBig);
  assert(/limit/i.test(rBig.stderr), `mentions limit: ${rBig.stderr}`);
  eq(readdirSync(root).length, 0, 'root stayed empty');
});

// ---------------------------------------------------------------------------------------
// install over an existing file / update stack / rollback
// ---------------------------------------------------------------------------------------
test('install over an existing module archives the previous version in .bak and records prev', () => {
  const { root, srcDir } = makeBase();
  const v1 = wasm('archive-v1');
  const v2 = wasm('archive-v2');
  const h1 = sha(v1);
  okExit(installModule(root, 'wkhush', v1, srcDir));
  const r = installModule(root, 'wkhush', v2, srcDir);
  okExit(r);
  assert(readFileSync(path.join(root, 'wkhush.wasm')).equals(v2), 'current is v2');
  const reg = readReg(root);
  eq(reg.modules.wkhush.sha256, sha(v2), 'registry sha v2');
  eq(reg.modules.wkhush.prev.length, 1, 'prev length 1');
  eq(reg.modules.wkhush.prev[0].sha256, h1, 'prev sha v1');
  const rel = reg.modules.wkhush.prev[0].file;
  eq(rel, `.bak/wkhush.${h1.slice(0, 12)}.wasm`, 'backup relative path');
  const backup = path.join(root, rel);
  assert(existsSync(backup), 'backup file exists');
  assert(readFileSync(backup).equals(v1), 'backup bytes are v1');
  assert(r.stdout.includes('archived previous'), 'stdout mentions archived previous');
  const list = runCli(['list', '--root', root]);
  okExit(list);
  assert(/yes \(1\)/.test(list.stdout), `list says prev yes (1): ${list.stdout}`);
});

test('update requires an installed module', () => {
  const { base, srcDir } = makeBase();
  const root = path.join(base, 'bin');
  const v = wasm('update-ghost');
  const p = srcFile(srcDir, v);
  const r = runCli(['update', 'ghost', p, '--sha256', sha(v), '--root', root]);
  failExit(r);
  assert((r.stderr + r.stdout).includes('not installed'), 'mentions not installed');
  assert(!existsSync(root), 'root not created');
});

test('update swaps atomically and keeps the previous version in prev', () => {
  const { root, srcDir } = makeBase();
  const v1 = wasm('upd-v1');
  const v2 = wasm('upd-v2');
  okExit(installModule(root, 'wkhush', v1, srcDir));
  const r = updateModule(root, 'wkhush', v2, srcDir);
  okExit(r);
  assert(r.stdout.startsWith('updated wkhush'), `stdout says updated: ${r.stdout}`);
  assert(readFileSync(path.join(root, 'wkhush.wasm')).equals(v2), 'current is v2');
  const reg = readReg(root);
  eq(reg.modules.wkhush.sha256, sha(v2), 'current sha v2');
  eq(reg.modules.wkhush.prev.length, 1, 'prev length 1');
  eq(reg.modules.wkhush.prev[0].sha256, sha(v1), 'prev is v1');
  const backup = path.join(root, reg.modules.wkhush.prev[0].file);
  assert(readFileSync(backup).equals(v1), 'backup bytes v1');
  okExit(runCli(['verify', '--root', root]));
});

test('update preserves the prev stack across multiple versions', () => {
  const { root, srcDir } = makeBase();
  const v1 = wasm('stack-v1');
  const v2 = wasm('stack-v2');
  const v3 = wasm('stack-v3');
  okExit(installModule(root, 'wkhush', v1, srcDir));
  okExit(updateModule(root, 'wkhush', v2, srcDir));
  okExit(updateModule(root, 'wkhush', v3, srcDir));
  const reg = readReg(root);
  eq(reg.modules.wkhush.sha256, sha(v3), 'current v3');
  eq(reg.modules.wkhush.prev.length, 2, 'prev length 2');
  eq(reg.modules.wkhush.prev[0].sha256, sha(v2), 'prev[0] v2');
  eq(reg.modules.wkhush.prev[1].sha256, sha(v1), 'prev[1] v1');
  for (const p of reg.modules.wkhush.prev) {
    assert(readFileSync(path.join(root, p.file)).length === p.size, `backup ${p.file} present`);
  }
  const j = JSON.parse(runCli(['list', '--root', root, '--json']).stdout);
  eq(j.modules[0].prev.length, 2, 'list --json prev length');
  eq(j.modules[0].hasPrev, true, 'hasPrev');
  okExit(runCli(['verify', '--root', root]));
});

test('update with a wrong sha256 changes nothing', () => {
  const { root, srcDir } = makeBase();
  okExit(installModule(root, 'wkhush', wasm('safe-v1'), srcDir));
  okExit(updateModule(root, 'wkhush', wasm('safe-v2'), srcDir));
  const snap = snapshot(root);
  const v4 = wasm('bad-v4');
  const p = srcFile(srcDir, v4);
  const r = runCli(['update', 'wkhush', p, '--sha256', sha(Buffer.from('wrong')), '--root', root]);
  failExit(r);
  assertSameSnapshot(root, snap);
});

test('rollback restores the previous verified version atomically within 1 second', () => {
  const { root, srcDir } = makeBase();
  const v1 = wasm('rb-v1');
  const v2 = wasm('rb-v2');
  const v3 = wasm('rb-v3');
  okExit(installModule(root, 'wkhush', v1, srcDir));
  okExit(updateModule(root, 'wkhush', v2, srcDir));
  okExit(updateModule(root, 'wkhush', v3, srcDir));
  const t0 = process.hrtime.bigint();
  const r = runCli(['rollback', 'wkhush', '--root', root]);
  const elapsedMs = Number(process.hrtime.bigint() - t0) / 1e6;
  okExit(r);
  assert(elapsedMs < 1000, `rollback took ${elapsedMs.toFixed(1)} ms (limit 1000)`);
  assert(r.stdout.includes('rolled back wkhush'), `stdout: ${r.stdout}`);
  assert(readFileSync(path.join(root, 'wkhush.wasm')).equals(v2), 'current restored to v2');
  const reg = readReg(root);
  eq(reg.modules.wkhush.sha256, sha(v2), 'registry sha v2');
  eq(reg.modules.wkhush.size, v2.length, 'registry size v2');
  eq(reg.modules.wkhush.prev.length, 1, 'prev length 1');
  eq(reg.modules.wkhush.prev[0].sha256, sha(v1), 'prev now v1');
  assert(!existsSync(path.join(root, `.bak/wkhush.${sha(v2).slice(0, 12)}.wasm`)), 'consumed backup removed');
  const leftovers = readdirSync(root).filter((f) => f.startsWith('.wkpkg-tmp-') || f === '.wkpkg.lock');
  eq(leftovers.length, 0, 'no temp or lock files');
  okExit(runCli(['verify', '--root', root]));
});

test('rollback again walks back to the oldest version and then has no prev', () => {
  const { root, srcDir } = makeBase();
  const v1 = wasm('walk-v1');
  const v2 = wasm('walk-v2');
  const v3 = wasm('walk-v3');
  okExit(installModule(root, 'wkhush', v1, srcDir));
  okExit(updateModule(root, 'wkhush', v2, srcDir));
  okExit(updateModule(root, 'wkhush', v3, srcDir));
  okExit(runCli(['rollback', 'wkhush', '--root', root]));
  okExit(runCli(['rollback', 'wkhush', '--root', root]));
  assert(readFileSync(path.join(root, 'wkhush.wasm')).equals(v1), 'current back to v1');
  const reg = readReg(root);
  eq(reg.modules.wkhush.sha256, sha(v1), 'registry sha v1');
  eq(reg.modules.wkhush.prev.length, 0, 'prev empty');
  const list = runCli(['list', '--root', root]);
  okExit(list);
  assert(/\bno\b/.test(list.stdout.split('\n')[1]), 'list prev no');
  okExit(runCli(['verify', '--root', root]));
});

test('rollback without a previous version fails and leaves the module untouched', () => {
  const { root, srcDir } = makeBase();
  okExit(installModule(root, 'wkhush', wasm('only-v1'), srcDir));
  const snap = snapshot(root);
  const r = runCli(['rollback', 'wkhush', '--root', root]);
  failExit(r);
  assert((r.stderr + r.stdout).includes('no previous'), `mentions no previous: ${r.stderr}`);
  assertSameSnapshot(root, snap);
});

test('rollback refuses a tampered backup and leaves everything unchanged', () => {
  const { root, srcDir } = makeBase();
  const v1 = wasm('badbak-v1');
  const v2 = wasm('badbak-v2');
  okExit(installModule(root, 'wkhush', v1, srcDir));
  okExit(updateModule(root, 'wkhush', v2, srcDir));
  const regBefore = readReg(root);
  const backupPath = path.join(root, regBefore.modules.wkhush.prev[0].file);
  writeFileSync(backupPath, Buffer.from('corrupted backup bytes'));
  const snap = snapshot(root);
  const r = runCli(['rollback', 'wkhush', '--root', root]);
  failExit(r);
  assert(/match|tamper/i.test(r.stderr + r.stdout), `mentions mismatch: ${r.stderr}`);
  assertSameSnapshot(root, snap);
  const regAfter = readReg(root);
  eq(regAfter.modules.wkhush.prev.length, 1, 'prev not popped');
  eq(regAfter.modules.wkhush.sha256, sha(v2), 'current sha unchanged');
});

test('verify detects a tampered .bak previous version', () => {
  const { root, srcDir } = makeBase();
  okExit(installModule(root, 'wkhush', wasm('prevverify-v1'), srcDir));
  okExit(updateModule(root, 'wkhush', wasm('prevverify-v2'), srcDir));
  const reg = readReg(root);
  writeFileSync(path.join(root, reg.modules.wkhush.prev[0].file), Buffer.from('tampered backup'));
  const r = runCli(['verify', '--root', root]);
  failExit(r);
  assert(r.stdout.includes('PREV_TAMPER'), `reports PREV_TAMPER: ${r.stdout}`);
  const rj = runCli(['verify', '--root', root, '--json']);
  failExit(rj);
  const j = JSON.parse(rj.stdout);
  assert(j.failures.some((f) => f.kind === 'prev_tampered'), 'json kind prev_tampered');
});

// ---------------------------------------------------------------------------------------
// name / path / symlink guards
// ---------------------------------------------------------------------------------------
test('path escape: ../ name is rejected and nothing is written outside root', () => {
  const { base, root, srcDir } = makeBase();
  mkdirSync(root);
  const v = wasm('escape-dotdot');
  const p = srcFile(srcDir, v);
  const r = runCli(['install', '../evil', p, '--sha256', sha(v), '--root', root]);
  failExit(r);
  assert((r.stderr + r.stdout).includes('invalid module name'), 'mentions invalid module name');
  assert(!existsSync(path.join(base, 'evil.wasm')), 'no evil.wasm next to root');
  eq(readdirSync(root).length, 0, 'root stayed empty');
});

test('path escape: nested path name a/b is rejected', () => {
  const { root, srcDir } = makeBase();
  mkdirSync(root);
  const v = wasm('escape-slash');
  const p = srcFile(srcDir, v);
  const r = runCli(['install', 'a/b', p, '--sha256', sha(v), '--root', root]);
  failExit(r);
  assert(!existsSync(path.join(root, 'a')), 'no subdirectory created');
  eq(readdirSync(root).length, 0, 'root stayed empty');
});

test('path escape: absolute path name is rejected', () => {
  const { root, srcDir } = makeBase();
  mkdirSync(root);
  const v = wasm('escape-abs');
  const p = srcFile(srcDir, v);
  const r = runCli(['install', '/tmp/wkpkg-abs-evil', p, '--sha256', sha(v), '--root', root]);
  failExit(r);
  assert(!existsSync('/tmp/wkpkg-abs-evil.wasm'), 'absolute target not created');
  eq(readdirSync(root).length, 0, 'root stayed empty');
});

test('name regex rejects uppercase, leading digit, leading dash, dot, space and dot-name', () => {
  const { root, srcDir } = makeBase();
  mkdirSync(root);
  const v = wasm('bad-names');
  const p = srcFile(srcDir, v);
  const h = sha(v);
  for (const bad of ['Evil', '1abc', '-x', '.hidden', 'a b', 'a.b', '']) {
    const r = runCli(['install', bad, p, '--sha256', h, '--root', root]);
    failExit(r, `name ${JSON.stringify(bad)} must be rejected`);
  }
  eq(readdirSync(root).length, 0, 'root stayed empty');
});

test('name regex accepts 48 chars and rejects 49 chars', () => {
  const { root, srcDir } = makeBase();
  const okName = 'a' + 'b'.repeat(47);
  const tooLong = 'a' + 'b'.repeat(48);
  eq(okName.length, 48, 'fixture length');
  eq(tooLong.length, 49, 'fixture length');
  assert(NAME_RE.test(okName) && !NAME_RE.test(tooLong), 'regex boundary');
  const v = wasm('name-length');
  okExit(installModule(root, okName, v, srcDir));
  assert(existsSync(path.join(root, `${okName}.wasm`)), '48-char module installed');
  const r = installModule(root, tooLong, v, srcDir);
  failExit(r);
  assert(!existsSync(path.join(root, `${tooLong}.wasm`)), '49-char module not installed');
});

test('symlink target is refused and the link destination is untouched', () => {
  const { base, root, srcDir } = makeBase();
  mkdirSync(root);
  const victim = path.join(base, 'victim.bin');
  writeFileSync(victim, Buffer.from('do not touch'));
  const v = wasm('symlink-target');
  const p = srcFile(srcDir, v);
  mustSymlink(victim, path.join(root, 'wkhush.wasm'));
  const r = runCli(['install', 'wkhush', p, '--sha256', sha(v), '--root', root]);
  failExit(r);
  assert((r.stderr + r.stdout).toLowerCase().includes('symbolic link'), `mentions symbolic link: ${r.stderr}`);
  assert(readFileSync(victim).equals(Buffer.from('do not touch')), 'victim unchanged');
  assert(lstatSync(path.join(root, 'wkhush.wasm')).isSymbolicLink(), 'symlink still a symlink');
  assert(!existsSync(path.join(root, 'registry.json')), 'registry not written');
  eq(readdirSync(root).sort().join(','), 'wkhush.wasm', 'no lock/temp left behind');
});

test('symlink source file is refused', () => {
  const { base, root, srcDir } = makeBase();
  const v = wasm('symlink-source');
  const real = srcFile(srcDir, v);
  const link = path.join(base, 'link.wasm');
  mustSymlink(real, link);
  const r = runCli(['install', 'wkhush', link, '--sha256', sha(v), '--root', root]);
  failExit(r);
  assert((r.stderr + r.stdout).toLowerCase().includes('symbolic link'), `mentions symbolic link: ${r.stderr}`);
  assert(!existsSync(path.join(root, 'wkhush.wasm')), 'nothing installed');
});

test('symlink registry.json is refused and its destination is untouched', () => {
  const { base, root, srcDir } = makeBase();
  mkdirSync(root);
  const victim = path.join(base, 'victim-registry.json');
  writeFileSync(victim, '{"keep":true}\n');
  mustSymlink(victim, path.join(root, 'registry.json'));
  const v = wasm('symlink-registry');
  const p = srcFile(srcDir, v);
  const r = runCli(['install', 'wkhush', p, '--sha256', sha(v), '--root', root]);
  failExit(r);
  assert((r.stderr + r.stdout).toLowerCase().includes('symbolic link'), `mentions symbolic link: ${r.stderr}`);
  eq(readFileSync(victim, 'utf8'), '{"keep":true}\n', 'victim registry unchanged');
  assert(lstatSync(path.join(root, 'registry.json')).isSymbolicLink(), 'registry symlink intact');
  assert(!existsSync(path.join(root, 'wkhush.wasm')), 'no module written');
});

test('symlink .bak directory is refused and the update changes nothing', () => {
  const { base, root, srcDir } = makeBase();
  const v1 = wasm('baklink-v1');
  const v2 = wasm('baklink-v2');
  okExit(installModule(root, 'wkhush', v1, srcDir));
  const outside = path.join(base, 'outside-bak');
  mkdirSync(outside);
  mustSymlink(outside, path.join(root, '.bak'));
  const before = snapshot(root);
  const r = updateModule(root, 'wkhush', v2, srcDir);
  failExit(r);
  assert((r.stderr + r.stdout).toLowerCase().includes('symbolic link'), `mentions symbolic link: ${r.stderr}`);
  assert(dumpEquals(root, before), 'root module and registry unchanged');
  eq(readdirSync(outside).length, 0, 'outside .bak destination stayed empty');
});

function dumpEquals(root, snap) {
  try {
    assertSameSnapshot(root, snap);
    return true;
  } catch {
    return false;
  }
}

// ---------------------------------------------------------------------------------------
// default root / exec <name> compatibility
// ---------------------------------------------------------------------------------------
test('default root is $HOME/bin and the installed path matches the exec <name> contract', () => {
  const base = tempDir();
  const fakeHome = path.join(base, 'home');
  mkdirSync(fakeHome);
  const srcDir = path.join(base, 'src');
  mkdirSync(srcDir);
  const v1 = wasm('exec-abi2');
  const h1 = sha(v1);
  const p = srcFile(srcDir, v1);
  const r = runCli(['install', 'wkhush', p, '--sha256', h1], { env: { HOME: fakeHome } });
  okExit(r);
  const binDir = path.join(fakeHome, 'bin');
  const target = path.join(binDir, 'wkhush.wasm');
  assert(existsSync(target), `installed at $HOME/bin/wkhush.wasm: ${r.stdout}`);
  assert(!existsSync(path.join(fakeHome, 'wkhush.wasm')), 'not at HOME root');
  const st = lstatSync(target);
  assert(st.isFile() && !st.isSymbolicLink(), 'regular file, not a symlink');
  // ExecTool.bin(): name matches BIN_NAME, real parent equals the canonical bin folder,
  // size is within 1..MAX_WASM_BYTES and the audit sha256(real).take(12) matches.
  assert(EXEC_BIN_NAME_RE.test('wkhush'), 'ExecTool BIN_NAME accepts the name');
  eq(realpathSync(path.dirname(target)), realpathSync(binDir), 'real parent is the bin folder');
  assert(st.size > 0 && st.size <= EXEC_MAX_WASM_BYTES, 'size within exec bounds');
  eq(sha(readFileSync(target)).slice(0, 12), h1.slice(0, 12), 'exec audit sha prefix');
  assert(existsSync(path.join(binDir, 'registry.json')), 'registry lives in $HOME/bin');
  const reg = readReg(binDir);
  eq(reg.modules.wkhush.sha256, h1, 'registry records the module');
  const list = runCli(['list', '--json'], { env: { HOME: fakeHome } });
  okExit(list);
  eq(JSON.parse(list.stdout).root, binDir, 'list reports $HOME/bin as root');
});

test('r1806 swap: an untracked $HOME/bin/wkhush.wasm (ABI 2) is adopted, archived, replaced and rolled back at the same exec path', () => {
  const base = tempDir();
  const fakeHome = path.join(base, 'home');
  const binDir = path.join(fakeHome, 'bin');
  mkdirSync(binDir, { recursive: true });
  const srcDir = path.join(base, 'src');
  mkdirSync(srcDir);
  // r1806 state: $HOME/bin/wkhush.wasm exists (ABI 2) but wkpkg never installed it.
  const abi2 = wasm('wkhush-abi2');
  const abi3 = wasm('wkhush-abi3');
  const h2 = sha(abi2);
  const h3 = sha(abi3);
  const target = path.join(binDir, 'wkhush.wasm');
  writeFileSync(target, abi2);
  const p3 = srcFile(srcDir, abi3);
  // One command, no app reinstall: verify -> temp -> atomic rename, ABI 2 archived in .bak/.
  const r = runCli(['install', 'wkhush', p3, '--sha256', h3], { env: { HOME: fakeHome } });
  okExit(r);
  assert(r.stdout.includes('archived previous'), `archived previous: ${r.stdout}`);
  assert(readFileSync(target).equals(abi3), 'same exec path now holds ABI 3');
  assert(lstatSync(target).isFile() && !lstatSync(target).isSymbolicLink(), 'still a regular file at $HOME/bin');
  eq(realpathSync(path.dirname(target)), realpathSync(binDir), 'parent folder unchanged');
  const reg = readReg(binDir);
  eq(reg.modules.wkhush.sha256, h3, 'registry sha ABI 3');
  eq(reg.modules.wkhush.prev.length, 1, 'prev length 1');
  eq(reg.modules.wkhush.prev[0].sha256, h2, 'prev is ABI 2');
  const backup = path.join(binDir, reg.modules.wkhush.prev[0].file);
  assert(readFileSync(backup).equals(abi2), 'ABI 2 bytes preserved in .bak');
  okExit(runCli(['verify'], { env: { HOME: fakeHome } }));
  // Rollback restores ABI 2 at the same exec path.
  const rb = runCli(['rollback', 'wkhush'], { env: { HOME: fakeHome } });
  okExit(rb);
  assert(readFileSync(target).equals(abi2), 'rollback put ABI 2 back at $HOME/bin/wkhush.wasm');
  eq(sha(readFileSync(target)).slice(0, 12), h2.slice(0, 12), 'exec sha prefix back to ABI 2');
  okExit(runCli(['verify'], { env: { HOME: fakeHome } }));
});

test('reinstalling the same sha256 is idempotent and keeps the prev stack intact', () => {
  const { root, srcDir } = makeBase();
  const v1 = wasm('idem-v1');
  const v2 = wasm('idem-v2');
  okExit(installModule(root, 'wkhush', v1, srcDir));
  okExit(updateModule(root, 'wkhush', v2, srcDir));
  const before = readReg(root);
  const r = updateModule(root, 'wkhush', v2, srcDir);
  okExit(r);
  assert(r.stdout.startsWith('unchanged wkhush'), `stdout says unchanged: ${r.stdout}`);
  assert(readFileSync(path.join(root, 'wkhush.wasm')).equals(v2), 'bytes still v2');
  const after = readReg(root);
  eq(after.modules.wkhush.prev.length, 1, 'prev length still 1');
  eq(after.modules.wkhush.prev[0].sha256, before.modules.wkhush.prev[0].sha256, 'prev unchanged');
  const baks = readdirSync(path.join(root, '.bak'));
  eq(baks.length, 1, 'single backup file');
  okExit(runCli(['verify', '--root', root]));
});

test('install resets the prev stack to the archived version while update preserves it', () => {
  const { root, srcDir } = makeBase();
  const v1 = wasm('sem-v1');
  const v2 = wasm('sem-v2');
  const v3 = wasm('sem-v3');
  const v4 = wasm('sem-v4');
  okExit(installModule(root, 'wkhush', v1, srcDir));
  okExit(updateModule(root, 'wkhush', v2, srcDir));
  okExit(updateModule(root, 'wkhush', v3, srcDir));
  eq(readReg(root).modules.wkhush.prev.length, 2, 'update kept 2 prev');
  okExit(installModule(root, 'wkhush', v4, srcDir));
  const reg = readReg(root);
  eq(reg.modules.wkhush.sha256, sha(v4), 'current v4');
  eq(reg.modules.wkhush.prev.length, 1, 'install reset prev to just the replaced version');
  eq(reg.modules.wkhush.prev[0].sha256, sha(v3), 'prev[0] is v3');
  okExit(runCli(['verify', '--root', root]));
});

test('corrupt registry.json is rejected and never overwritten', () => {
  const { root, srcDir } = makeBase();
  mkdirSync(root);
  const regPath = path.join(root, 'registry.json');
  writeFileSync(regPath, '{ not json');
  const v = wasm('corrupt-reg');
  const p = srcFile(srcDir, v);
  const r = runCli(['install', 'wkhush', p, '--sha256', sha(v), '--root', root]);
  failExit(r);
  assert(/registry/i.test(r.stderr + r.stdout), `mentions registry: ${r.stderr}`);
  eq(readFileSync(regPath, 'utf8'), '{ not json', 'corrupt registry untouched');
  assert(!existsSync(path.join(root, 'wkhush.wasm')), 'no module written');
  eq(readdirSync(root).sort().join(','), 'registry.json', 'no lock/temp left behind');
  failExit(runCli(['list', '--root', root]));
  failExit(runCli(['verify', '--root', root]));
});

test('help exits 0, unknown command and missing arguments exit 2 with usage', () => {
  const help = runCli(['--help']);
  okExit(help);
  assert(help.stdout.includes('usage:') && help.stdout.includes('wkpkg install'), 'help text');
  const unknown = runCli(['frobnicate']);
  failExit(unknown);
  eq(unknown.code, 2, 'unknown command exit 2');
  assert(unknown.stderr.includes('unknown command'), 'unknown command message');
  const missing = runCli(['install', 'wkhush']);
  failExit(missing);
  eq(missing.code, 2, 'missing arguments exit 2');
  assert(missing.stderr.includes('usage:'), 'usage shown on error');
  const version = runCli(['--version']);
  okExit(version);
  assert(/^wkpkg \d+\.\d+\.\d+/.test(version.stdout), 'version line');
});

// ---------------------------------------------------------------------------------------
// redteam regression (2026-12-29): F-01 fsync under --permission / F-07 uppercase sha256
// ---------------------------------------------------------------------------------------
test('F-01: install works under the Node Permission Model (fsync ERR_ACCESS_DENIED -> skip + warning)', () => {
  const { base, root, srcDir } = makeBase();
  const v1 = wasm('perm-fsync-v1');
  const h1 = sha(v1);
  const p = srcFile(srcDir, v1);
  const r = runCliWithPermission(['install', 'wkhush', p, '--sha256', h1, '--root', root], base);
  okExit(r, 'permission-mode install');
  assert(existsSync(path.join(root, 'wkhush.wasm')), 'installed under --permission');
  assert(readFileSync(path.join(root, 'wkhush.wasm')).equals(v1), 'bytes equal source');
  assert(/fsync skipped/i.test(r.stderr), `expected fsync warning on stderr: ${r.stderr}`);
  const rj = runCliWithPermission(['install', 'wkhush', p, '--sha256', h1, '--root', root, '--json'], base);
  okExit(rj, 'permission-mode install --json');
  const j = JSON.parse(rj.stdout);
  eq(j.ok, true, 'install --json ok');
  assert(Array.isArray(j.warnings) && j.warnings.includes('fsync_skipped'), `json warning flag: ${rj.stdout}`);
  okExit(runCliWithPermission(['verify', '--root', root], base), 'permission-mode verify');
});

test('F-01: a directory sync that fails any way after the rename does not fail the install', () => {
  if (PERMISSION_MODEL || useInProcess) skipTest('needs a child process with a preload');
  const { base, root, srcDir } = makeBase();
  const preload = path.join(base, 'dir-fsync-einval.cjs');
  writeFileSync(preload, `const fs = require('node:fs');
const real = fs.fsyncSync;
fs.fsyncSync = (fd) => {
  if (fs.fstatSync(fd).isDirectory()) throw Object.assign(new Error('EINVAL: fsync'), { code: 'EINVAL' });
  return real(fd);
};
require('node:module').syncBuiltinESMExports();
`);
  const v1 = wasm('dir-fsync-einval');
  const r = runCli(['install', 'wkhush', srcFile(srcDir, v1), '--sha256', sha(v1), '--root', root],
    { env: { NODE_OPTIONS: `--require=${preload}` } });
  okExit(r, 'install with a failing directory sync');
  assert(readFileSync(path.join(root, 'wkhush.wasm')).equals(v1), 'bytes equal source');
  okExit(runCli(['verify', '--root', root]), 'verify');
});

test('F-01: normal Node run has no fsync warning and no warnings field', () => {
  if (PERMISSION_MODEL) skipTest('suite is running under the Node Permission Model');
  const { root, srcDir } = makeBase();
  const r = installModule(root, 'wkhush', wasm('fsync-normal'), srcDir);
  okExit(r);
  assert(!/fsync skipped/i.test(r.stderr), `unexpected fsync warning: ${r.stderr}`);
  const rj = runCli(['list', '--root', root, '--json']);
  okExit(rj);
  const j = JSON.parse(rj.stdout);
  eq(j.warnings, undefined, 'warnings field absent when fsync works');
});

test('F-07: uppercase sha256 in registry.json is normalized to lowercase (verify + list + rollback)', () => {
  const { root, srcDir } = makeBase();
  const v1 = wasm('upper-v1');
  const v2 = wasm('upper-v2');
  okExit(installModule(root, 'wkhush', v1, srcDir));
  okExit(updateModule(root, 'wkhush', v2, srcDir));
  const regPath = path.join(root, 'registry.json');
  const reg = JSON.parse(readFileSync(regPath, 'utf8'));
  reg.modules.wkhush.sha256 = reg.modules.wkhush.sha256.toUpperCase();
  for (const p of reg.modules.wkhush.prev) p.sha256 = p.sha256.toUpperCase();
  writeFileSync(regPath, JSON.stringify(reg, null, 2) + '\n');
  const ver = runCli(['verify', '--root', root]);
  okExit(ver, 'verify must accept uppercase registry sha256');
  assert(ver.stdout.includes('OK wkhush'), `verify OK line: ${ver.stdout}`);
  const list = runCli(['list', '--root', root, '--json']);
  okExit(list);
  const j = JSON.parse(list.stdout);
  eq(j.modules[0].sha256, sha(v2), 'list sha256 lowercased');
  eq(j.modules[0].prev[0].sha256, sha(v1), 'prev sha256 lowercased');
  const rb = runCli(['rollback', 'wkhush', '--root', root]);
  okExit(rb, 'rollback must accept uppercase registry sha256');
  assert(readFileSync(path.join(root, 'wkhush.wasm')).equals(v1), 'rolled back to v1');
  eq(readReg(root).modules.wkhush.sha256, sha(v1), 'registry rewritten lowercase');
});

// ---------------------------------------------------------------------------------------
// summary
// ---------------------------------------------------------------------------------------
const passed = results.filter((r) => r.ok && !r.skipped).length;
const skipped = results.filter((r) => r.skipped).length;
const failed = results.filter((r) => !r.ok).length;
console.log(`# tests ${results.length}`);
console.log(`# pass ${passed}`);
console.log(`# skipped ${skipped}`);
console.log(`# fail ${failed}`);
cleanupTemps();
process.exitCode = failed === 0 ? 0 : 1;
