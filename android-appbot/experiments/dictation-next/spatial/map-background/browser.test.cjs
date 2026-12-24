/* Optional local Chromium presentation smoke; no external origins, no downloads. */
const { chromium } = require('playwright');
const { pathToFileURL } = require('node:url');
const { join } = require('node:path');
const assert = require('node:assert/strict');
const fs = require('node:fs');
(async()=>{
 const browser = await chromium.launch({ executablePath: process.env.CHROMIUM_PATH || '/usr/bin/chromium', headless:true,
    args:['--disable-dev-shm-usage','--no-sandbox'] });
 try {
  for(const colorScheme of ['light','dark']){
   const page=await browser.newPage({viewport:{width:360,height:780},deviceScaleFactor:1,colorScheme});
   const errors=[], requests=[];
   page.on('pageerror',err=>errors.push(String(err)));
   page.on('request',req=>requests.push(req.url()));
   await page.route('**/*',route=>route.request().url().startsWith('file:')?route.continue():route.abort());
   await page.goto(pathToFileURL(join(__dirname,'index.html')).href);
   const snap=async()=>page.evaluate(()=>Object.fromEntries([...document.querySelectorAll('[data-track]')].map(g=>[g.dataset.track,g.outerHTML])));
   const init=await snap();assert.equal(Object.keys(init).length,4);assert.equal(await page.locator('[data-kind=xyz]').count(),2);
   const phone=await page.locator('#world > g').last().innerHTML();
   if(process.env.SCREENSHOT_DIR){fs.mkdirSync(process.env.SCREENSHOT_DIR,{recursive:true});await page.screenshot({path:join(process.env.SCREENSHOT_DIR,`${colorScheme}-0.png`)});}
   for(let k=0;k<6;k++)await page.getByRole('button',{name:'한 단계'}).click();
   const next=await snap();assert.equal(init['fixture-a'],next['fixture-a']);assert.equal(init['fixture-b'],next['fixture-b']);assert.notEqual(init['fixture-c'],next['fixture-c']);
   assert.notEqual(phone,await page.locator('#world > g').last().innerHTML());
   if(process.env.SCREENSHOT_DIR)await page.screenshot({path:join(process.env.SCREENSHOT_DIR,`${colorScheme}-6.png`)});
   await page.getByRole('checkbox').uncheck();assert.equal((await snap())['fixture-a'],undefined);assert.equal(await page.locator('[data-track]').count(),0);
   assert.match(await page.locator('#status').innerText(),/검증된 자세 없음/);
   assert.equal(await page.locator('.transcript .line').count(),5);
   assert.equal(await page.locator('.stage').evaluate(e=>e.scrollWidth<=e.clientWidth),true);
   if(process.env.SCREENSHOT_DIR)await page.screenshot({path:join(process.env.SCREENSHOT_DIR,`${colorScheme}-uncalibrated.png`)});
   await page.getByRole('checkbox').check();await page.getByRole('button',{name:'초기화'}).click();assert.deepEqual(await snap(),init);
   assert.deepEqual(errors,[]);assert.ok(requests.every(s=>s.startsWith('file:')));
   await page.close();console.log(`${colorScheme}: 4 marks, fixed static marks, moving phone and point, invalid pose hides, reset exact, zero external requests`);
  }
 }finally{await browser.close();}
})().catch(e=>{console.error(e);process.exitCode=1;});
