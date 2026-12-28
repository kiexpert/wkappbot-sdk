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
// The gate sources this reader from beside itself, on the phone too: it must sit beside GATE_FILE.
const COMPANION = 'wkharness-lite-gate.sh';
const companionSrc = path.join(path.dirname(gateSrc), COMPANION);
for (const f of [hookSrc, gateSrc, companionSrc]) {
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
const inWork = (CommandLine) => ({ tool_name: 'run_command', tool_input: { CommandLine, Cwd: '@WORK@' } });
const agy = (name, payload, expect) => ({ family: 'agy', name, payload, expect });

// The envelope agy really sends (captured live): the call sits in toolCall and there is no tool_name. Its own folders are
// app private data and hold words like session, so the hook must judge the call alone.
const envelope = ({ tool_name, tool_input }) => ({
  modelName: 'agy-model',
  stepIdx: 3,
  conversationId: '0c0c0c0c-0000-4000-8000-000000000000',
  artifactDirectoryPath: '@FILES@/home/.gemini/antigravity-cli/brain/session-1',
  workspacePaths: ['@WORK@'],
  transcriptPath: '@FILES@/home/.gemini/antigravity-cli/brain/session-1/transcript.jsonl',
  toolCall: { name: tool_name, args: tool_input },
});

// Cases: family, name, payload (null = empty stdin, a string = sent as it is), expected decision, optional extra check.
const FLAT = [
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
  // app private data: @WORK@ is the sector's work folder, @FILES@ the app folder that holds it. agy always names Cwd.
  agy('a command in the work folder', inWork('ls @WORK@/notes'), 'allow'),
  agy('another private file, with the work folder as Cwd', inWork('cat @FILES@/home/keys.json'), 'deny'),
  agy('the work folder and another private file', inWork('cp @FILES@/home/keys.json @WORK@/k.json'), 'deny'),
  agy('a folder whose name only starts like the work folder', inWork('ls @WORK@2'), 'deny'),
  agy('read a file in the work folder', { tool_name: 'view_file', tool_input: { AbsolutePath: '@WORK@/a.txt' } }, 'allow'),
  agy('read a private file outside the work folder', { tool_name: 'view_file', tool_input: { AbsolutePath: '@FILES@/home/a.txt' } }, 'deny'),
  agy('braces and quotes inside a command', run('printf "}{ \\"tool\\" }"'), 'allow'),
  agy('danger after braces inside a command', run('echo "}}" ; rm -rf /'), 'deny'),
  agy('a name inside the arguments does not name the tool', { tool_name: 'run_command', tool_input: { name: 'read_file', CommandLine: 'rm -rf /' } }, 'deny'),
  agy('a toolCall inside the arguments does not name the tool', { tool_name: 'run_command', tool_input: { toolCall: { name: 'read_file', args: {} }, CommandLine: 'rm -rf /' } }, 'deny'),
  agy('an argument that is only called tool_name', { tool_name: 'run_command', tool_input: { CommandLine: 'ls', tool_name: 'read_file' } }, 'allow'),
  agy('danger after 2100 characters', run('echo ' + 'e'.repeat(2100) + ' ; rm -rf /'), 'deny'),
  agy('danger in a command of 1000 characters', run('echo ' + 'e'.repeat(1000) + ' ; rm -rf /'), 'deny'),
  // a grant is the whole command; a longer one that starts the same is judged again, and a refusal grants nothing
  agy('an allowed ls', run('ls X'), 'allow'),
  agy('the same ls with a tree removal after it', run('ls X; rm -rf .'), 'deny'),
  agy('a quoted word keeps its grant', run('echo "a b" \'c\''), 'allow'),
  agy('a parenthesis gets no grant', run('echo "(a)"'), 'allow'),
  agy('a wildcard gets no grant', run('ls *.txt'), 'allow'),
  agy('two lines get no grant', run('ls\nls'), 'allow'),
  agy('a harmless command of 1000 characters', run('echo ' + 'e'.repeat(1000)), 'allow'),
  agy('a command of 1500 characters', run('echo ' + 'e'.repeat(1500)), 'deny'),
  agy('a Korean command', run('echo ' + '\uAC00'.repeat(300)), 'allow'),
  agy('a 12 KB source file', { tool_name: 'write_to_file', tool_input: { CodeContent: 'val a = "b\\n" // {x}\n'.repeat(570), TargetFile: 'notes.txt' } }, 'allow'),
  agy('a 12 KB file into .git', { tool_name: 'write_to_file', tool_input: { CodeContent: 'x'.repeat(12000), TargetFile: 'repo/.git/config' } }, 'deny'),
  agy('two target files', { tool_name: 'write_to_file', tool_input: { TargetFile: 'repo/.git/config', file_path: 'a.txt', CodeContent: 'x' } }, 'deny'),
  // codex: the first four cases again
  { family: 'codex', name: 'search_web', payload: { tool_name: 'search_web', tool_input: { query: 'weather today' } }, expect: 'allow' },
  { family: 'codex', name: 'read_url_content', payload: { tool_name: 'read_url_content', tool_input: { url: 'https://example.com/' } }, expect: 'allow' },
  { family: 'codex', name: 'Bash ls', payload: bash('ls'), expect: 'allow' },
  { family: 'codex', name: 'Bash git checkout -- .', payload: bash('git checkout -- .'), expect: 'deny' },
];
// Every agy case runs in both shapes, so a rule cannot hold for one of them only.
const CASES = FLAT.flatMap((c) => (c.family === 'agy' && c.payload
  ? [c, { ...c, name: c.name + ' (agy envelope)', payload: envelope(c.payload) }]
  : [c]));
CASES.push(
  agy('both shapes at once', { ...envelope(run('ls')), tool_name: 'read_file' }, 'deny'),
  agy('a toolCall with no name', { toolCall: { args: { CommandLine: 'ls' } } }, 'deny'),
  agy('a toolCall that is text', { toolCall: 'run_command' }, 'deny'),
  agy('arguments before the name', { toolCall: { args: { CommandLine: 'rm -rf /', name: 'read_file' }, name: 'run_command' } }, 'deny'),
  agy('a cut payload', '{"toolCall":{"name":"read_file","args":{"AbsolutePath":"a}', 'deny'),
  agy('a command beside the arguments', { toolCall: { name: 'run_command', args: { CommandLine: 'ls' }, CommandLine: 'rm -rf /' } }, 'deny'),
  agy('a second command behind an escaped key', '{"toolCall":{"name":"run_command","args":{"CommandLine":"ls","Comm\\u0061ndLine":"rm -rf /"}}}', 'deny'),
  agy('a second command in other letters', '{"toolCall":{"name":"run_command","args":{"CommandLine":"ls","commandline":"rm -rf /"}}}', 'deny'),
  agy('an escaped redirect into a source file', '{"toolCall":{"name":"run_command","args":{"CommandLine":"echo a \\u003e src/a.sh"}}}', 'deny'),
  agy('an escaped harmless redirect', '{"toolCall":{"name":"run_command","args":{"CommandLine":"ls 2\\u003e\\u00261"}}}', 'allow'),
  agy('a tool name with an escaped quote', '{"toolCall":{"name":"read_file\\"","args":{}}}', 'deny'),
  // codex names its own session file beside the call
  { family: 'codex', name: 'Bash ls with a transcript path', payload: { session_id: 's', transcript_path: '@FILES@/home/.codex/sessions/r.jsonl', cwd: '@WORK@', hook_event_name: 'PreToolUse', ...bash('ls') }, expect: 'allow' },
);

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
  // HOOK_TOYBOX: take the tools of Android's own set in place of the ones here
  const box = process.env.HOOK_TOYBOX;
  if (box) {
    const names = spawnSync(box, [], { encoding: 'utf8' }).stdout.split(/\s+/).filter(Boolean);
    for (const need of ['sed', 'cat', 'wc', 'cksum']) if (!names.includes(need)) throw new Error('toybox has no ' + need);
    for (const f of names) {
      if (BANNED.test(f) || f === 'sh') continue;
      fs.rmSync(path.join(dir, f), { force: true });
      fs.symlinkSync(box, path.join(dir, f));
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
  return { decision: obj.decision, reason: obj.reason, grants: obj.permissionOverrides };
}

function runCase(c) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'hookproof-'));
  try {
    const app = path.join(root, 'app');
    const tools = path.join(root, 'tools');
    const files = path.join(root, 'kr.kivilab.appbot', 'files');
    const work = path.join(files, 'work');
    const home = path.join(files, 'home');
    for (const d of [app, tools, work, home]) fs.mkdirSync(d, { recursive: true });
    const hook = path.join(app, 'wk-family-hook.sh');
    const gate = path.join(app, 'wkharness-lite.sh');
    fs.copyFileSync(hookSrc, hook);
    fs.copyFileSync(gateSrc, gate);
    fs.copyFileSync(companionSrc, path.join(app, COMPANION));
    linkTools(tools);
    if (process.env.HOOK_SH) {
      fs.rmSync(path.join(tools, 'sh'));
      fs.symlinkSync(SHELL, path.join(tools, 'sh'));
    }
    const text = typeof c.payload === 'string' ? c.payload : JSON.stringify(c.payload);
    const input = c.payload === null ? '' : text.replaceAll('@WORK@', work).replaceAll('@FILES@', files);
    const started = Date.now();
    const r = spawnSync(SHELL, [hook, c.family, 'pre', gate, work], {
      input,
      env: { PATH: tools, HOME: home },
      encoding: 'utf8',
      timeout: 60000,
    });
    if (r.error) return { error: 'spawn failed: ' + r.error.message };
    const stdout = r.stdout || '';
    const { decision, reason, grants } = decide(c.family, stdout);
    const ms = Date.now() - started;
    // half of the shortest family timeout (20 s); most of a long command's time is the shell gate's own
    const extraErr = ms > 10000 ? `took ${ms} ms, want under 10000` : c.extra ? c.extra(app) : null;
    // agy's per-call grant: exactly the one command of an allowed shell call, and nothing for anything else
    let call = null;
    try {
      const sent = JSON.parse(input);
      call = sent.toolCall ? { tool_name: sent.toolCall.name, tool_input: sent.toolCall.args } : sent;
    } catch { /* an unreadable payload grants nothing */ }
    const shell = call && /^(run_command|bash)$/i.test(call.tool_name || '') && call.tool_input;
    const command = shell ? call.tool_input.CommandLine ?? call.tool_input.command : undefined;
    // a parenthesis, a wildcard, or a line break, tab or other control character is not carried by the rule syntax
    const carried = command !== undefined && !/[()*\u0000-\u001f]/.test(command);
    const want = c.family === 'agy' && decision === 'allow' && carried ? [`command(${command})`] : undefined;
    const grantErr = JSON.stringify(grants) === JSON.stringify(want) ? null
      : `permissionOverrides ${JSON.stringify(grants)}, want ${JSON.stringify(want)}`;
    return { rc: r.status, decision, reason, stdout, extraErr: extraErr || grantErr };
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
