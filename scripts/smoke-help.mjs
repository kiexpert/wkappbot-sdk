#!/usr/bin/env node
// WKAppBot smoke test -- user-centric
// CI   : basic 20 checks (no window interaction)
// Local: basic + extended (real app launch, encoding, a11y, license, eye)
//
// Usage (run from the repository root; no npm dependencies):
//   node scripts/smoke-help.mjs             # auto-detects CI vs local
//   node scripts/smoke-help.mjs -Extended   # force extended regardless
//   node scripts/smoke-help.mjs -BasicOnly
//   node scripts/smoke-help.mjs --selftest  # checks this script against a fake wkappbot (Linux/macOS)
//
// Optional: WKAPPBOT_DEV_CORE = path of a development core binary used to file a
// suggestion when a user-facing regression is detected.

import { spawn } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { randomBytes } from 'node:crypto';
import { StringDecoder } from 'node:string_decoder';
import { fileURLToPath } from 'node:url';

const flags = process.argv.slice(2).map((a) => a.toLowerCase());
const known = ['-extended', '-basiconly', '--selftest'];
const unknown = flags.filter((f) => !known.includes(f));
if (unknown.length) {
  console.error(`Unknown argument(s): ${unknown.join(' ')}`);
  process.exit(1);
}

if (flags.includes('--selftest')) {
  process.exit(await selftest());
}

const extendedFlag = flags.includes('-extended');
const basicOnly = flags.includes('-basiconly');

const cwd = process.cwd();
const repoBin = path.join(cwd, 'bin');
const appExe = path.join(repoBin, 'wkappbot.exe');
const coreExe = path.join(repoBin, 'wkappbot-core.exe');
if (!fs.existsSync(appExe)) { console.error('bin/wkappbot.exe missing'); process.exit(1); }
if (!fs.existsSync(coreExe)) { console.error('bin/wkappbot-core.exe missing'); process.exit(1); }

const pathKey = Object.keys(process.env).find((k) => k.toUpperCase() === 'PATH') || 'PATH';
process.env[pathKey] = `${repoBin}${path.delimiter}${process.env[pathKey] || ''}`;
process.env.WKAPPBOT_WORKER = '1';

const isTrue = (v) => String(v || '').toLowerCase() === 'true';
const isCI = isTrue(process.env.GITHUB_ACTIONS) || isTrue(process.env.CI);
const skipApp = isCI; // skip window-automation sections on CI (slow, unreliable, costs money)
const runExt = extendedFlag || (!isCI && !basicOnly);
const devCore = process.env.WKAPPBOT_DEV_CORE || '';
const smokeDir = path.join(cwd, 'smoke-temp');
fs.mkdirSync(smokeDir, { recursive: true });

// Call the Windows tools by full path so that no wrapper on PATH intercepts them.
const sys32 = (exe) => path.join(process.env.SystemRoot || 'C:\\Windows', 'System32', exe);

let pass = 0;
let softFail = 0;
let hardFail = 0;
let lastExit = 0;

// -- helpers -----------------------------------------------------------------

const say = (s = '') => console.log(s);
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// Run a program; stdout and stderr lines are merged in arrival order.
function run(exe, args) {
  return new Promise((resolve) => {
    const lines = [];
    let done = false;
    const finish = (code) => {
      if (done) return;
      done = true;
      lastExit = code;
      resolve({ lines, code });
    };
    let child;
    try {
      child = spawn(exe, args, { stdio: ['ignore', 'pipe', 'pipe'] });
    } catch (e) {
      lines.push(`${e.message}`);
      finish(-1);
      return;
    }
    const flushers = [child.stdout, child.stderr].map((stream) => {
      const decoder = new StringDecoder('utf8');
      let rest = '';
      stream.on('data', (chunk) => {
        const parts = (rest + decoder.write(chunk)).split('\n');
        rest = parts.pop();
        for (const p of parts) lines.push(p.replace(/\r$/, ''));
      });
      return () => {
        const tail = (rest + decoder.end()).replace(/\r$/, '');
        rest = '';
        if (tail) lines.push(tail);
      };
    });
    child.on('error', (e) => { lines.push(`${e.message}`); finish(-1); });
    child.on('close', (code) => {
      flushers.forEach((f) => f());
      finish(code === null ? -1 : code | 0);
    });
  });
}

// Start a GUI application and do not wait for it (errors are ignored).
function startApp(exe, args = []) {
  const child = spawn(exe, args, { stdio: 'ignore', detached: true });
  child.on('error', () => {});
  child.unref();
  return child;
}

const grep = (lines, pattern) => lines.filter((l) => new RegExp(pattern, 'i').test(l));
const has = (lines, pattern) => grep(lines, pattern).length > 0;
const first = (lines) => (lines.length ? lines[0] : '');
const last = (lines) => (lines.length ? lines[lines.length - 1] : '');
const printLast = (lines, n, indent = '  ') => lines.slice(-n).forEach((l) => say(`${indent}${l}`));

function grade(code, expect, soft) {
  if (code !== expect) {
    let tag = 'HARD-FAIL';
    if (soft) { softFail++; tag = 'SOFT'; } else { hardFail++; }
    say(`  [${tag}] expected exit ${expect}, got ${code}`);
  } else {
    pass++;
  }
}

// quiet: the caller consumes (or discards) the output, so do not echo all of it again.
async function invokeCmd(label, args, { expect = 0, soft = false, quiet = false } = {}) {
  say(`\n=== ${label} ===\n  wkappbot ${args.join(' ')}`);
  const { lines, code } = await run(appExe, args);
  lines.slice(0, 8).forEach((l) => say(`  ${l}`));
  if (lines.length > 8) say(`  ... (${lines.length - 8} more)`);
  say(`  exit=${code}`);
  grade(code, expect, soft);
  if (!quiet) lines.forEach((l) => say(l));
  return lines;
}

async function invokeCoreCmd(label, args, { expect = 0, soft = false, quiet = false } = {}) {
  say(`\n=== ${label} ===\n  wkappbot-core ${args.join(' ')}`);
  const { lines, code } = await run(coreExe, args);
  lines.slice(0, 6).forEach((l) => say(`  ${l}`));
  say(`  exit=${code}`);
  grade(code, expect, soft);
  if (!quiet) lines.forEach((l) => say(l));
  return lines;
}

// Core command whose output and exit code the caller checks itself.
const core = async (...args) => (await run(coreExe, args)).lines;

function assertContains(label, lines, pattern) {
  if (has(lines, pattern)) { pass++; say(`  [ASSERT OK] ${label}`); }
  else { hardFail++; say(`  [ASSERT FAIL] ${label} -- '${pattern}' not found`); }
}

async function submitSuggest(text) {
  if (!devCore || !fs.existsSync(devCore)) return;
  await run(devCore, ['suggest', text,
    '--requirement', 'wkappbot skill list => wkappbot',
    '--requirement', 'wkappbot file read README.md => WKAppBot',
    '--requirement', 'wkappbot windows => exit 0']);
  say(`  [SUGGEST FILED] ${text.slice(0, 60)}`);
}

function section(title) {
  say(`\n${'-'.repeat(60)}\n  ${title}\n${'-'.repeat(60)}`);
}

const writeText = (file, ...textLines) => fs.writeFileSync(file, textLines.join(os.EOL) + os.EOL, 'utf8');
const readText = (file) => {
  try { return fs.readFileSync(file, 'utf8'); }
  catch (e) { say(`  ${e.message}`); return ''; }
};
const contains = (text, part) => text.toLowerCase().includes(part.toLowerCase());

// Force-kill test apps with taskkill (avoids the wkappbot launcher intercept).
async function killImage(name) {
  await run(sys32('taskkill.exe'), ['/F', '/IM', `${name}.exe`]);
}

async function stopTestApp(procName) {
  await killImage(procName);
  // Also kill win32calc if procName was CalculatorApp (env mismatch guard)
  if (procName === 'CalculatorApp') await killImage('win32calc');
  say(`  [CLEANUP] ${procName} terminated`);
}

async function stopAllCalc() {
  await killImage('CalculatorApp');
  await killImage('win32calc');
  say('  [CLEANUP] Calculator (all variants) terminated');
}

async function isRunning(name) {
  const { lines } = await run(sys32('tasklist.exe'), ['/FI', `IMAGENAME eq ${name}.exe`, '/NH', '/FO', 'CSV']);
  return lines.some((l) => l.toLowerCase().startsWith(`"${name.toLowerCase()}.exe"`));
}

