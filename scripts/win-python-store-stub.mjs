// Store python stub first, every real python hidden: a fresh Windows 11 where the only "python" is the
// App execution alias (owner 2026-11-09: the harness install failed with code 49 there).
// - python.exe / python3.exe in %LOCALAPPDATA%\Microsoft\WindowsApps (the image's own stub if present,
//   else a stand-in with the same rc 9009 and the Store message);
// - real pythons hidden: PATH entries (process, machine, user), the py launcher, the tool cache, PEP 514 keys;
// - the job PATH (GITHUB_ENV) and the user PATH end with WindowsApps, as on a real machine;
// - fails if python3 -c "print(3)" still prints 3 (the leg would not test the stub).
// Writes "stub=<image|built> rc=<n>" to $RUNNER_TEMP\stub.txt. Run it from `shell: cmd`: Git Bash adds its own
// folders to PATH, and they would land in the job PATH this writes.
// --check      : only the leg check (exit 1 while a real python3 is reachable); the failing control.
// --fresh-path : only print the machine;user PATH a new terminal would get.  --self-test : pure helpers only.
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';

const MACHINE = 'HKLM\\SYSTEM\\CurrentControlSet\\Control\\Session Manager\\Environment';
const USER = 'HKCU\\Environment';
export const keepPath = s => String(s).split(';').filter(e => e && !/\\python|\\pyenv|\\pipx|WindowsApps/i.test(e));
export const expand = (s, env) => s.replace(/%([^%;]+)%/g, (m, n) => {
  const k = Object.keys(env).find(x => x.toLowerCase() === n.toLowerCase());
  return k ? env[k] : m;
});
export const regValue = text => /^\s+Path\s+REG_(?:EXPAND_)?SZ\s+(.*?)\s*$/im.exec(text)?.[1] ?? '';

const reg = args => spawnSync('reg', args, { encoding: 'utf8' });
function regMust(args) { const r = reg(args); if (r.status !== 0) throw new Error(`reg ${args[0]} ${args[1]} failed: ${r.stderr || r.error}`); }
const getPath = key => expand(regValue(reg(['query', key, '/v', 'Path']).stdout || ''), process.env);
const setPath = (key, v) => regMust(['add', key, '/v', 'Path', '/t', 'REG_SZ', '/d', v.endsWith('\\') ? `${v};` : v, '/f']);
export const freshPath = () => `${getPath(MACHINE)};${getPath(USER)}`;

// What python3 answers from the current PATH; "3" means a real python is still reachable.
function probe() {
  const r = spawnSync(process.env.ComSpec, ['/d', '/c', 'python3', '-c', 'print(3)'], { encoding: 'utf8' });
  if (r.error) throw r.error;
  return { rc: r.status, out: `${r.stdout}${r.stderr}`.trim() };
}

function check() {
  const { rc, out } = probe();
  console.log(`python3 -c print(3) -> rc=${rc} '${out.split('\n')[0]}'`);
  if (out === '3') { console.log('a real python is reachable'); process.exit(1); }
}

function main() {
  const wa = path.join(process.env.LOCALAPPDATA, 'Microsoft', 'WindowsApps');
  fs.mkdirSync(wa, { recursive: true });
  const present = f => { try { fs.lstatSync(f); return true; } catch (e) { return e.code !== 'ENOENT'; } };
  const kind = present(path.join(wa, 'python.exe')) ? 'image' : 'built';
  if (kind === 'built') {
    const src = path.join(process.env.RUNNER_TEMP, 'store-stub.cs');
    fs.writeFileSync(src, 'using System; public static class StoreStub { public static int Main(string[] a) { Console.Error.WriteLine("Python was not found; run without arguments to install from the Microsoft Store, or disable this shortcut from Settings > Apps > Advanced app settings > App execution aliases."); return 9009; } }');
    const csc = path.join(process.env.SystemRoot, 'Microsoft.NET', 'Framework64', 'v4.0.30319', 'csc.exe');
    for (const n of ['python.exe', 'python3.exe']) {
      const r = spawnSync(csc, ['/nologo', '/target:exe', `/out:${path.join(wa, n)}`, src], { stdio: 'inherit' });
      if (r.status !== 0) throw new Error(`csc failed for ${n} (rc ${r.status})`);
    }
  }
  for (const f of ['C:\\Windows\\py.exe', 'C:\\Windows\\pyw.exe', 'C:\\hostedtoolcache\\windows\\Python', 'C:\\Python']) {
    if (fs.existsSync(f)) fs.renameSync(f, `${f}.hidden`);
  }
  for (const k of ['HKLM\\SOFTWARE\\Python', 'HKCU\\SOFTWARE\\Python', 'HKLM\\SOFTWARE\\WOW6432Node\\Python']) {
    if (reg(['query', k]).status === 0) regMust(['delete', k, '/f']);
  }
  const keep = keepPath(process.env.PATH);
  setPath(MACHINE, keepPath(getPath(MACHINE)).join(';'));
  setPath(USER, [...keepPath(getPath(USER)), wa].join(';'));
  const next = [...keep, wa].join(';');
  fs.appendFileSync(process.env.GITHUB_ENV, `PATH=${next}\n`);
  process.env.PATH = next;
  const { rc, out: o } = probe();
  console.log(`stub=${kind} at ${wa}; python3 -c print(3) -> rc=${rc} '${o}'`);
  if (o === '3') { console.log('::error::a real python is still reachable: the leg would not test the stub'); process.exit(1); }
  fs.writeFileSync(path.join(process.env.RUNNER_TEMP, 'stub.txt'), `stub=${kind} rc=${rc}\r\n`);
}

function selfTest() {
  assert.deepEqual(keepPath('C:\\a;;C:\\Python312;C:\\x\\pipx\\bin;C:\\U\\Microsoft\\WindowsApps;D:\\b'), ['C:\\a', 'D:\\b']);
  assert.equal(expand('%systemroot%\\s;%NOPE%', { SystemRoot: 'C:\\Windows' }), 'C:\\Windows\\s;%NOPE%');
  assert.equal(regValue('\r\nHKEY_CURRENT_USER\\Environment\r\n    Path    REG_EXPAND_SZ    C:\\a b;%X%\r\n\r\n'), 'C:\\a b;%X%');
  assert.equal(regValue('ERROR: not found'), '');
  console.log('self-test OK');
}

if (process.argv[1] && path.basename(process.argv[1]) === 'win-python-store-stub.mjs') {
  if (process.argv.includes('--self-test')) selfTest();
  else if (process.argv.includes('--check')) check();
  else if (process.argv.includes('--fresh-path')) console.log(freshPath());
  else main();
}
