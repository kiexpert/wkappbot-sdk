import assert from 'node:assert/strict';
import gateway from '../src/index.js';
import { ContinuationVault, parseContinuation, continuationOwner } from '../src/explicit-continuation.js';
import { DeviceConnection } from '../src/device-connection.js';
import { receiptCallerKey, resetRequiredCache } from '../src/required-skills.js';
import { resetSkillCache } from '../src/skills.js';
resetRequiredCache(); resetSkillCache();

const BASE='https://wkappbot-mcp.kiexpert.workers.dev';
const S1='1'.repeat(32), S2='2'.repeat(32), S3='3'.repeat(32), OTHER='4'.repeat(32);
const own='Bearer fixture-owner', foreign='Bearer fixture-other';
const ownKey=await receiptCallerKey(own);
const sessions=new Map([[S1,own],[S2,own],[S3,own],[OTHER,foreign]]);
const state=new Map();
const socket={readyState:1}; let activeSocket=socket;
let now=10000;
const ctx={getWebSockets:()=>[activeSocket]};
const doInstance=new DeviceConnection(ctx,{}); doInstance.continuations=new ContinuationVault(()=>now);
let forwards=[], receipts=[], receiptMode='recorded', grantPaths=[], searchRecorded=true;
const stub={fetch:async (uri, init)=>{
  const path=new URL(String(uri.url||uri)).pathname;
  if(path==='/relay-kv') return Response.json({value:null});
  if(path==='/continuation'){grantPaths.push(JSON.parse(init.body).op);return doInstance.fetch(new Request(uri,init));}
  if(path==='/receipt'){
    const f=JSON.parse(init.body);receipts.push(f);
    if(sessions.get(f.session)!==own || f.owner!==ownKey) return Response.json({sent:false,status:'phone_rejected',reason:'session_other_owner'});
    if(f.kind==='read'){if(receiptMode!=='recorded') return Response.json({sent:true,status:receiptMode});state.set(f.session,{...state.get(f.session),read:true});return Response.json({sent:true,status:'recorded'});}
    if(f.words>=3){if(searchRecorded)state.set(f.session,{...state.get(f.session),search:true});return Response.json({sent:true});}
    return Response.json({sent:false});
  }
  if(path==='/forward'){
    const req=JSON.parse(init.body), msg=JSON.parse(req.body);forwards.push({headers:req.headers,msg});
    const sid=req.headers['mcp-session-id'];
    if(sessions.get(sid)!==req.headers.authorization) return Response.json({jsonrpc:'2.0',id:msg.id,error:{code:-32001,message:'session not found'}},{status:404});
    if(msg.method==='ping') return Response.json({jsonrpc:'2.0',id:msg.id,result:{}});
    const good=state.get(sid)?.read&&state.get(sid)?.search;
    return Response.json({jsonrpc:'2.0',id:msg.id,result:good?{content:[{type:'text',text:'fixture status'}]}:{isError:true,content:[{type:'text',text:'REFUSED[skills-lock]: fixture'}]}});
  }
  throw new Error('unexpected internal path');
}};
const env={DEVICE_KEY:'a'.repeat(64),DEVICE:{idFromName:n=>n,get:()=>stub}};
const path='skills/wkappbot-workflow/on-load.skill.json';
globalThis.fetch=async u=>String(u).startsWith('https://api.github.com/') ? Response.json({tree:[{path,type:'blob'}]}) : String(u).endsWith(path)?Response.json({id:'on-load',title:'on-load',desc:'fixture',steps:['one','two']}):new Response('not found',{status:404});
const cli=(args, meta)=>JSON.stringify({jsonrpc:'2.0',id:5,method:'tools/call',params:{name:'wkappbot_cli',arguments:{args},...(meta?{_meta:meta}:{})}});
const call=async (args,sid=S1,auth=own,meta)=>{
  const headers={'content-type':'application/json',...(auth?{authorization:auth}:{}),...(sid?{'mcp-session-id':sid}:{})};
  const res=await gateway.fetch(new Request(BASE+'/mcp',{method:'POST',headers,body:cli(args,meta)}),env);
  return {http:res.status,...await res.json()};
};
const result=r=>r.result?.content?.[0]?.text??'';
const ticket=r=>result(r).match(/\[explicit continuation: (sc1_[0-9a-f]{64});/)?.[1];
const begin=()=>call(['--gate-continuation','begin','skill','read','on-load']);
const search=(t,sid=S2,auth=own)=>call(['--gate-continuation',t,'skill','search','check','dictation','status'],sid,auth);
const status=(t,sid=S3,auth=own)=>call(['--gate-continuation',t,'dictation','status'],sid,auth);
let passed=0;
async function test(name,fn){await fn();console.log('PASS '+name);passed++;}
await test('normal path stays session-bound; arbitrary conversation metadata never authorizes',async()=>{
  await call(['skill','read','on-load'],S1,own,{'openai/session':'fixture'});
  const r=await call(['dictation','status'],S2,own,{'openai/session':'fixture'});
  assert.match(result(r),/REFUSED/);assert.equal(ticket(r),undefined);
});
await test('explicit complete read, search, then read-only diagnostics reuse original verified session',async()=>{
  const a=await begin(), t1=ticket(a);assert.ok(t1);assert.match(result(a),/one/);
  const b=await search(t1),t2=ticket(b);assert.ok(t2);assert.notEqual(t1,t2);
  const c=await status(t2);assert.equal(result(c),'fixture status');assert.equal(ticket(c),undefined);
  assert.equal(receipts.at(-2).session,S1);assert.equal(receipts.at(-1).session,S1);
  assert.ok(forwards.some(x=>x.msg.method==='ping'&&x.headers['mcp-session-id']===S2));
  assert.ok(forwards.some(x=>x.msg.method==='ping'&&x.headers['mcp-session-id']===S3));
  assert.equal(forwards.at(-1).headers['mcp-session-id'],S1);
  assert.deepEqual(forwards.at(-1).msg.params.arguments.args,['dictation','status']);
  assert.ok(!JSON.stringify({forwards,receipts}).includes(t1));assert.ok(!JSON.stringify({forwards,receipts}).includes(t2));
  assert.match(result(await status(t2)),/unavailable/);
});
await test('wrong bearer, unknown or absent live session cannot consume a proof',async()=>{
  const t=ticket(await begin());assert.ok(t);
  assert.match(result(await search(t,OTHER,foreign)),/unavailable/);
  assert.match(result(await search(t,'9'.repeat(32))),/unavailable/);
  assert.match(result(await search(t,null)),/unavailable/);
  assert.ok(ticket(await search(t)));
});
await test('wrong stage, destructive command, short search do not consume or forward proof',async()=>{
  const t=ticket(await begin());const n=forwards.length;
  for(const cmd of [['dictation','status'],['a11y','click','target'],['apk-update','request','1','x'],['skill','search','one','two']]){
    assert.match(result(await call(['--gate-continuation',t,...cmd],S2)),/unavailable/);
  }
  assert.equal(forwards.slice(n).filter(x=>x.msg.method==='tools/call').length,0);
  assert.ok(ticket(await search(t)));
});
await test('pending or rejected read produces no capability',async()=>{
  receiptMode='pending_catalog';assert.equal(ticket(await begin()),undefined);
  receiptMode='recorded';assert.ok(ticket(await begin()));
});
await test('expired ticket and device socket replacement fail closed',async()=>{
  let t=ticket(await begin());now+=5*60_000;assert.match(result(await search(t)),/unavailable/);
  t=ticket(await begin());activeSocket={readyState:1};assert.match(result(await search(t)),/unavailable/);activeSocket=socket;
});
await test('source session invalidation is not replaced by new session',async()=>{
  const a=await begin(),b=await search(ticket(a));sessions.delete(S1);
  assert.equal((await status(ticket(b))).http,404);sessions.set(S1,own);
});
await test('queued search without recorded intent cannot manufacture a phone gate approval',async()=>{
  state.delete(S1);searchRecorded=false;
  const t1=ticket(await begin());const t2=ticket(await search(t1));assert.ok(t2);
  assert.match(result(await status(t2)),/REFUSED/);searchRecorded=true;
});
await test('second proof inherits fixed deadline and guess does not dispatch',async()=>{
  const t1=ticket(await begin());now+=4*60_000;
  const t2=ticket(await search(t1));assert.ok(t2);now+=60_000;
  assert.match(result(await status(t2)),/unavailable/);
  assert.match(result(await status('sc1_'+ '0'.repeat(64))),/unavailable/);
});
await test('atomic single use on concurrent claims, independent bearer proof',async()=>{
  const v=new ContinuationVault(()=>now), o=await continuationOwner(own), other=await continuationOwner(foreign);
  const t=await v.issue({owner:o,source:S1,stage:'search'},socket);
  assert.equal(await v.claim({owner:other,ticket:t,stage:'search'},socket),null);
  const x=await Promise.all([v.claim({owner:o,ticket:t,stage:'search'},socket),v.claim({owner:o,ticket:t,stage:'search'},socket)]);
  assert.equal(x.filter(Boolean).length,1);
});
await test('typed prefix only; ordinary unprefixed call never opts in',()=>{
  assert.equal(parseContinuation(cli(['skill','read','on-load'])),null);
  assert.equal(parseContinuation(cli('--gate-continuation begin skill read on-load')).invalid,true);
  assert.equal(parseContinuation(cli(['--gate-continuation','begin','skill','read','on-load','--keep','one'])).invalid,true);
});
console.log(`EXPLICIT CONTINUATION RESULT ${passed}/${passed}`);
