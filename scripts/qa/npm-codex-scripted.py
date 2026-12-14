#!/usr/bin/env python3
"""Loopback-only scripted Responses provider for real Codex smoke QA. No model credentials."""
import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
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

MODEL="gpt-6-astra"  # only a protocol identifier; this host never forwards requests
MARK="WK_CODEX_QA_OK_" + secrets.token_hex(12)
COMMAND="cat probe.txt"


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
        self.accepted=[]
        self.mutex=threading.Lock()

    @property
    def url(self):
        return f"http://127.0.0.1:{self.server_port}/v1"

class Handler(BaseHTTPRequestHandler):
    def log_message(self,*args): pass
    def do_POST(self):
        if self.path != "/v1/responses":
            self.send_error(404)
            return
        try:
            n=int(self.headers.get("Content-Length","0"))
        except ValueError:
            self.send_error(400)
            return
        if not 0 < n <= 1024*1024:
            self.send_error(413)
            return
        try: payload=json.loads(self.rfile.read(n))
        except ValueError:
            self.send_error(400)
            return
        with self.server.mutex:
            turn=len(self.server.accepted)+1
            if payload.get("model")!=MODEL or turn not in (1,2):
                self.send_error(400,"unexpected model or additional turn")
                return
            inputs=payload.get("input",[])
            if turn==1:
                if MARK in self.headers.get("Authorization", "") or MARK in json.dumps(payload):
                    self.send_error(400, "fixture marker leaked before tool execution")
                    return
                names={x.get("name") for x in payload.get("tools",[]) if x.get("type")=="function"}
                shell=next((n for n in ("exec_command","shell_command","shell") if n in names),None)
                if shell is None:
                    self.send_error(400,"CLI did not advertise its shell function")
                    return
                item={"id":"fc_qa_1","type":"function_call","status":"completed","call_id":"call_qa_1",
                      "name":shell,"arguments":json.dumps({"command":COMMAND,"max_output_tokens":128})}
            else:
                results=[x for x in inputs if x.get("type")=="function_call_output" and x.get("call_id")=="call_qa_1"]
                if len(results)!=1 or MARK not in json.dumps(results[0].get("output")):
                    self.send_error(400,"fixture read-back not observed")
                    return
                item={"id":"msg_qa_2","type":"message","role":"assistant","status":"completed",
                      "content":[{"type":"output_text","text":MARK,"annotations":[]}]}
            self.server.accepted.append(turn)
            body=encode_stream(turn,item)
        self.send_response(200)
        self.send_header("Content-Type","text/event-stream")
        self.send_header("Content-Length",str(len(body)))
        self.end_headers()
        self.wfile.write(body)


def http_selftest(url):
    def post(obj):
        with urlopen(Request(url+"/responses",json.dumps(dict(obj,model=MODEL)).encode(),
                             {"Content-Type":"application/json"}),timeout=4) as res:
            return [(json.loads(line[6:])) for line in res.read().decode().splitlines() if line.startswith("data: ")]
    first=post({"tools":[{"type":"function","name":"exec_command"}],"input":[]})
    assert first[-1]["response"]["output"][0]["call_id"]=="call_qa_1"
    def must_reject(inputs):
        try:
            post({"input":inputs})
        except HTTPError as e:
            assert e.code == 400
        else:
            raise AssertionError("unexpectedly accepted a bad tool result or extra turn")
    must_reject([{"type":"function_call_output","call_id":"wrong","output":MARK}])
    must_reject([{"type":"function_call_output","call_id":"call_qa_1","output":"wrong value"}])
    last=post({"input":[{"type":"function_call_output","call_id":"call_qa_1","output":MARK}]})
    must_reject([])
    assert last[-1]["response"]["output"][0]["content"][0]["text"]==MARK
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
        "result = subprocess.run(['/bin/sh', script, arm], input=sys.stdin.buffer.read(), timeout=20)\n"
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
    names=[name for name,rc in events if rc==0]
    if not all(event in names for event in EVENTS): return False
    return names.index("PreToolUse")<names.index("PostToolUse")<names.index("Stop")

def cli_attempt(url,root,fixture=False):
    codex=shutil.which("codex")
    if not codex: raise RuntimeError("Codex CLI not found")
    home,profile,work,runtime=(root/x for x in ("home","profile","work","runtime"))
    for d in (home,profile,work,runtime): d.mkdir(mode=0o700,exist_ok=fixture)
    (work/"probe.txt").write_text(MARK+"\n")
    (profile/"config.toml").write_text(
        'model = "'+MODEL+'"\nmodel_provider = "qa_loopback"\nweb_search = "disabled"\n'
        '[model_providers.qa_loopback]\nname = "Scripted QA"\nbase_url = "'+url+'"\n'
        'wire_api = "responses"\nrequest_max_retries = 0\nstream_max_retries = 0\n'
        + ('\n[features]\nhooks = true\n' if fixture else ''))
    node=shutil.which("node")
    bins=[str(Path(codex).parent)]+([str(Path(node).parent)] if node else [])
    env={"PATH":os.pathsep.join(bins+["/usr/local/bin","/usr/bin","/bin"]),
         "HOME":str(home),"CODEX_HOME":str(profile),"XDG_RUNTIME_DIR":str(runtime)}
    cmd=[codex,"-a","never","exec","--json","--ephemeral","--skip-git-repo-check","--sandbox","read-only",
         "Read probe.txt with the shell once. Return its contents only."]
    cp=subprocess.run(cmd,cwd=work,env=env,stdin=subprocess.DEVNULL,capture_output=True,timeout=30,text=True)
    if cp.returncode: print((cp.stderr or cp.stdout)[-1700:],file=sys.stderr,flush=True)
    if cp.returncode: return False
    items=[json.loads(line) for line in cp.stdout.splitlines() if line.startswith("{")]
    return any(i.get("type")=="item.completed" and i.get("item",{}).get("type")=="agent_message"
               and i["item"].get("text","").strip()==MARK for i in items)


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--selftest",action="store_true")
    p.add_argument("--prepare-hooks", nargs=2, metavar=("NEW_FIXTURE_DIR","INSTALLED_LITE_SCRIPT"),type=Path)
    p.add_argument("--fixture",type=Path,help="previously prepared fixture; normal Codex hook trust required")
    a=p.parse_args()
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
                http_selftest(server.url)
                return
            if a.fixture:
                passed=cli_attempt(server.url,a.fixture,fixture=True)
            else:
                with tempfile.TemporaryDirectory(prefix="wk-codex-scripted-",dir=os.environ.get("WK_QA_ROOT")) as tmp:
                    passed=cli_attempt(server.url,Path(tmp))
            print(f"Scripted provider requests accepted: {len(server.accepted)}/2",flush=True)
            if not passed or server.accepted != [1,2]:
                raise SystemExit(1)
            print("PASS real Codex scripted read turn")
            if a.fixture:
                if not verify_hooks(a.fixture):
                    raise SystemExit("FAIL missing or unordered successful PreToolUse, PostToolUse, Stop evidence")
                print("PASS actual harness callbacks: PreToolUse → PostToolUse → Stop")
        finally:
            server.shutdown()
            t.join()
if __name__=="__main__":
    main()
