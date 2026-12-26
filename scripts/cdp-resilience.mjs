#!/usr/bin/env node
// Steps of the CDP Resilience workflow (thesis / antithesis / synthesis).
// Usage: node cdp-resilience.mjs <jeong|jeong-fallback|ban|hap|promote>
//        node cdp-resilience.mjs --selftest
// Env: TARGET_NAME, TARGET_URL, TARGET_EXPECT; jeong writes CDP_PORT and CDP_GRAP to GITHUB_ENV.
import { appendFileSync, existsSync, readFileSync, writeFileSync } from 'node:fs';
import { spawn } from 'node:child_process';
import http from 'node:http';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { fakeProgram, reporter, run, runScript, sleep, tempDir, wkappbot } from './cdp-lib.mjs';

const env = process.env;
const testPort = env.CDP_TEST_PORT; // selftest hook
const PORT = Number(testPort || 9222);
const url = env.TARGET_URL ?? '';
const expect = env.TARGET_EXPECT ?? '';
const say = (s) => console.log(s);

function api(route, method = 'GET') {
  return new Promise((resolve, reject) => {
    const req = http.request({ host: '127.0.0.1', port: PORT, path: route, method, agent: false }, (res) => {
      let body = '';
      res.setEncoding('utf8').on('data', (d) => { body += d; });
      res.on('end', () => {
        if (res.statusCode >= 300) return reject(new Error(`${method} ${route}: HTTP ${res.statusCode}`));
        try { resolve(JSON.parse(body)); } catch { resolve(body); }
      });
    });
    req.setTimeout(10000, () => req.destroy(new Error(`${method} ${route}: timeout`)));
    req.on('error', reject);
    req.end();
  });
}
const quietly = (p) => p.catch(() => null);

async function chromeCount() {
  const r = await run('tasklist', ['/FI', 'IMAGENAME eq chrome.exe', '/FO', 'CSV', '/NH']);
  return r.lines.filter((l) => /^"chrome\.exe"/i.test(l)).length;
}

async function jeong() {
  say('=== 정(正): Start Chrome headless (same step to prevent process kill) ===');
  // where.exe chrome matched the repo folder named Chrome (no extension filter), so use the installed exe first
  let chrome = env.CDP_TEST_CHROME || 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe';
  if (!existsSync(chrome)) {
    const found = (env.PATH ?? '').split(path.delimiter).map((d) => path.join(d, 'chrome.exe')).find((p) => existsSync(p));
    if (found) chrome = found;
  }
  if (!existsSync(chrome)) { say(`Chrome not found: ${chrome}`); return 1; }
  say(`Starting Chrome headless on port ${PORT}: ${chrome}`);
  const args = [
    '--headless=new',
    `--remote-debugging-port=${PORT}`,
    '--remote-debugging-address=127.0.0.1',
    '--no-sandbox',
    '--disable-dev-shm-usage',
    '--disable-gpu',
    `--user-data-dir=${path.join(env.RUNNER_TEMP ?? '.', 'chrome-headless')}`,
    'about:blank',
  ];
  const viaNode = chrome.endsWith('.mjs');
  const proc = spawn(viaNode ? process.execPath : chrome, viaNode ? [chrome, ...args] : args,
    { detached: true, stdio: 'ignore', windowsHide: true });
  proc.on('error', (e) => say(`Chrome start error: ${e.message}`));
  proc.unref();

  say(`Waiting for Chrome CDP port ${PORT} to be ready...`);
  const start = Date.now();
  let ready = false;
  while (!ready && Date.now() - start < 30000) {
    const json = await quietly(api('/json/version'));
    if (json?.webSocketDebuggerUrl) ready = true;
    else await sleep(0.5);
  }
  if (!ready) {
    throw new Error(`[정] Chrome did not answer port ${PORT} after 30s (exit code: ${proc.exitCode ?? 'still running'})`);
  }
  say(`✓ Chrome headless ready on port ${PORT}`);

  say('=== 정(正): Running CDP content checks ===');
  const grap = `{proc:'chrome',cdp:${PORT}}`;
  say(`  Using headless Chrome: port=${PORT}`);

  // Navigate and read back through the browser's own HTTP endpoints: wkappbot prints a LAUNCH banner around its
  // result, so its text is not a trustworthy URL or title (measured in run 36931009802).
  await quietly(api(`/json/new?${url}`, 'PUT'));
  await sleep(8);
  const pages = (await api('/json/list')).filter((p) => p.type === 'page' && p.url !== 'about:blank');
  if (pages.length < 1) throw new Error(`[정] No navigated page listed on port ${PORT} -- CDP endpoint dead`);
  const pageUrl = String(pages[0].url);
  const title = String(pages[0].title ?? '');
  say(`  PASS [정]: URL=${pageUrl.slice(0, 80)}`);

  // Informational: the same read through wkappbot (never decides the step)
  const probe = (await wkappbot(['a11y', 'read', grap, '--eval-js', 'document.title'])).text;
  say(`  wkappbot a11y read probe (info): ${probe.slice(0, 60)}`);

  if (new RegExp(expect, 'i').test(title)) say(`  PASS [정]: Title matches expected pattern: ${expect}`);
  else say(`  WARN [정]: Title doesn't match (expected: ${expect}, got: ${title.slice(0, 60)})`);

  // Store port for the 반(反) step
  appendFileSync(env.GITHUB_ENV, `CDP_PORT=${PORT}\nCDP_GRAP=${grap}\n`, 'utf8');
  return 0;
}

