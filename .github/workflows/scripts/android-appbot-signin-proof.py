#!/usr/bin/env python3
"""The owner GitHub sign-in on an emulator against a local stand-in for GitHub.

  android-appbot-signin-proof.py APK   run on the booted emulator (debug APK)
  android-appbot-signin-proof.py       check the stand-in server itself; needs no device

The device page copies what public automation code describes: eight one-character boxes #user-code-0..8 with a
read-only dash at 4, rendered late by script after an account step that changes the address without a load.
It is a copy, not GitHub: what GitHub serves today is not proven here.
"""
import json
import re
import subprocess
import sys
import threading
import time
import urllib.parse
import urllib.request
import uuid
import xml.etree.ElementTree as ET
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PACKAGE = "kr.kivilab.appbot.debug"
FIXTURE = PACKAGE + "/kr.kivilab.appbot.DebugOwnerSignInFixtureActivity"
CODE = "ABCD-1234"
REPOSITORIES = ["proof/alpha", "proof/beta", "proof/gamma"]

PAGE = """<!doctype html><meta name=viewport content="width=device-width"><title>Device Activation</title>
<div id=app><h1>Signed in as proof-owner</h1></div>
<script>
var state=['','','','','-','','','',''], app=document.getElementById('app'), sent=false;
function trace(what){navigator.sendBeacon('/trace?what='+what+'&at='+encodeURIComponent(location.pathname+location.search)
  +'&shown='+document.visibilityState+'&boxes='+encodeURIComponent(state.join('').replace(/ /g,'_')))}
['visibilitychange','pagehide','pageshow'].forEach(function(n){addEventListener(n,function(){trace(n)})});
window.onerror=function(m){trace('error-'+encodeURIComponent(m))};
trace('load');
function render(){
  if(!document.getElementById('user-code-0')){
    app.innerHTML='<h1>Enter the code</h1>'+state.map(function(v,i){
      return '<input id="user-code-'+i+'" size=1'+(i==4?' readonly value="-"':' maxlength=1')+'>'}).join('');
    trace('boxes-rendered');
    state.forEach(function(v,i){var e=document.getElementById('user-code-'+i);
      e.addEventListener('input',function(){state[i]=e.value.slice(0,1);trace('input-'+i);render();
        if(i<8){var n=document.getElementById('user-code-'+(i==3?5:i+1));if(n)n.focus()}done()});
      e.addEventListener('paste',function(ev){ev.preventDefault();state[i]=ev.clipboardData.getData('text').slice(0,1);render()});
    });
  }
  state.forEach(function(v,i){var e=document.getElementById('user-code-'+i);if(e.value!==v)e.value=v});
}
function done(){
  var code=state.join('');
  if(sent||code.length!==9||location.search.indexOf('step=direct')>=0)return;
  if(MANUAL&&!window.tapped){ // no label this app knows: only a person's tap goes on
    if(!document.getElementById('other')){var b=document.createElement('button');b.id='other';b.textContent='Weiter zzz';
      b.onclick=function(){window.tapped=true;b.disabled=true;done()};app.appendChild(b)}
    return}
  sent=true;trace('full');
  setTimeout(function(){fetch('/approve?code='+code).then(function(){
    history.pushState({},'','/login/device/success');app.innerHTML='<h1>Congratulations</h1>'})},500);
}
if(location.search.indexOf('step=direct')>=0){render()}
else{setTimeout(function(){history.pushState({},'','/login/device?step=code');setTimeout(render,700)},800)}
</script>"""


class Stand(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self):
        super().__init__(("127.0.0.1", 0), Handler)
        self.base = "http://127.0.0.1:%d" % self.server_address[1]
        self.approved = None
        self.manual = False  # True: the page waits for a button whose label the app does not know
        self.began, self.trail = time.time(), []  # what the page reported, printed only when a wait fails


