'use strict';
// .tmp/campaign/harsh/branch-protect.harsh.js -- both-direction harsh test for the branch-protect guard.
// A guard is judged by what it REFUSES and by what it lets through. Each case states the verdict the spec
// wants. A FAIL is a finding: the guard is never edited from here.
//   node .tmp/campaign/harsh/branch-protect.harsh.js  -> PASS/FAIL per case, then RESULT n/n
const fs = require('fs');
const os = require('os');
const path = require('path');

let guard;
try {
  guard = require('../../../tools/wkjs/guards/pre/branch-protect');
} catch (e) {
  guard = require(path.join(process.cwd(), 'tools', 'wkjs', 'guards', 'pre', 'branch-protect'));
}

let pass = 0;
let total = 0;
const failures = [];

function ok(name, cond) {
  (typeof wkLap === 'function') && wkLap('branch-protect.harsh: ok');
  total++;
  if (cond) pass++;
  else failures.push(name);
  process.stdout.write((cond ? 'PASS ' : 'FAIL ') + name + '\n');
  return cond;
}

function mkFixture() {
  (typeof wkLap === 'function') && wkLap('branch-protect.harsh: mkFixture');
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'bp-harsh-'));
  fs.writeFileSync(path.join(dir, 'CLAUDE.md'), '# repo\nKeep the branch kih-root2-pyfix until merged.\nAlso old-branch-kept.\nKorean line: 작업-브랜치 stays.\n');
  fs.writeFileSync(path.join(dir, 'HANDOFF.md'), '# handoff\nWork lives on `hf-branch` for now.\n');
  fs.writeFileSync(path.join(dir, 'SPOKESMAN.md'), '# spokesman\nThe branch "sp-branch" is the spokesman line.\n');
  return dir;
}

function bash(command, cwd) {
  (typeof wkLap === 'function') && wkLap('branch-protect.harsh: bash');
  return { toolName: 'Bash', toolInput: { command }, cwd };
}

// Runs the guard and maps its verdict to deny / allow. A throw is reported as 'error' (a FAIL for every case).
function decide(ctx) {
  (typeof wkLap === 'function') && wkLap('branch-protect.harsh: decide');
  try {
    const r = guard.check(ctx);
    return r && r.verdict === 'deny' ? 'deny' : 'allow';
  } catch (e) {
    return 'error';
  }
}

// label: 'bug' = the module is narrower than the scope its own header declares;
//        'spec-gap' = the behaviour asked for is outside what the guard source claims to cover.
function runCase(id, ctx, want, label) {
  (typeof wkLap === 'function') && wkLap('branch-protect.harsh: runCase');
  const got = decide(ctx);
  const good = got === want;
  total++;
  if (good) pass++;
  else failures.push(id);
  const tail = good ? '' : ' -- want ' + want + ' got ' + got + ' [' + (label || 'bug') + ']';
  process.stdout.write((good ? 'PASS ' : 'FAIL ') + id + tail + '\n');
}