// cdp open fallback probe: expected to fail with a caller validation error on CI, never fails the step
async function jeongFallback() {
  say('=== [정-fallback] Chrome process check ===');
  say(`  Chrome processes: ${await chromeCount()}`);
  say('=== [정-fallback] Standard cdp open (CI expected fail) ===');
  const raw = (await wkappbot(['cdp', 'open', '--timeout', '15', url])).text;
  const port = raw.match(/cdp:(\d+)/i)?.[1];
  if (/no caller window|CALLER:RESOLVE/i.test(raw)) {
    say('  EXPECTED FAIL on CI: caller validation timeout (Session 0 has no UI window)');
    say('  Reason: GitHub Actions runners lack visible caller window for placement');
    say('  Workaround in use: pre-launched headless Chrome on port 9222');
  } else if (!port) {
    say(`  cdp open failed with: ${raw.slice(0, 100)}`);
  } else {
    say(`  Unexpected success on CI: cdp open returned port=${port}`);
  }
  return 0;
}

// Failure injection. The step's exit code is the exit code of the last wkappbot call.
async function ban() {
  say('=== [반] Chrome process check ===');
  say(`  Chrome processes: ${await chromeCount()}`);
  say('=== 반(反): Failure injection ===');
  const port = env.CDP_PORT ?? '';
  const grap = env.CDP_GRAP ?? '';

  // 반1: close the session first
  await wkappbot(['cdp', 'close', '--grap', grap]);
  await sleep(2);
  say(`  Session closed (port=${port})`);

  // 반2: eval on dead session -- must fail gracefully (not crash)
  const dead = (await wkappbot(['a11y', 'read', grap, '--eval-js', 'document.title'])).text;
  if (/result=ok/i.test(dead)) say('  WARN [반]: Dead-tab eval returned ok (session may still linger)');
  else say(`  PASS [반]: Dead-tab eval correctly failed: ${dead.slice(0, 60)}`);

  // 반3: open a clearly bad/slow URL
  const bad = await wkappbot(['cdp', 'open', 'https://httpstat.us/404']);
  let last = bad.code;
  say(`  404 open result: ${bad.text.slice(0, 80)}`);
  const badPort = bad.text.match(/cdp:(\d+)/i)?.[1];
  if (badPort) {
    const badGrap = `{proc:'chrome',cdp:${badPort}}`;
    await sleep(4);
    const state = (await wkappbot(['a11y', 'read', badGrap, '--eval-js', 'document.readyState'])).text;
    say(`  PASS [반]: 404 page readyState=${state.trim().slice(0, 40)}`);
    last = (await wkappbot(['cdp', 'close', '--grap', badGrap])).code;
  }
  say('  PASS [반]: Failures handled without crash');
  return last;
}