class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        print("stand-in:", self.command, self.path.split("?")[0], flush=True)

    def trace(self, url):
        self.server.trail.append("%.1fs %s" % (time.time() - self.server.began, urllib.parse.unquote(url.query)))

    def reply(self, body, kind="application/json"):
        data = (body if isinstance(body, str) else json.dumps(body)).encode()
        self.send_response(200)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(data)))
        # say so: a client that pooled a connection this server then closes fails on its next request
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        url = urllib.parse.urlparse(self.path)
        if url.path == "/login/device":
            self.reply(PAGE.replace("<script>", "<script>var MANUAL=%s;" % ("true" if self.server.manual else "false"), 1),
                       "text/html; charset=utf-8")
        elif url.path == "/approve":
            self.server.approved = urllib.parse.parse_qs(url.query).get("code", [""])[0]
            self.reply({})
        elif url.path == "/user/installations":
            self.reply({"total_count": 1, "installations": [{
                "id": 22, "app_id": 11, "repository_selection": "all", "suspended_at": None,
                "permissions": {"contents": "write", "metadata": "read"}}]})
        elif url.path == "/user/installations/22/repositories":
            self.reply({"total_count": len(REPOSITORIES), "repositories": [
                {"id": i + 1, "full_name": name, "default_branch": "main", "archived": False, "disabled": False,
                 "permissions": {"push": True}} for i, name in enumerate(REPOSITORIES)]})
        else:
            self.send_error(404)

    def do_POST(self):
        self.rfile.read(int(self.headers.get("Content-Length") or 0))
        url = urllib.parse.urlparse(self.path)
        if url.path == "/trace":
            self.trace(url)
            self.reply({})
        elif self.path == "/login/device/code":
            self.reply({"device_code": "d" * 40, "user_code": CODE, "verification_uri": self.server.base + "/login/device",
                        "expires_in": 900, "interval": 5})
        elif self.path == "/login/oauth/access_token":
            if self.server.approved != CODE:
                self.reply({"error": "authorization_pending"})
            else:
                self.reply({"access_token": "ghu_" + "a" * 36, "expires_in": 28800, "token_type": "bearer", "scope": ""})
        else:
            self.send_error(404)


def adb(*args, timeout=120):
    done = subprocess.run(["adb", *args], check=True, capture_output=True, text=True, timeout=timeout)
    # uiautomator says why it wrote nothing on stderr and still exits 0
    return done.stdout + (done.stderr if args[1:2] == ("uiautomator",) else "")


def screen():
    # A guest uiautomator killed mid-dump (137), or one that exits 0 without writing the file, is not UI evidence.
    # Only retry those two, with a new path and no stale reads.
    for attempt in range(3):
        path = "/sdcard/signin-" + uuid.uuid4().hex + ".xml"
        try:
            adb("shell", "rm", "-f", path, timeout=5)
            try:
                said = adb("shell", "uiautomator", "dump", path, timeout=20)
            except subprocess.CalledProcessError as error:
                if error.returncode != 137 or attempt == 2:
                    raise
                print("UI dump exit 137; retrying fresh evidence (%d/2)" % (attempt + 1), flush=True)
                time.sleep(1)
                continue
            if path not in said:  # a written dump names its file
                if attempt == 2:
                    raise RuntimeError("UI dump wrote no file in 3 attempts: " + said.strip())
                print("UI dump wrote no file (%s); retrying fresh evidence (%d/2)" % (said.strip(), attempt + 1), flush=True)
                time.sleep(1)
                continue
            xml = adb("shell", "cat", path, timeout=10)
            if ET.fromstring(xml).tag != "hierarchy":
                raise ValueError("UI dump root is not hierarchy")
            return xml
        finally:
            # This per-attempt path is never reused even if teardown fails.
            try:
                adb("shell", "rm", "-f", path, timeout=5)
            except (subprocess.CalledProcessError, subprocess.TimeoutExpired) as error:
                print("UI dump cleanup unavailable: %s" % error, file=sys.stderr)


def nodes(xml):
    return [dict(re.findall(r'([\w-]+)="([^"]*)"', n)) for n in re.findall(r"<node [^>]*>", xml)]


def why_it_left(stand):
    """For a failed wait: where the page last was, which windows and activities there are, and who ended whom."""
    print("--- the page's own trail ---")
    print("\n".join(stand.trail[-40:]) if stand and stand.trail else "(the page never reported)")
    for title, command, wanted in [
            ("window focus", ["dumpsys", "window"], r"mCurrentFocus|mFocusedApp"),
            ("windows", ["dumpsys", "window", "windows"], r"Window #\d+"),
            ("activities", ["dumpsys", "activity", "activities"], r"Hist +#|ResumedActivity"),
            ("processes", ["ps", "-A"], r"kivilab|webview|sandboxed"),
            ("who started or ended what", ["logcat", "-d", "-v", "time"],
             r"(ActivityTaskManager|ActivityManager|WindowManager|chromium|AndroidRuntime|lowmemorykiller|DEBUG).*"
             r"(kivilab|owner_signin|OwnerSignIn|webview|FATAL|crash)")]:
        print("--- %s ---" % title)
        try:
            print("\n".join([line for line in adb("shell", *command).splitlines() if re.search(wanted, line)][-60:]))
        except Exception as error:  # the report must not hide the failure it describes
            print("not available: %s" % error)


def wait(what, probe, seconds=90, stand=None):
    end = time.time() + seconds
    while True:
        found = probe()
        if found:
            return found
        if time.time() > end:
            print(screen())
            print(adb("logcat", "-d", "-t", "200"))
            why_it_left(stand)
            raise SystemExit("FAIL: timed out waiting for " + what)
        time.sleep(2)


def tap(node):
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", node["bounds"]))
    adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))


def start(mode, base):
    adb("shell", "am", "force-stop", PACKAGE)
    adb("shell", "am", "broadcast", "-a", "android.intent.action.CLOSE_SYSTEM_DIALOGS")
    adb("shell", "am", "start", "-W", "-n", FIXTURE, "--es", "mode", mode, "--es", "base", base)


