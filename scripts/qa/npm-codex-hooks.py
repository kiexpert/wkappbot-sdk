#!/usr/bin/env python3
"""Isolated wkappbot-code install + real Codex hook discovery (Linux/macOS, zero model calls)."""
import argparse
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import threading
import time
import queue

EVENTS = {"PreToolUse": ("pre", "preToolUse", 30),
          "PostToolUse": ("post", "postToolUse", 10),
          "Stop": ("stop", "stop", 10)}


def run(args, env, cwd, *, data=None, timeout=90):
    sub = subprocess.run(args, env=env, cwd=cwd, input=data, stdin=subprocess.DEVNULL if data is None else None,
                         stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=timeout)
    if sub.returncode:
        raise RuntimeError(f"{Path(args[0]).name} exited {sub.returncode}: " +
                           sub.stdout.decode(errors="replace")[-1800:])
    return sub.stdout.decode(errors="replace")


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def discover(codex, env, work):
    with subprocess.Popen([codex, "app-server", "--listen", "stdio://"],
                          cwd=work, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                          stderr=subprocess.DEVNULL, text=True, bufsize=1) as p:
        inbox = queue.Queue()
        def read():
            try:
                for line in p.stdout:
                    inbox.put(json.loads(line))
            finally:
                inbox.put(None)
        threading.Thread(target=read, daemon=True).start()
        def send(obj):
            p.stdin.write(json.dumps(obj) + "\n")
            p.stdin.flush()
        def get(request_id):
            deadline = time.monotonic() + 15
            while True:
                event = inbox.get(timeout=max(0, deadline-time.monotonic()))
                require(event is not None, "Codex app-server exited before replying")
                if event.get("id") == request_id:
                    require("result" in event, f"Codex request {request_id} failed: {event.get('error')}")
                    return event["result"]
        try:
            send({"id":1,"method":"initialize","params":{"clientInfo":{"name":"wk-npm-codex-qa","version":"1"},
                  "capabilities":{"experimentalApi":True}}})
            get(1)
            send({"method":"initialized"})
            send({"id":2,"method":"hooks/list","params":{"cwds":[str(work)]}})
            rows = get(2)["data"]
            require(len(rows) == 1 and not rows[0]["errors"], "Codex reported hook configuration errors")
            return rows[0]["hooks"]
        finally:
            p.terminate()
            try:
                p.wait(timeout=5)
            except subprocess.TimeoutExpired:
                p.kill()


