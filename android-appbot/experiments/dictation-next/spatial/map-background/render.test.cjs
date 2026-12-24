/* Minimal DOM contract smoke: execute the actual renderer + button handlers in a local VM.
   Does not claim browser paint/layout success; browser.test.cjs does that separately. */
const test=require('node:test');const assert=require('node:assert/strict');const fs=require('node:fs');const vm=require('node:vm');
const model=require('./model.js');
class Node {
  constructor(tag){this.tag=tag;this.attrs={};this.children=[];this.events={};this.textContent='';}
  setAttribute(k,v){this.attrs[k]=String(v);}
  append(node){this.children.push(node);}
  replaceChildren(){this.children=[];}
  addEventListener(n,f){this.events[n]=f;}
  fire(n){assert.ok(this.events[n],`missing handler ${n}`);this.events[n]();}
}
function fixture(){
  const ids=['world','status','counts','calibrated','play','step','reset'];
  const html=fs.readFileSync(`${__dirname}/index.html`,'utf8');
  const elements=Object.fromEntries(ids.map(id=>{assert.ok(html.includes(`id="${id}"`));return [id,new Node(id)];}));
  elements.calibrated.checked=true;
  const document={getElementById:id=>elements[id],createElementNS:(ns,tag)=>new Node(tag)};
  const window={AcousticMap:model,addEventListener:(name,f)=>{window[name]=f;}};
  let active=null;
  vm.runInNewContext(fs.readFileSync(`${__dirname}/render.js`,'utf8'),{document,window,
    setInterval:fn=>{active=fn;return 1;},clearInterval:()=>active=null});
  return {elements,tick:()=>{assert.ok(active);active();},timerOn:()=>active!==null,pagehide:()=>window.pagehide()};
}
const group=(elements,id)=>elements.world.children.find(n=>n.attrs.id===id);
const tracks=elements=>Object.fromEntries(group(elements,'map-marks').children.map(node=>[node.attrs['data-track'],JSON.stringify(node)]));
test('actual SVG rendering and stepping keep static world coordinates and move source/icon',()=>{
  const f=fixture(),e=f.elements;const before=tracks(e),phone=JSON.stringify(group(e,'map-phone'));
  assert.equal(Object.keys(before).length,4);assert.match(e.counts.textContent,/3D 2 · 2D 1 · 방향 1/);
  for(let i=0;i<7;i++)e.step.fire('click');
  const after=tracks(e);assert.equal(before['fixture-a'],after['fixture-a']);assert.equal(before['fixture-b'],after['fixture-b']);
  assert.notEqual(before['fixture-c'],after['fixture-c']);assert.notEqual(phone,JSON.stringify(group(e,'map-phone')));
  e.reset.fire('click');assert.deepEqual(tracks(e),before);
});
test('missing calibration hides grid, phone and all marks; checking recovers without invented state',()=>{
  const {elements:e}=fixture();const before=tracks(e);e.calibrated.checked=false;e.calibrated.fire('change');
  assert.equal(Object.keys(tracks(e)).length,0);assert.equal(group(e,'map-phone').children.length,0);
  assert.equal(group(e,'map-grid').attrs.opacity,'0');assert.match(e.status.textContent,/검증된 자세 없음/);
  e.calibrated.checked=true;e.calibrated.fire('change');assert.deepEqual(tracks(e),before);
});
test('play toggles timer, ticks and stops on pagehide; no sense APIs exposed',()=>{
  const f=fixture(),e=f.elements;const before=tracks(e);e.play.fire('click');assert.ok(f.timerOn());f.tick();assert.notEqual(tracks(e)['fixture-c'],before['fixture-c']);
  f.pagehide();assert.equal(f.timerOn(),false);assert.equal(e.play.attrs['aria-pressed'],'false');
});

// Optional SVG-only artifact generated from the actual renderer, never a browser screenshot.
if(process.env.SVG_SNAPSHOT_DIR){
  const path=require('node:path'), f=fixture(), dir=process.env.SVG_SNAPSHOT_DIR;
  const colors={surface:'#f2f6f8',secondary:'#496472',grid:'#7d9aa8',xyz:'#147c8e',xy:'#627cb5',bearing:'#ac7736',moving:'#179578'};
  const escape=s=>String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/"/g,'&quot;');
  const xml=node=>`<${node.tag}${Object.entries(node.attrs).map(([k,v])=>` ${k}="${escape(v.replace(/var\(--([a-z]+)\)/g,(_,n)=>colors[n]))}"`).join('')}>${escape(node.textContent)}${node.children.map(xml).join('')}</${node.tag}>`;
  const save=name=>fs.writeFileSync(path.join(dir,name),`<svg xmlns="http://www.w3.org/2000/svg" width="360" height="580" viewBox="0 0 360 580"><rect width="360" height="580" fill="${colors.surface}"/>${f.elements.world.children.map(xml).join('')}</svg>`);
  fs.mkdirSync(dir,{recursive:true});save('map-0.svg');for(let i=0;i<7;i++)f.elements.step.fire('click');save('map-7.svg');
  f.elements.calibrated.checked=false;f.elements.calibrated.fire('change');save('map-uncalibrated.svg');
}
