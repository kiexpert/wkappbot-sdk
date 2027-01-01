"""Emulator proof of the small tools inside the app, through its own MCP server: one version row and one real job each.

usage: tools-ci.py APK_DIR   (a booted google_apis emulator on adb; debug APK)
       tools-ci.py           (self-check of the rows, no device)
"""
import http.client
import importlib.util
import json
import pathlib
import re
import sys
import time
import zipfile

HERE = pathlib.Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("runtimes_ci", HERE.parent / "runtimes-ci.py")
app = importlib.util.module_from_spec(spec)
spec.loader.exec_module(app)

SEED = "mkdir -p tools && cd tools && echo 바늘 > 건초.txt && "
# (tool, command run after SEED, text that must be in the output, expect success)
ROWS = [
    ("jq", """jq --version && echo '{"이름":41}' > 자료.json && jq '."이름"+1' 자료.json""", "42", True),
    ("rg", "rg --version && rg 바늘 .", "건초.txt", True),
    ("fd", "fd --version && fd 건초", "건초.txt", True),
    ("fzf", "fzf --version && fzf -f 바늘 < 건초.txt", "바늘", True),
    ("yq", "yq --version && echo 'a: 41' > 설정.yaml && yq '.a + 1' 설정.yaml", "42", True),
    ("zip", "z=z$$ && mkdir $z && zip -q $z/묶음.zip 건초.txt && unzip -q $z/묶음.zip -d $z/풀 && cat $z/풀/건초.txt", "바늘", True),
    ("xz", "xz --version && cp 건초.txt 압축.txt && xz -f 압축.txt && unxz -f 압축.txt.xz && cat 압축.txt", "바늘", True),
    ("zstd", "zstd --version && zstd -q -f 건초.txt -o 건초.zst && zstd -dc 건초.zst", "바늘", True),
    ("openssl", "openssl version && openssl dgst -sha256 건초.txt", "건초.txt", True),
    ("less", "less --version && less -FX 건초.txt", "바늘", True),
]
ROWS.append(("sqlite3", "sqlite3 --version && sqlite3 표$$.db 'create table t(a); insert into t values(42); select a from t'",
             "42", True))
ROWS.append(("gh", "gh --version && gh config get git_protocol", "gh version 2.108.0", True))
# the bundled read-only session reader: its own usage and stats (empty or not, one JSON object each)
ROWS.append(("wkhippo", "wkhippo help && wkhippo stats", "usage: wkhippo", True))
# (tool, command): the argument can start a program, so the tool itself refuses it
REFUSALS = [
    ("rg", "rg --pre cat 바늘 건초.txt"), ("rg", "rg -z 바늘 건초.txt"), ("fd", "fd 건초 -x cat"), ("fd", "fd -HX cat"),
    ("fd", "fd -l 건초"), ("fzf", "fzf --bind 'start:execute(id)' -f 바늘 < 건초.txt"), ("fzf", "fzf --listen -f 바늘 < 건초.txt"),
    ("zip", "zip -T -TT id z$$.zip 건초.txt"), ("yq", "yq --security-enable-system-operator -n 1"), ("openssl", "openssl engine dynamic"),
]
ROWS += [("ssh", "ssh -V 2>&1 && ssh-keygen -q -t ed25519 -N '' -f 열쇠$$ && cat 열쇠$$.pub", "ssh-ed25519", True),
         ("ssh", "ssh -o BatchMode=yes -T git@github.com 2>&1", "Permission denied (publickey)", False),
         ("ssh-keygen", "ssh-keygen -q -t ed25519 -N '' -f 키$$ && ssh-keygen -l -f 키$$.pub", "ED25519", True),
         ("scp", "scp -o BatchMode=yes 건초.txt git@github.com:x 2>&1", "Permission denied (publickey)", False),
         ("kubectl", "kubectl version --client && kubectl create configmap c --from-file=note=건초.txt --dry-run=client -o yaml",
          "바늘", True)]
REFUSALS += [("ssh", "ssh -o ProxyCommand=id -T git@github.com"), ("scp", "scp -S id 건초.txt git@github.com:x"),
             ("ssh-keygen", "ssh-keygen -D /system/lib64/libc.so"), ("kubectl", "kubectl edit configmap c")]
REFUSALS += [("gh", "gh extension install cli/cli"), ("gh", "gh copilot suggest x"), ("gh", "gh alias set --shell x id"),
             ("gh", "gh co"), ("gh", "gh pr view 1 --web"), ("gh", "gh issue comment 1 -e"), ("gh", "gh browse")]
