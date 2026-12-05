// Records the WKAppBot SDK demo video: one scene per entry in scenes.json, each held at least as long as its
// narration, and writes every scene's start and end so the captions come from the recording itself.
//   node record.js <out dir> <durations.json> <install-output.txt>
// Every scene asserts what it shows (a heading, a page title, the installer's PASS line); a failed assertion fails
// the build instead of being edited out of the video. The pages are the live public site (DEMO_BASE overrides it);
// the terminal scene replays the real output of the installer run that build.sh made a moment before.
const { chromium } = require('playwright');
const fs = require('fs'), path = require('path');

const OUT = path.resolve(process.argv[2] || 'out');
const DUR = process.argv[3] && fs.existsSync(process.argv[3]) ? JSON.parse(fs.readFileSync(process.argv[3], 'utf8')) : {};
const TERM = process.argv[4] && fs.existsSync(process.argv[4]) ? fs.readFileSync(process.argv[4], 'utf8') : '';
const BASE = process.env.DEMO_BASE || 'https://kiexpert.github.io/wkappbot-sdk/';
const INSTALL = 'curl -fsSL https://kiexpert.github.io/wkappbot-kih/webvm/x64/harness/install.sh | sh';
const SCENES = JSON.parse(fs.readFileSync(path.join(__dirname, 'scenes.json'), 'utf8')).scenes;

// a visible cursor: the headless browser draws none, so the recorder moves a dot to whatever it points at
const CURSOR = `(() => { if (document.getElementById('__cur')) return;
  const c = document.createElement('div'); c.id = '__cur';
  c.style.cssText = 'position:fixed;left:640px;top:360px;width:18px;height:18px;margin:-9px 0 0 -9px;border-radius:50%;' +
    'background:rgba(255,80,80,.85);box-shadow:0 0 0 3px rgba(255,255,255,.7);z-index:2147483647;pointer-events:none;transition:left .6s ease,top .6s ease';
  document.documentElement.appendChild(c); })()`;

function check(ok, what) { if (!ok) throw new Error('assert failed: ' + what); }

(async () => {
  fs.mkdirSync(OUT, { recursive: true });
  const browser = await chromium.launch();
  const ctx = await browser.newContext({ viewport: { width: 1280, height: 720 }, colorScheme: 'dark', locale: 'en-US',
    recordVideo: { dir: OUT, size: { width: 1280, height: 720 } } });
  const page = await ctx.newPage();
  const t0 = Date.now(), stamps = [], errors = [];
  page.on('pageerror', (e) => errors.push(e.message));
  const sec = () => (Date.now() - t0) / 1000;
  const pause = (ms) => page.waitForTimeout(ms);
  const go = async (u) => { const r = await page.goto(u, { waitUntil: 'networkidle' }); check(r && r.status() === 200, u + ' answers 200'); await page.evaluate(CURSOR); };
  const scrollTo = async (y) => { await page.evaluate((t) => window.scrollTo({ top: t, behavior: 'smooth' }), y); await pause(1200); };
  const pointAt = async (loc) => {
    const b = await loc.boundingBox(); if (!b) return;
    await page.evaluate(([x, y]) => { const c = document.getElementById('__cur'); if (c) { c.style.left = x + 'px'; c.style.top = y + 'px'; } }, [b.x + b.width / 2, b.y + b.height / 2]);
    await pause(700);
  };
  const topOf = (loc) => loc.evaluate((e) => e.getBoundingClientRect().top + window.scrollY - 80);
  const scene = async (id, act) => {
    const s = SCENES.find((x) => x.id === id), start = sec();
    await act();
    const left = (DUR[id] || 4) + 0.8 - (sec() - start);
    if (left > 0) await pause(left * 1000);
    stamps.push({ id, start: Math.round(start * 100) / 100, end: Math.round(sec() * 100) / 100, text: s.text });
  };

  await scene('intro', async () => {
    await go(BASE);
    check(await page.locator('h1').first().isVisible(), 'landing hero heading');
    await pause(1500);
    await scrollTo(520);
    await scrollTo(0);
  });

  await scene('install', async () => {
    check(/PASS 6\/6/.test(TERM), 'installer output carries PASS 6/6');
    const lines = TERM.replace(/\x1b\[[0-9;]*m/g, '').split('\n').map((l) => l.trimEnd()).filter(Boolean).slice(-18);
    await page.setContent('<html><body style="margin:0;background:#0b0f14;color:#d7dde5;font:17px/1.5 ui-monospace,Menlo,Consolas,monospace">' +
      '<div style="padding:14px 22px;background:#151b23;color:#8b95a3;font:14px system-ui">bash on a fresh Linux runner</div>' +
      '<pre id="t" style="margin:0;padding:22px;white-space:pre-wrap"></pre></body></html>');
    const t = page.locator('#t');
    const add = (s) => t.evaluate((e, x) => { e.textContent += x; }, s);
    await add('$ ');
    for (const ch of INSTALL) { await add(ch); await pause(28); }
    await add('\n'); await pause(600);
    for (const l of lines) { await add(l + '\n'); await pause(l.includes('PASS') ? 900 : 180); }
    await t.evaluate((e) => { e.innerHTML = e.innerHTML.replace(/(PASS 6\/6)/g, '<b style="color:#3fdc7a">$1</b>'); });
  });

  await scene('commands', async () => {
    await go(BASE + 'reference/commands');
    const h = page.locator('h2', { hasText: 'wkappbot a11y' }).first();
    check(await h.count() === 1, 'commands page lists wkappbot a11y');
    await pause(800);
    const y = await topOf(h);
    await scrollTo(y);
    await pointAt(h);
    await scrollTo(y + 420);
  });

  await scene('skills', async () => {
    await go(BASE + 'skills/');
    const n = await page.locator('h2').count();
    check(n >= 5, 'skill browser shows at least 5 app groups (saw ' + n + ')');
    const sdk = page.locator('h2', { hasText: 'wkappbot-sdk' }).first();
    if (await sdk.count()) { await scrollTo(await topOf(sdk)); await pointAt(sdk); }
    const link = page.locator('a[href*="wkappbot-sdk/"]').first();
    if (await link.count()) {
      await pointAt(link);
      await Promise.all([page.waitForLoadState('networkidle'), link.click()]);
      await page.evaluate(CURSOR);
      check(/skill|WKAppBot/i.test(await page.title()), 'skill detail page opened');
      await pause(800);
      await scrollTo(300);
    }
  });

  await scene('constitution', async () => {
    await go(BASE + 'reflex-constitution.html');
    check(/Reflex Constitution/.test(await page.locator('h1').first().innerText()), 'constitution heading');
    await pause(1200);
    await scrollTo(600);
    await scrollTo(1300);
  });

  await scene('outro', async () => {
    await go(BASE);
    await pause(600);
  });

  const video = page.video();
  await ctx.close();
  fs.renameSync(await video.path(), path.join(OUT, 'raw.webm'));
  fs.writeFileSync(path.join(OUT, 'stamps.json'), JSON.stringify({ base: BASE, length: Math.round(sec() * 100) / 100, page_errors: errors, scenes: stamps }, null, 1));
  await browser.close();
  console.log('STATE recorded ' + stamps.length + ' scenes, ' + sec().toFixed(1) + ' s, page errors ' + errors.length);
})().catch((e) => { console.error('STATE record failed: ' + e.message); process.exit(1); });
