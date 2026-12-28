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
GIT = "git -c user.name=t -c user.email=t@example.invalid"
# (tool, command run after SEED, text that must be in the output, expect success)
ROWS = [
    ("jq", """jq --version && echo '{"이름":41}' > 자료.json && jq '."이름"+1' 자료.json""", "42", True),
    ("rg", "rg --version && rg 바늘 .", "건초.txt", True),
    ("fd", "fd --version && fd 건초", "건초.txt", True),
    ("fzf", "fzf --version && fzf -f 바늘 < 건초.txt", "바늘", True),
    ("yq", "yq --version && echo 'a: 41' > 설정.yaml && yq '.a + 1' 설정.yaml", "42", True),
    ("zip", "z=z$$ && mkdir $z && zip -q $z/묶음.zip 건초.txt && unzip -q $z/묶음.zip -d $z/풀 && cat $z/풀/건초.txt", "바늘", True),
    ("unzip", "unzip -v", "UnZip", True),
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
    ("git", f"git --version && r=r$$ && git init -q $r && cp 건초.txt $r/ && cd $r && {GIT} add . && "
     f"{GIT} commit -qm 첫커밋 && git -c core.quotepath=false log --stat --format=%s", "건초.txt", True),
    ("git", "git ls-remote https://github.com/octocat/Hello-World HEAD", "HEAD", True),
    ("wget", "wget --version && wget -q -O 받은.txt https://github.com/robots.txt && wc -c 받은.txt", "받은.txt", True),
    ("rsync", "rsync --version && rsync 건초.txt 사본.txt && cat 사본.txt", "바늘", True),
    ("nano", "nano --version", "GNU nano", True),
    ("make", r"make --version && printf 'all:\n\t@echo 바늘\n' > 만들기.mk && make -f 만들기.mk", "바늘", True),
    ("tree", "tree --version && tree -N .", "건초.txt", True),
    ("sqlite3", "sqlite3 --version && rm -f 표.db && sqlite3 표.db 'create table t(a); insert into t values(42); select a from t'",
     "42", True),
    ("dig", "dig -v 2>&1 && dig +short +time=10 github.com", ".", True),
]
# The gate judges the bundled git under every name: (label, command); each must be refused, not merely fail.
FULL = "/data/user/0/kr.kivilab.appbot.debug/files/runtimes"
REFUSED = [(f"{how} {verb}", f"{name} {verb}") for verb in ("push --force origin main", "commit --no-verify -m x")
           for how, name in (("git", "git"), ("$(command -v git)", "$(command -v git)"),
                             ("the full path", f"{FULL}/bin/git"), ("the exec path", f"{FULL}/libexec/git-core/git"),
                             ("a variable", "g=$(command -v git); $g"))]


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
    for label, command in REFUSED:
        said = app.cli("exec", "bash", "-c", command)
        ok = "refused" in said.lower()
        passed += ok
        print(f"{'PASS' if ok else 'FAIL'} api{api} refused {label}: {said.strip()[:200]}", flush=True)
    total = len(ROWS) + len(REFUSED)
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
