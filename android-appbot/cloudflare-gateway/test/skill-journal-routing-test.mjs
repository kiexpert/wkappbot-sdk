import assert from "node:assert/strict";
import worker from "../src/index.js";
import { gate } from "../../../services/wksig/src/harness-trail.js";
import { review } from "../../../services/wksig/src/harness-review.js";

const url = "https://wkappbot-mcp.kiexpert.workers.dev";
const pairings = new Map([["Bearer fixture-a", "fixture-A"], ["Bearer fixture-b", "fixture-B"]]);
const capture = [];
const states = new Map();
const owned = new Map();
let online = true;
const ruleSkill = "harness-guard-exemption-ladder-spec";
const past = { type:"assistant", uuid:"late-violation", timestamp:"2026-12-15T00:00:00Z",
  message:{content:[{type:"tool_use",id:"late",name:"Bash",input:{command:"cd fixture && printf QA"}}]} };
const stamp = () => "2026-12-15T00:00:01Z";
function gateIn(phoneSession, id, name, input) {
  const read = () => owned.get(phoneSession) || [];
  return gate({streams:()=>["appbot"],read:(_,cursor)=>({rows:read().slice(cursor||0),cursor:read().length}),
    stateGet:()=>states.get(phoneSession),statePut:s=>states.set(phoneSession,JSON.parse(JSON.stringify(s)))},
    { mode:"block",platform:"android",current:{stream:"appbot",id,name,input,recorded:true},now:stamp() },review);
}
const stub = { async fetch(endpoint, init) {
  assert.equal(String(endpoint), "https://device.internal/forward");
  const wire = JSON.parse(init.body);
  const msg = JSON.parse(wire.body);
  capture.push({ id:msg.id, session:wire.headers["mcp-session-id"], auth:wire.headers.authorization });
  if (!online) return new Response("",{status:503});
  const owner = pairings.get(wire.headers.authorization);
  if (!owner) return new Response("",{status:401});
  if (wire.headers["mcp-session-id"] !== owner) return new Response("",{status:404});
  if (!owned.has(owner)) owned.set(owner,[]);
  const args = msg.params.arguments, name = msg.params.name;
  const gateResult = gateIn(owner,String(msg.id),name,args);
  let result;
  if (gateResult.block) result={isError:true,content:[{type:"text",text:gateResult.text}]};
  else if (args.args?.[0] === "skill") {
    // A phone protocol fixture uses the same read-only Worker endpoint as PublicSkillRelay.
    const req = new Request(url+"/skills/mcp", {method:"POST",body:JSON.stringify(msg)});
    assert.equal(req.headers.has("Authorization"),false);
    assert.equal(req.headers.has("Mcp-Session-Id"),false);
    result=(await (await worker.fetch(req,env)).json()).result;
  } else result={isError:false,content:[{type:"text",text:"ran"}]};
  owned.get(owner).push({type:"assistant",timestamp:stamp(),message:{content:[{type:"tool_use",id:String(msg.id),name,input:args}]}},
    {type:"user",timestamp:stamp(),message:{content:[{type:"tool_result",tool_use_id:String(msg.id),is_error:result.isError}]}});
  return Response.json({jsonrpc:"2.0",id:msg.id,result});
}};
const env = {DEVICE_KEY:"a".repeat(64),DEVICE:{idFromName:x=>x,get:()=>stub}};
function make(id, args) { return {jsonrpc:"2.0",id,method:"tools/call",params:{name:"wkappbot_cli",arguments:{args}}}; }
function send(id,args,auth="Bearer fixture-a",sid="fixture-A",route="/mcp") {
  const headers={"content-type":"application/json"};
  if (auth) headers.authorization=auth;
  if (sid) headers["mcp-session-id"]=sid;
  return worker.fetch(new Request(url+route,{method:"POST",headers,body:JSON.stringify(make(id,args))}),env);
}
const net = globalThis.fetch;
globalThis.fetch = async input => {
  // Only fake public GitHub skill data, never a live account or external side effect.
  const endpoint = String(input);
  if (endpoint.includes("/git/trees/")) return Response.json({tree:[{type:"blob",path:"skills/workflow/"+ruleSkill+".skill.json"}]});
  if (endpoint.includes(ruleSkill)) return Response.json({id:ruleSkill,title:"fixture",desc:"fixture",steps:["read this fixture"]});
  return new Response("",{status:404});
};
try {
  const cold=await send(1,["skill","read",ruleSkill]);
  assert.equal((await cold.json()).result.isError,false);
  assert.deepEqual(capture[0],{id:1,session:"fixture-A",auth:"Bearer fixture-a"});
  assert.equal(owned.get("fixture-A").length,2); // actual Worker → modeled Android journal
  assert.equal((await send(2,["skill","read",ruleSkill],null)).status,401);
  assert.equal((await send(3,["skill","read",ruleSkill],"Bearer fixture-b","fixture-A")).status,404);
  owned.get("fixture-A").push(past);
  assert.equal((await (await send(4,["a11y","tree"])).json()).result.isError,true);
  assert.equal((await (await send(5,["a11y","tree"],"Bearer fixture-b","fixture-B")).json()).result.isError,false);
  assert.equal((await (await send(6,["skill","read",ruleSkill])).json()).result.isError,false);
  const failed = await (await send(7,["skill","edit",ruleSkill,"--like","read this fixture"])).json();
  assert.equal(failed.result.isError,true);
  const blocked = await (await send(8,["a11y","tree"])).json();
  assert.match(blocked.result.content[0].text,/\(read, not liked\)/);
  const overlap = await Promise.all(Array.from({length:40}, async (_, n) => {
    const owner = n % 2 ? "fixture-B" : "fixture-A";
    const token = n % 2 ? "Bearer fixture-b" : "Bearer fixture-a";
    const id = 100 + Math.floor(n / 2); // identical RPC IDs on different owner sessions
    const reply = await (await send(id,["a11y","tree"],token,owner)).json();
    assert.equal(reply.id,id);
    assert.equal(reply.result.isError, n % 2 === 0);
    return reply.id;
  }));
  assert.equal(overlap.length,40);
  online=false;
  assert.equal((await send(9,["skill","read",ruleSkill])).status,503);
  const before=capture.length;
  const publicReply=await send(10,["skill","read",ruleSkill],null,null,"/skills/mcp");
  assert.equal((await publicReply.json()).result.isError,false);
  assert.equal(capture.length,before); // offline catalog never hits the phone
  console.log("PASS real Worker routing: authenticated skill calls reach the journal; anonymous catalog stays offline-capable; 401/404/503 and failed remedy preserved");
} finally { globalThis.fetch = net; }
