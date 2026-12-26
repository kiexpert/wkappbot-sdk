#!/usr/bin/env node
// CDP Chrome reuse + alert auto-dismiss + CDP eval smoke test
//
// Usage: node test-cdp-reuse.mjs [--url URL]
//        node test-cdp-reuse.mjs --selftest
import { fileURLToPath } from 'node:url';
import { fakeProgram, option, reporter, runScript, sleep, tempDir, wkappbot } from './cdp-lib.mjs';

const argv = process.argv.slice(2);

async function main() {
  const url = option(argv, '--url', 'https://chatgpt.com');
  let pass = true;
  const say = (s) => console.log(s);
  const ok = (m) => say(`  PASS: ${m}`);
  const fail = (m) => { say(`  FAIL: ${m}`); pass = false; };
  const wrn = (m) => say(`  WARN: ${m}`);

  // --timeout 9: skip if Chrome CDP unavailable, matches cdp-smoke pattern
  say(`[1] First cdp open ${url}...`);
  const r1 = await wkappbot(['cdp', 'open', url, '--timeout', '9']);
  if (r1.code === 2 || /timeout \d+s/i.test(r1.text)) {
    wrn('cdp open timed out -- Chrome CDP unavailable. Skip.');
    say('');
    say('RESULT: SKIP [cdp-reuse] (cdp-open timeout)');
    return 0;
  }
  const port = r1.text.match(/cdp:(\d+)/i)?.[1];
  if (!port) { fail(`cdp open 1: ${r1.text.slice(0, 200)}`); return 1; }
  const grap = `{proc:'chrome',cdp:${port}}`;
  ok(`Port ${port} (${/Reusing/i.test(r1.text) ? 'reuse' : 'launch'})`);

  say('[2] Second cdp open (MUST reuse)...');
  const r2 = (await wkappbot(['cdp', 'open', url, '--timeout', '9'])).text;
  if (/Reusing Chrome/i.test(r2)) ok(`Chrome reused on port ${port}`);
  else if (/Launching Chrome/i.test(r2)) fail('Chrome NOT reused -- new process launched (accumulation bug)');
  else wrn(`No reuse confirmation: ${r2.slice(0, 120)}`);

  await sleep(3);

  say('[3] CDP eval (document.title)...');
  const ev = await wkappbot(['a11y', 'read', grap, '--eval-js', 'document.title']);
  const lines = ev.lines.filter((l) => /\S/.test(l) && !/^\{/.test(l) && !/^\s*\[/.test(l));
  const res = (lines.at(-1) ?? '').trim();
  if (res.length > 2) ok(`CDP eval: ${res.slice(0, 60)}`);
  else fail('CDP eval empty or no result');

  say('[4] Alert auto-dismiss...');
  const alertUrl = "data:text/html,<script>setTimeout(()=>alert('CDP-smoke'),500)</script><h1>Alert Test</h1>";
  const alert = await wkappbot(['cdp', 'open', alertUrl], { timeoutSec: 15 });
  if (alert.timedOut) fail('Hung 15s waiting for alert dismiss');
  else if (/OK \{hwnd|cdp:\d+/i.test(alert.text)) ok('Alert auto-dismissed OK');
  else wrn(`Alert result: ${alert.text.slice(0, 120)}`);

  say('[5] Cleanup...');
  await wkappbot(['cdp', 'close', '--grap', grap]);
  ok('Session closed');

  say('');
  say(`RESULT: ${pass ? 'ALL PASS' : 'FAIL'} [cdp-reuse]`);
  return pass ? 0 : 1;
}

const FAKE = `
import { existsSync, writeFileSync } from 'node:fs';
const s = process.env.FAKE_SCENARIO;
if (args[0] === 'cdp' && args[1] === 'open') {
  if (args[2].startsWith('data:')) {
    if (s === 'alert-hang') setTimeout(() => {}, 60000); else say('OK {hwnd:0x1}');
  } else if (s === 'open-exit2') process.exit(2);
  else if (s === 'no-port') say('ERR boom');
  else {
    const seen = existsSync(process.env.FAKE_STATE);
    writeFileSync(process.env.FAKE_STATE, '1');
    say((seen && s !== 'no-reuse' ? 'Reusing Chrome' : 'Launching Chrome') + ' cdp:9301');
  }
} else if (args[0] === 'a11y') say(s === 'empty-eval' ? '[x]' : 'Example Domain');
`;

async function selftest() {
  const tmp = tempDir();
  const t = reporter();
  try {
    const fake = fakeProgram(tmp.dir, 'wkappbot', FAKE);
    const self = fileURLToPath(import.meta.url);
    const cases = [
      ['healthy', 0, /Chrome reused on port 9301[\s\S]*Alert auto-dismissed OK[\s\S]*ALL PASS/],
      ['open-exit2', 0, /RESULT: SKIP \[cdp-reuse\]/],
      // failing controls
      ['no-port', 1, /cdp open 1: ERR boom/],
      ['no-reuse', 1, /Chrome NOT reused[\s\S]*RESULT: FAIL/],
      ['empty-eval', 1, /CDP eval empty[\s\S]*RESULT: FAIL/],
      ['alert-hang', 1, /Hung 15s[\s\S]*RESULT: FAIL/],
    ];
    for (const [scenario, code, pattern] of cases) {
      const r = await runScript(self, [], {
        WKAPPBOT_BIN: fake, FAKE_SCENARIO: scenario,
        FAKE_STATE: `${tmp.dir}/${scenario}.state`, CDP_TEST_TIME_SCALE: '0.1',
      });
      t.check(`${scenario} -> exit ${code} ${pattern.source}`, r.code === code && pattern.test(r.output), `exit ${r.code}\n${r.output}`);
    }
  } finally {
    tmp.remove();
  }
  t.finish();
}

if (argv.includes('--selftest')) await selftest();
else process.exitCode = await main();
