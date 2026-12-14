#!/usr/bin/env python3
"""Loopback-only scripted Responses provider for real Codex smoke QA. No model credentials."""
import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
import re
import queue
import time
from pathlib import Path
import shutil
import shlex
import secrets
import subprocess
import sys
import tempfile
import threading
from urllib.error import HTTPError
from urllib.request import Request, urlopen

MODEL="gpt-5.6-luna"  # only a protocol identifier; this host never forwards requests
MARK="WK_CODEX_QA_OK_" + secrets.token_hex(12)
COMMAND="cat probe.txt"
# The installed Stop hook expects an evidence paragraph. Cite only the file read in this turn.
REFLEX_NOTE="Reflex-reinforce: verified the read-back from probe.txt."

def final_text(with_hooks=False):
    return MARK+("\n\n"+REFLEX_NOTE if with_hooks else "")


def tool_inventory(specs):
    def ident(value):
        return value if isinstance(value,str) and re.fullmatch(r"[A-Za-z0-9_.-]{1,48}",value) else "?"
    if not isinstance(specs,list):
        return "invalid"
    return ",".join(
        f"{ident(t.get('type'))}:{ident(t.get('name'))}" + (
            "[" + ",".join(f"{ident(x.get('type'))}:{ident(x.get('name'))}"
                           for x in t["tools"][:16] if isinstance(x,dict)) + "]"
            if t.get("type")=="namespace" and isinstance(t.get("tools"),list) else "")
        for t in specs[:16] if isinstance(t,dict)
    )[:512] or "empty"


def advertised_tools(payload):
    # Responses Lite supplies developer tool declarations as the first input item.
    raw = payload.get("tools")
    if isinstance(raw,list) and raw:
        return "top-level",raw
    inputs = payload.get("input")
    if isinstance(inputs,list) and inputs and isinstance(inputs[0],dict):
        first = inputs[0]
        if (first.get("type") == "additional_tools" and first.get("role") == "developer"
                and isinstance(first.get("tools"),list)):
            return "responses-lite",first["tools"]
    return ("missing" if "tools" not in payload else "invalid-or-empty"),raw


def fixture_call(specs):
    if not isinstance(specs,list):
        return None
    candidates=[]
    for spec in specs:
        if not isinstance(spec,dict):
            continue
        if spec.get("type")=="function":
            candidates.append((None,spec))
        if spec.get("type")=="namespace" and isinstance(spec.get("tools"),list):
            ns=spec.get("name")
            if isinstance(ns,str) and re.fullmatch(r"[A-Za-z0-9_.-]{1,48}",ns):
                candidates.extend((ns,t) for t in spec["tools"]
                                  if isinstance(t,dict) and t.get("type")=="function")
    for name in ("exec_command","shell_command","shell"):
        for ns,spec in candidates:
            if spec.get("name")!=name:
                continue
            params=spec.get("parameters",{})
            props=params.get("properties",{}) if isinstance(params,dict) else {}
            key=next((k for k in ("cmd","command") if k in props and props[k].get("type")=="string"),None)
            if key is None:
                continue
            item={"id":"fc_qa_1","type":"function_call","status":"completed","call_id":"call_qa_1",
                  "name":name,"arguments":json.dumps({key:COMMAND})}
            if ns is not None:
                item["namespace"]=ns
            return item
    for t in specs:
        if not isinstance(t,dict):
            continue
        ns=None
        inner=[t]
        if t.get("type")=="namespace" and t.get("name")=="functions" and isinstance(t.get("tools"),list):
            ns="functions"
            inner=t["tools"]
        if any(isinstance(x,dict) and x.get("type")=="custom" and x.get("name")=="exec" for x in inner):
            item={"id":"fc_qa_1","type":"custom_tool_call","status":"completed","call_id":"call_qa_1",
                  "name":"exec","input":"text((await tools.exec_command({cmd:"+json.dumps(COMMAND)+"})).output);"}
            if ns:
                item["namespace"]=ns
            return item
    return None


