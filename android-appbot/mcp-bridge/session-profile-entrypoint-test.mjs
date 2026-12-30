import assert from "node:assert/strict";
import { createServer } from "node:http";
import { spawn } from "node:child_process";
import { mkdtempSync, readFileSync, writeFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
const root=mkdtempSync(join(tmpdir(),"appbot-profile-entrypoint-"));
const token=join(root,"token.json"), profile=join(root,"profile"), cli=fileURLToPath(new URL("./wkappbot-mcp-bridge.mjs",import.meta.url));
writeFileSync(token,JSON.stringify({access_token:"fixture-a"}),{mode:0o600});
let count=0, calls=[], live=new Map();
const server=createServer(async (req,res)=>{
  let raw=""; for await(const chunk of req) raw+=chunk;
  const m=JSON.parse(raw), sid=req.headers["mcp-session-id"];
  calls.push({method:m.method,sid});
  const answer=(result,headers={})=>{res.writeHead(200,{"content-type":"application/json",...headers});res.end(JSON.stringify({jsonrpc:"2.0",id:m.id,result}));};
  if(req.headers.authorization!=="Bearer fixture-a"){res.writeHead(401);res.end();return;}
  if(m.method==="initialize"){const fresh=String(++count).padStart(32,"0");live.set(fresh,{read:false});answer({protocolVersion:"2025-11-25",capabilities:{}},{"Mcp-Session-Id":fresh});return;}
  const state=live.get(sid);if(!state){res.writeHead(404);res.end();return;}
  if(m.method==="notifications/initialized"){res.writeHead(202);res.end();return;}
  if(m.method==="tools/list"){answer({tools:[],_meta:{"appbot/isolatedDiagnostic":true}});return;}
  if(m.params.arguments.args[0]==="skill"){state.read=true;answer({read:true});return;}
  answer({state:state.read?"REACHED":"REFUSED"});
});
try{
  await new Promise((ok,no)=>{server.once("error",no);server.listen(0,"127.0.0.1",ok);});
  const base="http://127.0.0.1:"+server.address().port;
  const msg=(method,id,params)=>JSON.stringify({jsonrpc:"2.0",...(id?{id}:{}),method,...(params?{params}:{})});
  const init=msg("initialize",1,{protocolVersion:"2025-11-25",capabilities:{},clientInfo:{name:"fixture",version:"1"}});
  const notice=msg("notifications/initialized");
  const read=msg("tools/call",2,{name:"wkappbot_cli",arguments:{args:["skill","read","on-load"]}});
  const status=msg("tools/call",3,{name:"wkappbot_cli",arguments:{args:["apk-update","status"]}});
  const run=(commands)=>new Promise((ok,no)=>{
    const proc=spawn(process.execPath,[cli],{env:{...process.env,APPBOT_GATEWAY:base,APPBOT_TOKEN_FILE:token,APPBOT_SESSION_PROFILE_DIR:profile},stdio:["pipe","pipe","pipe"]});
    let stdout="",stderr="";proc.stdout.on("data",x=>stdout+=x);proc.stderr.on("data",x=>stderr+=x);
    proc.on("error",no);proc.on("exit",code=>code===0?ok(stdout.trim().split("\n").map(JSON.parse)):no(new Error(stderr)));
    proc.stdin.end(commands.join("\n")+"\n");
  });
  assert.equal((await run([init,notice,read,status])).at(-1).result.state,"REACHED");
  const identity=readFileSync(join(profile,"identity.json"),"utf8"), n=calls.length;
  assert.equal((await run([init,notice,status])).at(-1).result.state,"REACHED");
  assert.equal(readFileSync(join(profile,"identity.json"),"utf8"),identity);
  assert.deepEqual(calls.slice(n).map(x=>x.method),["tools/list","tools/call"]);assert.equal(count,1);
  console.log("PASS real stdio CLI two independent process starts, same stable profile + validated live session, no fake fresh receipt");
}finally{await new Promise(ok=>server.close(ok));rmSync(root,{recursive:true,force:true});}
