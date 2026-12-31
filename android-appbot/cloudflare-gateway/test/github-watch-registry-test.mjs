import assert from "node:assert/strict";
import {createHmac} from "node:crypto";
import {applyWatchSync as syncWithEpoch,watchMatches} from "../src/github-watch-registry.js";
import {handleWebhook,seenStore} from "../src/github-notice.js";
const mem=new Map(), storage={get:async k=>mem.get(k),put:async (k,v)=>mem.set(k,v)};
const secret="synthetic-not-a-real-secret",nonce="synthetic_nonce_0001";
let cases=0, forwarded=[], looked=0;
const row={repo:"owner/repo",repoId:42,pull:12,events:["pull_request","issue_comment"]};
const epoch="server_epoch_synthetic_a";
const frame=(revision=1,rows=[row])=>({type:"watch_sync",epoch,revision,nonce,rows});
const applyWatchSync=(storage,frame,current)=>syncWithEpoch(storage,frame,current,epoch);
const fact={repoId:42,repo:"OWNER/repo",pull:true,number:12,event:"pull_request"};
const env={GITHUB_WEBHOOK_SECRET:secret,GITHUB_WATCH_REGISTRY_ENABLED:"1",GITHUB_NOTICE_RULES:"[]",DEVICE:{idFromName:()=>1,get:()=>({fetch:async(url,init)=>{
  const obj=JSON.parse(init.body);
  if(url.endsWith("/github-watch-match")){looked++;return Response.json({matched:await watchMatches(storage,obj)})}
  if(url.endsWith("/github-seen"))return seenStore(storage,obj);
  forwarded.push(JSON.parse(obj.body));return new Response("",{status:200});
}})}};
let i=0;
const body=(action="opened",repoId=42,number=12)=>({action,repository:{id:repoId,full_name:"owner/repo"},pull_request:{number,draft:false,title:"SECRET",body:"SECRET",head:{sha:"a".repeat(40)}}});
async function hook(payload,{key=secret,event="pull_request",e=env}={}){
 const raw=JSON.stringify(payload),delivery="00000000-0000-0000-0000-"+String(++i).padStart(12,"0");
 const r=await handleWebhook(new Request("https://fixture.invalid/github/webhook",{method:"POST",body:raw,headers:{"x-hub-signature-256":"sha256="+createHmac("sha256",key).update(raw).digest("hex"),"x-github-event":event,"x-github-delivery":delivery}}),e);
 return [r.status,(await r.json()).reason];
}
async function test(name,fn){mem.clear();forwarded=[];looked=0;await fn();cases++;console.log("PASS",name)}
await test("strict bounded snapshot and idempotent replay",async()=>{
 assert.equal((await applyWatchSync(storage,frame(),()=>true)).ok,true);
 assert.equal((await applyWatchSync(storage,frame(),()=>true)).ok,true);
 for(const bad of [frame(2,[{...row,recipient:"someone"}]),frame(2,[{...row,callback:"https://x"}]),frame(2,[{...row,repoId:0}]),frame(2,Array(65).fill(row)),frame(2,[{...row,events:["push"]}])])
   assert.equal((await applyWatchSync(storage,bad,()=>true)).ok,false);
 assert.equal(await watchMatches(storage,fact),true);
});
await test("stale revisions and socket lease mismatch fail closed",async()=>{
 assert.equal((await applyWatchSync(storage,frame(2),()=>false)).reason,"stale_socket");
 assert.equal(await watchMatches(storage,fact),false);
 await applyWatchSync(storage,frame(2),()=>true);
 assert.equal((await applyWatchSync(storage,frame(1,[]),()=>true)).reason,"stale_revision");
 assert.equal((await applyWatchSync(storage,frame(2,[]),()=>true)).reason,"revision_conflict");
 assert.equal(await watchMatches(storage,fact),true);
 await applyWatchSync(storage,frame(3,[]),()=>true);
 assert.equal(await watchMatches(storage,fact),false);
});
await test("signed fact exact targets and no content",async()=>{
 await applyWatchSync(storage,frame(),()=>true);
 assert.deepEqual(await hook(body()),[200,"sent"]);
 assert.equal(forwarded.length,1);assert.equal(forwarded[0].registry,true);assert.equal(forwarded[0].repoId,42);
 assert.equal(forwarded[0].pull,true);assert.deepEqual(forwarded[0].to,[]);assert.ok(!JSON.stringify(forwarded).includes("SECRET"));
 assert.deepEqual(await hook(body("opened",99)),[202,"not-watched"]);
 assert.deepEqual(await hook(body("opened",42,13)),[202,"not-watched"]);
});
await test("invalid HMAC does not read watch storage",async()=>{
 await applyWatchSync(storage,frame(),()=>true);
 assert.deepEqual(await hook(body(),{key:"wrong"}),[401,"signature"]);
 assert.equal(looked,0);assert.equal(forwarded.length,0);
});
await test("registry-only synchronize and disabled feature",async()=>{
 await applyWatchSync(storage,frame(),()=>true);
 assert.deepEqual(await hook(body("synchronize")),[200,"sent"]);
 assert.equal(forwarded[0].action,"synchronize");
 assert.deepEqual(await hook(body("synchronize"),{e:{...env,GITHUB_WATCH_REGISTRY_ENABLED:""}}),[202,"not-watched"]);
});
await test("ordinary issue comment is never PR watch",async()=>{
 await applyWatchSync(storage,frame(),()=>true);
 const issue={action:"created",repository:{id:42,full_name:"owner/repo"},issue:{number:12},comment:{body:"SECRET"}};
 assert.deepEqual(await hook(issue,{event:"issue_comment"}),[202,"not-watched"]);
});
await test("legacy with feature off exact wire preserved",async()=>{
 const legacy={...env,GITHUB_WATCH_REGISTRY_ENABLED:"",GITHUB_NOTICE_RULES:JSON.stringify([{repo:"owner/repo",events:["pull_request"],to:["legacy"]}])};
 assert.deepEqual(await hook(body(),{e:legacy}),[200,"sent"]);
 assert.deepEqual(forwarded[0],{kind:"review_request",event:"pull_request",action:"opened",repo:"owner/repo",number:12,head:"a".repeat(40),url:"https://github.com/owner/repo/pull/12",to:["legacy"]});
 assert.equal(looked,0);
});
await test("legacy review dedup cannot suppress a distinct registry delivery",async()=>{
 await applyWatchSync(storage,frame(),()=>true);
 const both={...env,GITHUB_NOTICE_RULES:JSON.stringify([{repo:"owner/repo",events:["pull_request"],to:["legacy"]}])};
 assert.deepEqual(await hook(body(),{e:both}),[200,"sent"]);
 assert.equal(forwarded.length,2);
 assert.deepEqual(await hook(body("reopened"),{e:both}),[200,"sent"]);
 assert.equal(forwarded.length,3);
 assert.equal(forwarded.at(-1).registry,true);
 assert.equal(forwarded.at(-1).action,"reopened");
});
await test("corrupt watch snapshot makes eligible lookup retryable",async()=>{
 mem.set("github-watch-registry-v1",{revision:1,rows:"bad"});
 const bad={...env,DEVICE:{idFromName:()=>1,get:()=>({fetch:async()=>new Response("",{status:503})})}};
 assert.deepEqual(await hook(body(),{e:bad}),[503,"watch-lookup-unavailable"]);
 assert.equal(forwarded.length,0);
});
await test("authenticated new epoch can reset to empty, old epoch cannot replay",async()=>{
 const next="server_epoch_synthetic_b";
 assert.equal((await applyWatchSync(storage,frame(99),()=>true)).ok,true);
 assert.equal((await syncWithEpoch(storage,{...frame(0,[]),epoch:next},()=>true,next)).ok,true);
 assert.equal(await watchMatches(storage,fact),false);
 assert.equal((await syncWithEpoch(storage,frame(100),()=>true,next)).ok,false);
 assert.equal((await syncWithEpoch(storage,{...frame(0),epoch:next},()=>true,next)).ok,false);
 assert.equal((await syncWithEpoch(storage,{...frame(1),epoch:next},()=>true,next)).ok,true);
 assert.equal(await watchMatches(storage,fact),true);
});
console.log("PASS",cases,"gateway cases");