async function hap() {
  say('=== [합] Chrome process check ===');
  say(`  Chrome processes at step start: ${await chromeCount()}`);
  say('=== 합(合): Recovery verification ===');

  // 합1: Eye still alive after failures?
  const tick = (await wkappbot(['eye', 'tick'])).text;
  if (!/result=ok|end:0|ctx=/i.test(tick)) throw new Error(`[합] Eye died after failure injection: ${tick}`);
  say('  PASS [합]: Eye alive after failures');

  // 합2: no zombie Chrome processes?
  const count = await chromeCount();
  say(`  Chrome processes after test: ${count}`);
  if (count > 3) say(`  WARN [합]: ${count} Chrome processes -- possible leak`);
  else say(`  PASS [합]: Chrome process count OK (${count})`);

  // 합3: fresh CDP session opens correctly?
  // wkappbot cdp open needs a visible caller window and CI has none, so the fresh-session proof goes through the browser's own endpoint
  const fresh = await api(`/json/new?${url}`, 'PUT');
  if (!fresh?.id) throw new Error('[합] Fresh tab was not created after recovery');
  await sleep(3);
  const listed = (await api('/json/list')).filter((p) => p.id === fresh.id);
  if (listed.length < 1) throw new Error(`[합] Fresh tab ${fresh.id} is not listed on port ${PORT}`);
  say(`  PASS [합]: Fresh tab OK id=${fresh.id}`);
  await quietly(api(`/json/close/${fresh.id}`));

  // informational only: the standard open path (expected to fail on a runner without a caller window)
  const std = (await wkappbot(['cdp', 'open', '--timeout', '15', url])).text;
  say(`  wkappbot cdp open (info): ${std.slice(0, 60)}`);

  // cleanup (never on a selftest machine)
  if (!testPort) await run('taskkill', ['/F', '/IM', 'chrome.exe']);

  say('');
  say(`RESULT: 정반합 ALL PASS [${env.TARGET_NAME ?? ''}]`);
  return 0;
}

async function promote() {
  if (!env.CORE_REPO || !env.GH_TOKEN) {
    say('::warning::Core promotion skipped -- WKAPPBOT_CORE_REPO / WKAPPBOT_CORE_PAT not set.');
    return 0;
  }
  const summary = JSON.stringify({
    source_repo: env.GITHUB_REPOSITORY,
    workflow: env.GITHUB_WORKFLOW,
    run_id: env.GITHUB_RUN_ID,
    run_number: env.GITHUB_RUN_NUMBER,
    sha: env.GITHUB_SHA,
    target: env.TARGET_NAME,
    url,
    expect,
    status: env.JOB_STATUS,
    built_at_utc: new Date().toISOString(),
  });
  const content = Buffer.from(summary, 'utf8').toString('base64');
  const file = `wkappbot.hq/promotions/public-sdk/cdp-resilience/${env.GITHUB_RUN_ID}-${env.TARGET_NAME}.json`;
  const r = await run(env.GH_BIN || 'gh', [
    'api', '--method', 'PUT', `repos/${env.CORE_REPO}/contents/${file}`,
    '-f', 'message=ci: promote cdp resilience summary from public sdk [skip ci]',
    '-f', `content=${content}`,
    '-f', 'branch=main',
  ]);
  say(r.raw);
  return r.code;
}

// ---- selftest ---------------------------------------------------------------

const FAKE_WK = `
const s = process.env.FAKE_SCENARIO;
if (args[0] === 'eye') say(s === 'eye-dead' ? 'gone' : 'ctx=1%');
else if (args[1] === 'open') {
  if (s === 'open-fails') { say('CALLER:RESOLVE no caller window'); process.exit(3); }
  say('cdp:9301');
} else say('some output');
`;