def check_existing_install(home, codex):
    """Assert this QA leg's actual install is visible to the actual Codex binary."""
    home = home.resolve(strict=True)
    profile = home / ".codex"
    hooks = profile / "hooks.json"
    harness = home / ".wk-harness/tools/wkharness-lite.sh"
    require(harness.is_file() and hooks.is_file(), "actual QA install missing its harness or hooks.json")
    node = shutil.which("node")
    bins = [str(Path(codex).parent)] + ([str(Path(node).parent)] if node else [])
    with tempfile.TemporaryDirectory(prefix="wk-codex-discovery-", dir=os.environ.get("WK_QA_ROOT")) as temp:
        env = {"HOME": str(home), "CODEX_HOME": str(profile), "XDG_RUNTIME_DIR": temp,
               "PATH": os.pathsep.join(bins + ["/usr/local/bin", "/usr/bin", "/bin"])}
        rows = discover(codex, env, Path(temp))
    for event, (arm, wire, _) in EVENTS.items():
        command = f'sh "{harness}" {arm}'
        found = [row for row in rows if row["eventName"] == wire and row.get("command") == command
                 and row.get("enabled") is True and row.get("sourcePath") == str(hooks)]
        require(len(found) == 1, f"actual QA install: missing or duplicate enabled {event} hook")
        print(f"PASS installed {event} discovered (trust: {found[0].get('trustStatus', 'unknown')})", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("tarball", type=Path, nargs="?", help="exact npm pack artifact")
    parser.add_argument("--version", help="expected wkappbot-code version")
    parser.add_argument("--installed-home", type=Path, help="existing isolated QA home; report hook discovery without invoking hooks")
    args = parser.parse_args()
    require(os.name == "posix", "This QA currently covers POSIX lite hooks, not Windows")
    npm, codex = map(shutil.which, ("npm", "codex"))
    require(codex, "Codex CLI must be on PATH")
    if args.installed_home:
        if args.tarball or args.version:
            parser.error("--installed-home is separate from tarball QA")
        check_existing_install(args.installed_home, codex)
        return
    if args.tarball is None or args.version is None:
        parser.error("tarball and --version are required unless using --installed-home")
    package = args.tarball.resolve(strict=True)
    require(npm, "npm must be on PATH")
    with tempfile.TemporaryDirectory(prefix="wk-npm-codex-", dir=os.environ.get("WK_QA_ROOT")) as tmp:
        root=Path(tmp).resolve()
        home, work, prefix, runtime, xdg = (root / x for x in ("home","work","prefix","runtime","xdg"))
        for d in (home,work,prefix,runtime,xdg): d.mkdir(mode=0o700)
        cfg=home / ".codex"
        cfg.mkdir(mode=0o700)
        env={"PATH":os.pathsep.join((str(prefix/"bin"),str(Path(npm).parent),str(Path(codex).parent),"/usr/bin","/bin")),
             "HOME":str(home),"CODEX_HOME":str(cfg),"XDG_RUNTIME_DIR":str(runtime),
             "XDG_CONFIG_HOME":str(xdg/"config"),"XDG_DATA_HOME":str(xdg/"data"),"XDG_STATE_HOME":str(xdg/"state"),
             "XDG_CACHE_HOME":str(xdg/"cache"),"GIT_CONFIG_NOSYSTEM":"1","GIT_CONFIG_GLOBAL":str(root/"gitconfig"),
             "NPM_CONFIG_USERCONFIG":os.devnull,"NPM_CONFIG_GLOBALCONFIG":str(root/"npm-global"),
             "NPM_CONFIG_CACHE":str(root/"npm-cache"),"WKAPPBOT_CODE_NO_UPDATE_CHECK":"1"}
        run([npm,"install","--global","--prefix",str(prefix),"--offline","--omit=optional","--no-audit","--no-fund",str(package)],env,work)
        wk=str(prefix/"bin/wkcode")
        require(run([wk,"--version"],env,work).split()[1]==args.version,"wrong installed npm version")
        install=[wk,"install","--no-npm","--no-bin"]
        harness=home/".wk-harness"/"tools"/"wkharness-lite.sh"
        user={"type":"command","command":"printf preserved","timeout":8}
        config=cfg/"config.toml"
        hooks=cfg/"hooks.json"
        config.write_text('[features]\nhooks = false\n\n[history]\npersistence = "none"\n')
        hooks.write_text(json.dumps({"hooks":{"PreToolUse":[{"matcher":".*","hooks":[
            {"type":"command","command":f'sh "{harness}" wrong',"timeout":1},user]}]}}))
        run(install,env,work)
        expected={event:f'sh "{harness}" {arm}' for event,(arm,_,_) in EVENTS.items()}
        payload=json.loads(hooks.read_text())["hooks"]
        for event,command in expected.items():
            ours=[h for g in payload[event] for h in g["hooks"] if str(harness) in h.get("command","")]
            require(len(ours)==1 and ours[0]["command"]==command and ours[0]["timeout"]==EVENTS[event][2],
                    f"{event}: missing, stale or duplicate AppBot hook")
        require(user in [h for g in payload["PreToolUse"] for h in g["hooks"]],"user hook overwritten")
        require(re.search(r"(?m)^hooks\s*=\s*true\s*$",config.read_text()) and 'persistence = "none"' in config.read_text(),
                "installer did not enable hooks or changed unrelated config")
        before=(hooks.read_bytes(),config.read_bytes())
        run(install,env,work)
        require(before==(hooks.read_bytes(),config.read_bytes()),"repeat install changed or duplicated hooks")
        print("PASS npm install, bad/missing hook repair, user settings, repeat install")
        rows=discover(codex,env,work)
        for event,command in expected.items():
            arm, wire, timeout=EVENTS[event]
            found=[r for r in rows if r["eventName"]==wire and r.get("command")==command
                   and r.get("enabled") is True and r.get("sourcePath")==str(hooks)]
            require(len(found)==1,f"Codex cannot discover the enabled {event} entry")
            print(f"PASS Codex sees {event} (trust: {found[0].get('trustStatus','unknown')})")
            data={"hook_event_name":event,"session_id":"wk-npm-codex-qa","cwd":str(work),
                  "tool_name":"Bash","tool_input":{"command":"printf QA_OK"},"tool_response":"QA_OK",
                  "stop_hook_active":True,"last_assistant_message":"OK"}
            run(["/bin/sh",str(harness),arm],env,work,data=json.dumps(data).encode(),timeout=timeout)
            print(f"PASS direct {event} invocation")
        data.update(hook_event_name="PostToolUse",tool_response="x"*(32*1024*1024))
        start=time.monotonic()
        run(["/bin/sh",str(harness),"post"],env,work,data=json.dumps(data).encode(),timeout=10)
        elapsed=time.monotonic()-start
        require(elapsed < 3,f"32 MiB fixture exceeded 3 s: {elapsed:.2f}s")
        print(f"PASS 32 MiB PostToolUse: {elapsed:.2f}s; no model called")
        print("NOTE Direct invocations do not establish trusted hook execution inside a Codex turn.")


if __name__ == "__main__":
    main()