# wkhippo is read-only: any verb but help, stats, list and search is refused by the tool itself
REFUSALS += [("wkhippo", "wkhippo remember 비밀"), ("wkhippo", "wkhippo delete s1")]
# the bundled tools reached by `exec <name>` directly (no shell): (tool, verb, text the answer carries)
DIRECT = [("wkhippo", ["stats"], '"ok":true'), ("jq", ["-n", "40+2"], "42"), ("rg", ["--version"], "ripgrep"),
          ("fd", ["--version"], "fd "), ("fzf", ["--version"], "0."), ("yq", ["-n", "40+2"], "42"), ("zip", ["-h"], "Zip 3.0"),
          ("less", ["--version"], "less "), ("xz", ["--version"], "xz "), ("unxz", ["--version"], "xz "),
          ("xzcat", ["--version"], "xz "), ("zstd", ["--version"], "Zstandard"), ("unzstd", ["--version"], "Zstandard"),
          ("zstdcat", ["--version"], "Zstandard"), ("sqlite3", [":memory:", "select 40+2"], "42"),
          ("openssl", ["list", "-providers"], "default"), ("ssh", ["-Q", "cipher"], "aes256"),
          ("ssh-keygen", ["-Q", "-f", "none", "none"], "none"), ("scp", ["-3"], "usage: scp"),
          ("kubectl", ["completion", "bash"], "kubectl"), ("gh", ["--version"], "gh version")]
# (tool, arguments): the same guard refuses on the direct road
DIRECT_REFUSALS = [("rg", ["--pre", "cat", "x"]), ("ssh", ["-oProxyCommand=id", "host"]), ("kubectl", ["edit", "cm", "x"])]
# sqlite3 is built without the commands that start a program or load a library: (command, text it must not print)
ABSENT = [("sqlite3 :memory: '.shell id'", "uid="), ("sqlite3 :memory: '.system id'", "uid="),
          ("sqlite3 :memory: '.load ./x'", "cannot open"), ("""sqlite3 :memory: '.output "|id"' 'select 1'""", "uid="),
          ("""sqlite3 :memory: '.once "|id"' 'select 1'""", "uid="), ("""sqlite3 :memory: '.import "|id" t' 'select * from t'""", "uid=")]
# the other names a program is linked under
ALIASES = [("unxz", "cp 건초.txt a$$ && xz a$$ && unxz a$$.xz && cat a$$", "바늘"),
           ("xzcat", "cp 건초.txt b$$ && xz b$$ && xzcat b$$.xz", "바늘"),
           ("unzstd", "zstd -q 건초.txt -o c$$.zst && unzstd -q c$$.zst -o c$$ && cat c$$", "바늘"),
           ("zstdcat", "zstd -q 건초.txt -o d$$.zst && zstdcat d$$.zst", "바늘")]
ROWS += [(name, command, want, True) for name, command, want in ALIASES]


def follow(said, tool, bound=120, sleep=time.sleep, clock=time.monotonic):
    """A slow call answers with a running task handle: read it with task_status for at most `bound` seconds.
    The finished call's own text comes back, so the row judges the real output; None when there is none."""
    try:
        handle = json.loads(said)
        tid = handle["task_id"] if handle.get("status") == "running" else None
    except (ValueError, KeyError, AttributeError, TypeError):
        return said
    if tid is None:
        return said
    end = clock() + bound
    while clock() < end:
        sleep(0.5)
        state = json.loads(tool("task_status", {"task_id": tid}))
        if state.get("status") != "running":
            content = (state.get("result") or {}).get("content") or [{}]
            return content[0].get("text")
    tool("task_cancel", {"task_id": tid})
    return None


def row(command):
    """One exec row's final answer. A call that never finished answers None, and every kind of row fails on that."""
    return follow(app.cli("exec", "bash", "-c", SEED + command), app.tool)


def size(apk):
    """What the tools add to the APK: the compressed size of every file tools.py wrote, per ABI."""
    with zipfile.ZipFile(apk) as z:
        files = json.loads(z.read("assets/runtimes/index.json"))["toolFiles"]
        for abi, names in files.items():
            entries = [z.getinfo(f"lib/{abi}/{name}") for name in names]
            print(f"MEASURE {abi}: {len(entries)} tool files, {sum(e.compress_size for e in entries)} bytes in the APK "
                  f"({sum(e.file_size for e in entries)} unpacked)")
    print(f"MEASURE debug APK total {apk.stat().st_size} bytes")


