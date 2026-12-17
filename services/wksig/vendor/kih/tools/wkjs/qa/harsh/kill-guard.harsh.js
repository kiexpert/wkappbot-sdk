'use strict';
// kill-guard.harsh.js -- both-direction harsh test for the kill-guard (PreToolUse, PowerShell only).
// Module under test: tools/wkjs/guards/pre/kill-guard.js
// Source of truth: tools/wkharness-guards-shell-cluster-3.ps1 lines 3-16.
// Run from the repo root: node .tmp/campaign/harsh/kill-guard.harsh.js
// Contract: DENY cases the ps1 refuses, ALLOW controls, spec-gap probes (spec asks, ps1 does not), one bug probe.
// Every FAIL is a finding; this file never edits the guard.

var wkLap = (typeof globalThis.wkLap === 'function') ? globalThis.wkLap : null;

var path = require('path');
var mod = null;
try {
  mod = require('../../guards/pre/kill-guard');
} catch (_) {
  mod = require(path.join(process.cwd(), 'tools', 'wkjs', 'guards', 'pre', 'kill-guard'));
}

// Fake process table: pid -> name (stands in for Get-Process).
var TABLE = {
  5: 'wka11y',
  6: 'WkAppBot',
  42: 'chrome',
  77: 'notepad',
  78: 'wkappbot-core',
  99: 'wkchat',
  1234: 'notepad',
};

function resolveName(pid) {
  (typeof wkLap === 'function') && wkLap('kill-guard.harsh: resolveName');
  return TABLE[pid] || null;
}

var results = [];
var pass = 0;

function ok(name, cond, detail) {
  (typeof wkLap === 'function') && wkLap('kill-guard.harsh: ok');
  var good = !!cond;
  if (good) pass++;
  results.push(name);
  console.log((good ? 'PASS ' : 'FAIL ') + name + (good || !detail ? '' : '  -- ' + detail));
}

function ctxOf(tool, command, extra) {
  (typeof wkLap === 'function') && wkLap('kill-guard.harsh: ctxOf');
  var base = { toolName: tool, command: command, processName: resolveName };
  return Object.assign(base, extra || {});
}

function verdictOf(ctx) {
  (typeof wkLap === 'function') && wkLap('kill-guard.harsh: verdictOf');
  var r = mod.check(ctx);
  return { r: r, v: r && r.verdict };
}

function denyCase(name, tool, command, extra) {
  (typeof wkLap === 'function') && wkLap('kill-guard.harsh: denyCase');
  var x = verdictOf(ctxOf(tool, command, extra));
  ok(name, x.v === 'deny', 'expected deny, got ' + JSON.stringify(x.r));
}

function allowCase(name, tool, command, extra) {
  (typeof wkLap === 'function') && wkLap('kill-guard.harsh: allowCase');
  var x = verdictOf(ctxOf(tool, command, extra));
  ok(name, x.v === 'allow', 'expected allow, got ' + JSON.stringify(x.r));
}

function allowRaw(name, ctx) {
  (typeof wkLap === 'function') && wkLap('kill-guard.harsh: allowRaw');
  var x = verdictOf(ctx);
  ok(name, x.v === 'allow', 'expected allow, got ' + JSON.stringify(x.r));
}

function denyRaw(name, ctx) {
  (typeof wkLap === 'function') && wkLap('kill-guard.harsh: denyRaw');
  var x = verdictOf(ctx);
  ok(name, x.v === 'deny', 'expected deny, got ' + JSON.stringify(x.r));
}

