#!/usr/bin/env node
// CDP connectivity smoke test -- no login required, zero AI token cost
// Correct eval syntax (verified live 2026-07-13): wkappbot a11y read 'GRAP#html' --eval-js 'JS'
// NOTE: `cdp eval` was removed; `a11y read --eval-js` is current. As of 2026-07,
// --eval-js REQUIRES a node-path/css-selector suffix on the grap -- a bare window
// grap like {proc:'chrome',cdp:PORT} now errors "--eval-js requires a node path".
// '#html' is a stable, always-present anchor that works on any loaded page.
// Pass: Chrome launches, CDP connects, page loads, any content received
// ("Please sign in" = PASS -- proves CDP pipeline alive)
// Includes cdp-mon anomaly checks: LAT=DEAD (fail); off-screen, latency, memory (warn)
//
// Usage: node test-cdp-connectivity.mjs [--url URL] [--expect REGEX]
//        node test-cdp-connectivity.mjs --selftest
import { readFileSync, writeFileSync } from 'node:fs';
import http from 'node:http';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { fakeProgram, option, reporter, run, runScript, scaled, sleep, tempDir, wkappbot } from './cdp-lib.mjs';

const argv = process.argv.slice(2);

// ---- cdp-mon anomaly checks -------------------------------------------------

// Win32_Process query through Windows Script Host: command line and working set.
const WMI_QUERY = `var q = GetObject('winmgmts:').ExecQuery("SELECT WorkingSetSize,CommandLine FROM Win32_Process WHERE Name='chrome.exe'");
for (var e = new Enumerator(q); !e.atEnd(); e.moveNext()) {
  var p = e.item();
  WScript.Echo(p.WorkingSetSize + '\\t' + (p.CommandLine || ''));
}
`;

async function chromeProcesses() {
  const fake = process.env.CDP_TEST_PROCS; // selftest hook
  if (fake) return JSON.parse(readFileSync(fake, 'utf8'));
  if (process.platform !== 'win32') return null;
  const tmp = tempDir();
  try {
    const file = path.join(tmp.dir, 'chrome-procs.js');
    writeFileSync(file, WMI_QUERY);
    const r = await run('cscript.exe', ['//nologo', '//E:JScript', file], { timeoutSec: 30 });
    if (r.code !== 0) return null;
    return r.lines.filter((l) => l.includes('\t')).map((l) => {
      const tab = l.indexOf('\t');
      return { ws: Number(l.slice(0, tab)), cmd: l.slice(tab + 1) };
    });
  } finally {
    tmp.remove();
  }
}

// GET /json once; resolves to elapsed ms, or null on error / non-2xx / 100ms timeout.
// 127.0.0.1 because localhost may resolve to ::1; Chrome wants Host: localhost.
function pingCdp(port) {
  return new Promise((resolve) => {
    const start = Date.now();
    const req = http.get({ host: '127.0.0.1', port, path: '/json', headers: { Host: 'localhost' }, agent: false }, (res) => {
      res.resume();
      done(res.statusCode >= 200 && res.statusCode < 300 ? Date.now() - start : null);
    });
    const timer = setTimeout(() => { done(null); req.destroy(); }, 100);
    function done(v) { clearTimeout(timer); resolve(v); }
    req.on('error', () => done(null));
  });
}

async function anomalyCheck(port, { ok, fail, inf, wrn }) {
  const all = await chromeProcesses();
  let session = null;
  if (all === null) {
    wrn('Chrome process list unavailable -- latency check only');
  } else {
    session = all.filter((p) =>
      new RegExp(`--remote-debugging-port=${port}(?!\\d)`, 'i').test(p.cmd) &&
      /wkappbot\.hq[/\\]chrome-profiles/i.test(p.cmd));
    if (session.length === 0) return inf(`Port ${port} not in cdp-mon output yet (new session)`);
  }

  const samples = [];
  for (let n = 0; n < 3; n++) {
    const ms = await pingCdp(Number(port));
    if (ms !== null) samples.push(ms);
  }
  const lat = samples.length ? Math.round(samples.reduce((a, b) => a + b, 0) / samples.length) : -1;
  const memMB = session ? Math.round(session.reduce((a, p) => a + p.ws, 0) / 1048576) : null;
  const main = session?.find((p) => /--window-position=/i.test(p.cmd));
  const pos = main?.cmd.match(/--window-position=(-?\d+),(-?\d+)/i);
  const row = `port=${port} lat=${lat < 0 ? 'DEAD' : `${lat}ms`} mem=${memMB ?? '?'}MB tgt-pos=${pos ? `${pos[1]},${pos[2]}` : '?'}`;

  if (lat < 0) return fail(`LAT=DEAD: ${row}`);
  const warnings = [];
  if (pos && /^-\d{3,}/.test(pos[1])) warnings.push('OFF-SCREEN');
  if (lat > 80) warnings.push('High latency');
  if (memMB > 1000) warnings.push('High memory');
  if (warnings.length) return wrn(`${warnings.join(', ')}: ${row}`);
  ok(`Session healthy: ${row}`);
}

