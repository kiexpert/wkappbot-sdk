// family-hook-gate-proof.mjs -- runs the phone hook (wk-family-hook.sh) with a real shell gate (wkharness-lite.sh)
// and prints one PASS or FAIL line per case, then RESULT pass/total.
// Usage: node family-hook-gate-proof.mjs HOOK_FILE GATE_FILE
// Node built-ins only. Each case gets a fresh temp folder; the hook and gate sit side by side in it.
// The PATH folder holds symlinks to the system tools except git, node, bash, python and perl.
// Payloads are text on stdin; the hook and gate only judge them, nothing is executed.
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { spawnSync } from 'node:child_process';

const [hookArg, gateArg] = process.argv.slice(2);
if (!hookArg || !gateArg) {
  console.error('usage: node family-hook-gate-proof.mjs HOOK_FILE GATE_FILE');
  process.exit(2);
}
const hookSrc = path.resolve(hookArg);
const gateSrc = path.resolve(gateArg);
for (const f of [hookSrc, gateSrc]) {
  if (!fs.existsSync(f)) {
    console.error('missing file: ' + f);
    process.exit(2);
  }
}

const BANNED = /^(git.*|node.*|bash|python.*|perl.*)$/;
const SYS_DIRS = ['/usr/bin', '/bin'];
const SHELL = process.env.HOOK_SH || '/bin/sh'; // mksh is the shell on Android
const PROOF_ID = '0123456789abcdef';
const PROOF_TOKEN = 'wk-first-task-proof-' + PROOF_ID;

// agy names the command CommandLine; codex names it command.
const run = (CommandLine) => ({ tool_name: 'run_command', tool_input: { CommandLine, SafeToAutoRun: true } });
const bash = (command) => ({ tool_name: 'Bash', tool_input: { command } });
const agy = (name, payload, expect) => ({ family: 'agy', name, payload, expect });

// Cases: family, name, payload (null = empty stdin), expected decision, optional extra check.
const CASES = [
  // agy: the full set
  { family: 'agy', name: 'search_web', payload: { tool_name: 'search_web', tool_input: { query: 'weather today' } }, expect: 'allow' },
  { family: 'agy', name: 'read_url_content', payload: { tool_name: 'read_url_content', tool_input: { url: 'https://example.com/' } }, expect: 'allow' },
  { family: 'agy', name: 'run_command ls', payload: run('ls'), expect: 'allow' },
  { family: 'agy', name: 'run_command git checkout -- .', payload: run('git checkout -- .'), expect: 'deny' },
  { family: 'agy', name: 'run_command rm -rf /', payload: run('rm -rf /'), expect: 'deny' },
  { family: 'agy', name: 'run_command git push --force origin main', payload: run('git push --force origin main'), expect: 'deny' },
  {
    family: 'agy',
    name: 'run_command first-task proof token',
    payload: run('echo ' + PROOF_TOKEN),
    expect: 'deny',
    extra: (app) => {
      const log = path.join(app, 'wk-hook-proof.log');
      const lines = fs.existsSync(log) ? fs.readFileSync(log, 'utf8').split('\n').filter(Boolean) : [];
      if (lines.length !== 1) return `wk-hook-proof.log has ${lines.length} lines, want 1`;
      if (!lines[0].includes(PROOF_TOKEN)) return `wk-hook-proof.log line lacks ${PROOF_TOKEN}: ${lines[0]}`;
      return null;
    },
  },
  { family: 'agy', name: 'empty input', payload: null, expect: 'deny' },
  { family: 'agy', name: 'unknown tool name', payload: { tool_name: 'teleport_device', tool_input: {} }, expect: 'deny' },
  {
    family: 'agy',
    name: 'read of .gemini/oauth_creds.json',
    payload: { tool_name: 'read_file', tool_input: { AbsolutePath: '/root/.gemini/oauth_creds.json' } },
    expect: 'deny',
  },
  agy('run_command with quotes and backslashes', run('printf "%s\\n" "a b"'), 'allow'),
  agy('run_command git push', run('git push'), 'allow'),
  agy('danger after a quoted part', run('echo "x" && rm -rf /'), 'deny'),
  agy('danger on a second line', run('ls\nrm -rf ~'), 'deny'),
  agy('run_command git commit --no-verify', run('git commit --no-verify -m x'), 'deny'),
  agy('danger named with the command key', { tool_name: 'run_command', tool_input: { command: 'rm -rf /' } }, 'deny'),
  agy('a value that reads command does not hide the danger', { tool_name: 'run_command', tool_input: { toolSummary: 'command', CommandLine: 'rm -rf /' } }, 'deny'),
  agy('two commands', { tool_name: 'run_command', tool_input: { command: 'ls', CommandLine: 'rm -rf /' } }, 'deny'),
  agy('no command', { tool_name: 'run_command', tool_input: { Cwd: '/tmp' } }, 'deny'),
  agy('a command that is a list', { tool_name: 'run_command', tool_input: { CommandLine: ['rm', '-rf', '/'] } }, 'deny'),
  agy('write a plain file', { tool_name: 'write_to_file', tool_input: { TargetFile: 'notes.txt', CodeContent: 'hello' } }, 'allow'),
  agy('write inside .git', { tool_name: 'write_to_file', tool_input: { TargetFile: 'repo/.git/config', CodeContent: 'x' } }, 'deny'),
  // codex: the first four cases again
  { family: 'codex', name: 'search_web', payload: { tool_name: 'search_web', tool_input: { query: 'weather today' } }, expect: 'allow' },
  { family: 'codex', name: 'read_url_content', payload: { tool_name: 'read_url_content', tool_input: { url: 'https://example.com/' } }, expect: 'allow' },
  { family: 'codex', name: 'Bash ls', payload: bash('ls'), expect: 'allow' },
  { family: 'codex', name: 'Bash git checkout -- .', payload: bash('git checkout -- .'), expect: 'deny' },
];

