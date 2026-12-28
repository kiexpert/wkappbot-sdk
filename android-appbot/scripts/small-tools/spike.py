"""Path spike: do git, ssh and dig run outside the Termux prefix with environment overrides only?

usage: spike.py run      (a booted x86_64 emulator on adb; writes under /data/local/tmp/wk)
       spike.py          (self-check of the pins, no device)

Every file comes from runtimes/tools-pins.json and is checked by sha256. Rows marked INFO record behaviour and do not fail.
"""
import hashlib
import io
import json
import pathlib
import subprocess
import sys
import tarfile
import tempfile
import urllib.request

PINS = pathlib.Path(__file__).resolve().parents[2] / "runtimes" / "tools-pins.json"
PREFIX = "data/data/com.termux/files/usr/"
T = "/data/local/tmp/wk"
TOOLS = ("git", "ssh", "dig")


def members(pin):
    with urllib.request.urlopen(pin["url"], timeout=300) as response:
        data = response.read(120 * 1024 * 1024)
    if hashlib.sha256(data).hexdigest() != pin["sha256"]:
        raise SystemExit(f"FAIL: pin mismatch {pin['url']}")
    at = 8
    while at + 60 <= len(data):
        name = data[at:at + 16].decode().strip().rstrip("/")
        size = int(data[at + 48:at + 58])
        if name.startswith("data.tar"):
            files, links = {}, {}
            with tarfile.open(fileobj=io.BytesIO(data[at + 60:at + 60 + size])) as tar:
                for m in tar.getmembers():
                    path = m.name.lstrip("./")
                    if not path.startswith(PREFIX) or ".." in path.split("/"):
                        continue
                    if m.isfile():
                        files[path[len(PREFIX):]] = tar.extractfile(m).read()
                    elif m.issym():
                        links[path[len(PREFIX):]] = m.linkname
            return files, links
        at += 60 + size + (size & 1)
    raise SystemExit("FAIL: deb without data.tar")


def content(files, links, path):
    while path not in files and path in links:
        path = str(pathlib.PurePosixPath(path).parent / links[path])
    return files[path]


def stage(folder):
    pins = json.loads(PINS.read_text())["x86_64"]
    got = {}

    def package(name):
        if name not in got:
            got[name] = members(pins["packages"][name])
        return got[name]

    def put(target, data):
        out = folder / target
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_bytes(data)

    for tool in TOOLS:
        info = pins["tools"][tool]
        for binary in info["bins"]:
            put(binary, content(*package(info["package"]), binary))
        for soname, (owner, path) in info["libs"].items():
            put(f"lib/{soname}", content(*package(owner), path))
    put("libexec/git-core/git", (folder / "bin/git").read_bytes())
    put("libexec/git-core/git-remote-https", (folder / "libexec/git-core/git-remote-http").read_bytes())
    put("etc/cert.pem", content(*package("ca-certificates"), "etc/tls/cert.pem"))
    put("etc/ssh_config", b"")
    (folder / "home").mkdir(exist_ok=True)
    (folder / "home" / ".keep").write_bytes(b"")
    (folder / "empty").mkdir(exist_ok=True)
    (folder / "empty" / ".keep").write_bytes(b"")


ENV = (f"export LD_LIBRARY_PATH={T}/lib HOME={T}/home PATH={T}/bin:$PATH OPENSSL_CONF=/dev/null "
       f"GIT_EXEC_PATH={T}/libexec/git-core GIT_TEMPLATE_DIR={T}/empty GIT_CONFIG_NOSYSTEM=1 "
       f"GIT_SSL_CAINFO={T}/etc/cert.pem SSL_CERT_FILE={T}/etc/cert.pem; cd {T}/home; ")
SSH = (f"ssh -F {T}/etc/ssh_config -o StrictHostKeyChecking=accept-new -o UserKnownHostsFile={T}/home/known_hosts "
       f"-o GlobalKnownHostsFile=/dev/null -o BatchMode=yes -o ConnectTimeout=20")
GIT = "git -c core.quotepath=false -c user.name=t -c user.email=t@example.invalid"

# (label, shell command, text that must be in the output, exit codes allowed; None = INFO row)
ROWS = [
    ("git version", "git --version", "git version", (0,)),
    ("git local commit with a Hangul name",
     f"rm -rf r; git init -q r && cd r && echo hi > 한글.txt && {GIT} add . && {GIT} commit -qm 첫커밋 && "
     f"{GIT} log --stat --format=%s", "한글.txt", (0,)),
    ("git gc starts its helpers", "cd r && git gc && echo gc-done", "gc-done", (0,)),
    ("git ls-remote over https", "git ls-remote https://github.com/octocat/Hello-World HEAD", "HEAD", (0,)),
    ("git clone over https", "rm -rf h; git clone -q --depth 1 https://github.com/octocat/Hello-World h && ls h",
     "README", (0,)),
    ("ssh version", "ssh -V 2>&1", "OpenSSH", (0,)),
    ("ssh-keygen with a Hangul name", "rm -f 열쇠 열쇠.pub; ssh-keygen -q -t ed25519 -N '' -f 열쇠 && cat 열쇠.pub",
     "ssh-ed25519", (0,)),
    ("ssh reaches a server and is asked for a key", f"{SSH} -T git@github.com 2>&1", "Permission denied (publickey)",
     (255,)),
    ("dig asks a named server", "dig @10.0.2.3 +short +time=10 github.com", ".", (0,)),
    ("dig without a server name", "dig +short +time=5 github.com 2>&1", "", None),
    ("git with no override", "unset GIT_EXEC_PATH GIT_TEMPLATE_DIR GIT_CONFIG_NOSYSTEM GIT_SSL_CAINFO SSL_CERT_FILE; "
     "git ls-remote https://github.com/octocat/Hello-World HEAD 2>&1", "", None),
]


def adb(*args):
    return subprocess.run(["adb", *args], capture_output=True, text=True, timeout=300)


def run():
    with tempfile.TemporaryDirectory() as tmp:
        folder = pathlib.Path(tmp) / "wk"
        stage(folder)
        adb("shell", "rm", "-rf", T)
        pushed = adb("push", str(folder), T)
        if pushed.returncode:
            raise SystemExit(f"FAIL: push: {pushed.stderr}")
        adb("shell", f"chmod -R 755 {T}/bin {T}/libexec")
    api = adb("shell", "getprop", "ro.build.version.sdk").stdout.strip()
    passed = total = 0
    for label, command, want, codes in ROWS:
        done = adb("shell", ENV + command)
        text = (done.stdout + done.stderr).strip()
        tail = " | ".join(text.splitlines()[-3:])[:300]
        if codes is None:
            print(f"INFO api{api} {label}: rc={done.returncode} {tail}", flush=True)
            continue
        total += 1
        ok = done.returncode in codes and want in text
        passed += ok
        print(f"{'PASS' if ok else 'FAIL'} api{api} {label}: rc={done.returncode} {tail}", flush=True)
    print(f"RESULT api{api} {passed}/{total}")
    return 0 if passed == total else 1


def check_pins():
    pins = json.loads(PINS.read_text())
    for arch, data in pins.items():
        for tool, info in data["tools"].items():
            for name in [info["package"], *[owner for owner, _ in info["libs"].values()]]:
                if len(data["packages"][name]["sha256"]) != 64:
                    raise SystemExit(f"FAIL: {arch} {tool}: {name} has no sha256")
    print(f"PASS: pins name {len(pins['x86_64']['tools'])} tools for {len(pins)} ABIs")
    return 0


if __name__ == "__main__":
    sys.exit(run() if sys.argv[1:] == ["run"] else check_pins())