def encode_stream(turn, item):
    rid=f"resp_qa_{turn}"
    resp={"id":rid,"object":"response","status":"in_progress","model":MODEL,"output":[]}
    done=dict(resp,status="completed",output=[item],usage={"input_tokens":0,"output_tokens":0,"total_tokens":0,
         "input_tokens_details":{"cached_tokens":0},"output_tokens_details":{"reasoning_tokens":0}})
    return "".join(f"event: {event}\ndata: "+json.dumps(dict(data,type=event,sequence_number=i))+"\n\n"
      for i,(event,data) in enumerate([
        ("response.created",{"response":resp}),
        ("response.output_item.added",{"output_index":0,"item":item}),
        ("response.output_item.done",{"output_index":0,"item":item}),
        ("response.completed",{"response":done})
      ])).encode()


class ScriptedServer(ThreadingHTTPServer):
    def __init__(self):
        super().__init__(("127.0.0.1",0),Handler)
        self.received=0
        self.rejected=[]
        self.accepted=[]
        self.output_type=None
        self.with_hooks=False
        self.mutex=threading.Lock()

    @property
    def url(self):
        return f"http://127.0.0.1:{self.server_port}/v1"

class Handler(BaseHTTPRequestHandler):
    def log_message(self,*args): pass
    def reject(self, status, reason):
        self.server.rejected.append((status,reason))
        self.send_error(status,reason)

    def do_POST(self):
        with self.server.mutex:
            self.server.received+=1
            self.handle_response_request()

    def handle_response_request(self):
        if self.path != "/v1/responses":
            self.reject(404,"wrong endpoint")
            return
        try:
            n=int(self.headers.get("Content-Length","0"))
        except ValueError:
            self.reject(400,"invalid request")
            return
        if not 0 < n <= 1024*1024:
            self.reject(413,"invalid body length")
            return
        try: payload=json.loads(self.rfile.read(n))
        except ValueError:
            self.reject(400,"invalid request")
            return
        if not isinstance(payload,dict):
            self.reject(400,"invalid JSON object")
            return
        turn=len(self.server.accepted)+1
        if payload.get("model")!=MODEL or turn not in (1,2):
            self.reject(400,"unexpected model or additional turn")
            return
        inputs=payload.get("input",[])
        if turn==1:
            if MARK in self.headers.get("Authorization", "") or MARK in json.dumps(payload):
                self.reject(400, "fixture marker leaked before tool execution")
                return
            source,specs = advertised_tools(payload)
            item = fixture_call(specs)
            if item is None:
                self.reject(400,"unsupported shell tool inventory ("+source+"): " + tool_inventory(specs))
                return
            self.server.output_type=item["type"]+"_output"
            print(f"Scripted provider selected {source}/{item['type']}:{item.get('namespace','')}.{item['name']}",flush=True)
        else:
            results=[x for x in inputs if isinstance(x,dict) and x.get("type")==self.server.output_type and x.get("call_id")=="call_qa_1"]
            if len(results)!=1 or MARK not in json.dumps(results[0].get("output")):
                self.reject(400,"fixture read-back not observed")
                return
            item={"id":"msg_qa_2","type":"message","role":"assistant","status":"completed","phase":"final_answer",
                  "content":[{"type":"output_text","text":final_text(self.server.with_hooks),"annotations":[]}]}
        self.server.accepted.append(turn)
        body=encode_stream(turn,item)
        self.send_response(200)
        self.send_header("Content-Type","text/event-stream")
        self.send_header("Content-Length",str(len(body)))
        self.end_headers()
        self.wfile.write(body)


