// Counts every process one launcher command starts (Windows process-creation audit, event 4688), children of children included.
//   --before / --after : published launcher folders of main and of the change;  --core : the real wkappbot-core.exe
//   --selftest         : the event parsing and budget rules, runs anywhere
import { execFileSync, spawnSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { sleep, run, envWith, killImage } from './win-proc.mjs';

const unxml = s => s.replace(/&(lt|gt|quot|apos|amp|#x[0-9a-f]+|#\d+);/gi, (_, e) =>
  e[0] === '#' ? String.fromCodePoint(Number(e[1].toLowerCase() === 'x' ? `0x${e.slice(2)}` : e.slice(1))) : { lt: '<', gt: '>', quot: '"', apos: "'", amp: '&' }[e.toLowerCase()]);

export function parseEvents(xml) {
  return [...xml.matchAll(/<Event[ >][\s\S]*?<\/Event>/g)].map(([ev]) => {
    const x = { record: Number(/<EventRecordID>(\d+)<\/EventRecordID>/.exec(ev)?.[1] ?? 0) };
    for (const m of ev.matchAll(/<Data Name=(['"])(\w+)\1\s*(?:\/>|>([\s\S]*?)<\/Data>)/g)) x[m[2]] = unxml(m[3] ?? '');
    return x;
  }).sort((a, b) => a.record - b.record);
}

// The processes started by rootPid (itself included), in creation order, one printable line each.
export function ownProcesses(events, rootPid, root) {
  const ours = new Map();
  const rootRe = new RegExp(root.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'), 'gi');
  for (const x of events) {
    const id = Number(x.NewProcessId), parent = Number(x.ProcessId);
    if (id !== rootPid && !ours.has(parent)) continue;
    const cl = String(x.CommandLine ?? '').replace(rootRe, '.').slice(0, 130);
    const from = id === rootPid ? 'caller' : path.win32.basename(x.ParentProcessName ?? '');
    ours.set(id, `${path.win32.basename(x.NewProcessName ?? '')} parent=${from} :: ${cl}`);
  }
  return [...ours.values()];
}

export function budget(label, lines, rc) {
  const cmds = lines.filter(v => /^cmd\.exe /i.test(v)).length;
  const refused = label.startsWith('refused-');
  const limit = refused || label.startsWith('version-') ? 1 : 0;
  return { cmds, ok: cmds === 0 && (limit === 0 || lines.length === limit) && (!refused || rc === 3) };
}

const argv = process.argv.slice(2);
const opt = n => { const i = argv.indexOf(`--${n}`); return i < 0 || !argv[i + 1] ? '' : path.resolve(argv[i + 1]); };

if (argv.includes('--selftest')) {
  const { default: assert } = await import('node:assert/strict');
  const ev = (rec, id, parent, name, cl) => `<Event xmlns='x'><System><EventRecordID>${rec}</EventRecordID></System><EventData>` +
    `<Data Name='NewProcessId'>${id}</Data><Data Name='ProcessId'>${parent}</Data><Data Name='NewProcessName'>C:\\t\\${name}</Data>` +
    `<Data Name='ParentProcessName'>C:\\t\\p.exe</Data><Data Name='CommandLine'>${cl}</Data></EventData></Event>`;
  const xml = ev(2, '0x20', '0x10', 'cmd.exe', 'cmd /c &quot;x&quot;') + ev(1, '0x10', '0x1', 'wkappbot.exe', 'C:\\T\\lpc\\a') + ev(3, '0x99', '0x98', 'other.exe', 'o');
  const lines = ownProcesses(parseEvents(xml), 16, 'C:\\t\\lpc');
  assert.deepEqual(lines, ['wkappbot.exe parent=caller :: .\\a', 'cmd.exe parent=p.exe :: cmd /c "x"']);
  assert.equal(budget('version-cold', lines.slice(0, 1), 0).ok, true);
  assert.equal(budget('version-cold', lines, 0).ok, false);        // failing control: a cmd.exe child
  assert.equal(budget('refused-ask', lines.slice(0, 1), 0).ok, false);   // refused must exit 3
  assert.equal(budget('refused-ask', lines.slice(0, 1), 3).ok, true);
  console.log('selftest PASS');
  process.exit(0);
}

const before = opt('before'), after = opt('after'), core = opt('core');
if (!after) { console.log('usage: launcher-process-count.mjs --before DIR --after DIR --core EXE (CI only)'); process.exit(0); }
const temp = path.resolve(process.env.RUNNER_TEMP);
const tool = (exe, args) => {
  const r = spawnSync(exe, args, { encoding: 'utf8' });
  if (r.status !== 0) console.log(`WARN ${exe} exited ${r.status}: ${(r.stderr || r.error?.message || '').trim()}`);
};
tool('auditpol', ['/set', '/subcategory:{0CCE922B-69AE-11D9-BED3-505054503030}', '/success:enable']);
tool('reg', ['add', 'HKLM\\Software\\Microsoft\\Windows\\CurrentVersion\\Policies\\System\\Audit', '/v', 'ProcessCreationIncludeCmdLine_Enabled', '/t', 'REG_DWORD', '/d', '1', '/f']);
const root = path.join(temp, 'lpc');
let afterFails = 0;
const env = envWith({}, ['WKAPPBOT_WORKER']);
const stopOurs = async () => { killImage('wkappbot', 'wkappbot-core'); await sleep(2000); };

async function measure(variant, label, exe, args) {
  const since = new Date().toISOString();
  await sleep(300);
  const r = await run(exe, args, { cwd: temp, env, drainMs: 5000, keepPartial: true });
  await sleep(8000);   // background starts that happen after the command returned count too
  let xml = '';
  try {
    xml = execFileSync('wevtutil', ['qe', 'Security', `/q:*[System[(EventID=4688) and TimeCreated[@SystemTime>='${since}']]]`, '/f:xml'],
      { encoding: 'utf8', maxBuffer: 256 * 1024 * 1024 });
  } catch (e) { console.log(`WARN wevtutil: ${e.message}`); }
  const lines = ownProcesses(parseEvents(xml), r.pid, root);
  console.log(`RESULT ${variant} ${label} processes=${lines.length} rc=${r.rc} outBytes=${r.out.length}`);
  for (const v of lines) console.log(`PROC ${variant} ${label} ${v}`);
  if (variant === 'after') {
    const { cmds, ok } = budget(label, lines, r.rc);
    console.log(`RESULT after ${label}-no-cmd-and-within-budget ${ok ? 'PASS' : 'FAIL'} cmd=${cmds} processes=${lines.length}`);
    if (!ok) afterFails++;
  }
}

for (const variant of ['before', 'after']) {
  const dir = variant === 'before' ? before : after;
  const inst = path.join(root, variant, 'inst');
  const skills = path.join(inst, 'wkappbot.hq', 'skills');
  fs.mkdirSync(skills, { recursive: true });
  const exe = path.join(inst, 'wkappbot.exe');
  fs.copyFileSync(path.join(dir, 'wkappbot.exe'), exe);
  fs.copyFileSync(core, path.join(inst, 'wkappbot-core.exe'));
  fs.writeFileSync(path.join(inst, '.wkappbot-code-install'), 'qa\r\n');
  if (fs.existsSync('skills')) fs.cpSync('skills', skills, { recursive: true, force: true });
  const list = (await run(exe, ['skill', 'list'], { keepPartial: true })).out;
  await stopOurs();
  const id = /^\s*(?:[-*]\s*)?([a-z][a-z0-9]+(?:-[a-z0-9]+){2,})/m.exec(list)?.[1] ?? 'grap';
  console.log(`skill read id used: ${id}`);
  for (const [name, args] of [['version', ['--version']], ['skill-read', ['skill', 'read', id]], ['skill-list', ['skill', 'list']]]) {
    await stopOurs();
    await measure(variant, `${name}-cold`, exe, args);
    await measure(variant, `${name}-again`, exe, args);
  }
  if (variant === 'after') {
    await measure(variant, 'refused-ask', exe, ['ask', 'gpt', 'qa']);
    await measure(variant, 'refused-only-core-ask', exe, ['--only-core', 'ask', 'gpt', 'qa']);
  }
  await stopOurs();
}
console.log(`RESULT process-summary after-fails=${afterFails}`);
process.exit(afterFails ? 1 : 0);
