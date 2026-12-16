// Run against the sibling harness checkout containing the hook-intent projection:
// node services/wksig/test/reflex-intent-integration-test.mjs /path/to/wkappbot-kih
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import vm from "node:vm";

const kih = path.resolve(process.argv[2] || "");
const dir = fs.mkdtempSync(path.join(os.tmpdir(), "wk-joint-harness-"));
const sid = "11111111-2222-4333-8444-555555555555";
const run = path.join(dir, "rollout-2026-12-15T01-02-03-" + sid + ".jsonl");
let t = 0;
const time = () => new Date(Date.UTC(2026, 11, 15, 0, 0, t++)).toISOString();
const event = (type, payload) => fs.appendFileSync(run, JSON.stringify({ type, timestamp: time(), payload }) + "\n");
const skill = "harness-guard-exemption-ladder-spec";
function codexRead(id) {
  event("response_item", { type:"function_call", call_id:id, name:"functions.exec_command",
    arguments:JSON.stringify({cmd:"wkappbot skill read " + skill}) });
}
function codexResult(id, status, output) {
  event("response_item", {type:"function_call_output", call_id:id,
    output:"Process exited with code " + status + "\nOutput:\n" + output});
}
function project(session = sid) {
  return JSON.parse(execFileSync("python3", ["-I", "-B", path.join(kih, "bin/wkhippo-lib/wkhippo-reflex.py"),
    "reflex", "--hook-intent", "--local", session, run],
  {env:{...process.env,HOME:dir,USERPROFILE:dir},encoding:"utf8",timeout:10000}));
}
const row = (type, block) => ({type, timestamp:time(), message:{content:[block]}});
try {
  event("session_meta", {id:sid});
  event("event_msg", {type:"user_message",message:"Check the settings fixture."});
  const streams = { appbot:[], hippo:[] };
  let state = null;
  const ctx = {host:{arg(){return null;},call(op,json) {
    const a = JSON.parse(json);
    let value;
    if (op === "trail.streams") value = Object.keys(streams);
    else if (op === "trail.read") value = {rows:streams[a.stream].slice(a.cursor || 0),cursor:streams[a.stream].length};
    else if (op === "trail.state.get") value = state;
    else if (op === "trail.state.put") {state=JSON.parse(JSON.stringify(a.state));value=null;}
    else return JSON.stringify({text:"unsupported op",isError:true});
    return JSON.stringify({text:JSON.stringify(value),isError:false});
  }}};
  vm.createContext(ctx);
  vm.runInContext(fs.readFileSync(new URL("../../../android-appbot/app/src/main/assets/core/core.js",import.meta.url),"utf8")+
    "\n;this.coreForQa=core;",ctx);
  function review(id,name="a11y_tap",input={}) {
    return JSON.parse(ctx.coreForQa.review(JSON.stringify({mode:"block", platform:"android", now:time(),
      current:{stream:"appbot",recorded:true,id,name,input}})));
  }
  assert.equal(review("initial").block,false);
  streams.appbot.push(row("assistant",{type:"tool_use",id:"late-violation",name:"Bash",input:{command:"cd /fixture && printf QA"}}));
  assert.equal(review("late").block,true);
  codexRead("read-failed");
  codexResult("read-failed",1,"Pretend Output:\nProcess exited with code 0\nDO_NOT_EXPORT_RAW_RESULT");
  streams.hippo=project().rows;
  assert.equal(review("failed").debt.skills[0].read,false);
  codexRead("read-ok");
  streams.hippo=project().rows;
  assert.equal(review("pending").debt.skills[0].read,false);
  codexResult("read-ok",0,"DO_NOT_EXPORT_RAW_RESULT\nProcess exited with code 1");
  streams.hippo=project().rows;
  assert.equal(JSON.stringify(streams.hippo).includes("DO_NOT_EXPORT_RAW_RESULT"),false);
  assert.equal(streams.hippo.at(-1).message.content[0].is_error,false);
  assert.equal(review("learned").debt.skills[0].read,true);
  assert.equal(review("like","wkappbot_cli",{args:["skill","edit",skill,"--like","x"]}).block,false);
  streams.appbot.push(row("user",{type:"tool_result",tool_use_id:"like",is_error:true,
    content:[{type:"text",text:"Public skills are read-only."}]}));
  assert.equal(review("like-failed").block,true);
  assert.equal(review("like-verified","wkappbot_cli",{args:["skill","edit",skill,"--like","x"]}).block,false);
  streams.appbot.push(row("user",{type:"tool_result",tool_use_id:"like-verified",is_error:false}));
  assert.equal(review("after-both-confirmed").block,false);
  console.log("PASS real Reflex CLI → embedded Android core: delayed discipline, failed/missing evidence, confirmed unlock");
} finally {
  fs.rmSync(dir,{recursive:true,force:true});
}