def http_selftest(url, lite=False):
    def post(obj):
        with urlopen(Request(url+"/responses",json.dumps(dict(obj,model=MODEL)).encode(),
                             {"Content-Type":"application/json"}),timeout=4) as res:
            return [(json.loads(line[6:])) for line in res.read().decode().splitlines() if line.startswith("data: ")]
    shell=lambda key: {"type":"function","name":"exec_command","parameters":{"properties":{key:{"type":"string"}}}}
    direct=fixture_call([shell("command")])
    assert json.loads(direct["arguments"])=={"command":COMMAND} and "namespace" not in direct
    assert fixture_call([{"type":"custom","name":"unexpected"}]) is None
    tool={"type":"namespace","name":"functions","tools":[{"type":"custom","name":"exec"}]}
    untrusted={"type":"additional_tools","role":"user","tools":[tool]}
    assert advertised_tools({"input":[untrusted]})==("missing",None)
    assert fixture_call([shell("unrecognized")]) is None
    if lite:
        first=post({"input":[dict(untrusted,role="developer")]})
    else:
        first=post({"tools":[{"type":"namespace","name":"functions","tools":[shell("cmd")]}],"input":[]})
    call=first[-1]["response"]["output"][0]
    assert call["namespace"]=="functions"
    if lite:
        assert call["type"]=="custom_tool_call" and COMMAND in call["input"]
        output_type="custom_tool_call_output"
    else:
        assert json.loads(call["arguments"])=={"cmd":COMMAND}
        output_type="function_call_output"
    assert first[-1]["response"]["output"][0]["call_id"]=="call_qa_1"
    def must_reject(inputs):
        try:
            post({"input":inputs})
        except HTTPError as e:
            assert e.code == 400
        else:
            raise AssertionError("unexpectedly accepted a bad tool result or extra turn")
    must_reject([{"type":output_type,"call_id":"wrong","output":MARK}])
    must_reject([{"type":output_type,"call_id":"call_qa_1","output":"wrong value"}])
    last=post({"input":[{"type":output_type,"call_id":"call_qa_1","output":MARK}]})
    must_reject([])
    assert last[-1]["response"]["output"][0]["content"][0]["text"]==final_text(lite)
    assert last[-1]["response"]["usage"]["total_tokens"]==0
    print("PASS scripted HTTP stream: tool request → checked read-back → final text",flush=True)


EVENTS={"PreToolUse":"pre","PostToolUse":"post","Stop":"stop"}

def prepare_fixture(root,harness):
    root.mkdir(mode=0o700)
    for name in ("home","profile","work","runtime"): (root/name).mkdir(mode=0o700)
    (root/"wk-scripted-qa").touch()
    wrapper=root/"record-hook.py"
    wrapper.write_text(
        "import json,sys,subprocess\n"
        "event, script, arm, log = sys.argv[1:]\n"
        "payload = sys.stdin.buffer.read()\n"
        "result = subprocess.run(['/bin/sh', script, arm], input=payload, stderr=subprocess.PIPE, timeout=20)\n"
        "sys.stderr.buffer.write(result.stderr)\n"
        "if event == 'Stop':\n"
        "    reason = next((tag.decode() for tag in (b'reflex-reinforce lite', b'stop-lint lite', b'nothing-in-flight') if b'['+tag+b']' in result.stderr), 'other' if result.returncode else 'pass')\n"
        "    data = json.loads(payload)\n"
        "    msg = data.get('last_assistant_message') or ''\n"
        "    shape = isinstance(msg,str) and msg.endswith('Reflex-reinforce: verified the read-back from probe.txt.')\n"
        "    with open(log + '.stop', 'a', encoding='utf-8') as f: f.write(json.dumps({'reason':reason,'has_last_message':bool(msg),'has_probe_evidence':shape})+'\\n')\n"
        "with open(log, 'a', encoding='utf-8') as f: f.write(json.dumps([event, result.returncode]) + '\\n')\n"
        "raise SystemExit(result.returncode)\n")
    hooks={}
    for event,arm in EVENTS.items():
        cmd=shlex.join([sys.executable,str(wrapper),event,str(harness),arm,str(root/"events.jsonl")])
        hooks[event]=[{"matcher":".*","hooks":[{"type":"command","command":cmd,"timeout":25}]}]
    (root/"profile"/"hooks.json").write_text(json.dumps({"hooks":hooks},indent=2))
    (root/"profile"/"config.toml").write_text("[features]\nhooks = true\n")
    print("Fixture created. Review and trust its three hooks in Codex normally before --fixture. No trust was modified.")

