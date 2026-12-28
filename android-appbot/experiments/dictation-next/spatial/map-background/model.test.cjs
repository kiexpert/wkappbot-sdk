const test = require('node:test');
const assert = require('node:assert/strict');
const M = require('./model.js');
const mark = (s,id) => M.project(s).marks.find(x=>x.trackId===id);
const sample = () => M.fixture(10);
const one = id => {const f=sample();f.observations=f.observations.filter(x=>x.trackId===id);return f;};
const nearly = (a,b) => assert.ok(Math.abs(a-b)<1e-8, `${a} != ${b}`);

test('fixed world xyz and xy points do not move as phone rotates and translates', () => {
  const a=M.project(M.fixture(0));
  const pa=mark(M.fixture(0),'fixture-a'), pb=mark(M.fixture(0),'fixture-b');
  for(let k=1;k<=60;k++){
    assert.deepEqual(mark(M.fixture(k),'fixture-a').point,pa.point);
    assert.deepEqual(mark(M.fixture(k),'fixture-a').foot,pa.foot);
    assert.deepEqual(mark(M.fixture(k),'fixture-b').point,pb.point);
  }
  const p=M.project(M.fixture(9)).phone;
  assert.notDeepEqual(p,a.phone);assert.notEqual(p.yaw,a.phone.yaw);
});
test('moving source follows supplied new world estimates, not static history or phone', () => {
  const first=mark(M.fixture(0),'fixture-c'), end=mark(M.fixture(50),'fixture-c');
  assert.equal(first.motion,'moving');assert.equal(end.motion,'moving');assert.notDeepEqual(first.point,end.point);
  const f=sample(), c=f.observations.find(x=>x.trackId==='fixture-c'), old=mark(f,'fixture-c');
  f.pose.x+=1;f.pose.yaw-=1;
  assert.deepEqual(mark(f,c.trackId).point,old.point);
});
test('only independently validated xyz elevation becomes 3D; xy stays floor', () => {
  const f=one('fixture-a'), obs=f.observations[0];
  assert.equal(M.project(f).marks[0].kind,'xyz');
  obs.position.xyzValidated=false;
  assert.equal(M.project(f).marks[0].kind,'xy');
  obs.position.xyzValidated=true;delete obs.position.zConfidence;
  assert.equal(M.project(f).marks[0].kind,'xy');
  obs.position.zConfidence=.96;obs.position.xyzErrorM=1;
  assert.equal(M.project(f).marks[0].kind,'xy');
  obs.position.xyValidated=false;
  assert.equal(M.project(f).marks.length,0);
});
test('direction-only never becomes a point; yaw compensation preserves world ray angle', () => {
  const f=one('fixture-d'), obs=f.observations[0];
  const a=M.project(f).marks[0];assert.equal(a.kind,'bearing');assert.equal(a.foot,undefined);assert.equal(a.radius,undefined);
  const originalYaw=f.pose.yaw;
  f.pose.yaw+=.4;obs.bearing.localRadians-=f.pose.yaw-originalYaw;
  const b=M.project(f).marks[0];nearly(a.point.x,b.point.x);nearly(a.point.y,b.point.y);
  assert.equal(b.point.x,M.BOX.right);
});
test('ambiguous bearing, duplicates and low association never acquire location', () => {
  assert.equal(M.project(one('fixture-e')).marks.length,0);
  const f=one('fixture-a');f.observations.push({...f.observations[0]});assert.equal(M.project(f).marks.length,0);
  f.observations.pop();f.observations[0].associationConfidence=.2;assert.equal(M.project(f).marks.length,0);
});
test('pose timestamp, clock, calibration, coordinate frame and quality gate all spatial display', () => {
  for (const alter of [f=>f.pose.calibrated=false, f=>delete f.pose.calibrationId,
    f=>f.pose.timestampMs-=501, f=>f.pose.timestampMs+=1, f=>f.pose.confidence=.5,
    f=>f.pose.yaw=NaN, f=>f.pose.x=100, f=>f.schema='unknown']) {
    const f=sample();alter(f);const s=M.project(f);
    assert.equal(s.status,'pose-unavailable');assert.equal(s.marks.length,0);assert.equal(s.phone,null);
  }
  for(const alter of [f=>f.observations[0].frameId='other', f=>f.observations[0].clockId='other',
    f=>f.observations[0].calibrationId='other', f=>f.observations[0].timestampMs-=101,
    f=>f.observations[0].timestampMs+=1, f=>f.observations[0].associationConfidence=Infinity]){
    const f=one('fixture-a');alter(f);assert.equal(M.project(f).marks.length,0);
  }
});
test('invalid/out-of-frame world data is not clamped or shown at a fake location', () => {
  for(const alter of [p=>p.x=100,p=>p.y=NaN,p=>p.xyErrorM=-1,p=>p.xyConfidence=1.1,p=>p.worldCoordinates=false]){
    const f=one('fixture-a');alter(f.observations[0].position);assert.equal(M.project(f).marks.length,0);
  }
});
test('confirmed estimates are darker under bounded monotonic alpha; weak unknown stays hidden', () => {
  const marks=M.project(sample()).marks;assert.equal(marks.length,4);
  assert.ok(mark(sample(),'fixture-a').alpha>mark(sample(),'fixture-b').alpha);
  assert.ok(mark(sample(),'fixture-b').alpha>mark(sample(),'fixture-d').alpha);
  for(let i=0;i<=100;i++)assert.ok(M.opacity(i/100)<=.48+1e-9);
  assert.equal(M.project(sample()).hidden,1);
});
test('without independent XY proof, a validated bearing may be shown instead; no fake Z', () => {
  const f=one('fixture-a'), obs=f.observations[0];obs.position.xyValidated=false;
  obs.bearing={branchResolved:true,localRadians:0,confidence:.7};
  assert.equal(M.project(f).marks[0].kind,'bearing');
  obs.bearing.branchResolved=false;assert.equal(M.project(f).marks.length,0);
});
test('repeated snapshots deterministic; both map and source positions are absent for uncalibrated input',()=>{
  assert.deepEqual(M.project(sample()),M.project(sample()));
  const s=M.project(M.fixture(20,false));assert.deepEqual(s,{status:'pose-unavailable',phone:null,marks:[],hidden:0});
});
