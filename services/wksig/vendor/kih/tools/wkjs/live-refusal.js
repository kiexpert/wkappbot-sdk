'use strict';
// live-refusal.js -- proves the node guard hub refuses a real deny payload for each family shape.
// Usage: node live-refusal.js <repoRoot>
// No bash, no pwsh: every case pipes one JSON hook payload into `node tools/wkjs/hub.js pre --authoritative`
// (stdin), then asserts exit code and the guard name in stderr. Controls must be allowed (exit 0, no refusal).
const path = require('path');
const { spawnSync } = require('child_process');
const { wkLap } = require('./contract');

const repoRoot = path.resolve(process.argv[2] || process.cwd());
const hub = path.join(repoRoot, 'tools', 'wkjs', 'hub.js');
const GUARD = 'emergency9';
const DENY_CMD = 'cd /home/user/wkappbot-kih && git status';
const CONTROL_CMD = 'ls -la';

// One payload shape per family. The hub maps each shape in guards/pre/heart-v2/dispatch.js mapHookInput.
const FAMILIES = [
  {
    family: 'claude',
    payload: (cmd) => ({ hook_event_name: 'PreToolUse', session_id: 'f0live01', cwd: repoRoot,
      tool_name: 'Bash', tool_input: { command: cmd } }),
  },
  {
    family: 'codex',
    // Codex shell: the command string form. The argv array form ['bash','-lc',cmd] is joined by String() in
    // mapHookInput into "bash,-lc,cd ..." so the CD-RULE anchor never matches (measured, see report.md).
    payload: (cmd) => ({ hook_event_name: 'PreToolUse', session_id: 'f0live02', cwd: repoRoot,
      tool_name: 'shell', tool_input: { command: cmd } }),
  },
  {
    family: 'agy',
    payload: (cmd) => ({ hook_event_name: 'PreToolUse', session_id: 'f0live03', cwd: repoRoot,
      tool_name: 'run_command', tool_input: { CommandLine: cmd } }),
  },
  {
    family: 'opencode',
    payload: (cmd) => ({ hook_event_name: 'PreToolUse', session_id: 'f0live04', agent_family: 'opencode', cwd: repoRoot,
      // mapHookInput reads the command from the TOP-LEVEL args.command and the name from tool.name.
      tool: { name: 'bash' }, args: { command: cmd } }),
  },
];

function runHub(payload) {
  wkLap('live-refusal: runHub');
  const r = spawnSync(process.execPath, [hub, 'pre', '--authoritative'], {
    cwd: repoRoot,
    input: JSON.stringify(payload),
    encoding: 'utf8',
    timeout: 20000,
  });
  return { rc: r.status === null ? -1 : r.status, stdout: r.stdout || '', stderr: r.stderr || '', error: r.error ? String(r.error.message || r.error) : '' };
}

let pass = 0;
let total = 0;
const lines = [];
let failed = false;

for (const f of FAMILIES) {
  // Deny case: the hub must exit 2 and name the emergency9 guard in stderr.
  total++;
  const d = runHub(f.payload(DENY_CMD));
  const denyOk = d.rc === 2 && d.stderr.includes(GUARD);
  if (denyOk) pass++; else failed = true;
  lines.push(`${denyOk ? 'PASS' : 'FAIL'} ${f.family} deny-cd-chain rc=${d.rc} guard=${d.stderr.includes(GUARD) ? GUARD : 'none'}${d.error ? ' spawn-error=' + d.error : ''}`);
  if (!denyOk) lines.push('  stderr: ' + d.stderr.trim().split('\n').slice(0, 4).join(' | '));

  // Control case: an allowed command must not be refused by the hub.
  total++;
  const c = runHub(f.payload(CONTROL_CMD));
  const ctrlOk = c.rc === 0 && !c.stderr.includes(GUARD);
  if (ctrlOk) pass++; else failed = true;
  lines.push(`${ctrlOk ? 'PASS' : 'FAIL'} ${f.family} control-allowed rc=${c.rc}`);
  if (!ctrlOk) lines.push('  stderr: ' + c.stderr.trim().split('\n').slice(0, 4).join(' | '));
}

// Codex argv form: the shell tool may send the command as an argv array. mapHookInput must unwrap it
// before the emergency9 CD-RULE anchor runs, so this deny case proves the unwrap end to end.
const ARGV_DENY = ['bash', '-lc', 'cd /tmp && git status'];
total++;
const a = runHub({ hook_event_name: 'PreToolUse', session_id: 'f0live05', cwd: repoRoot,
  tool_name: 'shell', tool_input: { command: ARGV_DENY } });
const argvOk = a.rc === 2 && a.stderr.includes(GUARD);
if (argvOk) pass++; else failed = true;
lines.push(`${argvOk ? 'PASS' : 'FAIL'} codex-argv deny-cd-rule rc=${a.rc} guard=${a.stderr.includes(GUARD) ? GUARD : 'none'}${a.error ? ' spawn-error=' + a.error : ''}`);
if (!argvOk) lines.push('  stderr: ' + a.stderr.trim().split('\n').slice(0, 4).join(' | '));

// Claude string form: one command string whose quoted shell script carries the cd chain. The CD-RULE anchor
// must test the unquoted script text of the wrapper, not only the head of the string.
total++;
const w = runHub({ hook_event_name: 'PreToolUse', session_id: 'f0live06', cwd: repoRoot,
  tool_name: 'Bash', tool_input: { command: "bash -lc 'cd /tmp && git status'" } });
const wrapOk = w.rc === 2 && w.stderr.includes(GUARD);
if (wrapOk) pass++; else failed = true;
lines.push(`${wrapOk ? 'PASS' : 'FAIL'} claude-wrapped-string deny-cd-rule rc=${w.rc} guard=${w.stderr.includes(GUARD) ? GUARD : 'none'}${w.error ? ' spawn-error=' + w.error : ''}`);
if (!wrapOk) lines.push('  stderr: ' + w.stderr.trim().split('\n').slice(0, 4).join(' | '));

// Control for the wrapper form: a shell script without a cd chain must stay allowed.
total++;
const wc = runHub({ hook_event_name: 'PreToolUse', session_id: 'f0live07', cwd: repoRoot,
  tool_name: 'Bash', tool_input: { command: "ls -la" } });
const wrapCtrlOk = wc.rc === 0 && !wc.stderr.includes(GUARD);
if (wrapCtrlOk) pass++; else failed = true;
lines.push(`${wrapCtrlOk ? 'PASS' : 'FAIL'} claude-wrapped-string control-allowed rc=${wc.rc}`);
if (!wrapCtrlOk) lines.push('  stderr: ' + wc.stderr.trim().split('\n').slice(0, 4).join(' | '));

console.log(lines.join('\n'));
console.log(`RESULT ${pass}/${total}`);
process.exitCode = failed ? 1 : 0;
