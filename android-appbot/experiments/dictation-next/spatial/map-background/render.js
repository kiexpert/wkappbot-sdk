/* Static local SVG renderer: world viewport never follows phone position or yaw. */
(function () {
  'use strict';
  const M = window.AcousticMap, ns = 'http://www.w3.org/2000/svg';
  const svg = document.getElementById('world');
  const status = document.getElementById('status'), counts = document.getElementById('counts');
  const calibrated = document.getElementById('calibrated'), play = document.getElementById('play');
  let step = 0, timer = null;
  function elt(tag, attrs) {
    const node = document.createElementNS(ns, tag);
    for (const [key, value] of Object.entries(attrs)) node.setAttribute(key, String(value));
    return node;
  }
  function add(parent, tag, attrs) { const node = elt(tag, attrs); parent.append(node); return node; }
  function text(parent, x, y, label, attrs = {}) {
    const node = add(parent, 'text', {x,y,fill:'var(--secondary)','font-size':10,...attrs});
    node.textContent = label;
  }
  const defs = add(svg, 'defs', {});
  const clip = add(defs, 'clipPath', {id:'map-clip'});
  const B = M.BOX;
  add(clip,'rect',{x:B.left,y:B.top,width:B.right-B.left,height:B.bottom-B.top,rx:8});
  const grid = add(svg,'g',{id:'map-grid','clip-path':'url(#map-clip)'});
  for (let x=-4;x<=4;x++) {
    const p = M.floor(x,0), major = x===0;
    add(grid,'line',{x1:p.x,y1:B.top,x2:p.x,y2:B.bottom,stroke:'var(--grid)',opacity:major ? .32 : .17,'stroke-width':major ? 1.2 : .65});
  }
  for (let y=-7;y<=6;y++) {
    const p = M.floor(0,y), major = y===0;
    add(grid,'line',{x1:B.left,y1:p.y,x2:B.right,y2:p.y,stroke:'var(--grid)',opacity:major ? .32 : .17,'stroke-width':major ? 1.2 : .65});
  }
  add(grid,'rect',{x:B.left,y:B.top,width:B.right-B.left,height:B.bottom-B.top,rx:8,fill:'none',stroke:'var(--grid)',opacity:.24});
  text(grid,B.left+7,B.top+15,'고정 좌표계',{'font-size':10,opacity:.8});
  text(grid,B.right-6,B.top+15,'↑ +Y',{'font-size':10,'text-anchor':'end',opacity:.8});
  const layer = add(svg,'g',{id:'map-marks','clip-path':'url(#map-clip)'});
  const phoneLayer = add(svg,'g',{id:'map-phone'});
  function render() {
    const scene = M.project(M.fixture(step, calibrated.checked));
    layer.replaceChildren();phoneLayer.replaceChildren();
    if (!scene.phone) {
      status.textContent = '검증된 자세 없음 · 지도 비표시'; counts.textContent='음원 없음';
      grid.setAttribute('opacity','0');
      return;
    }
    grid.setAttribute('opacity','1');
    status.textContent = '폰 흔들림 보정 · 합성 좌표';
    const n = kind => scene.marks.filter(m=>m.kind===kind).length;
    counts.textContent = `3D ${n('xyz')} · 2D ${n('xy')} · 방향 ${n('bearing')}`;
    for (const m of scene.marks) {
      const color = m.kind==='bearing'?'var(--bearing)':m.motion==='moving'?'var(--moving)':m.kind==='xy'?'var(--xy)':'var(--xyz)';
      const g = add(layer,'g',{'data-kind':m.kind,'data-track':m.trackId,opacity:m.alpha});
      if (m.kind==='bearing') {
        add(g,'line',{x1:m.origin.x,y1:m.origin.y,x2:m.point.x,y2:m.point.y,stroke:color,'stroke-width':2,'stroke-dasharray':'5 7'});
        // Direction indicator is an open chevron, never a fake source position dot.
        const a=Math.atan2(m.point.y-m.origin.y,m.point.x-m.origin.x), t=13;
        const x=m.point.x-3*Math.cos(a),y=m.point.y-3*Math.sin(a);
        add(g,'path',{d:`M ${x-t*Math.cos(a-.45)} ${y-t*Math.sin(a-.45)} L ${x} ${y} L ${x-t*Math.cos(a+.45)} ${y-t*Math.sin(a+.45)}`,fill:'none',stroke:color,'stroke-width':2.5});
        continue;
      }
      if (m.kind==='xyz') {
        add(g,'line',{x1:m.foot.x,y1:m.foot.y,x2:m.point.x,y2:m.point.y,stroke:color,'stroke-width':1.3,'stroke-dasharray':'2 4'});
        add(g,'ellipse',{cx:m.foot.x,cy:m.foot.y,rx:7,ry:3.5,fill:color,opacity:.4});
      }
      add(g,'circle',{cx:m.point.x,cy:m.point.y,r:m.radius,fill:color,'fill-opacity':.14,stroke:color,'stroke-width':1.3,'stroke-dasharray':m.motion==='moving'?'4 3':'none'});
      if (m.kind==='xyz') {
        add(g,'circle',{cx:m.point.x,cy:m.point.y,r:7,fill:color,stroke:color});
        add(g,'circle',{cx:m.point.x-2,cy:m.point.y-2,r:1.9,fill:'var(--surface)',opacity:.7});
      } else add(g,'circle',{cx:m.point.x,cy:m.point.y,r:6,fill:'none',stroke:color,'stroke-width':2});
      if (m.motion==='moving') add(g,'circle',{cx:m.point.x,cy:m.point.y,r:11,fill:'none',stroke:color,'stroke-width':1.6,'stroke-dasharray':'3 3'});
    }
    const p = scene.phone, phone = add(phoneLayer,'g',{transform:`translate(${p.x} ${p.y}) rotate(${-p.yaw*180/Math.PI})`,opacity:.8});
    add(phone,'circle',{r:15,fill:'var(--surface)',stroke:'var(--grid)','stroke-width':1});
    add(phone,'path',{d:'M 11 0 L -5 -7 L -2 0 L -5 7 Z',fill:'var(--secondary)'});
    text(phoneLayer,p.x,p.y+30,'내 폰',{'text-anchor':'middle','font-size':10});
  }
  function stop() {if(timer!==null)clearInterval(timer);timer=null;play.textContent='재생';play.setAttribute('aria-pressed','false');}
  function next(){step=(step+1)%61;render();}
  play.addEventListener('click',()=>{if(timer!==null){stop();return;}play.textContent='일시 정지';play.setAttribute('aria-pressed','true');timer=setInterval(next,100);});
  document.getElementById('step').addEventListener('click',()=>{stop();next();});
  document.getElementById('reset').addEventListener('click',()=>{stop();step=0;render();});
  calibrated.addEventListener('change',render);
  window.addEventListener('pagehide',stop);
  render();
})();