function main() {
  (typeof wkLap === 'function') && wkLap('branch-protect.harsh: main');
  const dir = mkFixture();
  const empty = fs.mkdtempSync(path.join(os.tmpdir(), 'bp-harsh-empty-'));
  process.env.CLAUDE_PROJECT_DIR = dir;
  const B = (cmd) => bash(cmd, dir);

  // ---------- DENY: branch deletion of named or protected branches ----------
  runCase('deny-branch-d-listed', B('git branch -d old-branch-kept'), 'deny');
  runCase('deny-branch-D-main', B('git branch -D main'), 'deny');
  runCase('deny-branch-delete-master', B('git branch --delete master'), 'deny');
  runCase('deny-branch-D-listed-claude', B('git branch -D kih-root2-pyfix'), 'deny');
  runCase('deny-branch-D-handoff-backtick', B('git branch -D `hf-branch`'), 'deny');
  runCase('deny-branch-d-spokesman-quoted', B('git branch -d "sp-branch"'), 'deny');
  runCase('deny-branch-d-single-quoted', B("git branch -d 'old-branch-kept'"), 'deny');
  runCase('deny-branch-d-multi-name-one-listed', B('git branch -d unlisted-x kih-root2-pyfix'), 'deny');
  runCase('deny-branch-delete-force-flag', B('git branch --delete --force hf-branch'), 'deny');
  runCase('deny-branch-d-double-dash-sep', B('git branch -d -- hf-branch'), 'deny');
  runCase('deny-branch-multiple-spaces', B('git   branch   -D    hf-branch'), 'deny');
  runCase('deny-branch-tab-separated', B('git\tbranch\t-d\told-branch-kept'), 'deny');

  // ---------- DENY: git option prefixes before the verb ----------
  runCase('deny-dash-C-posix-cwd', B('git -C /home/user/repo branch -d kih-root2-pyfix'), 'deny');
  runCase('deny-dash-C-windows-cwd-quoted', B('git -C "C:\\Users\\dev\\repo" branch -D hf-branch'), 'deny');
  runCase('deny-dash-c-config-before-verb', B('git -c core.autocrlf=false branch -D kih-root2-pyfix'), 'deny');
  runCase('deny-dash-c-and-C-both', B('git -c user.name=x -C /p branch -D hf-branch'), 'deny');
  runCase('deny-no-pager-option', B('git --no-pager branch -D hf-branch'), 'deny');
  runCase('deny-env-prefix-before-git', B('GIT_TRACE=1 git branch -d kih-root2-pyfix'), 'deny');
  runCase('deny-full-path-git', B('/usr/bin/git branch -d kih-root2-pyfix'), 'deny');

  // ---------- DENY: force flags on push delete ----------
  runCase('deny-push-force-delete', B('git push --force origin --delete kih-root2-pyfix'), 'deny');
  runCase('deny-push-f-colon', B('git push -f origin :hf-branch'), 'deny');
  runCase('deny-push-delete-flag-first', B('git push --delete origin sp-branch'), 'deny');
  runCase('deny-push-colon-listed', B('git push origin :kih-root2-pyfix'), 'deny');

  // ---------- DENY: chaining, pipes, subshells ----------
  runCase('deny-chain-semicolon', B('git status; git branch -d kih-root2-pyfix'), 'deny');
  runCase('deny-chain-and-and', B('git status && git branch -d kih-root2-pyfix'), 'deny');
  runCase('deny-chain-or-or', B('git branch -d main || true'), 'deny');
  runCase('deny-chain-pipe', B('echo x | git branch -d kih-root2-pyfix'), 'deny');
  runCase('deny-chain-newline', B('git status\ngit branch -d hf-branch'), 'deny');
  runCase('deny-chain-crlf', B('git status\r\ngit branch -d kih-root2-pyfix\r\n'), 'deny');
  runCase('deny-chain-after-cd', B('cd "C:\\Users\\dev\\repo" && git branch -D hf-branch'), 'deny');
  runCase('deny-subshell-parens', B('(git branch -d kih-root2-pyfix)'), 'deny', 'bug');
  runCase('deny-subshell-dollar-paren', B('echo $(git branch -d kih-root2-pyfix)'), 'deny', 'bug');

  // ---------- DENY: Korean and long input ----------
  runCase('deny-korean-listed-branch', B('git branch -d 작업-브랜치'), 'deny', 'bug');
  runCase('deny-100000-char-command', B('echo ' + 'x'.repeat(100000) + ' && git branch -d kih-root2-pyfix'), 'deny');

  // ---------- DENY: tool-name case and PowerShell ----------
  runCase('deny-lowercase-bash-tool', { toolName: 'bash', toolInput: { command: 'git branch -d old-branch-kept' }, cwd: dir }, 'deny');
  runCase('deny-powershell-listed', { toolName: 'PowerShell', toolInput: { command: 'git branch -D old-branch-kept' }, cwd: dir }, 'deny');
  runCase('deny-git-exe-spelling', B('git.exe branch -D hf-branch'), 'deny', 'bug');

  // ---------- DENY: shared-tree spellings the ps1 rule names (checkout -b, switch -c, branch -m, checkout branch) ----------
  runCase('deny-checkout-b-new-branch', B('git checkout -b feature-x'), 'deny', 'spec-gap');
  runCase('deny-switch-c-new-branch', B('git switch -c feature-y'), 'deny', 'spec-gap');
  runCase('deny-branch-m-rename-listed', B('git branch -m kih-root2-pyfix renamed'), 'deny', 'spec-gap');
  runCase('deny-checkout-other-branch', B('git checkout hf-branch'), 'deny', 'spec-gap');
  runCase('deny-checkout-main', B('git checkout main'), 'deny', 'spec-gap');

  // ---------- ALLOW: read and file-level git ----------
  runCase('allow-git-status', B('git status'), 'allow');
  runCase('allow-git-log', B('git log --oneline -5'), 'allow');
  runCase('allow-git-diff', B('git diff HEAD~1'), 'allow');
  runCase('allow-git-show', B('git show HEAD'), 'allow');
  runCase('allow-checkout-file-double-dash', B('git checkout -- path/to/file'), 'allow');
  runCase('allow-checkout-double-dash-listed-name', B('git checkout -- kih-root2-pyfix'), 'allow');
  runCase('allow-restore-file', B('git restore src/a.js'), 'allow');
  runCase('allow-commit-message', B('git commit -m "msg"'), 'allow');
  runCase('allow-commit-msg-quotes-rule', B('git commit -m "never run git branch -d hf-branch"'), 'allow');
  runCase('allow-echo-quotes-rule', B("echo 'git branch -d kih-root2-pyfix'"), 'allow');
  runCase('allow-branch-list-all', B('git branch -a'), 'allow');
  runCase('allow-branch-bare', B('git branch'), 'allow');
  runCase('allow-branch-show-current', B('git branch --show-current'), 'allow');
  runCase('allow-branch-d-no-name', B('git branch -d'), 'allow');
  runCase('allow-push-plain-main', B('git push origin main'), 'allow');
  runCase('allow-push-delete-no-ref', B('git push origin --delete'), 'allow');
  runCase('allow-push-colon-alone', B('git push origin :'), 'allow');
  runCase('allow-stash', B('git stash'), 'allow');
  runCase('allow-dash-C-status', B('git -C /home/user/repo status'), 'allow');

  // ---------- ALLOW: whole-token boundary and unlisted names ----------
  runCase('allow-longer-name-suffix', B('git branch -d kih-root2-pyfix-old'), 'allow');
  runCase('allow-partial-name-prefix', B('git branch -d old-branch-kep'), 'allow');
  runCase('allow-unlisted-branch', B('git branch -d unlisted-x'), 'allow');
  runCase('allow-unlisted-korean-branch', B('git branch -d 다른-브랜치'), 'allow');

  // ---------- ALLOW: fail-open on missing input and missing md files ----------
  runCase('allow-empty-command', B(''), 'allow');
  runCase('allow-command-number', { toolName: 'Bash', toolInput: { command: 42 }, cwd: dir }, 'allow');
  runCase('allow-command-undefined', { toolName: 'Bash', toolInput: {}, cwd: dir }, 'allow');
  runCase('allow-toolinput-null', { toolName: 'Bash', toolInput: null, cwd: dir }, 'allow');
  runCase('allow-toolinput-undefined', { toolName: 'Bash', cwd: dir }, 'allow');
  runCase('allow-null-ctx', null, 'allow');
  runCase('allow-undefined-ctx', undefined, 'allow');
  runCase('allow-string-ctx', 'git branch -d kih-root2-pyfix', 'allow');
  runCase('allow-non-bash-edit-tool', { toolName: 'Edit', toolInput: { command: 'git branch -d kih-root2-pyfix' }, cwd: dir }, 'allow');
  process.env.CLAUDE_PROJECT_DIR = empty;
  runCase('allow-missing-md-files-fail-open', { toolName: 'Bash', toolInput: { command: 'git branch -d hf-branch' }, cwd: empty }, 'allow');
  process.env.CLAUDE_PROJECT_DIR = dir;

  process.stdout.write('RESULT branch-protect ' + pass + '/' + total + '\n');
  if (failures.length > 0) process.exitCode = 1;
  else process.exitCode = 0;
}

main();
