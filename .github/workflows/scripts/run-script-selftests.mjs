#!/usr/bin/env node
// Shared runner of script-selftest.yml and script-selftest-artifact.yml.
//   find                  write commit= and files= step outputs (push events only)
//   run [--label <name>] [--fail-fast]
//                         self-test the files of SELFTEST_SELECTION, or SELFTEST_FILES + SELFTEST_COMMIT
//   --self-test           check this runner in a temporary directory
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import assert from 'node:assert/strict';
import { fileURLToPath } from 'node:url';
import { selectLatestScriptFiles } from '../../../scripts/get-latest-script-files.mjs';
import { researchSelftestWorkflow, routingSelfTest, powershellSyntaxCheck } from './research-selftest-routing.mjs';

// These files require APK arguments or an Android emulator. Their full
// executions stay in android-appbot-build and android-local-runner.
const ANDROID_SYNTAX_ONLY = [
  '.github/workflows/scripts/android-appbot-signed-core-check.sh',
  'android-local-runner/core-proof-qa.sh',
  'android-local-runner/emulator-qa.sh',
];
const HOST_GIT_SYNTAX_ONLY = ['android-git-proof/owner-host-qa.py', 'android-git-proof/owner-host-stress.py'];
// Live reports and installers, not tests: they need a live repo state, a desktop session or a real machine.
const LIVE_REPORT_SYNTAX_ONLY = [
  '.github/scripts/runner-desktop/snapshot.sh',
  'scripts/bootstrap-harness.sh', // installer: edits PATH and shell profiles, clones, can wait for credentials
  'scripts/gg-main.sh',
];
const PY_SYNTAX = 'import ast, sys, tokenize; ast.parse(tokenize.open(sys.argv[1]).read(), filename=sys.argv[1])';

// Run a command with stdout and stderr interleaved into one text, as 2>&1 does.
function capture(command, args) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'selftest-out-'));
  const log = path.join(dir, 'log');
  const fd = fs.openSync(log, 'w');
  try {
    const result = spawnSync(command, args, { stdio: ['ignore', fd, fd] });
    if (result.error) throw new Error(`${command} could not start on runner: ${result.error.message}`);
    const output = fs.readFileSync(log, 'utf8').replace(/\r?\n$/, '');
    return { status: result.status ?? 1, lines: output ? output.split(/\r?\n/) : [] };
  } finally {
    fs.closeSync(fd);
    fs.rmSync(dir, { recursive: true, force: true });
  }
}

function parsePowershell(file) {
  const { status, output } = powershellSyntaxCheck(file);
  return { status, lines: output ? output.split(/\r?\n/) : [] };
}