async function selftest() {
  const tmp = tempDir();
  const t = reporter();
  let tabs = [];
  let dropNewTabs = false;
  const server = http.createServer((req, res) => {
    if (req.url === '/json/version') return res.end('{"webSocketDebuggerUrl":"ws://x"}');
    if (req.url.startsWith('/json/new?')) {
      const tab = { id: `t${tabs.length}`, type: 'page', url: req.url.slice(10), title: 'ChatGPT' };
      if (!dropNewTabs) tabs.push(tab);
      return res.end(JSON.stringify(tab));
    }
    res.end(JSON.stringify(tabs));
  });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  try {
    const wk = fakeProgram(tmp.dir, 'wkappbot', FAKE_WK);
    const chrome = fakeProgram(tmp.dir, 'chrome', '');
    const gh = fakeProgram(tmp.dir, 'gh', "say(args.join(' ')); if (process.env.FAKE_SCENARIO === 'gh-fails') process.exit(1);");
    const ghEnv = path.join(tmp.dir, 'github.env');
    const self = fileURLToPath(import.meta.url);
    const cases = [
      // [mode, scenario, expected exit, required output]
      ['jeong', 'ok', 0, /PASS \[정\]: Title matches/],
      ['jeong', 'dead-cdp', 1, /No navigated page listed/],
      ['jeong-fallback', 'open-fails', 0, /EXPECTED FAIL on CI/],
      ['ban', 'ok', 0, /Failures handled without crash/],
      ['ban', 'open-fails', 3, /Failures handled without crash/],
      ['hap', 'ok', 0, /RESULT: 정반합 ALL PASS \[chatgpt\]/],
      ['hap', 'eye-dead', 1, /Eye died/],
      ['hap', 'dead-cdp', 1, /is not listed/],
      ['promote', 'ok', 0, /repos\/o\/r\/contents\/wkappbot\.hq\/promotions/],
      ['promote', 'gh-fails', 1, /PUT/],
      ['promote', 'no-secrets', 0, /Core promotion skipped/],
    ];
    for (const [mode, scenario, code, pattern] of cases) {
      tabs = [];
      dropNewTabs = scenario === 'dead-cdp';
      writeFileSync(ghEnv, '');
      const r = await runScript(self, [mode], {
        WKAPPBOT_BIN: wk, GH_BIN: gh, FAKE_SCENARIO: scenario, CDP_TEST_CHROME: chrome,
        CDP_TEST_PORT: String(server.address().port), CDP_TEST_TIME_SCALE: '0.05',
        TARGET_NAME: 'chatgpt', TARGET_URL: 'https://chatgpt.com', TARGET_EXPECT: 'chatgpt|openai',
        CDP_GRAP: "{proc:'chrome',cdp:1}", GITHUB_ENV: ghEnv, GITHUB_RUN_ID: '1',
        CORE_REPO: scenario === 'no-secrets' ? '' : 'o/r', GH_TOKEN: 'fake',
      });
      t.check(`${mode} ${scenario} -> exit ${code} ${pattern.source}`, r.code === code && pattern.test(r.output), `exit ${r.code}\n${r.output}`);
      if (mode === 'jeong' && scenario === 'ok') {
        t.check('jeong writes CDP_PORT and CDP_GRAP', /CDP_PORT=\d+\nCDP_GRAP=\{proc:'chrome',cdp:\d+\}/.test(readFileSync(ghEnv, 'utf8')));
      }
    }
  } finally {
    server.close();
    tmp.remove();
  }
  t.finish();
}

const modes = { jeong, 'jeong-fallback': jeongFallback, ban, hap, promote };
const mode = process.argv[2];
if (mode === '--selftest') await selftest();
else if (modes[mode]) process.exitCode = await modes[mode]();
else { console.error('usage: cdp-resilience.mjs <jeong|jeong-fallback|ban|hap|promote|--selftest>'); process.exitCode = 2; }