def run(apk):
    stand = Stand()
    threading.Thread(target=stand.serve_forever, daemon=True).start()
    port = str(stand.server_address[1])
    # as android-appbot-anr-guard.sh: a launcher "not responding" dialog must not cover the screen
    adb("shell", "settings", "put", "global", "hide_error_dialogs", "1")
    # Play services restarts itself on a fresh emulator, and Android then kills every process that holds its font
    # provider, the sign-in page's among them. The stand-in needs nothing from it.
    adb("shell", "pm", "disable-user", "--user", "0", "com.google.android.gms")
    adb("install", "-r", "-g", apk)
    adb("reverse", "tcp:" + port, "tcp:" + port)

    adb("logcat", "-c")
    start("scripts", stand.base)
    log = wait("both scripts", lambda: (lambda t: t if "scripts done" in t else None)(adb("logcat", "-d", "-s", "SigninProof")))
    old = re.search(r'old answer="(.*?)" boxes="(.*?)"', log)
    new = re.search(r'new answer="(.*?)" boxes="(.*?)"', log)
    if not old or old.groups() != ("no-field", "________"):
        raise SystemExit("FAIL: expected the old script to fill nothing, got " + log)
    print("PASS red: build 1874's script answers no-field and every box stays empty")
    if not new or new.groups() != ("filled", CODE.replace("-", "")):
        raise SystemExit("FAIL: the new script did not fill the eight boxes: " + log)
    print("PASS green: the new script answers filled and the eight boxes hold the code")

    # The real screens: one press on the sign-in button, nothing else is pressed here.
    start("flow", stand.base)
    button = wait("the sign-in button", lambda: next((n for n in nodes(screen())  # buttons are drawn in capitals
                                                    if n.get("text", "").upper() == "GITHUB 로그인"
                                                    and n.get("class", "").endswith("Button")), None), stand=stand)
    tap(button)
    wait("the approval page to open by itself and send the code", lambda: stand.approved == CODE, stand=stand)
    print("PASS flow: the page opened without a second press and received the whole code after a change without a load")

    def listed():
        all_nodes = nodes(screen())
        rows = {n.get("text"): n.get("checked") for n in all_nodes if n.get("text") in REPOSITORIES}
        return rows if len(rows) == len(REPOSITORIES) else None

    rows = wait("the repository list", listed, stand=stand)
    if set(rows.values()) != {"true"}:
        raise SystemExit("FAIL: not every repository is ticked: %r" % rows)
    print("PASS flow: the repository list is in front with all %d ticked" % len(rows))

    # Every label unknown: the page stays open, the app presses nothing, the person's own tap still signs in and saves.
    stand.manual, stand.approved = True, None
    start("flow", stand.base)
    tap(wait("the sign-in button again", lambda: next((n for n in nodes(screen()) if n.get("text", "").upper() == "GITHUB 로그인"
                                                        and n.get("class", "").endswith("Button")), None), stand=stand))
    def unknown_button():
        return next((n for n in nodes(screen()) if n.get("text", "").lower() == "weiter zzz"), None)
    wait("the unknown button", unknown_button, stand=stand)
    time.sleep(10)
    if stand.approved is not None:
        raise SystemExit("FAIL: the app pressed a button whose label it does not know")
    # Reacquire current screen evidence after the negative-observation interval.
    button = wait("the unknown button before the person's tap", unknown_button, stand=stand)
    if stand.approved is not None:
        raise SystemExit("FAIL: the app pressed a button whose label it does not know")
    tap(button)
    wait("the code after the person's own tap", lambda: stand.approved == CODE, stand=stand)
    wait("the repository list after a manual tap", listed, stand=stand)
    print("PASS manual: an unknown label is left to the person, and the sign-in still completes")


def self_test():
    stand = Stand()
    threading.Thread(target=stand.serve_forever, daemon=True).start()

    def post(path):
        return json.load(urllib.request.urlopen(urllib.request.Request(stand.base + path, data=b"x=1"), timeout=10))

    assert post("/login/device/code")["user_code"] == CODE
    assert post("/trace?what=load&at=%2Flogin") == {} and stand.trail[-1].endswith("what=load&at=/login")
    assert post("/login/oauth/access_token") == {"error": "authorization_pending"}
    urllib.request.urlopen(stand.base + "/approve?code=" + CODE, timeout=10).read()
    assert post("/login/oauth/access_token")["access_token"].startswith("ghu_")
    assert "user-code-" in urllib.request.urlopen(stand.base + "/login/device", timeout=10).read().decode()
    stand.shutdown()
    print("PASS: the stand-in answers the device flow and serves the nine-box page")


if __name__ == "__main__":
    run(sys.argv[1]) if sys.argv[1:] else self_test()
