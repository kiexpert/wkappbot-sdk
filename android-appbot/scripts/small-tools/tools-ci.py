"""Emulator proof of the small tools inside the app, through its own MCP server: one version row and one real job each.

usage: tools-ci.py APK_DIR   (a booted google_apis emulator on adb; debug APK)
       tools-ci.py           (self-check of the rows, no device)
"""
import http.client
import importlib.util
import json
import pathlib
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
    ("tmux", "tmux -V && tmux -L wk new-session -d 'echo 바늘 > 판.txt' && sleep 2 && cat 판.txt", "바늘", True),
    ("ssh", "ssh -V 2>&1 && rm -f 열쇠 열쇠.pub && ssh-keygen -q -t ed25519 -N '' -f 열쇠 && cat 열쇠.pub",
     "ssh-ed25519", True),
    ("ssh", "ssh -o BatchMode=yes -T git@github.com 2>&1", "Permission denied (publickey)", False),
    ("kubectl", "kubectl version --client && kubectl create configmap c --from-file=note=건초.txt --dry-run=client -o yaml",
     "바늘", True),
]
# (tool, command): the argument can start a program, so the tool itself refuses it
REFUSALS = [
    ("rg", "rg --pre cat 바늘 건초.txt"), ("fd", "fd 건초 -x cat"), ("fd", "fd -HX cat"),
    ("fzf", "fzf --bind 'start:execute(id)' -f 바늘 < 건초.txt"), ("zip", "zip -T -TT id z$$.zip 건초.txt"),
    ("tmux", "tmux -L wk run-shell id"), ("ssh", "ssh -o ProxyCommand=id -T git@github.com"),
]


def size(apk):
    """What the tools add to the APK: the compressed size of every file tools.py wrote, per ABI."""
    with zipfile.ZipFile(apk) as z:
        files = json.loads(z.read("assets/runtimes/index.json"))["toolFiles"]
        for abi, names in files.items():
            entries = [z.getinfo(f"lib/{abi}/{name}") for name in names]
            kube = sum(e.compress_size for e in entries if e.filename.endswith("libwkt_kubectl.so"))
            print(f"MEASURE {abi}: {len(entries)} tool files, {sum(e.compress_size for e in entries)} bytes in the APK "
                  f"({sum(e.file_size for e in entries)} unpacked), kubectl {kube} of them")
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
        said = app.cli("exec", "bash", "-c", SEED + command)
        try:
            answer = json.loads(said)
        except ValueError:
            answer = {"stdout": said}
        text = f"{answer.get('stdout', '')}{answer.get('stderr', '')}{answer.get('error', '')}{answer.get('refused', '')}"
        ok = want in text and bool(answer.get("ok")) == success
        passed += ok
        tail = " | ".join(text.strip().splitlines()[-3:])[:300] or f"no output, whole answer: {said[:300]}"
        print(f"{'PASS' if ok else 'FAIL'} api{api} {tool}: {tail}", flush=True)
    for tool, command in REFUSALS:
        said = app.cli("exec", "bash", "-c", SEED + command)
        ok = "refused" in said.lower()
        passed += ok
        print(f"{'PASS' if ok else 'FAIL'} api{api} {tool} refuses: {command} -> {said.strip()[:200]}", flush=True)
    total = len(ROWS) + len(REFUSALS)
    print(f"RESULT api{api} {passed}/{total}")
    return 0 if passed == total else 1


def check_rows():
    sys.path.insert(0, str(HERE.parents[1] / "runtimes"))
    pins = json.loads((HERE.parents[1] / "runtimes" / "tools-pins.json").read_text())
    missing = set(pins["x86_64"]["tools"]) - {row[0] for row in ROWS}
    if missing:
        raise SystemExit(f"FAIL: tools without a row: {sorted(missing)}")
    print(f"PASS: every pinned tool has a row ({len(ROWS)} rows)")
    return 0


if __name__ == "__main__":
    sys.exit(main() if len(sys.argv) > 1 else check_rows())