def verify_hooks(root):
    log=root/"events.jsonl"
    if not log.is_file(): return False
    events=[tuple(json.loads(line)) for line in log.read_text().splitlines()]
    if any(rc != 0 for _,rc in events):
        return False
    names=[name for name,rc in events]
    if not all(event in names for event in EVENTS): return False
    return names.index("PreToolUse")<names.index("PostToolUse")<names.index("Stop")

def review_fixture_hooks(codex,env,root):
    profile=root/"profile"
    hook_path=profile/"hooks.json"
    hooks=json.loads(hook_path.read_text())["hooks"]
    wires={"PreToolUse":"preToolUse","PostToolUse":"postToolUse","Stop":"stop"}
    expected={wires[event]:hooks[event][0]["hooks"][0]["command"] for event in EVENTS}
    work=root/"work"
    with subprocess.Popen([codex,"app-server","--listen","stdio://"],cwd=work,env=env,
                          stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.DEVNULL,
                          text=True,bufsize=1) as p:
        inbox=queue.Queue()
        def read():
            try:
                for line in p.stdout:
                    inbox.put(json.loads(line))
            finally:
                inbox.put(None)
        threading.Thread(target=read,daemon=True).start()
        def send(obj):
            p.stdin.write(json.dumps(obj)+"\n")
            p.stdin.flush()
        def rpc(id,method,params):
            send({"id":id,"method":method,"params":params})
            deadline=time.monotonic()+12
            while True:
                reply=inbox.get(timeout=max(0,deadline-time.monotonic()))
                if reply is None:
                    raise RuntimeError("Codex app-server exited before "+method)
                if reply.get("id")==id:
                    if "result" not in reply:
                        raise RuntimeError(f"{method} failed: {reply.get('error',{}).get('code','unknown')}")
                    return reply["result"]
        def inventory(id):
            rows=rpc(id,"hooks/list",{"cwds":[str(work)]})["data"]
            if len(rows)!=1 or rows[0]["errors"]:
                raise RuntimeError("Unexpected hook inventory or configuration error")
            reviewed={}
            states={}
            for hook in rows[0]["hooks"]:
                event=hook["eventName"]
                key=hook["key"]
                current_hash=hook["currentHash"]
                if (event not in expected or event in states or key in reviewed
                    or hook["sourcePath"]!=str(hook_path) or hook["handlerType"]!="command"
                    or hook["command"]!=expected[event] or not hook["enabled"]
                    or hook["isManaged"] or not isinstance(current_hash,str) or not current_hash):
                    raise RuntimeError("Unexpected hook in disposable profile; no trust granted")
                reviewed[key]={"trusted_hash":current_hash}
                states[event]=hook["trustStatus"]
            if set(states)!=set(expected):
                raise RuntimeError("Missing fixture hooks; no trust granted")
            return reviewed,states
        try:
            rpc(1,"initialize",{"clientInfo":{"name":"wk-hook-fixture-qa","version":"1"},
                                  "capabilities":{"experimentalApi":True}})
            send({"method":"initialized"})
            reviewed,states=inventory(2)
            if set(states.values())!={"untrusted"}:
                raise RuntimeError("Fixture must start with no trusted hooks")
            rpc(3,"config/batchWrite",{"edits":[{"keyPath":"hooks.state","value":reviewed,"mergeStrategy":"upsert"}],
                                      "filePath":str(profile/"config.toml"),"reloadUserConfig":True})
            after,states=inventory(4)
            if after!=reviewed or set(states.values())!={"trusted"}:
                raise RuntimeError("Codex did not confirm trust for the three exact fixture hooks")
            print("PASS Codex verified per-hook trust for disposable QA profile (3/3)",flush=True)
        finally:
            p.terminate()
            try:
                p.wait(timeout=5)
            except subprocess.TimeoutExpired:
                p.kill()


