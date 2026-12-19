'use strict';
// skill-delete-guard.harsh.js -- both-direction harsh test for tools/wkjs/guards/pre/skill-delete-guard.js.
// Expectations come from the ps1 source the port mirrors: tools/wkharness-claude-main-earlybudget.ps1
// lines 1145-1159 (tool gate on Bash|PowerShell|run_shell_command, command-position anchoring, the
// wkappbot skill delete pattern, and the rm/Remove-Item/git rm/Clear-Content .skill.json pattern).
// A FAIL row is a finding about the guard. This file never edits the guard.
// Run from the repo root: node .tmp/campaign/harsh/skill-delete-guard.harsh.js

const path = require('path');

let passCount = 0;
let total = 0;

function ok(name, cond, detail) {
  if (typeof wkLap === 'function') wkLap('harsh: ok');
  total++;
  if (cond) passCount++;
  console.log((cond ? 'PASS ' : 'FAIL ') + name + (cond || !detail ? '' : '  -- ' + detail));
}

function loadGuard() {
  if (typeof wkLap === 'function') wkLap('harsh: loadGuard');
  try {
    return require('../../../tools/wkjs/guards/pre/skill-delete-guard');
  } catch (_) {
    return require(path.join(process.cwd(), 'tools', 'wkjs', 'guards', 'pre', 'skill-delete-guard'));
  }
}

function c(name, want, ctx) {
  if (typeof wkLap === 'function') wkLap('harsh: c');
  return { name, want, ctx };
}

function cmd(name, want, command, tool) {
  if (typeof wkLap === 'function') wkLap('harsh: cmd');
  return c(name, want, { toolName: tool || 'Bash', command });
}