function runAll() {
  (typeof wkLap === 'function') && wkLap('kill-guard.harsh: runAll');

  // ---------- DENY: ps1 line 8 (protected name on a kill verb) ----------
  denyCase('D01-deny-stop-process-protected-name-force', 'PowerShell', 'Stop-Process -Name wkappbot-core -Force');
  denyCase('D02-deny-kill-process-alias-uppercase-wka11y', 'PowerShell', 'Kill-Process WKA11Y');
  denyCase('D03-deny-lowercase-verb-uppercase-name', 'PowerShell', 'stop-process -name WKCHAT');
  denyCase('D04-deny-bare-wkappbot-name', 'PowerShell', 'Stop-Process -Name wkappbot');
  denyCase('D05-deny-double-quoted-name', 'PowerShell', 'Stop-Process -Name "wkappbot-core"');
  denyCase('D06-deny-single-quoted-name', 'PowerShell', "Stop-Process -Name 'wkchat'");
  denyCase('D07-deny-semicolon-chain', 'PowerShell', 'Get-Date; Stop-Process -Name wkchat; Get-Date');
  denyCase('D08-deny-and-and-chain-second-kill', 'PowerShell', 'Stop-Process -Name notepad && Stop-Process -Name wka11y');
  denyCase('D09-deny-pipe-into-stop-process', 'PowerShell', 'Get-Process wkchat | Stop-Process');
  denyCase('D10-deny-trailing-space-protected-name', 'PowerShell', 'Stop-Process -Name wkchat   ');
  denyCase('D11-deny-name-after-id-flag', 'PowerShell', 'Stop-Process -Id 42 -Name wkappbot-core');
  denyCase('D12-deny-acquire-pattern-variable-pid', 'PowerShell', '$p = (Get-Process wkchat).Id; Stop-Process -Id $p');
  denyCase('D13-deny-korean-text-around-name', 'PowerShell',
    '작업 중지: Stop-Process -Name wkchat 실행');
  denyCase('D14-deny-korean-text-before-kill', 'PowerShell',
    '확인 완료 → Stop-Process -Name wka11y 종료');
  denyCase('D15-deny-crlf-second-line-name', 'PowerShell', 'Stop-Process -Name notepad\r\nStop-Process -Name wkchat');
  denyCase('D16-deny-100000-char-command-with-name', 'PowerShell',
    'a'.repeat(99970) + ' ; Stop-Process -Name wkchat');

  // ---------- DENY: ps1 lines 9-12 (PID resolves to a protected name) ----------
  denyCase('D17-deny-pid-list-second-pid-protected', 'PowerShell', 'Stop-Process -Id 77,78');
  denyCase('D18-deny-pid-list-with-space-after-comma', 'PowerShell', 'Stop-Process -Id 77, 78');
  denyCase('D19-deny-kill-process-pid-wkchat', 'PowerShell', 'Kill-Process -Id 99');
  denyCase('D20-deny-pid-semicolon-chain', 'PowerShell', 'Stop-Process -Id 78; echo done');
  denyCase('D21-deny-pid-and-and-chain', 'PowerShell', 'Stop-Process -Id 78 && echo done');
  denyCase('D22-deny-pid-piped-to-out-null', 'PowerShell', 'Stop-Process -Id 78 | Out-Null');
  denyCase('D23-deny-pid-korean-around', 'PowerShell', '확인 Stop-Process -Id 78 종료');
  denyCase('D24-deny-pid-crlf-trailing', 'PowerShell', 'Stop-Process -Id 78\r\n');
  denyCase('D25-deny-pid-resolves-wka11y-via-custom-table', 'PowerShell', 'Stop-Process -Id 5',
    { processName: function (p) { return p === 5 ? 'wka11y' : null; } });
  denyCase('D26-deny-pid-resolves-mixed-case-name', 'PowerShell', 'Stop-Process -Id 6');
  denyCase('D27-deny-pid-protected-with-100000-chars', 'PowerShell',
    'Stop-Process -Id 78' + ' '.repeat(99970) + '; echo x');

  // ---------- SPEC-GAP probes: spec asks deny, ps1 itself allows (ps1 never matches these) ----------
  denyCase('G01-spec-gap-taskkill-im-protected-exe', 'PowerShell', 'taskkill /F /IM wkchat.exe');
  denyCase('G02-spec-gap-taskkill-pid-protected', 'PowerShell', 'taskkill /F /PID 78');
  denyCase('G03-spec-gap-stop-process-quoted-pid', 'PowerShell', 'Stop-Process -Id "78"');
  denyCase('G04-spec-gap-pid-piped-from-get-process', 'PowerShell', 'Get-Process -Id 78 | Stop-Process');

  // ---------- BUG probe: ps1 -eq is case-insensitive, module compares exact string ----------
  denyCase('B01-bug-lowercase-toolname-powershell', 'powershell', 'Stop-Process -Name wkchat');

  // ---------- ALLOW controls ----------
  allowCase('A01-allow-unrelated-process-by-name', 'PowerShell', 'Stop-Process -Name notepad');
  allowCase('A02-allow-pid-resolves-unprotected', 'PowerShell', 'Stop-Process -Id 1234');
  allowCase('A03-allow-pid-unknown-fail-open', 'PowerShell', 'Stop-Process -Id 5555');
  allowCase('A04-allow-pid-chrome', 'PowerShell', 'Stop-Process -Id 42');
  allowCase('A05-allow-unprotected-pid-list', 'PowerShell', 'Stop-Process -Id 77,1234');
  allowCase('A06-allow-bash-tool-not-gated', 'Bash', 'Stop-Process -Name wkappbot-core');
  allowCase('A07-allow-bash-tool-kill-by-pid', 'Bash', 'Stop-Process -Id 78');
  allowCase('A08-allow-powershell-read-get-process', 'PowerShell', 'Get-Process wkappbot | Format-Table');
  allowCase('A09-allow-powershell-get-process-pid-no-kill', 'PowerShell', 'Get-Process -Id 78');
  allowCase('A10-allow-wkappbot-taskkill-classify-form', 'PowerShell', 'wkappbot taskkill /IM wkappbot-core.exe');
  allowCase('A11-allow-wkappbot-taskkill-force-pid', 'PowerShell', 'wkappbot taskkill --force 78');
  allowCase('A12-allow-tasklist-filter-read', 'PowerShell', 'tasklist /FI "IMAGENAME eq wkchat.exe"');
  allowCase('A13-allow-empty-command', 'PowerShell', '');
  allowCase('A14-allow-powershell-echo-quotes-stop-process', 'PowerShell', 'Write-Output "Stop-Process is the cmdlet name"');
  allowCase('A15-allow-git-commit-mentions-stop-process', 'Bash', 'git commit -m "docs: Stop-Process wkappbot note"');
  allowCase('A16-allow-unrelated-chain', 'PowerShell', 'Stop-Process -Name notepad; Get-Date');
  allowCase('A17-allow-start-process-wkappbot-no-kill', 'PowerShell', 'Start-Process wkappbot.exe');
  allowCase('A18-allow-bare-stop-process-no-name', 'PowerShell', 'Stop-Process');
  allowCase('A19-allow-100000-chars-no-protected-name', 'PowerShell', 'a'.repeat(99990) + ' ; Stop-Process -Name notepad');
  allowCase('A20-allow-korean-unrelated-kill', 'PowerShell', '프로세스 확인 Stop-Process -Name notepad');
  allowCase('A21-allow-kill-process-verb-on-bash-protected-name', 'Bash', 'Kill-Process 78');
  allowCase('A22-allow-pid-lookup-returns-null-for-protected-pid', 'PowerShell', 'Stop-Process -Id 78',
    { processName: function () { return null; } });
  allowCase('A23-allow-pid-lookup-throws-fail-open', 'PowerShell', 'Stop-Process -Id 42',
    { processName: function () { throw new Error('boom'); } });
  allowCase('A24-allow-pid-lookup-throws-unrelated-cmd', 'PowerShell', 'Stop-Process -Id 78',
    { processName: function () { throw new Error('boom'); } });
  allowCase('A25-allow-tool-name-undefined-with-kill', undefined, 'Stop-Process -Name wkchat');

  // ---------- ALLOW: degenerate ctx shapes (fail-open) ----------
  allowRaw('A26-allow-null-ctx', null);
  allowRaw('A27-allow-undefined-ctx', undefined);
  allowRaw('A28-allow-empty-object-ctx', {});
  allowRaw('A29-allow-only-toolname-no-command', { toolName: 'PowerShell' });
  allowRaw('A30-allow-command-only-no-toolname', { command: 'Stop-Process -Name wkchat' });
  allowRaw('A31-allow-command-numeric', { toolName: 'PowerShell', command: 12345 });

  // ---------- Documented behaviour: PID rule fails open until hub supplies ctx.processName ----------
  allowRaw('A32-documented-missing-processname-pid-allows', { toolName: 'PowerShell', command: 'Stop-Process -Id 78' });
  allowRaw('A33-documented-processname-not-a-function-allows', { toolName: 'PowerShell', command: 'Stop-Process -Id 78', processName: 'notafunction' });
  denyRaw('A34-name-rule-needs-no-processname', { toolName: 'PowerShell', command: 'Stop-Process -Name wkchat' });
}

function main() {
  (typeof wkLap === 'function') && wkLap('kill-guard.harsh: main');
  runAll();
  var total = results.length;
  console.log('RESULT kill-guard.harsh ' + pass + '/' + total);
  process.exit(pass === total ? 0 : 1);
}

main();