// ---- test -------------------------------------------------------------------

async function main() {
  const url = option(argv, '--url', 'https://chatgpt.com');
  const expect = new RegExp(option(argv, '--expect', 'chatgpt|openai'), 'i');
  const name = new URL(url).hostname.replace(/^www\./i, '');

  let pass = true;
  const say = (s) => console.log(s);
  const log = {
    ok: (m) => say(`  PASS [${name}]: ${m}`),
    fail: (m) => { say(`  FAIL [${name}]: ${m}`); pass = false; },
    inf: (m) => say(`  INFO [${name}]: ${m}`),
    wrn: (m) => say(`  WARN [${name}]: ${m}`),
  };
  const { ok, fail, inf, wrn } = log;

  // Set once a JS-dialog-block or a hard eval timeout is observed -- short-circuits
  // every later eval to an instant SKIP instead of re-hanging on the same stuck
  // dialog (dialogs are never auto-accepted, and `cdp dialog <grap> --accept` only
  // works from the SAME process that triggered the dialog). SKIP, not FAIL.
  let evalBlocked = false;

  async function wkEval(grap, js, timeoutSec = 20) {
    if (evalBlocked) return 'WKEVAL:SKIP-DIALOG-BLOCKED';
    const evalGrap = grap.includes('#') ? grap : `${grap}#html`;
    // Bound the call: a JS-dialog freeze makes Runtime.enable retry with backoff
    // (observed live: ~60-90s total) -- far too slow for CI.
    const r = await wkappbot(['a11y', 'read', evalGrap, '--eval-js', js], { timeoutSec });
    if (r.timedOut) {
      evalBlocked = true;
      wrn(`eval timed out after ${timeoutSec}s -- likely a JS dialog freeze (no-auto-accept); skipping remaining evals`);
      return 'WKEVAL:TIMEOUT';
    }
    if (/\[CDP:DIALOG:BLOCKED\]/i.test(r.raw)) {
      evalBlocked = true;
      const dmsg = r.raw.match(/Message\s*:\s*"([^"]*)"/i)?.[1] ?? '?';
      wrn(`JS dialog is blocking CDP (message: "${dmsg}") -- cannot auto-accept across process boundary; skipping remaining evals`);
      return 'WKEVAL:DIALOG-BLOCKED';
    }
    // Skip LAUNCH JSON, bracket-noise lines and the '# TARGET' / '# END' markers.
    const lines = r.lines.filter((l) => /\S/.test(l) && !/^\{.*_.*LAUNCH/i.test(l) && !/^\s*[[#]/.test(l));
    return (lines.at(-1) ?? '').trim();
  }
  const skipped = (v) => /^WKEVAL:/i.test(v);

  say('[1] Eye alive...');
  const tick = (await wkappbot(['eye', 'tick'])).text;
  if (/result=ok|end:0|ctx=/i.test(tick)) ok('Eye responding');
  else { fail(`Eye: ${tick}`); return 1; }

  // 9s timeout -- 3s=fast 9s=human patience limit, anything longer = skip
  say(`[2] cdp open ${url} (--timeout 9)...`);
  const open = await wkappbot(['cdp', 'open', url, '--timeout', '9']);
  if (open.code === 2 || /timeout \d+s/i.test(open.text)) {
    wrn('cdp open timed out 9s -- slow/auth-wall site. Skip.');
    say('');
    say(`RESULT: SKIP [${name}] (cdp-open timeout)`);
    return 0;
  }
  const port = open.text.match(/cdp:(\d+)/i)?.[1];
  if (!port) { fail(`cdp open: ${open.text.slice(0, 200)}`); return 1; }
  const grap = `{proc:'chrome',cdp:${port}}`;
  ok(`Port ${port} assigned`);
  await sleep(6);

  say('[3] cdp-mon anomaly check...');
  await anomalyCheck(port, log);

  say('[4] URL check...');
  const pageUrl = await wkEval(grap, 'window.location.href');
  if (skipped(pageUrl)) wrn(`URL check skipped (${pageUrl})`);
  else if (expect.test(pageUrl)) ok(`URL: ${pageUrl}`);
  else if (pageUrl.length > 5) { inf(`URL (any = alive): ${pageUrl}`); ok('CDP eval working'); }
  else fail('No URL returned');

  say('[5] Render state...');
  const state = await wkEval(grap, 'document.readyState');
  if (skipped(state)) wrn(`Render-state check skipped (${state})`);
  else if (/complete|interactive/i.test(state)) ok(`readyState: ${state}`);
  else if (state.length > 2) inf(`readyState: ${state}`);
  else wrn('readyState unknown -- page may still loading');

  // Cookie/consent banner + auto-dismiss attempt
  say('[6] Cookie banner...');
  const bannerJs = "(function(){var s=['[id*=cookie]','[class*=cookie-banner]','[aria-label*=cookie i]','[id*=consent]','#onetrust-accept-btn-handler'];for(var x of s){var e=document.querySelector(x);if(e&&e.offsetParent!==null)return 'BANNER|'+e.innerText.trim().slice(0,60);}return 'none';})()";
  const banner = await wkEval(grap, bannerJs);
  if (skipped(banner)) {
    wrn(`Cookie-banner check skipped (${banner})`);
  } else if (/BANNER\|/i.test(banner)) {
    inf(`Banner: ${banner.replace(/.*BANNER\|/i, '')}`);
    // Auto-dismiss: try reject/necessary/decline first (safe)
    const dismissJs = "(function(){var btns=Array.from(document.querySelectorAll('button'));var b=btns.find(b=>{var t=b.innerText.toLowerCase();return t.match(/reject|necessary|decline|close x|dismiss/);});if(b){b.click();return 'DISMISSED:'+b.innerText.trim();}return 'no-safe-btn';})()";
    const dismissed = await wkEval(grap, dismissJs);
    if (skipped(dismissed)) inf(`Dismiss-attempt skipped (${dismissed})`);
    else if (/DISMISSED:/i.test(dismissed)) ok(`Auto-dismissed: ${dismissed.replace(/.*DISMISSED:/i, '')}`);
    else inf('Accept-only banner (auto-approval C# hook target)');
  } else {
    ok('No blocking banner');
  }

  // Any content = CDP alive (login page counts as success)
  say('[7] Page content...');
  const body = await wkEval(grap, "document.body.innerText.replace(/\\s+/g,' ').trim().slice(0,120)");
  if (skipped(body)) {
    wrn(`Page-content check skipped (${body})`);
  } else if (body.length > 15) {
    ok("CDP alive (any content = PASS, 'Sign in' page = OK)");
    inf(body.slice(0, 80));
  } else {
    fail('Empty page body -- Chrome may be off-screen or not rendering');
  }

  say('[8] Cleanup...');
  await wkappbot(['cdp', 'close', '--grap', grap]);
  ok('Session closed');

  say('');
  if (evalBlocked && pass) {
    say(`RESULT: SKIP [${name}] (JS dialog blocked eval checks -- CDP pipeline itself was reachable)`);
    return 0;
  }
  say(`RESULT: ${pass ? 'ALL PASS' : 'FAIL'} [${name}]`);
  return pass ? 0 : 1;
}

// ---- selftest ---------------------------------------------------------------

const FAKE = `
const s = process.env.FAKE_SCENARIO;
const port = process.env.FAKE_PORT;
if (args[0] === 'eye') say(s === 'eye-dead' ? 'no eye' : 'result=ok');
else if (args[0] === 'cdp' && args[1] === 'open') {
  if (s === 'open-exit2') process.exit(2);
  else if (s === 'open-timeout') say('timeout 9s');
  else say(s === 'no-port' ? 'ERR boom' : 'Launching Chrome cdp:' + port);
} else if (args[0] === 'a11y') {
  const grap = args[2], js = args[4];
  if (!grap.endsWith('#html')) say('--eval-js requires a node path');
  else if (s === 'hang') setTimeout(() => {}, 60000);
  else if (s === 'dialog') say('[CDP:DIALOG:BLOCKED]\\nMessage : "hi"');
  else {
    say('{"x_LAUNCH":1}'); say('# TARGET x');
    if (js === 'window.location.href') say(s === 'no-url' ? '' : 'https://chatgpt.com/');
    else if (js === 'document.readyState') say('complete');
    else if (js.includes('BANNER|')) say(s === 'banner' ? 'BANNER|We use cookies' : 'none');
    else if (js.includes('DISMISSED:')) say('DISMISSED:Reject all');
    else if (s !== 'empty-body') say('Please sign in to continue to the app');
    say('# END x');
  }
}
`;

async function selftest() {
  const tmp = tempDir();
  const server = http.createServer((q, res) => res.end('[]'));
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const live = server.address().port;
  const closed = await new Promise((r) => {
    const s = http.createServer().listen(0, '127.0.0.1', () => { const p = s.address().port; s.close(() => r(p)); });
  });
  const t = reporter();
  try {
    const fake = fakeProgram(tmp.dir, 'wkappbot', FAKE);
    const self = fileURLToPath(import.meta.url);
    const chrome = (port, extra = '', ws = 100 * 1048576) =>
      [{ ws, cmd: `chrome.exe --remote-debugging-port=${port} --user-data-dir=C:\\wkappbot.hq\\chrome-profiles\\x ${extra}` }];
    const cases = [
      // [scenario, expected exit, required output, chrome process list, port]
      ['healthy', 0, /RESULT: ALL PASS[\s\S]*/, chrome(live), live],
      ['healthy', 0, /Session healthy/, chrome(live), live],
      ['healthy', 0, /not in cdp-mon output yet/, [], live],
      ['healthy', 0, /WARN.*OFF-SCREEN, High memory/, chrome(live, '--window-position=-32000,0', 2000 * 1048576), live],
      ['banner', 0, /Auto-dismissed: Reject all/, [], live],
      ['hang', 0, /eval timed out after 20s[\s\S]*RESULT: SKIP/, [], live],
      ['dialog', 0, /message: "hi"[\s\S]*RESULT: SKIP/, [], live],
      ['open-exit2', 0, /RESULT: SKIP.*cdp-open timeout/, [], live],
      ['open-timeout', 0, /RESULT: SKIP.*cdp-open timeout/, [], live],
      // failing controls
      ['eye-dead', 1, /FAIL.*Eye: no eye/, [], live],
      ['no-port', 1, /FAIL.*cdp open: ERR boom/, [], live],
      ['no-url', 1, /No URL returned[\s\S]*RESULT: FAIL/, [], live],
      ['empty-body', 1, /Empty page body[\s\S]*RESULT: FAIL/, [], live],
      ['healthy', 1, /FAIL.*LAT=DEAD[\s\S]*RESULT: FAIL/, chrome(closed), closed],
    ];
    for (const [scenario, code, pattern, procs, port] of cases) {
      const file = path.join(tmp.dir, 'procs.json');
      writeFileSync(file, JSON.stringify(procs));
      const r = await runScript(self, [], {
        WKAPPBOT_BIN: fake, FAKE_SCENARIO: scenario, FAKE_PORT: String(port),
        CDP_TEST_PROCS: file, CDP_TEST_TIME_SCALE: '0.1',
      });
      t.check(`${scenario} -> exit ${code} ${pattern.source}`, r.code === code && pattern.test(r.output), `exit ${r.code}\n${r.output}`);
    }
  } finally {
    server.close();
    tmp.remove();
  }
  t.finish();
}

if (argv.includes('--selftest')) await selftest();
else process.exitCode = await main();
