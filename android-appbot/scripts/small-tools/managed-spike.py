"""Emulator spike: the managed program inside the app domain, started by the app's own exec tool.

usage: managed-spike.py APK_DIR DLL_DIR   (a booted google_apis emulator on adb; debug APK built with -PwkManagedLibDir)
       managed-spike.py           (nothing to check without a device)
"""
import http.client
import importlib.util
import json
import pathlib
import sys
import time

HERE = pathlib.Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("runtimes_ci", HERE.parent / "runtimes-ci.py")
app = importlib.util.module_from_spec(spec)
spec.loader.exec_module(app)

# The native host and the runtime sit beside the other tools in the native library folder; the trimmed DLLs are data
# files in the work folder. .NET looks for libssl.so.3: the OpenSSL 3 that ships with python3 is linked under that name.
SETUP = ('n=$(dirname "$(readlink -f "$(command -v jq)")") && mkdir -p spike/ssl && cd spike && '
         'ln -sf "$n/libssl_python.so" ssl/libssl.so.3 && ln -sf "$n/libcrypto_python.so" ssl/libcrypto.so.3 && '
         'export LD_LIBRARY_PATH="$PWD/ssl:$n" WKDOTNET_APP="$PWD/app" && ')
TIMED = 'for i in 1 2 3 4 5; do a=$(date +%s%N); "$n/libwkdotnet.so" spike start || exit 1; b=$(date +%s%N); echo "START_MS $(( (b-a)/1000000 ))"; done'
STAGE = "/data/local/tmp/wkdll"
WORK = "files/work/home/work/spike"


def main():
    apk = next(pathlib.Path(sys.argv[1]).glob("*.apk"))
    app.become_root()
    app.adb("install", "-r", "-g", str(apk))
    pathlib.Path("old-appbot.xml").write_text(app.old_preferences(), encoding="utf-8")
    app.adb("push", "old-appbot.xml", "/data/local/tmp/old-appbot.xml")
    app.adb("shell", "run-as", app.PKG, "sh", "-c",
            "'mkdir -p shared_prefs files && cp /data/local/tmp/old-appbot.xml shared_prefs/appbot.xml && touch files/gate-bypass'")
    app.adb("shell", "rm", "-rf", STAGE)
    app.adb("push", sys.argv[2], STAGE)
    app.adb("shell", "chmod", "-R", "755", STAGE)
    app.adb("shell", "run-as", app.PKG, "sh", "-c", f"'mkdir -p {WORK}/app && cp {STAGE}/*.dll {WORK}/app/'")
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
    ok = True
    for label, command in (("checks", SETUP + 'printf hi | "$n/libwkdotnet.so" spike'), ("start", SETUP + TIMED)):
        said = app.cli("exec", "bash", "-c", command)
        try:
            answer = json.loads(said)
        except ValueError:
            answer = {"stdout": said}
        print(f"api{api} {label}: exit {answer.get('exitCode')}")
        for line in f"{answer.get('stdout', '')}\n{answer.get('stderr', '')}\n{answer.get('error', '')}".splitlines():
            if line.strip():
                print(f"api{api}   {line[:300]}")
        ok = ok and bool(answer.get("ok"))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main() if len(sys.argv) > 1 else print("PASS: nothing to check without a device"))