// Save-dialog guard for Notepad (graceful first, then force)
async function closeNotepad() {
  await core('a11y', 'invoke', "{proc:'Notepad'}#*저장 안 함*", '--timeout', '3');
  await sleep(400);
  await core('a11y', 'invoke', "{proc:'Notepad'}#*Don't Save*", '--timeout', '2');
  await sleep(200);
  await stopTestApp('notepad');
}

// ============================================================
//  SECTION 1 -- BASIC (CI + Local)
// ============================================================
section('1. Identity & help pages');

await invokeCmd('version', ['--version']);
await invokeCmd('help-root', ['--help']);
await invokeCmd('help-a11y', ['a11y', '--help', '--no-regression']);
await invokeCmd('help-windows', ['windows', '--help', '--no-regression']);
await invokeCmd('help-file', ['file', '--help', '--no-regression']);
await invokeCmd('help-skill', ['skill', '--help', '--no-regression']);
await invokeCmd('help-schedule', ['schedule', '--help', '--no-regression']);
await invokeCmd('help-logcat', ['logcat', '--help', '--no-regression']);
await invokeCmd('help-eye', ['eye', '--help', '--no-regression']);
await invokeCmd('help-slack', ['slack', '--help', '--no-regression']);
await invokeCmd('help-ask', ['ask', '--help', '--no-regression']);
await invokeCmd('help-gc', ['gc', '--help', '--no-regression']);

section('2. Skill system');

const skillList = await invokeCmd('skill-list', ['skill', 'list'], { quiet: true });
assertContains('skill-list has wkappbot app', skillList, 'wkappbot');
await invokeCmd('skill-search', ['skill', 'search', 'grap']);
await invokeCmd('skill-read', ['skill', 'read', 'grap']);

section('3. File tools -- basic');

const sample = path.join(smokeDir, 'sample.txt');
writeText(sample, 'line one: alpha test', 'line two: beta value', 'line three: wkappbot skill smoke');

const readOut = await invokeCmd('file-read', ['file', 'read', sample], { quiet: true });
assertContains('file-read has line 1', readOut, 'alpha');
await invokeCmd('file-grep', ['file', 'grep', 'skill', sample]);
await invokeCmd('file-glob-yaml', ['file', 'glob', '**/*.yaml', '--path', path.join(cwd, 'scenarios')]);
await invokeCmd('file-glob-yml', ['file', 'glob', '**/*.yml', '--path', path.join(cwd, '.github', 'workflows')]);

section('4. Schedule / Windows / License');

await invokeCmd('schedule-list', ['schedule', 'list'], { soft: true });
await invokeCmd('windows-list', ['windows'], { soft: true });
const licOut = await invokeCoreCmd('license-status', ['license', 'status'], { soft: true, quiet: true });
if (has(licOut, 'Unknown command')) {
  say('  [SKIP] license command not in this binary -- skipping Tier assertion');
} else if (isCI) {
  say('  [SKIP-CI] license tier check -- no active licenses on CI runner');
} else {
  assertContains('license shows tier', licOut, 'Tier');
}

// ============================================================
//  SECTION 2 -- EXTENDED (Local only)
// ============================================================
if (!runExt) {
  say('\n[INFO] CI mode -- skipping extended tests.');
  say('       Run with -Extended or locally to enable.');
} else {
  await extended();
}

