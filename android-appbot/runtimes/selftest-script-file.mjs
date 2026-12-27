// Selftest for a script file on the phone: the JavaScript bootstrap (node-boot.js) and the Python prelude (wkpython.c)
// are run here with the host's node and python3. The launchers themselves (libwknode, libwkpython) are not run: they
// need the Android NDK build. Run: node runtimes/selftest-script-file.mjs   (prints RESULT n/N)
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const boot = join(here, 'node-boot.js');
const cFile = join(here, 'wkpython.c');
const dir = mkdtempSync(join(tmpdir(), 'wk-script-file-'));
const encodeArgs = (args) => args.map((a) => '\u0001' + a).join('');

function bootNode({ judged, file, args, env = {} }) {
  const run = spawnSync(process.execPath, [boot], {
    input: dir + '\0' + judged,
    env: { PATH: process.env.PATH, ...(file === undefined ? {} : { WKRT_FILE: file, WKRT_ARGV: encodeArgs(args) }), ...env },
    encoding: 'utf8',
  });
  return { out: run.stdout, err: run.stderr, code: run.status };
}

// The prelude is the C string literal in wkpython.c; read it from there so the test checks the shipped text.
function preludeFromC() {
  const text = readFileSync(cFile, 'utf8');
  const start = text.indexOf('script_prelude[] =');
  assert.ok(start >= 0, 'script_prelude is in wkpython.c');
  const block = text.slice(start, text.indexOf(';\n', start));
  const literals = [...block.matchAll(/"((?:[^"\\]|\\.)*)"/g)].map((m) => m[1]);
  return literals.join('').replace(/\\(.)/g, (_, c) => (c === 'n' ? '\n' : c));
}

const cases = [];
const check = (name, fn) => cases.push([name, fn]);

check('a script runs with its arguments, __filename and __dirname as on a desktop', () => {
  const file = join(dir, 'a.js');
  const r = bootNode({ judged: 'console.log(JSON.stringify([process.argv.slice(1), __filename, __dirname]))', file, args: ['b', '-x', 'c d'] });
  assert.equal(r.code, 0, r.err);
  assert.equal(r.out.trim(), JSON.stringify([[file, 'b', '-x', 'c d'], file, dir]));
});

check('an empty argument survives (the ^A encoding)', () => {
  const file = join(dir, 'e.js');
  const r = bootNode({ judged: 'console.log(JSON.stringify(process.argv.slice(2)))', file, args: ['', 'z'] });
  assert.equal(r.out.trim(), JSON.stringify(['', 'z']));
});

check('a script with no arguments has an empty argv tail', () => {
  const file = join(dir, 'n.js');
  const r = bootNode({ judged: 'console.log(process.argv.length)', file, args: [] });
  assert.equal(r.out.trim(), '2');
});

check('built-in modules load from a script', () => {
  const file = join(dir, 'p.js');
  const r = bootNode({ judged: "console.log(require('node:path').basename(__filename))", file, args: [] });
  assert.equal(r.out.trim(), 'p.js', r.err);
});

check('a local file next to the script is refused and is not loaded', () => {
  writeFileSync(join(dir, 'neighbor.js'), "console.log('LOADED')");
  const file = join(dir, 'r.js');
  const judged = "try { require('./neighbor') } catch (e) { console.log(e.message) }";
  const r = bootNode({ judged, file, args: [] });
  assert.match(r.out, /refused on the phone/);
  assert.doesNotMatch(r.out, /LOADED/);
});

check('a judged local module runs its judged bytes, not the file on disk', () => {
  writeFileSync(join(dir, 'jm1.js'), "module.exports = 'ON DISK'");
  const judgedModules = JSON.stringify([{ path: join(dir, 'jm1.js'), text: "module.exports = 'JUDGED'" }]);
  const r = bootNode({ judged: "console.log(require('./jm1.js'))", file: join(dir, 'jmain.js'), args: [], env: { WKRT_MODULES: judgedModules } });
  assert.equal(r.out.trim(), 'JUDGED', r.err);
});

check('a judged module that requires another judged module runs both judged texts', () => {
  const judgedModules = JSON.stringify([
    { path: join(dir, 'jm2.js'), text: "module.exports = 'two+' + require('./jm3')" },
    { path: join(dir, 'jm3.cjs'), text: "module.exports = 'three'" },
  ]);
  const r = bootNode({ judged: "console.log(require('./jm2'))", file: join(dir, 'jmain2.js'), args: [], env: { WKRT_MODULES: judgedModules } });
  assert.equal(r.out.trim(), 'two+three', r.err);
});

