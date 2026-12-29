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
let now=10000, activeSocket, socket;
const ctx={getWebSockets:()=>[activeSocket]};
let doInstance=new DeviceConnection(ctx,{}); doInstance.continuations=new ContinuationVault(()=>now);
let forwards=[], receipts=[], receiptMode='recorded', grantPaths=[], searchRecorded=true, isolatedSupported=true, revoked=false, race=null, listChanged=false;
function makeSocket(){
  const ws={readyState:1};
  ws.send=text=>{
    const f=JSON.parse(text);
    if(f.type==='gate_receipt'){
      receipts.push(f);
      const ok=sessions.get(f.session)===own&&f.owner===ownKey;
      if(f.kind==='read'){
        const st=ok?receiptMode:'phone_rejected';
        if(st==='recorded')state.set(f.session,{...state.get(f.session),read:true});
        queueMicrotask(()=>doInstance.webSocketMessage(ws,JSON.stringify({type:'gate_receipt_ack',ack:f.ack,status:st,...(!ok?{reason:'session_other_owner'}:{})})));
      }else if(ok&&f.words>=3&&searchRecorded){state.set(f.session,{...state.get(f.session),search:true});}
      return;
    }
    assert.equal(f.type,'http_request');const msg=JSON.parse(f.body);forwards.push({headers:f.headers,msg});
    const sid=f.headers['mcp-session-id'];
    const valid=!revoked&&sessions.get(sid)===f.headers.authorization;
    const isolated=msg.params?._meta?.['appbot/isolatedDiagnostic']===true;
    const good=!listChanged&&state.get(sid)?.read&&state.get(sid)?.search;
    const otherWindow=msg.params?.name==='a11y_screenshot'&&msg.params.arguments?.windowId===99;
    const status=valid?200:404;
    const body=valid?{jsonrpc:'2.0',id:msg.id,result:msg.method==='tools/list'?{tools:[],_meta:{'appbot/isolatedDiagnostic':isolatedSupported}}:
      good&&otherWindow?{isError:true,content:[{type:'text',text:'{"error":"window_refused"}'}]}:
      good?{content:[{type:'text',text:'fixture status'}],...(!isolated?{inbox:['fixture private session notice']}:{})}:{isError:true,content:[{type:'text',text:'REFUSED[skills-lock]: fixture'}]}}:
      {jsonrpc:'2.0',id:msg.id,error:{code:-32001,message:'session not found'}};
    queueMicrotask(()=>doInstance.webSocketMessage(ws,JSON.stringify({type:'http_response',id:f.id,status,headers:{'content-type':'application/json'},body:JSON.stringify(body)})));
  };
  return ws;
}
socket=makeSocket();activeSocket=socket;
const stub={fetch:async (uri, init)=>{
  const path=new URL(String(uri.url||uri)).pathname;
  if(path==='/relay-kv') return Response.json({value:null});
  const args=JSON.parse(init.body);
  const phase=path==='/continuation'?args.op:path==='/receipt'?`${args.kind}-receipt`:path==='/forward'&&JSON.parse(args.body).method==='tools/call'?'status-forward':'probe';
  if(race===phase){race=null;activeSocket=makeSocket();}
  if(path==='/continuation')grantPaths.push(args.op);
  if(['/continuation','/receipt','/forward'].includes(path))return doInstance.fetch(new Request(uri,init));
  throw new Error('unexpected internal path');
}};
const env={DEVICE_KEY:'a'.repeat(64),DEVICE:{idFromName:n=>n,get:()=>stub}};
const path='skills/wkappbot-workflow/on-load.skill.json';
globalThis.fetch=async u=>String(u).startsWith('https://api.github.com/') ? Response.json({tree:[{path,type:'blob'}]}) : String(u).endsWith(path)?Response.json({id:'on-load',title:'on-load',desc:'fixture',steps:['one','two']}):new Response('not found',{status:404});
const cli=(args, meta)=>JSON.stringify({jsonrpc:'2.0',id:5,method:'tools/call',params:{name:'wkappbot_cli',arguments:{args,...(Array.isArray(args)&&args[0]==='--gate-continuation'&&args[1]==='begin'?{budget:40000}:{})},...(meta?{_meta:meta}:{})}});
const call=async (args,sid=S1,auth=own,meta,budget)=>{
  const msg=JSON.parse(cli(args,meta));
  if(budget!==undefined)msg.params.arguments.budget=budget;
  const headers={'content-type':'application/json',...(auth?{authorization:auth}:{}),...(sid?{'mcp-session-id':sid}:{})};
  const res=await gateway.fetch(new Request(BASE+'/mcp',{method:'POST',headers,body:JSON.stringify(msg)}),env);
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
  assert.ok(forwards.some(x=>x.msg.method==='tools/list'&&x.headers['mcp-session-id']===S2));
  assert.ok(forwards.some(x=>x.msg.method==='tools/list'&&x.headers['mcp-session-id']===S3));
  assert.equal(forwards.at(-1).headers['mcp-session-id'],S1);
  assert.deepEqual(forwards.at(-1).msg.params.arguments.args,['dictation','status']);
  assert.equal(forwards.at(-1).msg.params._meta['appbot/isolatedDiagnostic'],true);assert.equal(c.result.inbox,undefined);
  assert.ok(!JSON.stringify({forwards,receipts}).includes(t1));assert.ok(!JSON.stringify({forwards,receipts}).includes(t2));
  assert.match(result(await status(t2)),/unavailable/);
});
await test('git status is isolated read-only; login and all mutation verbs remain refused without consuming proof',async()=>{
  const t1=ticket(await begin()); assert.ok(t1);
  const t2=ticket(await search(t1)); assert.ok(t2);
  const before=[forwards.length,receipts.length,grantPaths.length];
  for(const argv of [['git','login'],['git','status','extra'],['git','branch-create','x'],['git','file-write','x','y'],['git','file-edit','x','y','z'],['git','commit','x','test'],['git','push','x']]) {
    assert.match(result(await call(['--gate-continuation',t2,...argv],S3)),/unavailable/);
  }
  assert.deepEqual([forwards.length,receipts.length,grantPaths.length],before);
  assert.match(result(await call(['--gate-continuation',t2,'git','status'],OTHER,foreign)),/unavailable/);
  assert.match(result(await call(['--gate-continuation',t2,'Git','status'],S3)),/unavailable/);
  const c=await call(['--gate-continuation',t2,'git','status'],S3);
  assert.equal(result(c),'fixture status'); assert.equal(c.result.inbox,undefined);
  assert.deepEqual(forwards.at(-1).msg.params.arguments.args,['git','status']);
  assert.equal(forwards.at(-1).headers['mcp-session-id'],S1);
  assert.equal(forwards.at(-1).msg.params._meta['appbot/isolatedDiagnostic'],true);
  assert.match(result(await call(['--gate-continuation',t2,'git','status'],S3)),/unavailable/);
});
await test('low explicit budget gives static syntax guidance without probing or consuming proof; corrected budget works',async()=>{
  const t=ticket(await begin()); assert.ok(t);
  const args=['--gate-continuation',t,'skill','search','check','dictation','status'];
  const before=[forwards.length,receipts.length,grantPaths.length];
  const rejected=await call(args,S2,own,undefined,12000);
  assert.match(result(rejected),/invalid budget/);
  assert.doesNotMatch(result(rejected),/sc1_/);
  const guessed=await call(['--gate-continuation','sc1_'+'0'.repeat(64),...args.slice(2)],S2,own,undefined,12000);
  assert.equal(result(rejected),result(guessed));
  assert.deepEqual([forwards.length,receipts.length,grantPaths.length],before);
  const t2=ticket(await call(args,S2,own,undefined,40000)); assert.ok(t2);
  const statusArgs=['--gate-continuation',t2,'dictation','status'];
  assert.match(result(await call(statusArgs,S3,own,undefined,12000)),/invalid budget/);
  assert.equal(result(await call(statusArgs,S3,own,undefined,40000)),'fixture status');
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
  t=ticket(await begin());activeSocket=makeSocket();assert.match(result(await search(t)),/unavailable/);activeSocket=socket;
});
await test('re-instantiation with same socket models loss of in-memory vault and safely refuses',async()=>{
  const t=ticket(await begin()); assert.ok(t);
  // Model only the observable reset boundary, not actual Cloudflare timing.
  // A fresh object may retain the live socket but not any previous capability.
  const ws=activeSocket, n=receipts.length;
  doInstance=new DeviceConnection(ctx,{}); doInstance.continuations=new ContinuationVault(()=>now);
  assert.equal(activeSocket,ws);
  assert.match(result(await search(t)),/unavailable/);
  assert.equal(receipts.length,n);
  // A fresh authenticated read still works; there is no recovery from stale proof.
  assert.ok(ticket(await begin()));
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
await test('revoked bearer and old phone cannot mint proof even if existing session id is known',async()=>{
  const n=receipts.length;revoked=true;assert.equal(ticket(await begin()),undefined);revoked=false;
  isolatedSupported=false;assert.equal(ticket(await begin()),undefined);isolatedSupported=true;assert.equal(receipts.length,n);
});
await test('socket replacement between authenticated probe and read/issue/claim/send fails closed',async()=>{
  const old=socket;
  for(const step of ['read-receipt','issue']){race=step;assert.equal(ticket(await begin()),undefined);activeSocket=old;}
  let t=ticket(await begin());race='claim';assert.equal(ticket(await search(t)),undefined);activeSocket=old;
  t=ticket(await begin());race='search-receipt';assert.equal(ticket(await search(t)),undefined);activeSocket=old;
  t=ticket(await begin());race='issue';assert.equal(ticket(await search(t)),undefined);activeSocket=old;
  t=ticket(await begin());let t2=ticket(await search(t));assert.ok(t2);
  const n=forwards.filter(x=>x.msg.method==='tools/call').length;race='status-forward';assert.equal((await status(t2)).http,503);
  assert.equal(forwards.filter(x=>x.msg.method==='tools/call').length,n);activeSocket=old;
});
await test('repeated capability in metadata or argv is rejected before forwarding',async()=>{
  const t=ticket(await begin());const n=forwards.length;
  assert.match(result(await call(['--gate-continuation',t,'skill','search','one','two','three'],S2,own,{extra:t})),/unavailable/);
  assert.match(result(await call(['skill','search','one','two',t],S2)),/unavailable/);
  assert.equal(forwards.length,n);assert.ok(ticket(await search(t)));
});
await test('atomic single use on concurrent claims, independent bearer proof',async()=>{
  const v=new ContinuationVault(()=>now), o=await continuationOwner(own), other=await continuationOwner(foreign);
  const t=await v.issue({owner:o,source:S1,stage:'search'},socket);
  assert.equal(await v.claim({owner:other,ticket:t,stage:'search'},socket),null);
  const restarted=new ContinuationVault(()=>now);assert.equal(await restarted.claim({owner:o,ticket:t,stage:'search'},socket),null);
  const x=await Promise.all([v.claim({owner:o,ticket:t,stage:'search'},socket),v.claim({owner:o,ticket:t,stage:'search'},socket)]);
  assert.equal(x.filter(Boolean).length,1);
});
await test('legacy tunnel refuses reserved material rather than forwarding proof to another path',async()=>{
  const t=ticket(await begin());
  const r=await gateway.fetch(new Request(BASE+'/mcp',{method:'POST',headers:{authorization:own,'content-type':'application/json'},body:cli(['--gate-continuation',t,'dictation','status'])}),{DEVICE_ORIGIN:'https://fixture.trycloudflare.com'});
  assert.match(result(await r.json()),/unavailable/);
});
await test('ordinary source/document text mentioning a bare prefix remains an ordinary call',async()=>{
  const n=forwards.length;await call(['file','write','example','document --gate-continuation option'],S2);
  assert.equal(forwards.length,n+1);assert.deepEqual(forwards.at(-1).msg.params.arguments.args,['file','write','example','document --gate-continuation option']);
});
await test('typed prefix only; ordinary unprefixed call never opts in',()=>{
  assert.equal(parseContinuation(cli(['skill','read','on-load'])),null);
  assert.equal(parseContinuation(cli('--gate-continuation begin skill read on-load')).invalid,true);
  assert.equal(parseContinuation(cli(['--gate-continuation','begin','skill','read','on-load','--keep','one'])).invalid,true);
  const small=JSON.parse(cli(['--gate-continuation','begin','skill','read','on-load']));small.params.arguments.budget=20000;assert.equal(parseContinuation(JSON.stringify(small)).invalid,true);
});
await test('a refused request is answered under its own id, never under an id that carries ticket material',async()=>{
  const t='sc1_'+'ab'.repeat(32), n=forwards.length;
  const send=async(id,configured=env)=>(await gateway.fetch(new Request(BASE+'/mcp',{method:'POST',headers:{authorization:own,'content-type':'application/json'},
    body:JSON.stringify({jsonrpc:'2.0',id,method:'tools/call',params:{name:'saf_write',arguments:{text:'quoted '+t}}})}),configured)).json();
  for(const id of [42,'request-a',0]) assert.equal((await send(id)).id,id);
  assert.equal((await send(t)).id,null);
  assert.equal((await send(7,{DEVICE_ORIGIN:'https://fixture.trycloudflare.com'})).id,7);
  assert.equal(forwards.length,n);
});

// ---- the two screen reads of the last stage (a11y_windows, a11y_screenshot) ----
const screens=[['a11y_windows'],['a11y_screenshot','7']];
const proof=async()=>{const t=ticket(await search(ticket(await begin())));assert.ok(t);return t;};
const read=(t,cmd,sid=S3,auth=own)=>call(['--gate-continuation',t,...cmd],sid,auth);
const toolCalls=()=>forwards.filter(x=>x.msg.method==='tools/call').length;
// No tool call reaches the phone for a refused row.
const refused=async(run)=>{const n=toolCalls();const r=await run();assert.match(result(r),/unavailable/);assert.equal(toolCalls(),n);};
await test('screen read passes: exact tool call, isolation marker, original session, no ticket forwarded',async()=>{
  for(const cmd of screens){
    const t=await proof(), r=await read(t,cmd), sent=forwards.at(-1);
    assert.equal(result(r),'fixture status');assert.equal(r.result.inbox,undefined);assert.equal(ticket(r),undefined);
    assert.equal(sent.msg.params.name,cmd[0]);
    assert.deepEqual(sent.msg.params.arguments,cmd.length===1?{}:{windowId:7});
    assert.equal(sent.msg.params._meta['appbot/isolatedDiagnostic'],true);
    assert.equal(sent.headers['mcp-session-id'],S1);assert.ok(!JSON.stringify(sent).includes(t));
  }
});
await test('screen read: unrelated client is refused and cannot consume the ticket',async()=>{
  for(const cmd of screens){const t=await proof();await refused(()=>read(t,cmd,OTHER,foreign));assert.equal(result(await read(t,cmd)),'fixture status');}
});
await test('screen read: rotated or revoked bearer is refused',async()=>{
  const rotated='Bearer fixture-owner-rotated';
  for(const cmd of screens){
    let t=await proof();sessions.set(S3,rotated);await refused(()=>read(t,cmd,S3,rotated));sessions.set(S3,own);
    t=await proof();revoked=true;await refused(()=>read(t,cmd));revoked=false;
  }
});
await test('screen read: expired ticket is refused',async()=>{
  for(const cmd of screens){const t=await proof();now+=5*60_000;await refused(()=>read(t,cmd));}
});
await test('screen read: replayed ticket is refused',async()=>{
  for(const cmd of screens){const t=await proof();assert.equal(result(await read(t,cmd)),'fixture status');await refused(()=>read(t,cmd));}
});
await test('screen read: replaced device connection is refused',async()=>{
  const old=activeSocket;
  for(const cmd of screens){const t=await proof();activeSocket=makeSocket();await refused(()=>read(t,cmd));activeSocket=old;}
});
await test('screen read: changed skill list version, the phone refusal reaches the caller unchanged (rule: McpActionGateTest)',async()=>{
  for(const cmd of screens){const t=await proof();listChanged=true;assert.match(result(await read(t,cmd)),/REFUSED\[skills-lock\]/);listChanged=false;}
});
await test('screen read: other package, the gateway forwards only the id and the phone refusal reaches the caller (rule: McpActionGateTest)',async()=>{
  const r=await read(await proof(),['a11y_screenshot','99']);
  assert.equal(r.result.isError,true);assert.match(result(r),/window_refused/);
});
await test('screen read: any third command or extra word is refused and keeps the ticket',async()=>{
  const t=await proof();
  for(const cmd of [['a11y_tree'],['a11y_window_tree'],['a11y_ocr','7'],['a11y_click'],['a11y','windows'],['a11y_windows','7'],['a11y_screenshot'],
      ['a11y_screenshot','-1'],['a11y_screenshot','07'],['a11y_screenshot','7.5'],['a11y_screenshot','2147483648'],['a11y_screenshot','7','windowOnly'],['a11y_screenshot','--displayId=0']])
    await refused(()=>read(t,cmd));
  await refused(()=>call(['--gate-continuation',t,'a11y_windows'],S3,own,{'appbot/isolatedDiagnostic':true}));
  assert.equal(result(await read(t,['a11y_windows'])),'fixture status');
});
console.log(`EXPLICIT CONTINUATION RESULT ${passed}/${passed}`);