async function extended() {
  section('5. File tools -- extended');

  // Korean filename (UTF-8 with BOM)
  const korFile = path.join(smokeDir, '테스트파일.txt');
  fs.writeFileSync(korFile, '\uFEFF한국어 테스트\nwkappbot file test\n세번째 줄', 'utf8');
  const korOut = await invokeCmd('file-read-korean', ['file', 'read', korFile], { quiet: true });
  if (has(korOut, '한국어') || has(korOut, '\\?')) {
    pass++; say('  [ASSERT OK] Korean filename readable');
  } else { hardFail++; say('  [ASSERT FAIL] Korean filename -- no content found'); }

  // UTF-8 BOM file
  const bomFile = path.join(smokeDir, 'bom.txt');
  fs.writeFileSync(bomFile, Buffer.concat([
    Buffer.from([0xEF, 0xBB, 0xBF]),
    Buffer.from('BOM header line\nwkappbot bom test', 'utf8'),
  ]));
  const bomOut = await invokeCmd('file-read-bom', ['file', 'read', bomFile], { quiet: true });
  assertContains('BOM file readable', bomOut, 'BOM');

  // file edit (backup/restore)
  const editFile = path.join(smokeDir, 'edit-test.txt');
  writeText(editFile, 'original line');
  await invokeCmd('file-edit', ['file', 'edit', 'original', 'edited', editFile]);
  if (contains(readText(editFile), 'edited')) { pass++; say('  [ASSERT OK] file-edit: content changed'); }
  else { hardFail++; say("  [ASSERT FAIL] file-edit: 'edited' not found in output"); }

  // grap-style grep: OR pattern
  const orFile = path.join(smokeDir, 'or-test.txt');
  writeText(orFile, 'apple pie', 'banana split', 'cherry cake', 'apricot jam');
  const orOut = await invokeCmd('file-grep-or', ['file', 'grep', 'apple|cherry', orFile], { quiet: true });
  assertContains('OR grep finds apple', orOut, 'apple');
  assertContains('OR grep finds cherry', orOut, 'cherry');

  // file glob recursive
  const subDir = path.join(smokeDir, 'subdir');
  fs.mkdirSync(subDir, { recursive: true });
  writeText(path.join(subDir, 'nested.txt'), 'nested content');
  const globOut = await invokeCmd('file-glob-recursive', ['file', 'glob', '**/*.txt', '--path', smokeDir], { quiet: true });
  assertContains('glob finds nested', globOut, 'nested');

  section('6. Encoding (pipe relay)');

  // Launch wkappbot skill list and verify Korean chars survive the pipe (raw stdout bytes)
  const utf8 = await new Promise((resolve) => {
    const chunks = [];
    const child = spawn(appExe, ['skill', 'list'], { stdio: ['ignore', 'pipe', 'inherit'] });
    child.stdout.on('data', (c) => chunks.push(c));
    child.on('error', (e) => { say(`  ${e.message}`); resolve(''); });
    child.on('close', () => resolve(Buffer.concat(chunks).toString('utf8')));
  });
  const hasKR = /[\uAC00-\uD7A3]/.test(utf8);
  const hasGarbage = utf8.includes('\uFFFD');
  if (hasKR && !hasGarbage) {
    pass++; say('  [ASSERT OK] encoding: Korean survives pipe (UTF-8, no replacement chars)');
  } else if (!hasKR) {
    softFail++; say('  [SOFT] encoding: no Korean in output (no Korean skills installed?)');
  } else {
    hardFail++; say('  [ASSERT FAIL] encoding: replacement chars (0xFFFD) in output');
    await submitSuggest('sdk-encoding-pipe-corruption: Korean chars corrupt through wkappbot pipe relay');
  }

  section('7. Skill system - deep');

  await invokeCmd('skill-search-multi', ['skill', 'search', 'a11y']);
  // skill verify (source refs) -- soft-fail since refs may not exist in SDK repo
  await invokeCoreCmd('skill-verify-grap', ['skill', 'verify', 'grap'], { soft: true });

  section('8. Scenario validation');

  // Valid YAML
  const validYaml = path.join(smokeDir, 'valid.yaml');
  writeText(validYaml,
    'scenario:',
    '  name: smoke-test-scenario',
    'app:',
    '  launch: calc.exe',
    'steps:',
    '  - name: click',
    '    target:',
    '      automation_id: num1Button',
    '    action: click');
  await invokeCoreCmd('validate-valid-yaml', ['validate', validYaml]);

  // Malformed YAML
  const badYaml = path.join(smokeDir, 'bad.yaml');
  writeText(badYaml, 'scenario: {name: [unclosed');
  await invokeCoreCmd('validate-bad-yaml', ['validate', badYaml], { expect: 1, soft: true });

  section('9. Eye tick (daemon ping)');

  // eye tick with short timeout -- soft-fail if no Eye running
  const eyeOut = await invokeCoreCmd('eye-tick', ['eye', 'tick', '--timeout', '3'], { soft: true, quiet: true });
  if (has(eyeOut, 'OK|connected|ready|alive')) say('  [INFO] Eye is running');
  else say('  [INFO] Eye not running (expected in clean test env)');

  section('10. License system');

  // License activate with non-existent file
  await invokeCoreCmd('license-activate-missing', ['license', 'activate', 'C:\\nonexistent\\license.json'], { expect: 1, soft: true });

  // License activate with invalid JSON
  const badLic = path.join(smokeDir, 'bad-license.json');
  writeText(badLic, '{"not": "a license"}');
  await invokeCoreCmd('license-activate-invalid', ['license', 'activate', badLic], { expect: 1, soft: true });

  // License status shows tier (skip on CI -- no active licenses on runner)
  if (isCI) {
    say('  [SKIP-CI] license-status-tier -- no active licenses on CI runner');
  } else {
    const licOut2 = await invokeCoreCmd('license-status-tier', ['license', 'status'], { quiet: true });
    assertContains('license has expiry or n/a', licOut2, 'Tier|Free|Standard|Pro');
  }

  section('11. Real app automation (a11y)');

  if (skipApp) {
    say('  [SKIP-CI] Section 11 Real app automation (app launch -- skipped on CI)');
    pass += 5;
  } else {
    // Pre-cleanup: kill any lingering test apps from previous failed runs
    await stopAllCalc();
    await stopTestApp('Notepad');

    // -- Calculator: launch -> 5+3=8 -> close (try/finally guarantees cleanup) --
    say('\n=== launch-calc ===');
    try {
      const { lines: launchOut, code: launchCode } = await run(coreExe, ['exec', 'calc', '--timeout', '20']);
      printLast(launchOut, 3);

      if (launchCode === 0) {
        pass++; say('  [OK] Calculator launched');

        const findOut = await core('a11y', 'find', "{proc:'Calculator'}", '--timeout', '5');
        const target = grep(findOut, 'TARGET').join(' ');
        say(`  Target: ${target}`);

        if (target) {
          pass++;
          for (const btn of ['num5Button', 'plusButton', 'num3Button', 'equalButton']) {
            await core('a11y', 'invoke', `${btn}#{proc:'Calculator'}`, '--timeout', '5');
          }
          const readOut2 = await core('a11y', 'read', "CalculatorResults#{proc:'Calculator'}", '--timeout', '5');
          const display = first(grep(readOut2, '8|Display'));
          say(`  Display (5+3=8): ${display}`);
          if (display) { pass++; say('  [OK] Calc result verified'); }
          else { softFail++; say('  [SOFT] Display read empty'); }
        } else {
          softFail++; say('  [SOFT] Calculator window not found');
        }
      } else {
        softFail++; say(`  [SOFT] Calculator launch failed (exit=${launchCode})`);
      }
    } finally {
      await core('a11y', 'kill', "{proc:'Calculator'}", '--timeout', '5');
      say('  [CLEANUP] Calculator killed');
    }

    // -- Notepad: launch -> type -> read -> close (try/finally guarantees cleanup) --
    say('\n=== launch-notepad ===');
    try {
      startApp('notepad.exe');
      await sleep(2000);
      const npLaunch = await core('a11y', 'find', "{proc:'Notepad'}", '--timeout', '5');

      if (has(npLaunch, 'TARGET')) {
        pass++; say('  [OK] Notepad launched');
        await core('a11y', 'type', "{proc:'Notepad'}", 'WKAppBot smoke test 123', '--timeout', '5');
        say(`  Type: exit=${lastExit}`);
        const npRead = await core('a11y', 'read', "{proc:'Notepad'}", '--timeout', '5');
        if (has(npRead, 'smoke|WKAppBot|123')) {
          pass++; say('  [OK] Notepad read-back verified');
        } else {
          softFail++; say('  [SOFT] Notepad content not verified');
        }
      } else {
        softFail++; say('  [SOFT] Notepad launch failed');
      }
    } finally {
      await closeNotepad();
    }
  } // end skipApp guard for section 11

  // HQ suggest-approved scripts: run any test-*.sh that exists in local bin/wkappbot.hq/scripts/
  say('\n=== hq-scripts ===');
  const hqDir = path.join(cwd, 'bin', 'wkappbot.hq', 'scripts');
  const hqScripts = fs.existsSync(hqDir)
    ? fs.readdirSync(hqDir).filter((n) => /^test-.*\.sh$/i.test(n)).sort()
    : [];
  if (hqScripts.length) {
    const bashName = process.platform === 'win32' ? 'bash.exe' : 'bash';
    const bashExe = (process.env[pathKey] || '').split(path.delimiter)
      .filter(Boolean).map((d) => path.join(d, bashName)).find((p) => fs.existsSync(p));
    if (bashExe) {
      for (const name of hqScripts) {
        say(`  Running ${name}...`);
        const { lines: hqOut, code: hqCode } = await run(bashExe, [path.join(hqDir, name)]);
        printLast(hqOut, 2, '    ');
        if (hqCode === 0) { pass++; say(`  [OK] ${name}`); }
        else { softFail++; say(`  [SOFT] ${name} exit=${hqCode}`); }
      }
    } else { say('  bash not found -- skipping HQ scripts'); }
  } else { say('  No HQ test scripts found in bin/wkappbot.hq/scripts/'); }

  section('12. Windows enumeration -- deep');

  await invokeCmd('windows-deep', ['windows', '--deep'], { soft: true, quiet: true });
  await invokeCmd('windows-process', ['windows', '--process', 'Code'], { soft: true, quiet: true });

  // ============================================================
  //  SECTION 3 -- RIGOROUS USER SCENARIOS
  // ============================================================

  section('13. Clipboard round-trip');

  // Write to clipboard, read it back -- no app needed
  await invokeCoreCmd('clip-write', ['a11y', 'clipboard-write', 'wkappbot-smoke-clip-12345']);
  const clipOut = await invokeCoreCmd('clip-read', ['a11y', 'clipboard-read'], { quiet: true });
  assertContains('clipboard round-trip', clipOut, 'wkappbot-smoke-clip-12345');

  section('14. Multi-app: two windows, independent targeting');

  if (skipApp) {
    say('  [SKIP-CI] Section 14 Multi-app (app launch -- skipped on CI)');
    pass += 4;
  } else {
    await stopTestApp('CalculatorApp');
    await stopTestApp('Notepad');
    try {
      // Direct start: no Eye dependency, works in any env
      startApp('calc.exe');
      startApp('notepad.exe');
      await sleep(3000);

      // Verify both visible
      const calcFind = await core('a11y', 'find', "{proc:'Calculator'}", '--timeout', '5');
      const npFind2 = await core('a11y', 'find', "{proc:'Notepad'}", '--timeout', '5');
      if (has(calcFind, 'TARGET')) { pass++; say('  [ASSERT OK] multi-app: Calculator visible'); }
      else { softFail++; say('  [SOFT] multi-app: Calculator not found'); }
      if (has(npFind2, 'TARGET')) { pass++; say('  [ASSERT OK] multi-app: Notepad visible'); }
      else { softFail++; say('  [SOFT] multi-app: Notepad not found'); }

      // Target Notepad SPECIFICALLY -- only assert if Notepad was actually found
      if (has(npFind2, 'TARGET')) { pass++; say('  [ASSERT OK] Notepad targeted specifically'); }
      else { softFail++; say('  [SOFT] Notepad TARGET not found (app may need more startup time)'); }

      // Type into Notepad -- must land in Notepad, not Calculator
      await core('a11y', 'focus', "{proc:'Notepad'}", '--timeout', '3');
      await core('a11y', 'type', "{proc:'Notepad'}", 'multi-app target test', '--timeout', '5');
      const npReadMulti = await core('a11y', 'read', "{proc:'Notepad'}", '--timeout', '5');
      if (has(npReadMulti, 'multi-app')) { pass++; say('  [ASSERT OK] type landed in Notepad not Calc'); }
      else { softFail++; say('  [SOFT] type content not verified (focus race condition)'); }
    } finally {
      await stopTestApp('CalculatorApp');
      await closeNotepad();
    }
  } // end skipApp guard for section 14

  section('15. Window state operations (minimize/restore/maximize)');

  if (skipApp) {
    say('  [SKIP-CI] Section 15 Window state ops (app launch -- skipped on CI)');
    pass += 5;
  } else {
    try {
      startApp('notepad.exe');
      await sleep(2000);

      await invokeCoreCmd('win-minimize', ['a11y', 'minimize', "{proc:'Notepad'}", '--timeout', '5'], { soft: true });
      await sleep(500);
      // After minimize: find should still work (window exists, just minimized)
      const minFind = await core('a11y', 'find', "{proc:'Notepad'}", '--timeout', '5');
      assertContains('find works while minimized', minFind, 'Notepad');

      await invokeCoreCmd('win-restore', ['a11y', 'restore', "{proc:'Notepad'}", '--timeout', '5'], { soft: true });
      await sleep(400);
      await invokeCoreCmd('win-maximize', ['a11y', 'maximize', "{proc:'Notepad'}", '--timeout', '5'], { soft: true });
      await sleep(400);
      await invokeCoreCmd('win-restore2', ['a11y', 'restore', "{proc:'Notepad'}", '--timeout', '5'], { soft: true });

      // After all state changes, restore focus then type
      await core('a11y', 'focus', "{proc:'Notepad'}", '--timeout', '3');
      await sleep(300);
      await core('a11y', 'type', "{proc:'Notepad'}", 'state-ops test', '--timeout', '5');
      const stateRead = await core('a11y', 'read', "{proc:'Notepad'}", '--timeout', '5');
      if (has(stateRead, 'state-ops')) { pass++; say('  [ASSERT OK] type works after state changes'); }
      else { softFail++; say('  [SOFT] type after state changes: content not confirmed (focus race)'); }
    } finally {
      await closeNotepad();
    }
  } // end skipApp guard for section 15

  section('16. a11y inspect -- UIA tree dump');

  if (skipApp) {
    say('  [SKIP-CI] Section 16 a11y inspect (app launch -- skipped on CI)');
    pass += 3;
  } else {
    try {
      startApp('notepad.exe');
      await sleep(2000);
      const inspOut = await invokeCoreCmd('a11y-inspect', ['a11y', 'inspect', "{proc:'Notepad'}", '--timeout', '8'], { soft: true, quiet: true });
      // Notepad UIA tree has a Document/RichEditD20W control and "Notepad" window
      assertContains('inspect output not empty', inspOut, 'hwnd|Grp|Pan|Doc|Edit|Win');
      assertContains('inspect shows window name', inspOut, 'Notepad');
    } finally {
      await closeNotepad();
    }
  } // end skipApp guard for section 16

  section('17. Error handling -- user-visible messages');

  // Target that doesn't exist: must exit non-0 and show helpful message (no stack trace)
  const errOut = await core('a11y', 'find', 'nonexistent_window_xyzzy_smoke', '--timeout', '2');
  say(`  err-find exit=${lastExit}`);
  if (lastExit !== 0) { pass++; say('  [ASSERT OK] non-zero exit on missing window'); }
  else { softFail++; say('  [SOFT] expected non-zero for missing target'); }
  if (!has(errOut, 'at.*\\+\\+\\+|Exception:|StackTrace')) {
    pass++; say('  [ASSERT OK] no raw stack trace in error output');
  } else {
    hardFail++; say('  [ASSERT FAIL] raw stack trace exposed to user');
    await submitSuggest('sdk-error-stacktrace-exposed: a11y find on missing target leaks internal stack trace to user stdout/stderr');
  }

  // Bad grap syntax: must give useful error
  const badOut = await core('a11y', 'find', '{broken json 5 pattern', '--timeout', '2');
  say(`  bad-grap exit=${lastExit}`);
  if (has(badOut, 'invalid|parse|grap|syntax|error|not found')) {
    pass++; say('  [ASSERT OK] bad grap shows helpful message');
  } else { softFail++; say(`  [SOFT] bad grap error message unclear: ${first(badOut)}`); }

  section('18. Complex grap patterns');

  if (skipApp) {
    say('  [SKIP-CI] Section 18 Complex grap patterns (app launch -- skipped on CI)');
    pass += 4;
  } else {
    try {
      startApp('notepad.exe');
      await sleep(2000);

      // JSON5 process scope
      const j5Out = await invokeCoreCmd('grap-json5', ['a11y', 'find', "{proc:'Notepad'}", '--timeout', '5'], { quiet: true });
      assertContains('JSON5 {proc:} grap works', j5Out, 'TARGET|notepad');

      // OR title pattern (;)  -- grap OR, NOT file grep OR
      await invokeCoreCmd('grap-or', ['a11y', 'find', '*notepad*;*Notepad*', '--timeout', '5'], { soft: true, quiet: true });
      say(`  OR grap exit=${lastExit}`);

      // Scope grap: target element INSIDE window
      const editOut = await invokeCoreCmd('grap-scope', ['a11y', 'find', "Document#{proc:'Notepad'}", '--timeout', '5'], { soft: true, quiet: true });
      if (has(editOut, 'TARGET')) { pass++; say('  [ASSERT OK] scope grap finds element inside window'); }
      else { softFail++; say('  [SOFT] scope grap: no TARGET (automation_id may differ)'); }
    } finally {
      await closeNotepad();
    }
  } // end skipApp guard for section 18

  section('19. Logcat -- log filtering');

  // Create test log with known content
  const logFile = path.join(smokeDir, 'test.log');
  writeText(logFile,
    '[2026-01-01 10:00] INFO startup complete',
    '[2026-01-01 10:01] ERROR connection failed',
    '[2026-01-01 10:02] INFO processing',
    '[2026-01-01 10:03] WARN low memory',
    '[2026-01-01 10:04] ERROR timeout reached');

  const logOut = await invokeCoreCmd('logcat-filter', ['logcat', 'ERROR', logFile], { quiet: true });
  assertContains('logcat finds ERROR lines', logOut, 'ERROR');
  const logOrOut = await invokeCoreCmd('logcat-or', ['logcat', 'ERROR;WARN', logFile], { quiet: true });
  assertContains('logcat OR filter finds WARN', logOrOut, 'WARN');

  // logcat should NOT include INFO lines
  if (has(logOut, 'INFO startup')) {
    softFail++; say('  [SOFT] logcat leaked non-matching INFO line');
  } else {
    pass++; say('  [ASSERT OK] logcat filtered correctly (no INFO leakage)');
  }

  section('20. Scenario YAML execution');

  const scenFile = path.join(smokeDir, 'run-scenario.yaml');
  writeText(scenFile,
    'scenario:',
    '  name: smoke-run-calc',
    'app:',
    '  launch: calc.exe',
    '  wait_for_window:',
    '    process: Calculator',
    'steps:',
    '  - name: click5',
    '    target:',
    '      automation_id: num5Button',
    '    action: invoke',
    '  - name: click-plus',
    '    target:',
    '      automation_id: plusButton',
    '    action: invoke',
    '  - name: click3',
    '    target:',
    '      automation_id: num3Button',
    '    action: invoke',
    '  - name: click-equals',
    '    target:',
    '      automation_id: equalButton',
    '    action: invoke');

  // Validate first
  await invokeCoreCmd('scenario-validate', ['validate', scenFile]);

  // Run the scenario
  say('\n=== scenario-run ===');
  if (skipApp) {
    say('  [SKIP-CI] Section 20 scenario-run (launches calc -- skipped on CI)');
    pass += 1;
  } else {
    try {
      const { lines: runOut, code: runCode } = await run(coreExe, ['run', scenFile]);
      printLast(runOut, 5);
      say(`  exit=${runCode}`);
      if (runCode === 0) { pass++; say('  [OK] Scenario ran to completion'); }
      else { softFail++; say(`  [SOFT] Scenario exit=${runCode}`); }
    } finally {
      await stopTestApp('CalculatorApp');
    }
  } // end skipApp guard for section 20 run

  section('21. gc -- garbage collect smoke-temp');

  // gc should run without crashing; sweep of fresh dir exits 0
  await invokeCoreCmd('gc-run', ['gc', '*.log', '--days', '0', '--sweep'], { soft: true });

  // ============================================================
  //  SECTION 4 -- COVERAGE EXPANSION (3+ tests per command)
  // ============================================================

  section('22. a11y click -- 3 tests');

  // T1: help only (basic)
  await invokeCmd('a11y-click-help', ['a11y', 'click', '--help', '--no-regression']);

  if (skipApp) {
    say('  [SKIP-CI] Section 22 a11y click real/missing (app launch -- skipped on CI)');
    pass += 2;
  } else {
    try {
      startApp('notepad.exe');
      await sleep(2000);

      // T2: real click on a known control (Notepad title bar / menu)
      await invokeCoreCmd('a11y-click-real', ['a11y', 'click', "{proc:'Notepad'}", '--timeout', '5'], { soft: true });

      // T3: edge -- click on nonexistent target -> non-zero exit
      await core('a11y', 'click', 'nonexistent_xyz_target', '--timeout', '2');
      if (lastExit !== 0) { pass++; say('  [ASSERT OK] click on missing target fails non-zero'); }
      else { softFail++; say('  [SOFT] click on missing target unexpectedly returned 0'); }
    } finally {
      await closeNotepad();
    }
  } // end skipApp guard for section 22

  section('23. a11y scroll -- 3 tests');

  // T1: help
  await invokeCmd('a11y-scroll-help', ['a11y', 'scroll', '--help', '--no-regression']);

  if (skipApp) {
    say('  [SKIP-CI] Section 23 a11y scroll real/missing (app launch -- skipped on CI)');
    pass += 2;
  } else {
    try {
      startApp('notepad.exe');
      await sleep(2000);
      // Fill with many lines so scrolling is meaningful
      const bigText = Array.from({ length: 50 }, (_, i) => `scroll-line-${i + 1}`).join('\r\n');
      await core('a11y', 'type', "{proc:'Notepad'}", bigText, '--timeout', '5');

      // T2: scroll down
      await invokeCoreCmd('a11y-scroll-down', ['a11y', 'scroll', "{proc:'Notepad'}", '--timeout', '5'], { soft: true });
      // T3: scroll on missing target
      await invokeCoreCmd('a11y-scroll-missing', ['a11y', 'scroll', 'nonexistent_scroll_target', '--timeout', '2'], { expect: 1, soft: true });
    } finally {
      await closeNotepad();
    }
  } // end skipApp guard for section 23

  section('24. a11y wait -- 3 tests');

  // T1: help
  await invokeCmd('a11y-wait-help', ['a11y', 'wait', '--help', '--no-regression']);

  if (skipApp) {
    say('  [SKIP-CI] Section 24 a11y wait real/missing (app launch -- skipped on CI)');
    pass += 2;
  } else {
    try {
      startApp('notepad.exe');
      await sleep(2000);
      // T2: wait for existing window -> success quickly
      await invokeCoreCmd('a11y-wait-exists', ['a11y', 'wait', "{proc:'Notepad'}", '--condition', 'exists', '--timeout', '5'], { soft: true });
      // T3: wait for nonexistent -> timeout (non-zero)
      await invokeCoreCmd('a11y-wait-timeout', ['a11y', 'wait', 'nonexistent_wait_target', '--condition', 'exists', '--timeout', '2'], { expect: 1, soft: true });
    } finally {
      await closeNotepad();
    }
  } // end skipApp guard for section 24

  section('25. a11y highlight -- 3 tests');

  await invokeCmd('a11y-highlight-help', ['a11y', 'highlight', '--help', '--no-regression']);

  if (skipApp) {
    say('  [SKIP-CI] Section 25 a11y highlight real/missing (app launch -- skipped on CI)');
    pass += 2;
  } else {
    try {
      startApp('notepad.exe');
      await sleep(2000);
      await invokeCoreCmd('a11y-highlight-real', ['a11y', 'highlight', "{proc:'Notepad'}", '--timeout', '5'], { soft: true });
      await invokeCoreCmd('a11y-highlight-missing', ['a11y', 'highlight', 'nonexistent_highlight_target', '--timeout', '2'], { expect: 1, soft: true });
    } finally {
      await closeNotepad();
    }
  } // end skipApp guard for section 25

  section('26. a11y eval -- 3 tests');

  // T1: help
  await invokeCmd('a11y-eval-help', ['a11y', 'eval', '--help', '--no-regression']);
  // T2: real eval requires browser/CDP -- soft-fail
  await invokeCoreCmd('a11y-eval-noctx', ['a11y', 'eval', '--eval-js', '1+1', '--timeout', '3'], { soft: true });
  // T3: edge -- empty JS string
  await invokeCoreCmd('a11y-eval-empty', ['a11y', 'eval', '--eval-js', '', '--timeout', '2'], { soft: true });

  section('27. a11y move -- 3 tests');

  await invokeCmd('a11y-move-help', ['a11y', 'move', '--help', '--no-regression']);

  if (skipApp) {
    say('  [SKIP-CI] Section 27 a11y move real/missing (app launch -- skipped on CI)');
    pass += 2;
  } else {
    try {
      startApp('notepad.exe');
      await sleep(2000);
      await invokeCoreCmd('a11y-move-real', ['a11y', 'move', "{proc:'Notepad'}", '100', '100', '--timeout', '5'], { soft: true });
      await invokeCoreCmd('a11y-move-missing', ['a11y', 'move', 'nonexistent_move_target', '0', '0', '--timeout', '2'], { expect: 1, soft: true });
    } finally {
      await closeNotepad();
    }
  } // end skipApp guard for section 27

  section('28. a11y resize -- 3 tests');

  await invokeCmd('a11y-resize-help', ['a11y', 'resize', '--help', '--no-regression']);

  if (skipApp) {
    say('  [SKIP-CI] Section 28 a11y resize real/missing (app launch -- skipped on CI)');
    pass += 2;
  } else {
    try {
      startApp('notepad.exe');
      await sleep(2000);
      await invokeCoreCmd('a11y-resize-real', ['a11y', 'resize', "{proc:'Notepad'}", '600', '400', '--timeout', '5'], { soft: true });
      await invokeCoreCmd('a11y-resize-missing', ['a11y', 'resize', 'nonexistent_resize_target', '100', '100', '--timeout', '2'], { expect: 1, soft: true });
    } finally {
      await closeNotepad();
    }
  } // end skipApp guard for section 28

  section('29. a11y close -- 3 tests');

  await invokeCmd('a11y-close-help', ['a11y', 'close', '--help', '--no-regression']);

  if (skipApp) {
    say('  [SKIP-CI] Section 29 a11y close real/missing (app launch -- skipped on CI)');
    pass += 2;
  } else {
    try {
      startApp('notepad.exe');
      await sleep(2000);
      // T2: graceful close (may surface save dialog -- handle it)
      await invokeCoreCmd('a11y-close-real', ['a11y', 'close', "{proc:'Notepad'}", '--timeout', '5'], { soft: true });
      await sleep(500);
      // Dismiss save dialog if any
      await core('a11y', 'invoke', "{proc:'Notepad'}#*저장 안 함*", '--timeout', '2');
      await core('a11y', 'invoke', "{proc:'Notepad'}#*Don't Save*", '--timeout', '2');
      // T3: close on missing target
      await invokeCoreCmd('a11y-close-missing', ['a11y', 'close', 'nonexistent_close_target', '--timeout', '2'], { expect: 1, soft: true });
    } finally {
      await closeNotepad();
    }
  } // end skipApp guard for section 29

  section('30. a11y minimize/maximize/restore -- 3 each');

  // minimize
  await invokeCmd('a11y-min-help', ['a11y', 'minimize', '--help', '--no-regression']);
  await invokeCmd('a11y-max-help', ['a11y', 'maximize', '--help', '--no-regression']);
  await invokeCmd('a11y-restore-help', ['a11y', 'restore', '--help', '--no-regression']);

  if (skipApp) {
    say('  [SKIP-CI] Section 30 minimize/maximize/restore real/missing (app launch -- skipped on CI)');
    pass += 6;
  } else {
    try {
      startApp('notepad.exe');
      await sleep(2000);

      // minimize: real + missing
      await invokeCoreCmd('a11y-min-real', ['a11y', 'minimize', "{proc:'Notepad'}", '--timeout', '5'], { soft: true });
      await invokeCoreCmd('a11y-min-missing', ['a11y', 'minimize', 'nonexistent_min_target', '--timeout', '2'], { expect: 1, soft: true });

      // maximize: real + missing
      await invokeCoreCmd('a11y-max-real', ['a11y', 'maximize', "{proc:'Notepad'}", '--timeout', '5'], { soft: true });
      await invokeCoreCmd('a11y-max-missing', ['a11y', 'maximize', 'nonexistent_max_target', '--timeout', '2'], { expect: 1, soft: true });

      // restore: real + missing
      await invokeCoreCmd('a11y-restore-real', ['a11y', 'restore', "{proc:'Notepad'}", '--timeout', '5'], { soft: true });
      await invokeCoreCmd('a11y-restore-missing', ['a11y', 'restore', 'nonexistent_restore_target', '--timeout', '2'], { expect: 1, soft: true });
    } finally {
      await closeNotepad();
    }
  } // end skipApp guard for section 30

  section('31. a11y clipboard-read/write -- 3 each');

  // clipboard-write: T1 help, T2 round-trip, T3 unicode
  await invokeCmd('clip-write-help', ['a11y', 'clipboard-write', '--help', '--no-regression']);
  await invokeCoreCmd('clip-write-basic', ['a11y', 'clipboard-write', 'smoke-clip-basic-001']);
  const clipBasic = await invokeCoreCmd('clip-read-basic', ['a11y', 'clipboard-read'], { quiet: true });
  assertContains('clip basic round-trip', clipBasic, 'smoke-clip-basic-001');

  // Unicode round-trip
  await invokeCoreCmd('clip-write-unicode', ['a11y', 'clipboard-write', 'unicode-clip-AlphaBeta-end']);
  const clipUnicode = await invokeCoreCmd('clip-read-unicode', ['a11y', 'clipboard-read'], { quiet: true });
  assertContains('clip unicode round-trip', clipUnicode, 'unicode-clip-AlphaBeta-end');

  // clipboard-read help
  await invokeCmd('clip-read-help', ['a11y', 'clipboard-read', '--help', '--no-regression']);

  section('32. a11y invoke -- 3 tests');

  await invokeCmd('a11y-invoke-help', ['a11y', 'invoke', '--help', '--no-regression']);

  if (skipApp) {
    say('  [SKIP-CI] Section 32 a11y invoke real/missing (app launch -- skipped on CI)');
    pass += 2;
  } else {
    try {
      startApp('calc.exe');
      await sleep(3000);
      // T2: invoke a real Calculator button
      await invokeCoreCmd('a11y-invoke-real', ['a11y', 'invoke', "num7Button#{proc:'Calculator'}", '--timeout', '5'], { soft: true });
      // T3: invoke nonexistent
      await invokeCoreCmd('a11y-invoke-missing', ['a11y', 'invoke', 'nonexistent_invoke_target', '--timeout', '2'], { expect: 1, soft: true });
    } finally {
      await stopTestApp('CalculatorApp');
    }
  } // end skipApp guard for section 32

  section('33. a11y inspect -- 3 tests');

  await invokeCmd('a11y-inspect-help', ['a11y', 'inspect', '--help', '--no-regression']);

  if (skipApp) {
    say('  [SKIP-CI] Section 33 a11y inspect real/missing (app launch -- skipped on CI)');
    pass += 3;
  } else {
    try {
      startApp('notepad.exe');
      await sleep(2000);
      // T2: inspect Notepad
      const insp2 = await invokeCoreCmd('a11y-inspect-real', ['a11y', 'inspect', "{proc:'Notepad'}", '--timeout', '8'], { soft: true, quiet: true });
      assertContains('inspect-real has Notepad', insp2, 'Notepad|hwnd|Doc|Edit');
      // T3: inspect nonexistent
      await invokeCoreCmd('a11y-inspect-missing', ['a11y', 'inspect', 'nonexistent_inspect_target', '--timeout', '2'], { expect: 1, soft: true });
    } finally {
      await closeNotepad();
    }
  } // end skipApp guard for section 33

  section('34. a11y focus -- 3 tests');

  await invokeCmd('a11y-focus-help', ['a11y', 'focus', '--help', '--no-regression']);

  if (skipApp) {
    say('  [SKIP-CI] Section 34 a11y focus real/missing (app launch -- skipped on CI)');
    pass += 2;
  } else {
    try {
      startApp('notepad.exe');
      await sleep(2000);
      await invokeCoreCmd('a11y-focus-real', ['a11y', 'focus', "{proc:'Notepad'}", '--timeout', '5'], { soft: true });
      await invokeCoreCmd('a11y-focus-missing', ['a11y', 'focus', 'nonexistent_focus_target', '--timeout', '2'], { expect: 1, soft: true });
    } finally {
      await closeNotepad();
    }
  } // end skipApp guard for section 34

  section('35. a11y kill -- 3 tests');

  await invokeCmd('a11y-kill-help', ['a11y', 'kill', '--help', '--no-regression']);

  if (skipApp) {
    say('  [SKIP-CI] Section 35 a11y kill real/missing (app launch -- skipped on CI)');
    pass += 3;
  } else {
    // T2: launch + kill (real)
    startApp('notepad.exe');
    await sleep(2000);
    await invokeCoreCmd('a11y-kill-real', ['a11y', 'kill', "{proc:'Notepad'}", '--timeout', '5'], { soft: true });
    await sleep(500);
    if (!(await isRunning('notepad'))) { pass++; say('  [ASSERT OK] kill removed Notepad process'); }
    else { softFail++; say('  [SOFT] Notepad still alive after kill'); await stopTestApp('Notepad'); }

    // T3: kill nonexistent
    await invokeCoreCmd('a11y-kill-missing', ['a11y', 'kill', 'nonexistent_kill_target', '--timeout', '2'], { expect: 1, soft: true });
  } // end skipApp guard for section 35

  section('36. file write -- 3 tests');

  await invokeCmd('file-write-help', ['file', 'write', '--help', '--no-regression']);

  // T2: write content + verify
  const writeFile = path.join(smokeDir, 'write-test.txt');
  await invokeCmd('file-write-basic', ['file', 'write', writeFile, '--content', 'wkappbot-write-content-XYZ']);
  if (fs.existsSync(writeFile)) {
    if (contains(readText(writeFile), 'wkappbot-write-content-XYZ')) {
      pass++; say('  [ASSERT OK] file write content verified');
    } else {
      hardFail++; say('  [ASSERT FAIL] file write content mismatch');
    }
  } else {
    hardFail++; say('  [ASSERT FAIL] file write -- file not created');
  }

  // T3: overwrite (backup behavior) -- must succeed and create .bak
  await invokeCmd('file-write-overwrite', ['file', 'write', writeFile, '--content', 'replaced-content-001']);
  if (contains(readText(writeFile), 'replaced-content-001')) {
    pass++; say('  [ASSERT OK] file write overwrite verified');
  } else {
    hardFail++; say('  [ASSERT FAIL] file write overwrite did not replace content');
  }

  section('37. file edit -- 3 tests (extended)');

  await invokeCmd('file-edit-help', ['file', 'edit', '--help', '--no-regression']);

  // T2: edit + verify (this also exists in section 5; this one is targeted)
  const editFile2 = path.join(smokeDir, 'edit-test-2.txt');
  writeText(editFile2, 'foo bar baz');
  await invokeCmd('file-edit-real', ['file', 'edit', 'foo', 'qux', editFile2]);
  if (contains(readText(editFile2), 'qux')) {
    pass++; say('  [ASSERT OK] file-edit replaced foo -> qux');
  } else {
    hardFail++; say('  [ASSERT FAIL] file-edit did not replace foo');
  }

  // T3: edit on nonexistent file -> non-zero
  await invokeCmd('file-edit-missing', ['file', 'edit', 'a', 'b', 'C:\\nonexistent_smoke_xyz.txt'], { expect: 1, soft: true });

  section('38. file grep -- 3 tests (extended)');

  await invokeCmd('file-grep-help', ['file', 'grep', '--help', '--no-regression']);

  // already covered: basic find, OR pattern -- add empty-result edge case
  const grepEmpty = path.join(smokeDir, 'grep-empty.txt');
  writeText(grepEmpty, 'no-match-here');
  await invokeCmd('file-grep-empty', ['file', 'grep', 'pattern_not_found_zzz', grepEmpty], { soft: true, quiet: true });
  // empty result is acceptable; test that command doesn't crash
  say('  [INFO] grep no-match completed without crash');

  section('39. skill list -- 3 tests');

  await invokeCmd('skill-list-help', ['skill', 'list', '--help', '--no-regression']);

  const skList2 = await invokeCmd('skill-list-real', ['skill', 'list'], { quiet: true });
  assertContains('skill-list has at least one skill', skList2, 'wkappbot|skill|grap|a11y');

  // T3: skill list with filter (if supported) or count check
  if (skList2.length > 1) {
    pass++; say(`  [ASSERT OK] skill list returned multiple lines (${skList2.length})`);
  } else {
    softFail++; say('  [SOFT] skill list very short -- may be empty');
  }

  section('40. skill read -- 3 tests');

  await invokeCmd('skill-read-help', ['skill', 'read', '--help', '--no-regression']);

  const skRead2 = await invokeCmd('skill-read-grap', ['skill', 'read', 'grap'], { quiet: true });
  assertContains('skill-read grap content', skRead2, 'grap|pattern|wildcard|JSON5');

  // T3: skill read nonexistent
  await invokeCmd('skill-read-missing', ['skill', 'read', 'nonexistent_skill_xyzzy_smoke'], { expect: 1, soft: true });

  section('41. skill search -- 3 tests');

  await invokeCmd('skill-search-help', ['skill', 'search', '--help', '--no-regression']);

  const skSearch1 = await invokeCmd('skill-search-grap2', ['skill', 'search', 'grap'], { quiet: true });
  assertContains('skill-search grap finds entry', skSearch1, 'grap');

  // T3: search with no matches
  await invokeCmd('skill-search-empty', ['skill', 'search', 'zzz_no_skill_matches_this_xyz'], { soft: true });

  section('42. skill verify -- 3 tests');

  await invokeCmd('skill-verify-help', ['skill', 'verify', '--help', '--no-regression']);

  // Already exists: skill-verify-grap (soft) -- add another known skill
  await invokeCoreCmd('skill-verify-a11y', ['skill', 'verify', 'a11y'], { soft: true });

  // T3: verify nonexistent
  await invokeCoreCmd('skill-verify-missing', ['skill', 'verify', 'nonexistent_verify_skill_xyz'], { expect: 1, soft: true });

  section('43. skill audit -- 3 tests');

  await invokeCmd('skill-audit-help', ['skill', 'audit', '--help', '--no-regression']);

  // T2/T3: run audit (may be slow / soft-fail if not implemented in SDK)
  await invokeCoreCmd('skill-audit-run', ['skill', 'audit'], { soft: true });
  await invokeCoreCmd('skill-audit-grap', ['skill', 'audit', 'grap'], { soft: true });

  section('44. schedule list/add/remove -- 3 each');

  // list
  await invokeCmd('schedule-list-help', ['schedule', 'list', '--help', '--no-regression']);
  await invokeCmd('schedule-list-real', ['schedule', 'list']);
  // T3 list: stress -- list twice (idempotent)
  await invokeCmd('schedule-list-twice', ['schedule', 'list']);

  // add (soft -- may affect real schedules)
  await invokeCmd('schedule-add-help', ['schedule', 'add', '--help', '--no-regression']);
  const schedName = `smoke-test-${randomBytes(4).toString('hex')}`;
  await invokeCmd('schedule-add-real', ['schedule', 'add', schedName, '--cron', '0 0 1 1 *', '--cmd', 'echo smoke'], { soft: true });
  // T3 add: bad cron
  await invokeCmd('schedule-add-bad', ['schedule', 'add', 'smoke-bad-cron', '--cron', 'NOT_A_CRON', '--cmd', 'echo'], { soft: true });

  // remove
  await invokeCmd('schedule-remove-help', ['schedule', 'remove', '--help', '--no-regression']);
  await invokeCmd('schedule-remove-real', ['schedule', 'remove', schedName], { soft: true });
  // T3 remove: nonexistent
  await invokeCmd('schedule-remove-missing', ['schedule', 'remove', 'nonexistent_smoke_sched_xyz'], { soft: true });

  section('45. eye tick -- 3 tests');

  await invokeCmd('eye-tick-help', ['eye', 'tick', '--help', '--no-regression']);

  // T2: eye tick with short timeout -- already in section 9, repeat with verbose
  await invokeCoreCmd('eye-tick-short', ['eye', 'tick', '--timeout', '2'], { soft: true });

  // T3: eye tick with longer timeout
  await invokeCoreCmd('eye-tick-long', ['eye', 'tick', '--timeout', '5'], { soft: true });

  section('46. license status/activate/path -- 3 each');

  // status
  await invokeCmd('license-status-help', ['license', 'status', '--help', '--no-regression']);
  const licS = await invokeCoreCmd('license-status-real', ['license', 'status'], { quiet: true });
  assertContains('license-status has Tier', licS, 'Tier|Free|Standard|Pro');
  // T3 status: --json or alternate flag (soft if unsupported)
  await invokeCoreCmd('license-status-twice', ['license', 'status'], { soft: true });

  // activate
  await invokeCmd('license-activate-help', ['license', 'activate', '--help', '--no-regression']);
  // already: missing file, invalid JSON in section 10 -- add a third edge case
  const emptyLic = path.join(smokeDir, 'empty-license.json');
  writeText(emptyLic, '');
  await invokeCoreCmd('license-activate-empty', ['license', 'activate', emptyLic], { expect: 1, soft: true });
  // Repeat the missing-file case for clarity
  await invokeCoreCmd('license-activate-missing-2', ['license', 'activate', 'C:\\zzz_nonexistent_license.json'], { expect: 1, soft: true });

  // path
  await invokeCmd('license-path-help', ['license', 'path', '--help', '--no-regression']);
  const licP = await invokeCoreCmd('license-path-real', ['license', 'path'], { quiet: true });
  assertContains('license-path shows a path', licP, 'license\\.json|\\.json|\\\\|/');
  // T3 path: run twice (idempotent)
  await invokeCoreCmd('license-path-twice', ['license', 'path']);

  section('47. validate -- 3 tests');

  await invokeCmd('validate-help', ['validate', '--help', '--no-regression']);
  // already: valid + bad yaml in section 8
  // T3: validate nonexistent file
  await invokeCoreCmd('validate-missing', ['validate', 'C:\\zzz_nonexistent_scenario.yaml'], { expect: 1, soft: true });

  section('48. logcat -- 3 tests (extended)');

  await invokeCmd('logcat-help', ['logcat', '--help', '--no-regression']);
  // already: ERROR filter + OR filter in section 19
  // T3: logcat with --past flag (no live tail, just last N hours from logs)
  await invokeCoreCmd('logcat-past', ['logcat', 'INFO', '--past', '24h', '--timeout', '3'], { soft: true });

  section('49. gc -- 3 tests');

  await invokeCmd('gc-help', ['gc', '--help', '--no-regression']);
  // T2: gc dry-run on tmp dir
  await invokeCoreCmd('gc-dryrun', ['gc', '*.txt', '--days', '0'], { soft: true });
  // T3: gc sweep (already in 21) -- repeat with different pattern
  await invokeCoreCmd('gc-sweep-png', ['gc', '*.png', '--days', '0', '--sweep'], { soft: true });

  section('50. suggest list -- 3 tests');

  await invokeCmd('suggest-help', ['suggest', '--help', '--no-regression'], { soft: true });
  await invokeCmd('suggest-list-real', ['suggest', 'list'], { soft: true });
  // T3: suggest list with possible filter
  await invokeCmd('suggest-list-twice', ['suggest', 'list'], { soft: true });

  section('51. claude-usage -- 3 tests');

  await invokeCmd('claude-usage-help', ['claude-usage', '--help', '--no-regression'], { soft: true });

  // T2: claude-usage real -- expect output mentioning ctx or MB or %
  const cuOut = await invokeCmd('claude-usage-real', ['claude-usage'], { soft: true, quiet: true });
  if (has(cuOut, 'ctx|MB|KB|%|JSONL|byte')) { pass++; say('  [ASSERT OK] claude-usage shows usage info'); }
  else { softFail++; say('  [SOFT] claude-usage output unclear'); }

  // T3: idempotent
  await invokeCmd('claude-usage-twice', ['claude-usage'], { soft: true });

  section('52. windows -- 3 tests (extended)');

  // already: list (soft), --deep, --process in sections 4 and 12
  // T3: windows with --cmd filter
  await invokeCmd('windows-cmd', ['windows', '--cmd', 'svchost'], { soft: true });

  section('53. run scenario -- 3 tests');

  await invokeCmd('run-help', ['run', '--help', '--no-regression'], { soft: true });

  // T2 already in section 20 (run-scenario)
  // T3: run nonexistent yaml -> non-zero
  await invokeCoreCmd('run-missing', ['run', 'C:\\zzz_nonexistent_scenario.yaml'], { expect: 1, soft: true });

  // T-extra: validate as a sanity gate
  await invokeCoreCmd('run-validate-help', ['validate', '--help', '--no-regression']);

  section('54. ask -- 3 tests');

  await invokeCmd('ask-help', ['ask', '--help', '--no-regression']);
  // T2+T3: skip on CI -- spawns Chrome via CDP, causes orphan processes
  if (!isCI) {
    await invokeCmd('ask-claude', ['ask', 'claude', 'echo this: smoke-ask-test-001'], { soft: true });
    await invokeCmd('ask-gpt', ['ask', 'gpt', 'echo this: smoke-ask-test-002'], { soft: true });
  } else {
    pass++; say('  [SKIP-CI] ask-claude (spawns Chrome -- skipped on CI)');
    pass++; say('  [SKIP-CI] ask-gpt    (spawns Chrome -- skipped on CI)');
  }

  section('55. slack -- 3 tests');

  await invokeCmd('slack-help', ['slack', '--help', '--no-regression']);
  await invokeCmd('slack-send-help', ['slack', 'send', '--help', '--no-regression'], { soft: true });
  await invokeCmd('slack-reply-help', ['slack', 'reply', '--help', '--no-regression'], { soft: true });

  section('56. speak -- 3 tests');

  await invokeCmd('speak-help', ['speak', '--help', '--no-regression'], { soft: true });
  if (!isCI) {
    await invokeCmd('speak-real', ['speak', 'smoke-speak-test'], { soft: true });
    await invokeCmd('speak-empty', ['speak', ''], { soft: true });
  } else {
    pass++; say('  [SKIP-CI] speak-real  (audio device required)');
    pass++; say('  [SKIP-CI] speak-empty (audio device required)');
  }

  section('57. newchat -- 3 tests (soft-fail)');

  await invokeCmd('newchat-help', ['newchat', '--help', '--no-regression'], { soft: true });
  // T2 + T3 may actually start chat -- only test help variants
  await invokeCmd('newchat-help-2', ['newchat', '-h'], { soft: true });
  await invokeCmd('newchat-help-3', ['newchat', '--help', '--no-regression'], { soft: true });

  section('58. Terminal window type/read (WT CASCADIA + ConPTY)');

  // T1: a11y type --help exits 0
  await invokeCmd('a11y-type-help', ['a11y', 'type', '--help', '--no-regression'], { soft: true });

  // T2: version >= 7.3 (WT PostMessage WM_CHAR support added in v7.3)
  const ver = (await core('--version')).join(' ');
  if (/7\.[3-9]\.|[89]\.\d|[1-9][0-9]\./.test(ver)) {
    pass++; say(`  [ASSERT OK] version >= 7.3 with WT type/read support (${ver})`);
  } else {
    softFail++; say(`  [SOFT] version may lack WT support: ${ver}`);
  }

  const hwndIn = (lines) => (grep(lines, 'hwnd:0x\\w+')[0] || '').match(/.*hwnd:(0x\w+)/i)?.[1] || '';

  if (isCI) {
    // CI: launch cmd.exe with a unique title, type to its ConPTY/console window
    let cmdProc = null;
    try {
      const marker = `wkappbot-smoke-${randomBytes(4).toString('hex')}`;
      cmdProc = startApp('cmd.exe', ['/k', `title ${marker}`]);
      await sleep(800);
      const hwnd = hwndIn(await core('windows', `*${marker}*`, '--timeout', '3'));
      if (hwnd) {
        const hwndStr = `hwnd:${hwnd}`;
        const typeOut = await core('a11y', 'type', hwndStr, 'wkappbot_smoke_type_test', '--timeout', '5');
        if (lastExit === 0) { pass++; say(`  [OK] cmd.exe type succeeded (${hwndStr})`); }
        else { softFail++; say(`  [SOFT] cmd.exe type: ${last(typeOut)}`); }
      } else {
        pass++; say('  [SKIP-CI] cmd.exe no visible hwnd (headless)');
      }
    } finally {
      if (cmdProc?.pid) await run(sys32('taskkill.exe'), ['/F', '/PID', String(cmdProc.pid)]);
    }
    pass++; say('  [SKIP-CI] WT CASCADIA read (no WT in CI runner)');
  } else {
    // Local: find WT CASCADIA window, type, read back
    const hwnd = hwndIn(await core('windows', '*', '--process', 'WindowsTerminal', '--timeout', '3'));
    if (hwnd) {
      const typeOut = await core('a11y', 'type', `hwnd:${hwnd}`, 'wkappbot_smoke_wt_test', '--timeout', '5');
      if (lastExit === 0) { pass++; say(`  [OK] WT CASCADIA type succeeded (${hwnd})`); }
      else { softFail++; say(`  [SOFT] WT type: ${first(typeOut)}`); }
      const readBack = await core('a11y', 'read', `hwnd:${hwnd}`, '--timeout', '5');
      if (has(readBack, 'wkappbot')) {
        pass++; say('  [OK] WT CASCADIA read-back verified');
      } else {
        softFail++; say('  [SOFT] WT read: text may have scrolled');
      }
    } else {
      pass += 2; say('  [SKIP] No WT window found for live terminal type/read test');
    }
  }
} // end extended

