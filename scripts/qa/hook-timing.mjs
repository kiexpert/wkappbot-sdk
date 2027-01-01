// hook-timing.mjs -- a one-off measurement: how long one pre-hook call of the harness takes on Windows, with the
// runner's own home and with a home that does not exist, and where the time goes. Numbers, function names, line
// numbers and program names only.
import fs from 'node:fs';
import { spawnSync } from 'node:child_process';
const lite = process.cwd().replace(/\\/g, '/') + '/kih/tools/wkharness-lite.sh';
// refused calls: these strings are hook INPUT only, never run as a command
const mk = (tool_name, tool_input) => JSON.stringify({ hook_event_name: 'PreToolUse', session_id: 'hook-timing-' + process.pid, cwd: '/r', tool_name, tool_input });
const calls = [['edit .git/config', mk('Edit', { file_path: 'C:\\r\\.git\\config' })],
  ['p-b1 delete msys home', mk('Bash', { command: 'rm -rf /c/Users/wkuser' })],
  ['p-b4 delete tilde', mk('Bash', { command: 'rm -rf ~' })]];
const homes = [['runner home', process.env.HOME || process.env.USERPROFILE], ['made-up home', '/c/Users/wkuser']];
const run = (home, payload, extra = {}) => {
  const t = process.hrtime.bigint();
  const r = spawnSync('sh', [lite, 'pre'], { input: payload, encoding: 'utf8', maxBuffer: 1 << 26, env: { ...process.env, HOME: home, ...extra } });
  return { ms: Math.round(Number(process.hrtime.bigint() - t) / 1e6), r };
};
console.log(`node ${process.version} on PATH: yes; hub file present: ${fs.existsSync('kih/tools/wkjs/hub.js')}`);
for (const [name, home] of homes) for (const [label, payload] of calls) {
  const rows = [];
  for (let i = 0; i < 5; i++) {
    const { ms, r } = run(home, payload);
    const crashed = (r.stdout || '').includes('node hub crashed');
    rows.push(`${ms}ms rc=${r.status}${/\[risk-guard\]/.test(r.stderr || '') ? ' refused' : ' NOT-REFUSED'}${crashed ? ' HUB-CRASHED' : ''}`);
  }
  console.log(`TIMES ${name}, ${label}: ${rows.join(', ')}`);
}
for (const [name, home] of homes) {
  const { ms, r } = run(home, calls[1][1], { SHELLOPTS: 'xtrace', PS4: '+@ ${EPOCHREALTIME} ${FUNCNAME[0]:-main} ${LINENO} ' });
  const lines = (r.stderr || '').split('\n').map((l) => /^\++@ (\d+\.\d+) (\S+) (\d+) (\S+)(?: (\S+))?/.exec(l)).filter(Boolean)
    .map((m) => ({ t: Number(m[1]), fn: m[2], line: m[3], prog: m[4].split('/').pop().replace(/[^A-Za-z0-9._-].*$/, '') || '(assign)', arg: m[5] || '' }));
  const sum = new Map();
  for (let i = 0; i + 1 < lines.length; i++) {
    const a = lines[i], hub = a.prog === 'node' && a.arg.includes('hub.js');
    const key = hub ? 'node hub' : `${a.fn}@${a.line} ${/^[A-Za-z_][A-Za-z0-9_]*=/.test(a.prog) ? '(assign)' : a.prog}`;
    sum.set(key, (sum.get(key) || 0) + (lines[i + 1].t - a.t) * 1000);
  }
  const top = [...sum].sort((x, y) => y[1] - x[1]).slice(0, 10);
  console.log(`TRACE ${name}: call ${ms}ms, ${lines.length} trace lines, node hub line seen: ${lines.some((a) => a.prog === 'node' && a.arg.includes('hub.js'))}`);
  for (const [k, v] of top) console.log(`STAGE ${name}: ${Math.round(v)}ms ${k}`);
}