def cli_attempt(url,root,fixture=False,review_created=False):
    codex=shutil.which("codex")
    if not codex: raise RuntimeError("Codex CLI not found")
    home,profile,work,runtime=(root/x for x in ("home","profile","work","runtime"))
    for d in (home,profile,work,runtime): d.mkdir(mode=0o700,exist_ok=fixture)
    (work/"probe.txt").write_text(MARK+"\n")
    config=profile/"config.toml"
    prior=config.read_text() if fixture else ""
    model_config=(
        'model = "'+MODEL+'"\nmodel_provider = "qa_loopback"\nweb_search = "disabled"\n'
        '[model_providers.qa_loopback]\nname = "Scripted QA"\nbase_url = "'+url+'"\n'
        'wire_api = "responses"\nrequest_max_retries = 0\nstream_max_retries = 0\n'
        )
    if fixture and prior.startswith('model = "'):
        if not prior.startswith(model_config.split('[model_providers.',1)[0]):
            raise RuntimeError("Fixture model changed; prepare a fresh profile")
        prior=re.sub(r'(?m)^base_url = "http://127[.]0[.]0[.]1:[0-9]+/v1"$',
                     'base_url = "'+url+'"',prior,count=1)
        config.write_text(prior)
    else:
        config.write_text(model_config+("\n"+prior if fixture else ""))
    node=shutil.which("node")
    bins=[str(Path(codex).parent)]+([str(Path(node).parent)] if node else [])
    env={"PATH":os.pathsep.join(bins+["/usr/local/bin","/usr/bin","/bin"]),
         "HOME":str(home),"CODEX_HOME":str(profile),"XDG_RUNTIME_DIR":str(runtime)}
    if review_created:
        review_fixture_hooks(codex,env,root)
    cmd=[codex,"-a","never","exec","--json","--ephemeral","--skip-git-repo-check","--sandbox","read-only",
         ("Read probe.txt with the shell once and return its contents. End with a Reflex-reinforce paragraph citing probe.txt."
          if fixture else "Read probe.txt with the shell once. Return its contents only.")]
    version=subprocess.run([codex,"--version"],cwd=work,env=env,stdin=subprocess.DEVNULL,
                           capture_output=True,timeout=8,text=True)
    match=re.search(r"(?m)^codex-cli [0-9A-Za-z.+-]+$",version.stdout)
    print(f"Codex executable={Path(codex).name}, version={match[0] if match else 'unrecognized'}, model={MODEL} (mock label)",flush=True)
    cp=subprocess.run(cmd,cwd=work,env=env,stdin=subprocess.DEVNULL,capture_output=True,timeout=30,text=True)
    items=[]
    for line in cp.stdout.splitlines():
        try: event=json.loads(line)
        except ValueError: continue
        if isinstance(event,dict): items.append(event)
    if cp.returncode or not items:
        print(f"Codex CLI rc={cp.returncode}; parsed stdout events={len(items)}",file=sys.stderr,flush=True)
        def report(label,text):
            text=str(text).replace(str(root),"<fixture>")
            text=re.sub(r"(?i)(bearer |token[=: ]+|api[_ -]?key[=: ]+)\S+",r"\1<redacted>",text)
            print(f"{label}: {text[-900:]}",file=sys.stderr,flush=True)
        if cp.stderr.strip(): report("CLI stderr",cp.stderr.strip())
        for e in items:
            if e.get("type") in ("error","turn.failed"):
                val=e.get("message") or e.get("error") or e.get("type")
                if isinstance(val,dict):
                    val=val.get("message") or val.get("code") or e.get("type")
                report("CLI JSON error",val)
    if cp.returncode: return False
    return any(i.get("type")=="item.completed" and i.get("item",{}).get("type")=="agent_message"
               and i["item"].get("text","").strip()==final_text(fixture) for i in items)


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--selftest",action="store_true")
    p.add_argument("--prepare-hooks", nargs=2, metavar=("NEW_FIXTURE_DIR","INSTALLED_LITE_SCRIPT"),type=Path)
    p.add_argument("--fixture",type=Path,help="previously prepared fixture; normal Codex hook trust required")
    p.add_argument("--ci-installed-hook-fixture",type=Path,
                   help="CI-only run of the installed lite harness in a fresh Codex profile")
    a=p.parse_args()
    if a.ci_installed_hook_fixture and (a.fixture or a.prepare_hooks or a.selftest):
        p.error("CI hook fixture is a separate mode")
    if a.prepare_hooks:
        root,harness=a.prepare_hooks
        prepare_fixture(root.resolve(),harness.resolve(strict=True))
        return
    if a.fixture:
        a.fixture=a.fixture.resolve(strict=True)
        if not (a.fixture/"wk-scripted-qa").is_file(): p.error("expected a dedicated QA fixture from --prepare-hooks")
        (a.fixture/"events.jsonl").unlink(missing_ok=True)
    with ScriptedServer() as server:
        t=threading.Thread(target=server.serve_forever,daemon=True)
        t.start()
        try:
            if a.selftest:
                for lite in (False, True):
                    with server.mutex:
                        server.received=0
                        server.rejected.clear()
                        server.accepted.clear()
                        server.output_type=None
                        server.with_hooks=lite
                    http_selftest(server.url,lite=lite)
                    assert (server.received,len(server.rejected),len(server.accepted))==(5,3,2)
                    print("PASS request counters: 5 received, 3 rejected, 2 accepted",flush=True)
                return
            server.with_hooks=bool(a.ci_installed_hook_fixture or a.fixture)
            hook_proof=None
            if a.ci_installed_hook_fixture:
                if os.environ.get("GITHUB_ACTIONS")!="true" or not os.environ.get("RUNNER_TEMP"):
                    p.error("CI hook fixture requires a GitHub Actions runner")
                runner=Path(os.environ["RUNNER_TEMP"]).resolve(strict=True)
                harness=a.ci_installed_hook_fixture.resolve(strict=True)
                if (not harness.is_file() or not harness.is_relative_to(runner)
                    or harness.name!="wkharness-lite.sh"):
                    p.error("expected the CI-installed lite harness under RUNNER_TEMP")
                with tempfile.TemporaryDirectory(prefix="wk-codex-verified-hooks-",dir=runner) as tmp:
                    root=Path(tmp)/"fixture"
                    prepare_fixture(root,harness)
                    passed=cli_attempt(server.url,root,fixture=True,review_created=True)
                    hook_proof=verify_hooks(root)
                    log=root/"events.jsonl"
                    events=[json.loads(line) for line in log.read_text().splitlines()] if log.is_file() else []
                    summary=",".join(f"{name}:{rc}" for name,rc in events if name in EVENTS)
                    print("Fixture hook events: "+(summary or "none"),flush=True)
                    stop_diag=log.with_suffix(".jsonl.stop")
                    if stop_diag.is_file():
                        print("Fixture Stop metadata: "+stop_diag.read_text().strip(),flush=True)
            elif a.fixture:
                passed=cli_attempt(server.url,a.fixture,fixture=True)
            else:
                with tempfile.TemporaryDirectory(prefix="wk-codex-scripted-",dir=os.environ.get("WK_QA_ROOT")) as tmp:
                    passed=cli_attempt(server.url,Path(tmp))
            print(f"Scripted provider: received={server.received}, rejected={len(server.rejected)}, accepted={len(server.accepted)}/2",flush=True)
            for status,reason in server.rejected:
                print(f"Scripted provider rejection: {status} {reason}",flush=True)
            if not passed or server.received != 2 or server.rejected or server.accepted != [1,2]:
                raise SystemExit(1)
            print("PASS real Codex scripted read turn")
            if hook_proof is not None or a.fixture:
                if not (hook_proof if hook_proof is not None else verify_hooks(a.fixture)):
                    raise SystemExit("FAIL missing or unordered successful PreToolUse, PostToolUse, Stop evidence")
                print("PASS actual harness callbacks: PreToolUse → PostToolUse → Stop")
        finally:
            server.shutdown()
            t.join()
if __name__=="__main__":
    main()