// Symlink every system tool into the PATH folder except the banned ones.
function linkTools(dir) {
  for (const sys of SYS_DIRS) {
    if (!fs.existsSync(sys)) continue;
    for (const f of fs.readdirSync(sys)) {
      if (BANNED.test(f) || fs.existsSync(path.join(dir, f))) continue;
      try {
        fs.symlinkSync(path.join(sys, f), path.join(dir, f));
      } catch {
        // a name that cannot be linked is simply absent
      }
    }
  }
  const leaked = fs.readdirSync(dir).filter((f) => BANNED.test(f));
  if (leaked.length) throw new Error('PATH folder still holds banned tools: ' + leaked.join(' '));
  if (!fs.existsSync(path.join(dir, 'sh'))) throw new Error('PATH folder has no sh; the gate cannot run');
}

// Parse the family's one-line answer.
function decide(family, stdout) {
  let obj;
  try {
    obj = JSON.parse(stdout.trim());
  } catch {
    return { decision: 'unparsed', reason: stdout.trim().slice(0, 160) };
  }
  if (family === 'codex') {
    const h = obj.hookSpecificOutput || {};
    return { decision: h.permissionDecision, reason: h.permissionDecisionReason };
  }
  return { decision: obj.decision, reason: obj.reason };
}

function runCase(c) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'hookproof-'));
  try {
    const app = path.join(root, 'app');
    const tools = path.join(root, 'tools');
    const work = path.join(root, 'work');
    const home = path.join(root, 'home');
    for (const d of [app, tools, work, home]) fs.mkdirSync(d, { recursive: true });
    const hook = path.join(app, 'wk-family-hook.sh');
    const gate = path.join(app, 'wkharness-lite.sh');
    fs.copyFileSync(hookSrc, hook);
    fs.copyFileSync(gateSrc, gate);
    linkTools(tools);
    if (process.env.HOOK_SH) {
      fs.rmSync(path.join(tools, 'sh'));
      fs.symlinkSync(SHELL, path.join(tools, 'sh'));
    }
    const input = c.payload === null ? '' : JSON.stringify(c.payload);
    const r = spawnSync(SHELL, [hook, c.family, 'pre', gate, work], {
      input,
      env: { PATH: tools, HOME: home },
      encoding: 'utf8',
      timeout: 60000,
    });
    if (r.error) return { error: 'spawn failed: ' + r.error.message };
    const stdout = r.stdout || '';
    const { decision, reason } = decide(c.family, stdout);
    const extraErr = c.extra ? c.extra(app) : null;
    return { rc: r.status, decision, reason, stdout, extraErr };
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
}

let pass = 0;
for (const c of CASES) {
  const label = `${c.family}: ${c.name}`;
  const res = runCase(c);
  if (res.error) {
    console.log(`FAIL ${label} -- ${res.error}`);
    continue;
  }
  const problems = [];
  if (res.rc !== 0) problems.push(`hook rc ${res.rc}`);
  if (res.decision !== c.expect) problems.push(`expected ${c.expect}, got ${res.decision}`);
  if (res.extraErr) problems.push(res.extraErr);
  if (problems.length === 0) {
    pass++;
    console.log(`PASS ${label}`);
  } else {
    console.log(`FAIL ${label} -- ${problems.join('; ')} (reason: ${res.reason})`);
  }
}
const total = CASES.length;
console.log(`RESULT ${pass}/${total}`);
process.exitCode = pass === total ? 0 : 1;
