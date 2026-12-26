// Installed-software footprint for Windows runner desktops: baseline | save <dir> | restore <dir> | --selftest
// baseline (at boot, before the owner installs anything): records Program Files / ProgramData dirs, uninstall + Run
//   registry keys and services.  save: packs only what is NEW since baseline.  restore: replays it at the next boot.
// Not packed here: user profiles / AppData (Chrome travels separately via chrome.py), certificate stores, NPKI / *.pfx / *.p12 / *.key / *.der.
// Not replayable (reported as failed classes): kernel / file-system drivers, anything bound to the machine id.
// Node + reg.exe / sc.exe / robocopy, no npm packages.
import { spawn, spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

const UNINSTALL = ['HKLM\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\Uninstall', 'HKLM\\SOFTWARE\\WOW6432Node\\Microsoft\\Windows\\CurrentVersion\\Uninstall',
  'HKCU\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\Uninstall'];
const RUN = ['HKLM\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\Run', 'HKLM\\SOFTWARE\\WOW6432Node\\Microsoft\\Windows\\CurrentVersion\\Run',
  'HKCU\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\Run'];
const SERVICES = 'HKLM\\SYSTEM\\CurrentControlSet\\Services';
export const secretRx = /(\\NPKI\\|\\GPKI\\|\.(pfx|p12|key|der|pem)$|signPri|signCert|\\Cookies|\\User Data\\)/i;

export const packedName = d => d[0] + d.slice(2).replace(/[\\:]/g, '_');
export const stripBom = s => s.replace(/^\uFEFF/, '');
export const subkeys = (out, key) => {
  const depth = key.split('\\').length;
  return out.split(/\r?\n/).filter(l => l.startsWith('HKEY_') && l.split('\\').length === depth + 1);
};

const expand = s => s.replace(/%([^%]+)%/g, (m, n) => {
  const k = Object.keys(process.env).find(e => e.toUpperCase() === n.toUpperCase());
  return k ? process.env[k] : m;
});
const unq = s => s.slice(1, -1).replace(/\\(["\\])/g, '$1');
// Values of the first key in a `reg export` file: strings as is (expandable ones expanded unless raw), dwords as numbers.
export function parseReg(text, { raw = false } = {}) {
  const first = stripBom(text).split(/^\[/m)[1] ?? '';
  const body = first.slice(first.indexOf('\n') + 1).replace(/,\\\r?\n\s*/g, ',');
  const values = {};
  for (const m of body.matchAll(/^("(?:\\.|[^"\\])*"|@)=("(?:\\.|[^"\\])*"|[^\r\n]*)/gm)) {
    const name = m[1] === '@' ? '' : unq(m[1]), v = m[2];
    if (v.startsWith('"')) values[name] = unq(v);
    else if (v.startsWith('dword:')) values[name] = parseInt(v.slice(6), 16);
    else if (v.startsWith('hex(2):')) {
      const s = Buffer.from(v.slice(7).split(',').filter(Boolean).map(h => parseInt(h, 16))).toString('utf16le').replace(/\0+$/, '');
      values[name] = raw ? s : expand(s);
    }
  }
  return values;
}

// A Services key -> what to record: a Win32 service, a driver, or nothing.
export function classify(name, v) {
  if (v.Type & 0x30) return { service: { name, display: v.DisplayName ?? name, bin: v.ImagePath ?? '', start: { 2: 'Auto', 3: 'Manual', 4: 'Disabled' }[v.Start] ?? 'Manual' } };
  if (v.Type & 0x0B) return { driver: name };
  return {};
}

const exec = (exe, args) => spawnSync(exe, args, { encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 });
const ok = (exe, args) => spawnSync(exe, args, { stdio: 'ignore' }).status === 0;
function readKey(key, opts) {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'fp-'));
  try {
    const f = path.join(tmp, 'k.reg');
    return ok('reg', ['export', key, f, '/y']) ? parseReg(fs.readFileSync(f, 'utf16le'), opts) : {};
  } finally { fs.rmSync(tmp, { recursive: true, force: true }); }
}
const listKeys = key => { const r = exec('reg', ['query', key]); return r.status === 0 ? subkeys(r.stdout, key) : []; };

function isDir(p) { try { return fs.statSync(p).isDirectory(); } catch { return false; } }
function state() {
  const roots = [process.env.ProgramFiles, process.env['ProgramFiles(x86)'], process.env.ProgramData].filter(r => r && isDir(r));
  return {
    dirs: roots.flatMap(r => fs.readdirSync(r).map(n => path.join(r, n)).filter(isDir)),
    uninst: UNINSTALL.flatMap(listKeys),
    run: RUN.flatMap(k => Object.keys(readKey(k)).map(n => `${k}|${n}`)),
    svc: listKeys(SERVICES).map(k => k.slice(k.lastIndexOf('\\') + 1)),
  };
}
function files(dir) {
  let list;
  try { list = fs.readdirSync(dir, { withFileTypes: true }); } catch { return []; }
  return list.flatMap(e => e.isDirectory() ? files(path.join(dir, e.name)) : [path.join(dir, e.name)]);
}
const newOnly = (now, was) => { const seen = new Set((was ?? []).map(s => s.toLowerCase())); return now.filter(s => !seen.has(s.toLowerCase())); };
const readJson = f => JSON.parse(stripBom(fs.readFileSync(f, 'utf8')));
const arr = v => v == null ? [] : Array.isArray(v) ? v : [v];
const baseFile = () => path.join(process.env.RUNNER_TEMP, 'desktop-baseline.json');

function save(dir) {
  fs.mkdirSync(path.join(dir, 'files'), { recursive: true });
  const man = { dirs: [], reg: [], run: [], services: [], skipped: [] };
  let b = null;
  try { b = readJson(baseFile()); } catch (e) { console.log(`::warning::no software baseline (${e.message}) -- software layer left empty`); }
  if (b) {
    const n = state();
    for (const d of newOnly(n.dirs, b.dirs)) {
      const packed = `files\\${packedName(d)}`, dst = path.join(dir, packed);
      exec('robocopy', [d, dst, '/E', '/NFL', '/NDL', '/NJH', '/NJS', '/R:0', '/W:0', '/XF', '*.pfx', '*.p12', '*.key', '*.der', '*.pem', '/XD', 'NPKI', 'GPKI', 'User Data']);
      for (const f of files(dst)) if (secretRx.test(f)) fs.rmSync(f, { force: true });
      man.dirs.push({ path: d, packed });
    }
    let i = 0;
    for (const k of newOnly(n.uninst, b.uninst)) {
      const file = `reg${i++}.reg`;
      ok('reg', ['export', k, path.join(dir, file), '/y']);
      man.reg.push({ key: k, file });
    }
    for (const r of newOnly(n.run, b.run)) {
      const at = r.indexOf('|'), key = r.slice(0, at), name = r.slice(at + 1);
      man.run.push({ key, name, value: readKey(key)[name] });
    }
    for (const s of newOnly(n.svc, b.svc)) {
      const c = classify(s, readKey(`${SERVICES}\\${s}`, { raw: true }));
      if (c.service) man.services.push(c.service);
      else if (c.driver) man.skipped.push({ item: `driver:${s}`, class: 'kernel/file-system driver (not replayable)' });
    }
  }
  fs.writeFileSync(path.join(dir, 'manifest.json'), JSON.stringify(man, null, 2));
  console.log(`footprint: ${man.dirs.length} dirs, ${man.reg.length} uninstall keys, ${man.run.length} run entries, ${man.services.length} services, ${man.skipped.length} drivers skipped`);
}

function restore(dir) {
  const m = readJson(path.join(dir, 'manifest.json'));
  const done = [], failed = arr(m.skipped).map(s => `${s.item}: ${s.class}`);
  for (const d of arr(m.dirs)) {
    const r = exec('robocopy', [path.join(dir, d.packed), d.path, '/E', '/NFL', '/NDL', '/NJH', '/NJS', '/R:0', '/W:0']);
    if (r.status !== null && r.status < 8) done.push(`dir:${d.path}`); else failed.push(`dir:${d.path}: copy failed`);
  }
  for (const r of arr(m.reg)) { if (ok('reg', ['import', path.join(dir, r.file)])) done.push(`reg:${r.key}`); else failed.push(`reg:${r.key}: import failed`); }
  for (const r of arr(m.run)) {
    const key = r.key.replace(':', '');   // snapshots from the previous script spell the hive "HKLM:"
    const value = String(r.value ?? '');
    if (ok('reg', ['add', key, ...(r.name ? ['/v', r.name] : ['/ve']), '/t', 'REG_SZ', '/d', value, '/f'])) done.push(`run:${r.name}`);
    else failed.push(`run:${r.name}: registry write failed`);
  }
  for (const s of arr(m.services)) {
    const start = { Auto: 'auto', Manual: 'demand', Disabled: 'disabled' }[s.start] ?? 'demand';
    if (!ok('sc', ['query', s.name])) {
      const r = exec('sc', ['create', s.name, 'binPath=', s.bin, 'DisplayName=', s.display, 'start=', start]);
      if (r.status !== 0) { failed.push(`svc:${s.name}: ${(r.stdout || r.error?.message || '').trim().replace(/\s+/g, ' ')} (machine-bound or driver-dependent?)`); continue; }
    }
    if (start === 'auto') ok('sc', ['start', s.name]);
    done.push(`svc:${s.name}`);
  }
  for (const r of arr(m.run)) {
    const exe = String(r.value ?? '').replace(/^"([^"]+)".*$/, '$1').replace(/^(\S+\.exe).*$/i, '$1');
    if (exe && fs.existsSync(exe)) spawn(exe, [], { detached: true, stdio: 'ignore' }).on('error', () => {}).unref();
  }
  console.log(JSON.stringify({ restored: done, failed }));
}

async function selftest() {
  const { default: assert } = await import('node:assert/strict');
  assert.equal(packedName('C:\\Program Files\\Foo'), 'C_Program Files_Foo');
  assert.ok(secretRx.test('C:\\x\\NPKI\\a') && secretRx.test('C:\\x\\a.PFX') && secretRx.test('D:\\p\\User Data\\z'));
  assert.ok(!secretRx.test('C:\\x\\keyboard.exe'));   // failing control
  const hex = [...Buffer.from('%FPTEST%\\a.exe\0', 'utf16le')].map(b => b.toString(16).padStart(2, '0'));
  const reg = '\uFEFFWindows Registry Editor Version 5.00\r\n\r\n[HKEY_LOCAL_MACHINE\\S\\Run]\r\n"A b"="\\"C:\\\\x y\\\\a.exe\\" -q"\r\n' +
    `"E"=hex(2):${hex.slice(0, 6).join(',')},\\\r\n  ${hex.slice(6).join(',')}\r\n"Type"=dword:00000010\r\n\r\n[HKEY_LOCAL_MACHINE\\S\\Run\\Sub]\r\n"no"="1"\r\n`;
  process.env.FPTEST = 'C:\\t';
  assert.deepEqual(parseReg(reg), { 'A b': '"C:\\x y\\a.exe" -q', E: 'C:\\t\\a.exe', Type: 16 });
  assert.equal(parseReg(reg, { raw: true }).E, '%FPTEST%\\a.exe');
  assert.deepEqual(parseReg(''), {});
  assert.equal(classify('s', { Type: 16, Start: 2 }).service.start, 'Auto');
  assert.equal(classify('d', { Type: 1 }).driver, 'd');
  assert.deepEqual(classify('k', {}), {});
  assert.deepEqual(subkeys('\r\nHKEY_LOCAL_MACHINE\\S\\U\r\n    v    REG_SZ    1\r\nHKEY_LOCAL_MACHINE\\S\\U\\App\r\n', 'H\\S\\U'), ['HKEY_LOCAL_MACHINE\\S\\U\\App']);
  assert.deepEqual(newOnly(['A', 'b'], ['a']), ['b']);
  console.log('selftest PASS');
}

const [cmd, dir] = process.argv.slice(2);
if (cmd === '--selftest') await selftest();
else if (cmd === 'baseline') { fs.writeFileSync(baseFile(), JSON.stringify(state())); console.log('baseline recorded'); }
else if (cmd === 'save') save(dir);
else if (cmd === 'restore') restore(dir);
else { console.log('usage: footprint-win.mjs baseline | save <dir> | restore <dir>'); process.exitCode = 2; }
