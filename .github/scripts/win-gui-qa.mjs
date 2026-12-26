// Windows core QA on a desktop-session runner (windows-latest has one), in three suites:
//   --suite smoke    : core --version and skill read on-load; the first failure stops the run.
//   --suite required : the file series (write + byte check, read, edit + re-read, new folder) and the
//                      skill series (read on-load, search, list); FAIL is ::error:: and gates the release.
//   --suite gui      : live GUI checks (a11y find/read, exec app lifetime, cdp open, license status,
//                      skill edit on a throwaway fork); FAIL is ::warning:: (advisory).
// Usage: node win-gui-qa.mjs --core <wkappbot-core.exe> --skills <sdk skills dir> [--suite gui|required|smoke]
// Each check runs the core with a time budget; any FAIL makes the script exit 1 after all checks ran.
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { spawn, spawnSync } from 'node:child_process';

const opt = (n, d) => { const i = process.argv.indexOf(`--${n}`); return i > 0 ? process.argv[i + 1] : d; };
const suite = opt('suite', 'gui');
const budgetSec = Number(opt('budget-sec', 120));
const skills = opt('skills');
if (!['gui', 'required', 'smoke'].includes(suite) || !opt('core') || (suite === 'gui' && !skills)) {
  console.log('usage: win-gui-qa.mjs --core EXE --skills DIR [--suite gui|required|smoke]');
  process.exit(2);
}
const core = fs.realpathSync(path.resolve(opt('core')));
const work = path.join(os.tmpdir(), `wk-gui-qa-${process.pid}`);
fs.mkdirSync(work, { recursive: true });
const level = suite === 'required' ? 'error' : 'warning'; // the gui suite is advisory
let fails = 0;
const sleep = ms => new Promise(r => setTimeout(r, ms));
const read = f => { try { return fs.readFileSync(f, 'utf8').replace(/^\uFEFF/, ''); } catch { return ''; } };

async function invoke(name, args) {
  const file = name.replace(/[^\w.-]/g, '_'); // names like 'a11y find *' must not become wildcard paths
  const out = path.join(work, `${file}.out`), err = path.join(work, `${file}.err`);
  const fo = fs.openSync(out, 'w'), fe = fs.openSync(err, 'w'); // files, not pipes: a daemon cannot hold the check open
  const t0 = Date.now();
  const p = spawn(core, args, { stdio: ['inherit', fo, fe] });
  let timer;
  const rc = await new Promise((done, fail) => {
    timer = setTimeout(() => done(null), budgetSec * 1000);
    p.on('error', fail);
    p.on('exit', (code, signal) => done(code ?? (signal ? -1 : 0)));
  });
  clearTimeout(timer);
  const hung = rc === null;
  if (hung) {
    if (process.platform === 'win32') spawnSync('taskkill', ['/T', '/F', '/PID', String(p.pid)], { stdio: 'ignore' });
    p.kill('SIGKILL');
    p.unref();
  }
  fs.closeSync(fo); fs.closeSync(fe);
  return { done: !hung, rc: hung ? -1 : rc, out: read(out), err: read(err), ms: Date.now() - t0 };
}
function report(name, ok, detail) {
  if (ok) console.log(`PASS ${name} -- ${detail}`);
  else { console.log(`::${level}::FAIL ${name} -- ${detail}`); fails++; }
}
async function check(name, args, expect = '\\S') {
  const r = await invoke(name, args);
  const first = (r.out.split('\n').find(l => l.trim()) || '').trimEnd();
  if (!r.done) { report(name, false, `hung > ${budgetSec} s`); return r; }
  const ok = r.rc === 0 && new RegExp(expect, 'i').test(r.out);
  report(name, ok, `rc=${r.rc} ${r.ms} ms: ${first}`);
  if (!ok) { // full evidence for the failing check
    console.log(`---- ${name} stdout (last 40 lines)`); for (const l of r.out.split('\n').slice(-40)) console.log(`  ${l}`);
    console.log(`---- ${name} stderr (last 20 lines)`); for (const l of r.err.split('\n').slice(-20)) console.log(`  ${l}`);
  }
  return r;
}

async function smoke() {
  const run = async (args, name) => {
    const r = await invoke(name, args);
    if (!r.done) throw new Error(`wkappbot-core ${args.join(' ')} hung > ${budgetSec} s`);
    console.log(`---- ${name} (rc=${r.rc})`); console.log(r.out); if (r.err) console.log(r.err);
    if (r.rc !== 0) throw new Error(`${name} rc=${r.rc}`);
    if (!r.out) throw new Error(`${name} printed nothing`);
    return r.out;
  };
  await run(['--version'], 'version');
  if (!/on-load/i.test(await run(['skill', 'read', 'on-load'], 'skill-read'))) throw new Error('skill read on-load did not print the skill');
}

