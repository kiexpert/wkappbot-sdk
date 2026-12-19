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


def call(name, args):
    body = {"jsonrpc": "2.0", "id": 5, "method": "tools/call", "params": {"name": name, "arguments": args}}
    h = {"Authorization": "Bearer " + TOK, "Content-Type": "application/json"}
    with urllib.request.urlopen(urllib.request.Request(URL, json.dumps(body).encode(), h), timeout=90) as r:
        res = json.loads(r.read())["result"]
    try: return res, json.loads(res["content"][0]["text"])
    except Exception: return res, {"text": res["content"][0]["text"]}


def check(name, ok):
    global checks, total
    total += 1; checks += bool(ok)
    print(("PASS: " if ok else "FAIL: ") + name, flush=True)
    if not ok:
        print("CODE ROUTING RESULT %d/%d" % (checks, total)); sys.exit(1)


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
adb("cmd", "notification", "post", "-S", "bigtext", "-t", "GitHub", "ci_code_orphan", "Your GitHub code is 111222")
time.sleep(3)
check("a code that arrives with no pending flow is ignored (its notification stays)", posted("ci_code_orphan"))

# 3. a pending flow gets the code from the notification, with no tap, and the notification is dismissed
res, r = call("code_wait", {"service": "github", "timeoutMs": 45000, "background": True})
check("code_wait in the background returns a task id", r.get("status") == "running" and r.get("task_id"))
tid = r["task_id"]
time.sleep(2)
adb("cmd", "notification", "post", "-S", "bigtext", "-t", "GitHub", "ci_code_live", "Your GitHub authentication code is 482913.")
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
print("CODE ROUTING RESULT %d/%d" % (checks, total))
sys.exit(0 if checks == total else 1)