def main():
    apk = next(pathlib.Path(sys.argv[1]).glob("*.apk"))
    size(apk)
    app.become_root()
    app.adb("install", "-r", "-g", str(apk))
    pathlib.Path("old-appbot.xml").write_text(app.old_preferences(), encoding="utf-8")
    app.adb("push", "old-appbot.xml", "/data/local/tmp/old-appbot.xml")
    app.adb("shell", "run-as", app.PKG, "sh", "-c",
            "'mkdir -p shared_prefs files && cp /data/local/tmp/old-appbot.xml shared_prefs/appbot.xml && touch files/gate-bypass'")
    app.adb("shell", "am", "start-foreground-service", "-n", f"{app.PKG}/{app.NS}.McpServer")
    app.adb("forward", "tcp:8765", "tcp:8765")
    app.TOKEN = app.OLD_TOKEN
    for _ in range(60):
        try:
            app.tool("core_status", {})
            break
        except (OSError, http.client.HTTPException):
            time.sleep(1)
    else:
        raise SystemExit("FAIL: the MCP server never answered")
    api = app.adb("shell", "getprop", "ro.build.version.sdk").strip()
    passed = 0
    for tool, command, want, success in ROWS:
        said = row(command)
        finished = said is not None
        said = said if finished else "task did not finish"
        try:
            answer = json.loads(said)
        except ValueError:
            answer = {"stdout": said}
        text = f"{answer.get('stdout', '')}{answer.get('stderr', '')}{answer.get('error', '')}{answer.get('refused', '')}"
        ok = finished and want in text and bool(answer.get("ok")) == success
        passed += ok
        tail = " | ".join(text.strip().splitlines()[-3:])[:300] or f"no output, whole answer: {said[:300]}"
        print(f"{'PASS' if ok else 'FAIL'} api{api} {tool}: {tail}", flush=True)
    for tool, command in REFUSALS:
        said = row(command)
        ok = said is not None and "refused" in said.lower()
        said = said or "task did not finish"
        passed += ok
        print(f"{'PASS' if ok else 'FAIL'} api{api} {tool} refuses: {command} -> {said.strip()[:200]}", flush=True)
    for command, must_not in ABSENT:
        said = row(command)
        ok = said is not None and must_not not in said
        said = said or "task did not finish"
        passed += ok
        print(f"{'PASS' if ok else 'FAIL'} api{api} sqlite3 cannot: {command} -> {said.strip()[:200]}", flush=True)
    for tool, words, want in DIRECT + [(t, w, "refused") for t, w in DIRECT_REFUSALS]:
        said = follow(app.cli("exec", tool, *words), app.tool)
        body, ok = "", False
        if said is not None:
            try:
                answer = json.loads(said)
                body = answer.get("stdout", "") + answer.get("stderr", "")
                # scp without files and a file that is not there end with an error: the program's own text is the proof
                fails = want == "refused" or tool in ("scp", "ssh-keygen")
                ok = bool(answer.get("ok")) != fails and answer.get("bundled") == tool and want in body
            except ValueError:
                body = said
        passed += ok
        print(f"{'PASS' if ok else 'FAIL'} api{api} exec {tool} {' '.join(words)}: {(body.strip()[:200] or str(said)[:200])}", flush=True)
    total = len(ROWS) + len(REFUSALS) + len(ABSENT) + len(DIRECT) + len(DIRECT_REFUSALS)
    print(f"RESULT api{api} {passed}/{total}")
    return 0 if passed == total else 1


def check_follow():
    """A running handle is followed to the finished call's text, and a call that never finishes has no answer."""
    handle = json.dumps({"ok": True, "task_id": "t1", "status": "running"})
    done = {"status": "done", "result": {"content": [{"type": "text", "text": "42"}]}}
    for states, want in (([{"status": "running"}, done], "42"), ([dict(done, status="failed")], "42"),
                         ([{"status": "cancelled"}], None), ([{"status": "running"}] * 9, None)):
        ticks, left = iter(range(99)), list(states)
        got = follow(handle, lambda name, args: json.dumps(left.pop(0) if name == "task_status" else {}),
                     bound=5, sleep=lambda s: None, clock=lambda: next(ticks))
        if got != want:
            raise SystemExit(f"FAIL: follow {states[0]} -> {got!r}, want {want!r}")
    for plain in ('{"ok": true, "stdout": "x"}', "not json", "[1]"):
        if follow(plain, None) != plain:
            raise SystemExit(f"FAIL: follow changed a finished answer: {plain}")
    print("PASS: a running task handle is followed to the real output")


def check_rows():
    """Every name a program is linked under has a row."""
    check_follow()
    sys.path.insert(0, str(HERE.parents[1] / "runtimes"))
    import tools
    pins = json.loads((HERE.parents[1] / "runtimes" / "tools-pins.json").read_text())["x86_64"]["tools"]
    names = {binary.rsplit("/", 1)[1] for info in pins.values() for binary in info["bins"]}
    names |= {alias for tool in pins for alias in tools.ALIASES.get(tool, ())} | {"sqlite3", "wkhippo"}
    missing = names - {row[0] for row in ROWS}
    if missing:
        raise SystemExit(f"FAIL: linked names without a row: {sorted(missing)}")
    source = (HERE.parents[1] / "app/src/main/java/kr/kivilab/appbot/ExecTool.kt").read_text(encoding="utf-8")
    direct = set(re.findall(r'"([^"]+)"', re.search(r"DIRECT_BUNDLED: Set<String> = setOf\((.*?)\)", source, re.S).group(1)))
    if direct != names | {"gh"} or direct != {row[0] for row in DIRECT}:
        raise SystemExit(f"FAIL: `exec <name>` and the linked names differ: {sorted(direct ^ (names | {'gh'}))}, "
                         f"without a direct row: {sorted(direct ^ {row[0] for row in DIRECT})}")
    print(f"PASS: every linked name has a row ({len(names)} names, {len(ROWS)} rows)")
    return 0


if __name__ == "__main__":
    sys.exit(main() if len(sys.argv) > 1 else check_rows())