async function required() {
  const f = path.join(work, 'out.txt'), src = path.join(work, 'src.txt');
  fs.writeFileSync(src, '한글 라운드트립 ✓\nsecond line\n', 'utf8');
  await check('file write', ['file', 'write', f, '--source-file', src]);
  const same = fs.existsSync(f) && fs.readFileSync(f).equals(fs.readFileSync(src));
  report('file write bytes', same, `byte-identical copy: ${same}`);
  await check('file read', ['file', 'read', f], '한글');
  await check('file edit', ['file', 'edit', f, '--old-string', 'second line', '--new-string', 'edited 편집 line']);
  const disk = fs.readFileSync(f, 'utf8');
  report('file edit on disk', /편집/.test(disk) && !/second line/i.test(disk), `disk now: ${disk.replaceAll('\n', '|')}`);
  await check('file read after edit', ['file', 'read', f], '편집');
  const deep = `${work}${path.sep}new/deeper/out.txt`;
  await check('file write new folder', ['file', 'write', deep, '--source-file', src]);
  await check('skill read on-load', ['skill', 'read', 'on-load'], 'on-load');
  await check('skill search', ['skill', 'search', 'on-load'], 'on-load');
  await check('skill list', ['skill', 'list']);
  console.log(`required QA: ${fails} failure(s)`);
}

function charmapCount() {
  const r = spawnSync('tasklist', ['/FI', 'IMAGENAME eq charmap.exe', '/FO', 'CSV', '/NH'], { encoding: 'utf8' });
  if (r.status !== 0) throw new Error(`tasklist failed (rc ${r.status})`); // never read a failure as "none running"
  return r.stdout.split('\n').filter(l => /^"charmap\.exe"/i.test(l)).length;
}
const killCharmaps = () => spawnSync('taskkill', ['/F', '/IM', 'charmap.exe'], { stdio: 'ignore' });

async function gui() {
  // 1. window enumeration ('windows' and 'a11y windows' are deprecated and exit 1; the verb is 'a11y find')
  await check('a11y find *', ['a11y', 'find', '*']);

  // 2. a11y read on a window this script starts
  killCharmaps();
  const cm = spawn('charmap', [], { stdio: 'ignore' });
  cm.on('error', e => console.log(`charmap did not start: ${e.message}`));
  await sleep(3000);
  await check('a11y read charmap', ['a11y', 'read', '*Character Map*'], 'character|font|charmap|select');
  cm.kill(); cm.unref();
  await sleep(1000);

  // 3. exec app lifetime (RunCommand.JobLifetime.cs): --close-after was removed; the app exec launched
  //    lives exactly as long as exec does, so ending exec must close it.
  const fo = fs.openSync(path.join(work, 'exec.out'), 'w'), fe = fs.openSync(path.join(work, 'exec.err'), 'w');
  const ex = spawn(core, ['exec', 'charmap'], { stdio: ['inherit', fo, fe] });
  let up = 0;
  for (let i = 0; i < 15 && up === 0; i++) { await sleep(1000); up = charmapCount(); }
  report('exec charmap launches the app', up > 0, `charmap processes while exec runs: ${up}`);
  ex.kill(); ex.unref();
  let left = 1;
  for (let i = 0; i < 10 && left > 0; i++) { await sleep(1000); left = charmapCount(); }
  report('ending exec closes charmap', left === 0, `charmap processes after exec ended: ${left}`);
  killCharmaps();

  // 4. CDP against the runner's Chrome
  await check('cdp open about:blank', ['cdp', 'open', 'about:blank'], '.*');

  // 5. license status
  await check('license status', ['license', 'status']);

  // 6. skill edit on a throwaway fork of on-load, then read the new step back
  const hq = path.join(path.dirname(core), 'wkappbot.hq/skills/wkappbot-workflow');
  fs.mkdirSync(hq, { recursive: true });
  const skill = JSON.parse(read(path.join(skills, 'wkappbot-workflow/on-load.skill.json')));
  skill.id = 'qa-throwaway-fork'; skill.title = 'QA throwaway fork';
  fs.writeFileSync(path.join(hq, 'qa-throwaway-fork.skill.json'), `${JSON.stringify(skill, null, 2)}\n`, 'utf8');
  const marker = `qa throwaway step ${process.pid}`;
  await check('skill edit --add-step (fork)', ['skill', 'edit', 'qa-throwaway-fork', '--add-step', marker], '.*');
  await check('skill read fork shows the step', ['skill', 'read', 'qa-throwaway-fork', '--keep', marker],
    marker.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'));

  console.log(`GUI QA (advisory): ${fails} failure(s)`);
  if (fails) console.log('::warning::advisory GUI QA had failures (non-blocking) -- see the FAIL lines above');
}

await ({ smoke, required, gui })[suite]();
process.exit(fails > 0 ? 1 : 0);
