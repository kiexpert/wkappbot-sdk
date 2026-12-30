import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, statSync, rmSync, mkdirSync, symlinkSync, linkSync, writeFileSync, chmodSync, renameSync, existsSync, unlinkSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { openSessionProfile } from "./session-profile.mjs";
const root=mkdtempSync(join(tmpdir(),"appbot-profile-test-"));
process.env.APPBOT_TOKEN_FILE=join(root,"token.json");
const {forward,saveToken}=await import("./wkappbot-mcp-bridge.mjs");
const dir=join(root,"caller"), otherDir=join(root,"other");
let profile, other; try {
  let seq=0, auth="test-a", trace=[], live=new Map(), revoked=false, phoneMarker=true;
  const init=JSON.stringify({jsonrpc:"2.0",id:1,method:"initialize",params:{protocolVersion:"2025-11-25",capabilities:{},clientInfo:{name:"fixture",version:"1"}}});
  const notice=JSON.stringify({jsonrpc:"2.0",method:"notifications/initialized"});
  const read=JSON.stringify({jsonrpc:"2.0",id:2,method:"tools/call",params:{name:"wkappbot_cli",arguments:{args:["skill","read","on-load"]}}});
  const status=JSON.stringify({jsonrpc:"2.0",id:3,method:"tools/call",params:{name:"wkappbot_cli",arguments:{args:["apk-update","status"]}}});
  globalThis.fetch=async (url, options)=>{
    const b=JSON.parse(options.body), sid=options.headers["mcp-session-id"], bearer=options.headers.authorization;
    trace.push({method:b.method,sid,bearer});
    if(revoked||bearer!=="Bearer "+auth)return new Response("",{status:401});
    const answer=(result,headers={})=>Response.json({jsonrpc:"2.0",id:b.id,result},{headers});
    if(b.method==="initialize"){assert.equal(sid,undefined);const id=String(++seq).padStart(32,"0");live.set(id,{bearer,read:false});return answer({protocolVersion:"2025-11-25",capabilities:{}},{"Mcp-Session-Id":id});}
    const entry=live.get(sid);if(!entry||entry.bearer!==bearer)return new Response("",{status:404});
    if(b.method==="notifications/initialized")return new Response(null,{status:202});
    if(b.method==="tools/list")return answer({tools:[],_meta:{"appbot/isolatedDiagnostic":phoneMarker}});
    if(b.params.arguments.args[0]==="skill") {entry.read=true;return answer({read:true});}
    return answer({status:entry.read?"REACHED":"REFUSED[skills-lock]"});
  };
  saveToken({access_token:auth});
  profile=openSessionProfile(dir);const stable=profile.id;
  assert.throws(()=>openSessionProfile(dir),"concurrent processes must not share lease");
  let st={profile};await forward(init,st);const first=st.session;await forward(notice,st);
  assert.match(await forward(read,st),/read/);assert.match(await forward(status,st),/REACHED/);
  const raw=readFileSync(join(dir,"lease.json"),"utf8");
  assert.ok(!raw.includes(auth));assert.equal(statSync(join(dir,"identity.json")).mode&0o777,0o600);
  assert.equal(statSync(join(dir,"lease.json")).mode&0o777,0o600);
  profile.close();profile=openSessionProfile(dir);assert.equal(profile.id,stable);st={profile};
  let n=trace.length;assert.match(await forward(init,st),/protocolVersion/);assert.equal(st.session,first);assert.equal(trace.length,n+1);assert.equal(trace.at(-1).method,"tools/list");
  await forward(notice,st);assert.equal(trace.length,n+1);assert.match(await forward(status,st),/REACHED/);
  // Separate caller cannot inherit receipts even with an identical credential.
  other=openSessionProfile(otherDir);assert.notEqual(other.id,stable);let second={profile:other};
  await forward(init,second);await forward(notice,second);assert.notEqual(second.session,first);assert.match(await forward(status,second),/REFUSED/);other.close();other=null;
  // Endpoint/key/params mismatch invalidates only lease and preserves identity.
  const cached=profile.load("https://different.invalid",auth,JSON.parse(init).params);assert.equal(cached,null);assert.equal(profile.id,stable);
  await forward(init,st);await forward(notice,st);const newer=st.session;assert.notEqual(newer,first);
  // A known but expired server lease is not reused; no receipt transferred.
  profile.close();profile=openSessionProfile(dir);live.delete(newer);st={profile};await forward(init,st);await forward(notice,st);assert.notEqual(st.session,newer);assert.match(await forward(status,st),/REFUSED/);assert.equal(profile.id,stable);
  // Refresh/rotation keeps identity but rejects prior bearer lease and reads.
  profile.close();profile=openSessionProfile(dir);const old=st.session;auth="test-b";saveToken({access_token:auth});st={profile};await forward(init,st);await forward(notice,st);assert.notEqual(st.session,old);assert.equal(profile.id,stable);assert.match(await forward(status,st),/REFUSED/);
  // A public-looking catalogue without actual phone capability cannot resume.
  profile.close();profile=openSessionProfile(dir);const beforeMarker=st.session;
  phoneMarker=false;st={profile};await forward(init,st);await forward(notice,st);assert.notEqual(st.session,beforeMarker);assert.match(await forward(status,st),/REFUSED/);phoneMarker=true;
  // Changed seat config cannot silently reuse a prior bearer/profile.
  profile.close();profile=openSessionProfile(dir);process.env.APPBOT_SEAT_ID="other-seat";n=trace.length;st={profile};assert.match(await forward(init,st),/unavailable for seat/);assert.equal(trace.length,n);assert.equal(profile.id,stable);delete process.env.APPBOT_SEAT_ID;
  // Disk clear failure clears in-memory SID first, then refuses further calls.
  n=trace.length;let broken={profile:{clear(){throw new Error("disk full");}},profileAttempted:true,session:"old",sessionToken:auth};
  await forward(init,broken);assert.equal(broken.session,null);assert.equal(broken.sessionToken,null);assert.equal(broken.profileBroken,true);assert.match(await forward(status,broken),/storage failed/);assert.equal(trace.length,n);
  // Reestablish fresh lease for revoked-bearer test.
  st={profile};await forward(init,st);await forward(notice,st);
  // Revoked authentication cannot resume a stored session.
  profile.close();profile=openSessionProfile(dir);revoked=true;st={profile};await forward(init,st);assert.ok(!st.session);assert.equal(profile.id,stable);
  profile.close();profile=null;
  const unsafe=join(root,"unsafe");mkdirSync(unsafe,{mode:0o700});chmodSync(unsafe,0o777);assert.throws(()=>openSessionProfile(join(unsafe,"child")),/unsafe profile ancestor/);
  const alias=join(root,"alias");symlinkSync(dir,alias);assert.throws(()=>openSessionProfile(alias));assert.throws(()=>openSessionProfile(join(alias,"child")));
  const bad=join(root,"bad");mkdirSync(bad,{mode:0o700});writeFileSync(join(bad,"identity.json"),"null",{mode:0o600});assert.throws(()=>openSessionProfile(bad),/invalid profile identity/);assert.equal(readFileSync(join(bad,"identity.json"),"utf8"),"null");
  writeFileSync(join(bad,"identity.json")," ".repeat(300000));assert.throws(()=>openSessionProfile(bad),/too large/);
  unlinkSync(join(bad,"identity.json"));const target=join(root,"secret-file");writeFileSync(target,"{} Write nothing",{mode:0o600});linkSync(target,join(bad,"identity.json"));assert.throws(()=>openSessionProfile(bad),/private/);assert.equal(readFileSync(target,"utf8"),"{} Write nothing");
  const swap=join(root,"swap"),moved=join(root,"moved");let p=openSessionProfile(swap);renameSync(swap,moved);mkdirSync(swap,{mode:0o700});writeFileSync(join(swap,"active.lock"),"other",{mode:0o600});
  assert.throws(()=>p.clear(),/directory replaced/);p.close();assert.equal(readFileSync(join(swap,"active.lock"),"utf8"),"other");assert.ok(existsSync(join(moved,"active.lock")));
  console.log("PASS profile adversarial: seat change, disk failure, unverified marker, unsafe ancestors, symlinks, corrupt/oversized/hardlinked identity, dir replacement lock");
  console.log("PASS native stable profile: restart, exact validated lease, caller and endpoint isolation, expiry, rotation/revocation, exclusive use, 0600 files, no bearer export");
}finally{profile?.close();other?.close();rmSync(root,{recursive:true,force:true});}