check('a local file that is on disk but not judged is refused', () => {
  writeFileSync(join(dir, 'unjudged.js'), "console.log('LOADED-UNJUDGED')");
  const judgedModules = JSON.stringify([{ path: join(dir, 'other.js'), text: "module.exports = 1" }]);
  const r = bootNode({ judged: "try { require('./unjudged') } catch (e) { console.log(e.message) }", file: join(dir, 'umain.js'), args: [], env: { WKRT_MODULES: judgedModules } });
  assert.match(r.out, /refused on the phone/);
  assert.doesNotMatch(r.out, /LOADED-UNJUDGED/);
});

check('stdin of a script is the end of file (the request was the only input)', () => {
  const r = bootNode({ judged: "console.log(JSON.stringify(require('node:fs').readFileSync(0, 'utf8')))", file: join(dir, 'in.js'), args: [] });
  assert.equal(r.out.trim(), '""', r.err);
});

check('a judged local file is still refused by import(), never loaded from disk', () => {
  writeFileSync(join(dir, 'jm4.js'), "console.log('LOADED-DISK-JM4')");
  const judgedModules = JSON.stringify([{ path: join(dir, 'jm4.js'), text: "console.log('LOADED-JUDGED-JM4')" }]);
  const r = bootNode({ judged: "import('./jm4.js').then(() => console.log('LOADED-BY-IMPORT'), (e) => console.log('REFUSED ' + e.message))", file: join(dir, 'jmain4.js'), args: [], env: { WKRT_MODULES: judgedModules } });
  assert.match(r.out, /REFUSED/, r.err);
  assert.doesNotMatch(r.out, /LOADED/);
});

check('a dynamic import() of a local file is refused and is not loaded', () => {
  writeFileSync(join(dir, 'esm-neighbor.mjs'), "console.log('LOADED-ESM')");
  const file = join(dir, 'imp.js');
  const judged = "import('./esm-neighbor.mjs').then(() => console.log('LOADED-ESM-BY-IMPORT'), (e) => console.log('REFUSED ' + e.message))";
  const r = bootNode({ judged, file, args: [] });
  assert.match(r.out, /REFUSED/, r.err);
  assert.doesNotMatch(r.out, /LOADED/);
});

check('a dynamic import() of a built-in module still loads', () => {
  const r = bootNode({ judged: "import('node:path').then(() => console.log('BUILTIN-OK'))", file: join(dir, 'st.js'), args: [] });
  assert.equal(r.out.trim(), 'BUILTIN-OK', r.err);
});

check('a package (not built in) is refused too', () => {
  const r = bootNode({ judged: "try { require('left-pad') } catch (e) { console.log('refused') }", file: join(dir, 'k.js'), args: [] });
  assert.equal(r.out.trim(), 'refused');
});

check('the code that runs is the judged text, not the file on disk', () => {
  const file = join(dir, 'swap.js');
  writeFileSync(file, "console.log('ON DISK')");
  const r = bootNode({ judged: "console.log('JUDGED')", file, args: [] });
  assert.equal(r.out.trim(), 'JUDGED');
});

check('a run with no script file still runs -e code (WKRT_CODE)', () => {
  const r = spawnSync(process.execPath, [boot], { env: { PATH: process.env.PATH, WKRT_CODE: 'console.log(1+1)' }, encoding: 'utf8' });
  assert.equal(r.stdout.trim(), '2');
});

check('python prelude sets __file__ and sys.argv, and removes its variables from the environment', () => {
  const prelude = preludeFromC();
  const code = prelude + "import os, sys\nprint(sys.argv, __file__, 'WKRT_FILE' in os.environ, 'WKRT_ARGV' in os.environ)\n";
  const file = join(dir, 'a.py');
  const r = spawnSync('python3', ['-I', '-c', code], {
    env: { WKRT_FILE: file, WKRT_ARGV: encodeArgs(['b', '-x']) },
    encoding: 'utf8',
  });
  assert.equal(r.status, 0, r.stderr);
  assert.equal(r.stdout.trim(), `['${file}', 'b', '-x'] ${file} False False`);
});

check('python prelude keeps an empty argument', () => {
  const code = preludeFromC() + 'import sys\nprint(sys.argv[1:])\n';
  const r = spawnSync('python3', ['-I', '-c', code], { env: { WKRT_FILE: join(dir, 'e.py'), WKRT_ARGV: encodeArgs(['', 'z']) }, encoding: 'utf8' });
  assert.equal(r.stdout.trim(), "['', 'z']");
});

let passed = 0;
for (const [name, fn] of cases) {
  try {
    fn();
    passed++;
    console.log(`PASS ${name}`);
  } catch (e) {
    console.log(`FAIL ${name}: ${e.message.split('\n').slice(0, 4).join(' | ')}`);
  }
}
console.log(`RESULT ${passed}/${cases.length}`);
process.exitCode = passed === cases.length ? 0 : 1;