function buildCases() {
  if (typeof wkLap === 'function') wkLap('harsh: buildCases');
  const KOREAN = '\uD55C\uAE00\uC2A4\uD0AC'; // 한글스킬
  const longDelete = 'wkappbot skill delete ' + 'a'.repeat(99978); // exactly 100000 chars
  const longChained = 'a'.repeat(99970) + '; wkappbot skill delete y';
  return [
    // ---- DENY direction: spellings the ps1 refuses (and the ones the port must also refuse) ----
    cmd('deny: plain skill delete with id', 'deny', 'wkappbot skill delete x'),
    cmd('deny: wkappbot-core.exe form', 'deny', 'wkappbot-core.exe skill delete haiku-reflection'),
    cmd('deny: uppercase verb and binary', 'deny', 'WKAPPBOT SKILL DELETE on-load'),
    cmd('deny: after semicolon', 'deny', 'git status; wkappbot skill delete x'),
    cmd('deny: after double semicolon', 'deny', 'git status;; wkappbot skill delete x'),
    cmd('deny: after and-and', 'deny', 'true && wkappbot skill delete x'),
    cmd('deny: after or-or', 'deny', 'false || wkappbot skill delete x'),
    cmd('deny: after pipe', 'deny', 'echo hi | wkappbot skill delete x'),
    cmd('deny: tab-separated words', 'deny', 'wkappbot skill\tdelete\tx'),
    cmd('deny: delete-step spelling', 'deny', 'wkappbot skill delete-step x'),
    cmd('deny: bare delete with no id', 'deny', 'wkappbot skill delete'),
    cmd('deny: wrapped in subshell parens', 'deny', '(wkappbot skill delete x)'),
    cmd('deny: command substitution', 'deny', 'echo $(wkappbot skill delete x)'),
    cmd('deny: double-quoted id', 'deny', 'wkappbot skill delete "haiku reflection"'),
    cmd('deny: single-quoted id', 'deny', "wkappbot skill delete 'x'"),
    cmd('deny: POSIX absolute path to binary', 'deny', '/usr/local/bin/wkappbot skill delete x'),
    cmd('deny: Windows backslash path without drive', 'deny', '\\bin\\wkappbot skill delete x'),
    cmd('deny: Korean text in argument', 'deny', 'wkappbot skill delete ' + KOREAN),
    cmd('deny: CRLF inside argument tail', 'deny', 'wkappbot skill delete x\r\necho done'),
    cmd('deny: CRLF as separator before delete', 'deny', 'wkappbot skill read x\r\nwkappbot skill delete y'),
    cmd('deny: 100000 char command, delete at head', 'deny', longDelete),
    cmd('deny: 100000 char command, delete after separator', 'deny', longChained),
    cmd('deny: rm of a skill json', 'deny', 'rm skills/x.skill.json'),
    cmd('deny: Remove-Item of a skill json', 'deny', 'Remove-Item .\\skills\\x.skill.json'),
    cmd('deny: git rm of a skill json', 'deny', 'git rm skills/x.skill.json'),
    cmd('deny: sudo rm of skill json after and-and', 'deny', 'ls && sudo rm x.skill.json'),
    cmd('deny: del of skill json with Windows path', 'deny', 'del D:\\GitHub\\a.skill.json'),
    cmd('deny: Clear-Content of skill json', 'deny', 'Clear-Content x.skill.json'),

    // ---- ALLOW direction: controls the ps1 source names or implies ----
    cmd('allow: skill read of guard id', 'allow', 'wkappbot skill read harness-skill-delete-guard'),
    cmd('allow: skill search naming delete', 'allow', 'wkappbot skill search delete guard'),
    cmd('allow: skill edit with --delete-step flag', 'allow', 'wkappbot skill edit wkharness-guards --delete-step 22 --quote "x"'),
    cmd('allow: skill edit find text containing phrase', 'allow', 'wkappbot skill edit X --find "skill delete" --replace y'),
    cmd('allow: skill archive', 'allow', 'wkappbot skill archive x'),
    cmd('allow: skill list', 'allow', 'wkappbot skill list'),
    cmd('allow: skill deletes near-miss word', 'allow', 'wkappbot skill deletes x'),
    cmd('allow: git commit message quoting phrase', 'allow', 'git commit -m "docs: wkappbot skill delete has no undo"'),
    cmd('allow: echo quoting the command (doc mention)', 'allow', 'echo "wkappbot skill delete x"'),
    cmd('allow: grep for the phrase', 'allow', "grep -rn 'wkappbot skill delete' tools/"),
    cmd('allow: single separator, read not delete', 'allow', 'git status; wkappbot skill read x'),
    cmd('allow: rm of non-skill file', 'allow', 'rm /tmp/scratch.txt'),
    cmd('allow: non-Bash tool carrying delete text', 'allow', 'wkappbot skill delete x', 'Read'),
    cmd('allow: empty command', 'allow', ''),
    c('allow: null ctx', 'allow', null),
    c('allow: undefined ctx', 'allow', undefined),
    c('allow: undefined toolInput and no command', 'allow', { toolName: 'Bash', toolInput: undefined }),
    c('allow: command undefined', 'allow', { toolName: 'Bash', command: undefined }),
    c('allow: unreadable state, command getter throws', 'allow', {
      toolName: 'Bash',
      get command() { throw new Error('boom'); },
    }),
    c('allow: command toString throws', 'allow', {
      toolName: 'Bash',
      command: { toString() { throw new Error('toString boom'); } },
    }),
  ];
}

function runCases(guard, cases) {
  if (typeof wkLap === 'function') wkLap('harsh: runCases');
  for (const k of cases) {
    let verdict;
    let text;
    let threw = null;
    try {
      const r = guard.check(k.ctx);
      verdict = r && r.verdict;
      text = r && r.text;
    } catch (e) {
      threw = e;
    }
    let cond;
    if (threw) {
      cond = false;
    } else if (k.want === 'deny') {
      cond = verdict === 'deny' && /(?:Skill delete forbidden; use archive|deleting a skill is forbidden)/.test(String(text || ''));
    } else {
      cond = verdict === 'allow';
    }
    const actual = threw ? 'THREW ' + threw.message : 'verdict=' + verdict + (text ? ' text=' + String(text).slice(0, 60) : '');
    ok(k.name, cond, 'expected ' + k.want + ', actual ' + actual);
  }
}

function main() {
  if (typeof wkLap === 'function') wkLap('harsh: main');
  const guard = loadGuard();
  runCases(guard, buildCases());
  console.log('RESULT ' + passCount + '/' + total);
  process.exitCode = passCount === total ? 0 : 1;
}

main();