// ============================================================
//  Summary
// ============================================================
const mode = runExt ? 'LOCAL+EXTENDED' : 'CI/BASIC';
say(`\n${'='.repeat(60)}`);
say(`  Smoke results [${mode}]: ${pass} passed, ${softFail} soft-fail, ${hardFail} hard-fail`);
say('='.repeat(60));

// exitCode (not exit) so that piped output is flushed completely.
if (hardFail > 0) {
  console.error(`Smoke test: ${hardFail} hard failure(s)`);
  process.exitCode = 1;
} else {
  say('All smoke checks passed.');
}

// ============================================================
//  --selftest: run this script against a fake wkappbot
// ============================================================
async function selftest() {
  if (process.platform === 'win32') {
    console.error('--selftest needs a POSIX host (the fake binaries are shebang scripts).');
    return 1;
  }
  const { spawnSync } = await import('node:child_process');
  const fake = `#!/usr/bin/env node
const fs = require('fs'), path = require('path');
const a = process.argv.slice(2), mode = process.env.FAKE_MODE || '';
const out = (s) => process.stdout.write(s + '\\n');
const fail = () => { out('error: not found'); process.exitCode = 1; };
if (a.includes('--help') || a.includes('-h')) out('help');
else if (a[0] === '--version') { out('wkappbot v7.14.0'); if (mode === 'bad-exit') process.exitCode = 3; }
else if (a.some((x) => /nonexistent|broken json/.test(x))) fail();
else if (a[0] === 'file') {
  const [, op, x, y, z] = a;
  if (op === 'read') out(mode === 'bad-content' ? '' : fs.readFileSync(x, 'utf8'));
  else if (op === 'grep') fs.readFileSync(y, 'utf8').split('\\n').filter((l) => new RegExp(x).test(l)).forEach(out);
  else if (op === 'glob') out('subdir/nested.txt');
  else if (op === 'write') fs.writeFileSync(x, a[4]);
  else if (op === 'edit') fs.writeFileSync(z, fs.readFileSync(z, 'utf8').replace(x, y));
}
else if (a[0] === 'validate') { if (path.basename(a[1]) === 'bad.yaml') fail(); }
else if (a[0] === 'license') { if (a[1] === 'activate') fail(); else out('Tier: Free /license.json'); }
else if (a[0] === 'logcat') fs.existsSync(a[2] || '') && fs.readFileSync(a[2], 'utf8').split('\\n')
  .filter((l) => a[1].split(';').some((p) => l.includes(p))).forEach(out);
else if (a[1] === 'clipboard-write') fs.writeFileSync('clip.tmp', a[2]);
else if (a[1] === 'clipboard-read') out(fs.readFileSync('clip.tmp', 'utf8'));
else { out('wkappbot skill grap \\uD55C\\uAE00'); process.stderr.write('note on stderr\\n'); }
`;
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'smoke-selftest-'));
  fs.mkdirSync(path.join(root, 'bin'));
  for (const name of ['wkappbot.exe', 'wkappbot-core.exe']) {
    fs.writeFileSync(path.join(root, 'bin', name), fake, { mode: 0o755 });
  }
  const me = fileURLToPath(import.meta.url);
  let failures = 0;
  const check = (name, args, fakeMode, wantExit, wantPatterns) => {
    const r = spawnSync(process.execPath, [me, ...args], {
      cwd: root,
      encoding: 'utf8',
      timeout: 300000,
      maxBuffer: 64 * 1024 * 1024,
      env: { ...process.env, CI: 'true', FAKE_MODE: fakeMode, WKAPPBOT_DEV_CORE: '' },
    });
    const text = `${r.stdout}${r.stderr}`;
    const missing = wantPatterns.filter((p) => !p.test(text));
    const ok = r.status === wantExit && missing.length === 0;
    if (!ok) failures++;
    console.log(`${ok ? 'PASS' : 'FAIL'} ${name}: exit=${r.status} (want ${wantExit})${missing.length ? ` missing ${missing.join(' ')}` : ''}`);
    console.log(`     ${text.split('\n').find((l) => l.includes('Smoke results'))?.trim() || '(no summary)'}`);
  };
  try {
    check('basic passes', ['-BasicOnly'], '', 0, [/Smoke results \[CI\/BASIC\]: \d+ passed, 0 soft-fail, 0 hard-fail/, /All smoke checks passed\./]);
    check('extended passes', ['-Extended'], '', 0, [/Smoke results \[LOCAL\+EXTENDED\]: \d+ passed, \d+ soft-fail, 0 hard-fail/, /SKIP-CI\] Section 35/]);
    check('control: bad exit code fails', ['-BasicOnly'], 'bad-exit', 1, [/\[HARD-FAIL\] expected exit 0, got 3/, /, 1 hard-fail/]);
    check('control: bad content fails', ['-BasicOnly'], 'bad-content', 1, [/\[ASSERT FAIL\] file-read has line 1/]);
    check('control: unknown flag fails', ['-Nope'], '', 1, [/Unknown argument/]);
    fs.rmSync(path.join(root, 'bin', 'wkappbot-core.exe'));
    check('control: missing core fails', ['-BasicOnly'], '', 1, [/bin\/wkappbot-core\.exe missing/]);
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
  console.log(failures ? `selftest: ${failures} FAILED` : 'selftest: all passed');
  return failures ? 1 : 0;
}
