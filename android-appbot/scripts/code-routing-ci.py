#!/usr/bin/env python3
"""Emulator case for notification code routing: code_wait refuses with a named remedy until the owner's one-time Notification access switch is on,
then a code that arrives as a notification (an SMS-style text) completes the waiting flow with no owner tap and the notification is dismissed; a code
that arrives with no pending flow is ignored (its notification stays). Prints "CODE ROUTING RESULT n/n"."""
import json, os, subprocess, sys, time, urllib.request

if not (os.environ.get("TOKEN") and os.environ.get("APPBOT_PKG")):
    print("SKIP: TOKEN/APPBOT_PKG not provided; emulator-only case")
    sys.exit(0)
URL, TOK, PKG = os.environ["URL"], os.environ["TOKEN"], os.environ["APPBOT_PKG"]
checks = total = 0


def session(name):
    body = {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2025-03-26", "capabilities": {}, "clientInfo": {"name": name, "version": "1"}}}
    h = {"Authorization": "Bearer " + TOK, "Content-Type": "application/json"}
    with urllib.request.urlopen(urllib.request.Request(URL, json.dumps(body).encode(), h), timeout=30) as r:
        return r.headers.get("Mcp-Session-Id")


SID = session("code-owner")      # the caller that owns the flow
OTHER = session("code-thief")    # a second client of the same credential


def call(name, args, sid=None):
    body = {"jsonrpc": "2.0", "id": 5, "method": "tools/call", "params": {"name": name, "arguments": args}}
    h = {"Authorization": "Bearer " + TOK, "Content-Type": "application/json", "Mcp-Session-Id": sid or SID}
    with urllib.request.urlopen(urllib.request.Request(URL, json.dumps(body).encode(), h), timeout=90) as r:
        res = json.loads(r.read())["result"]
    try: return res, json.loads(res["content"][0]["text"])
    except Exception: return res, {"text": res["content"][0]["text"]}


def check(name, ok):
    global checks, total
    total += 1; checks += bool(ok)
    print(("PASS: " if ok else "FAIL: ") + name, flush=True)
    if not ok:
        diag()
        print("CODE ROUTING RESULT %d/%d" % (checks, total)); sys.exit(1)


def diag():
    # Failure evidence only (codes are redacted by the app): listener state, the app's routing log, the posted notifications.
    try:
        print("--- diag: enabled listeners ---"); print(adb("settings", "get", "secure", "enabled_notification_listeners") + "\n".join(l for l in adb("dumpsys", "notification").splitlines() if "isten" in l)[:1200])
        print("--- diag: AppBotCode log ---"); print(subprocess.run(["adb", "logcat", "-d", "-s", "AppBotCode:I"], capture_output=True, text=True).stdout[-1500:])
        print("--- diag: last task_status ---"); print(json.dumps(globals().get("st", {}))[:600])
        print("--- diag: notifications ---"); print("\n".join(l for l in adb("dumpsys", "notification", "--noredact").splitlines() if "ci_code" in l or "pkg=" in l and "shell" in l)[:1500])
    except Exception as e: print("diag failed:", e)


# adb joins its arguments and the device shell re-splits them: a message with spaces must carry its own quotes.
def adb(*a): return subprocess.run(["adb", "shell", *a], capture_output=True, text=True).stdout


def posted(tag): return tag in adb("dumpsys", "notification", "--noredact")


# 1. before the owner's switch: a named refusal with the remedy
res, r = call("code_wait", {"service": "github", "timeoutMs": 1000})
check("code_wait refuses with notification_access_required and a remedy until the owner switches Notification access on",
      res.get("isError") and r.get("error") == "notification_access_required" and "Notification access" in r.get("remedy", ""))

# the owner's one-time switch (the emulator test does it through the shell; on a phone it is the Settings toggle)
adb("cmd", "notification", "allow_listener", PKG + "/kr.kivilab.appbot.AppBotNotificationListener")
time.sleep(3)

# 2. a code with NO pending flow is ignored: its notification stays
adb("cmd", "notification", "post", "-S", "bigtext", "-t", "GitHub", "ci_code_orphan", "'Your GitHub code is 111222'")
time.sleep(3)
check("a code that arrives with no pending flow is ignored (its notification stays)", posted("ci_code_orphan"))

# 3. a pending flow gets the code from the notification, with no tap, and the notification is dismissed
res, r = call("code_wait", {"service": "github", "timeoutMs": 45000, "background": True})
check("code_wait in the background returns a task id", r.get("status") == "running" and r.get("task_id"))
tid = r["task_id"]
time.sleep(2)
# an allowlisted source posts a code naming a DIFFERENT service than the pending github flow: it must be ignored
adb("cmd", "notification", "post", "-S", "bigtext", "-t", "Cloudflare", "ci_code_other_service", "'Your Cloudflare verification code is 333444'")
time.sleep(3)
_, st0 = call("task_status", {"task_id": tid})
check("a code that names a DIFFERENT service than the pending flow is ignored (flow still running, notification stays)",
      st0.get("status") == "running" and posted("ci_code_other_service"))
_, thief = call("task_status", {"task_id": tid}, OTHER)
check("a second client of the same credential can neither read nor steal the flow (not_found)", thief.get("error") == "not_found")
adb("cmd", "notification", "post", "-S", "bigtext", "-t", "GitHub", "ci_code_live", "'Your GitHub authentication code is 482913.'")
deadline = time.time() + 40; st = {}
while time.time() < deadline:
    _, st = call("task_status", {"task_id": tid})
    if st.get("status") != "running": break
    time.sleep(1)
inner = {}
try: inner = json.loads(st["result"]["content"][0]["text"])
except Exception: pass
check("the waiting flow completes with the code from the notification (service github, no owner tap)", st.get("status") == "done" and inner.get("code") == "482913" and inner.get("service") == "github")
gone = False
for _ in range(10):
    if not posted("ci_code_live"): gone = True; break
    time.sleep(1)
check("the matched notification is dismissed so the owner never sees or types the code", gone)
check("the earlier orphan code was NOT consumed by the later flow", inner.get("code") != "111222")
check("debug build allowlist: the shell package is accepted here (a release build never accepts it; asserted by CodeRouterTest)", inner.get("shellAllowed") is True)
print("CODE ROUTING RESULT %d/%d" % (checks, total))
sys.exit(0 if checks == total else 1)