// Returns { status, lines } for one file, or null for a type we do not test.
export function selfTestOne(file) {
  const normalized = file.replaceAll('\\', '/');
  const scoped = (scope, result) => ({ status: result.status, lines: [scope, ...result.lines] });
  const researchWorkflow = researchSelftestWorkflow(normalized);
  if (researchWorkflow) {
    // Retain a Windows syntax smoke; actual research tests run in the
    // dedicated workflow with its own explicit fixtures/dependencies.
    const scope = `Scope: Windows syntax only; full research QA: ${researchWorkflow}.`;
    if (file.endsWith('.py')) return scoped(scope, capture('python', ['-c', PY_SYNTAX, file]));
    if (file.endsWith('.sh')) return scoped(scope, capture('bash', ['-n', file]));
    if (file.endsWith('.ps1')) return scoped(scope, parsePowershell(file));
    return { status: 0, lines: [scope] };
  }
  if (ANDROID_SYNTAX_ONLY.includes(normalized)) {
    return scoped('Scope: Windows syntax only; Android workflow performs emulator QA.', capture('bash', ['-n', file]));
  }
  if (LIVE_REPORT_SYNTAX_ONLY.includes(normalized)) {
    return scoped('Scope: Windows syntax only; a live report or installer, not a test.',
      capture('bash', ['-n', file]));
  }
  if (HOST_GIT_SYNTAX_ONLY.includes(normalized)) {
    return scoped('Scope: Windows syntax only; it needs the native libgit2 host build, which android-appbot-build runs (owner Git host QA step).',
      capture('python', ['-c', PY_SYNTAX, file]));
  }
  if (normalized === 'android-local-runner/prepare-harness.py') {
    return scoped('Scope: Windows syntax only; Android workflow verifies the pinned hook.', capture('python', ['-c', PY_SYNTAX, file]));
  }
  // A committed PowerShell script is a user-facing script: run it in PowerShell.
  if (file.endsWith('.ps1')) return capture('pwsh', ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', file]);
  if (file.endsWith('.py')) return capture('python', [file]);
  if (file.endsWith('.sh')) return capture('bash', [file]);
  return null;
}

// Writes <file>.self-test.txt for each file and returns the failed files.
export function runSelfTests(files, commit, { label = '', failFast = false } = {}) {
  routingSelfTest();
  const failed = [];
  for (const file of files) {
    console.log(`== SELF-TEST: ${file} ==`);
    const result = selfTestOne(file);
    if (!result) {
      console.log(`Skipping unknown type: ${file}`);
      continue;
    }
    const header = [`commit: ${commit}`, ...(label ? [`workflow: ${label}`] : []), `script: ${file}`,
      `exitcode: ${result.status}`, `timestamp_utc: ${new Date().toISOString()}`, ''];
    fs.writeFileSync(`${file}.self-test.txt`, `${[...header, ...result.lines].join('\n')}\n`);
    for (const line of result.lines) console.log(line);
    if (result.status !== 0) {
      failed.push(file);
      if (failFast) break;
    }
  }
  return failed;
}

function findChanged() {
  const output = (line) => fs.appendFileSync(process.env.GITHUB_OUTPUT, `${line}\n`);
  if (process.env.EVENT_NAME !== 'push') {
    console.log('workflow_dispatch — skipping script self-test.');
    output('files=[]');
    return;
  }
  const { selectedCommit, files } = selectLatestScriptFiles();
  if (!selectedCommit || !files.length) {
    console.log('No changed script files found.');
    output('files=[]');
    return;
  }
  console.log(`Commit: ${selectedCommit}`);
  for (const file of files) console.log(`SCRIPT: ${file}`);
  output(`commit=${selectedCommit}`);
  output(`files=${JSON.stringify(files)}`);
}

function runnerSelfTest() {
  const before = process.cwd();
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'selftest-runner-'));
  try {
    process.chdir(dir);
    fs.writeFileSync('good.sh', 'echo out; echo err >&2\n');
    fs.writeFileSync('bad.py', 'raise SystemExit(3)\n');
    fs.writeFileSync('later.sh', 'exit 0\n');
    fs.writeFileSync('good.ps1', 'Write-Output hello\n');
    fs.writeFileSync('bad.ps1', 'exit 4\n');
    assert.deepEqual(runSelfTests(['good.sh', 'good.ps1', 'skip.txt'], 'abc'), []);
    assert.match(fs.readFileSync('good.sh.self-test.txt', 'utf8'), /^commit: abc\nscript: good\.sh\nexitcode: 0\ntimestamp_utc: .*\n\nout\nerr\n$/);
    assert.match(fs.readFileSync('good.ps1.self-test.txt', 'utf8'), /\nhello\n$/);
    // Failing controls: a non-zero script must be reported, with and without fail-fast.
    assert.deepEqual(runSelfTests(['bad.py', 'bad.ps1', 'later.sh'], 'abc'), ['bad.py', 'bad.ps1']);
    assert.match(fs.readFileSync('bad.py.self-test.txt', 'utf8'), /\nexitcode: 3\n/);
    fs.rmSync('later.sh.self-test.txt');
    assert.deepEqual(runSelfTests(['bad.py', 'later.sh'], 'abc', { label: 'w', failFast: true }), ['bad.py']);
    assert.match(fs.readFileSync('bad.py.self-test.txt', 'utf8'), /\nworkflow: w\n/);
    assert.equal(fs.existsSync('later.sh.self-test.txt'), false);
    // Live reports are parsed, never run: exit 9 passes, a broken .sh fails.
    fs.mkdirSync('scripts');
    fs.writeFileSync('scripts/gg-main.sh', 'exit 9\n');
    assert.deepEqual(runSelfTests(['scripts/gg-main.sh'], 'abc'), []);
    assert.match(fs.readFileSync('scripts/gg-main.sh.self-test.txt', 'utf8'), /\nScope: Windows syntax only; a live report/);
    fs.writeFileSync('scripts/gg-main.sh', 'if true; then\n');
    assert.deepEqual(runSelfTests(['scripts/gg-main.sh'], 'abc'), ['scripts/gg-main.sh']);
  } finally {
    process.chdir(before);
    fs.rmSync(dir, { recursive: true, force: true });
  }
  console.log('Script self-test runner self-test PASS');
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const [mode, ...rest] = process.argv.slice(2);
  if (mode === '--self-test') {
    runnerSelfTest();
  } else if (mode === 'find') {
    findChanged();
  } else if (mode === 'run') {
    const selection = process.env.SELFTEST_SELECTION
      ? JSON.parse(process.env.SELFTEST_SELECTION)
      : { files: JSON.parse(process.env.SELFTEST_FILES), selectedCommit: process.env.SELFTEST_COMMIT };
    const label = rest.includes('--label') ? rest[rest.indexOf('--label') + 1] : '';
    const failed = runSelfTests(selection.files, selection.selectedCommit, { label, failFast: rest.includes('--fail-fast') });
    if (failed.length) {
      console.error(`Self-test failed: ${failed.join(', ')}`);
      process.exitCode = 1;
    }
  } else {
    console.error('usage: run-script-selftests.mjs find | run [--label <name>] [--fail-fast] | --self-test');
    process.exitCode = 2;
  }
}
