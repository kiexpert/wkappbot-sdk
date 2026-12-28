"""Extract only the release-pinned preflight hook and the reader it loads; never install npm packages or run installers.

The hook sources wkharness-lite-gate.sh from beside itself. Without that file it reads only the first 2000 bytes.
"""
import hashlib
import io
import pathlib
import sys
import tarfile
import urllib.request

URL = "https://registry.npmjs.org/wkappbot-code/-/wkappbot-code-1.2.10.tgz"
PACKAGE_SHA512 = "6a95b6b4065616efa06e5a24234aa8784f01212f4f8ab593a27adcbd196cdbc8acad1af082b874d0404f4d211e30a9c7d6f7da2e93dfffcc2962c5303391d2f3"
HOOK_SHA256 = "49abade4034aec9bad6c773cd5ff62ee198e26681764a0733a3fbd12753fff5e"
COMPANION_SHA256 = "3bd9eb5cf81c418e063b51a97d02c7e147f36c3b6727b023d9016b87b7292bfa"

LOADER = r"""var process = { env: {}, platform: "android", cwd: function () { return process.env.HOME || "/"; } };
var __mods = {};
function __def(name, factory) { __mods[name] = { factory: factory }; }
function __none(what) { return function () { throw new Error("not readable here: " + what); }; }
function __norm(p) {
  var out = [];
  p.split("/").forEach(function (s) { if (s === "..") out.pop(); else if (s && s !== ".") out.push(s); });
  return "/" + out.join("/");
}
var __path = {
  sep: "/",
  basename: function (p) { return String(p).replace(/\/+$/, "").replace(/^.*\//, ""); },
  dirname: function (p) { var d = String(p).replace(/\/+$/, "").replace(/\/[^\/]*$/, ""); return d || "/"; },
  isAbsolute: function (p) { return String(p).charAt(0) === "/"; },
  join: function () { return __norm(Array.prototype.join.call(arguments, "/")); },
  resolve: function () {
    var r = process.cwd();
    Array.prototype.forEach.call(arguments, function (a) { r = String(a).charAt(0) === "/" ? String(a) : r + "/" + a; });
    return __norm(r);
  },
  relative: function (from, to) {
    var a = __norm(from).split("/").filter(Boolean), b = __norm(to).split("/").filter(Boolean), i = 0;
    while (i < a.length && a[i] === b[i]) i++;
    return a.slice(i).map(function () { return ".."; }).concat(b.slice(i)).join("/");
  }
};
function require(name) {
  if (name === "./contract") return { wkLap: function () {} };
  if (name === "path") return __path;
  if (name === "fs") return { existsSync: __none("fs"), lstatSync: __none("fs"), statSync: __none("fs") };
  if (name === "child_process") return { spawnSync: __none("process"), execFileSync: __none("process") };
  var m = __mods[name];
  if (!m) throw new Error("no module " + name);
  if (!m.module) { m.module = { exports: {} }; m.factory(m.module, m.module.exports, require); }
  return m.module.exports;
}
"""
ENTRY = r"""
function __quoted(word) { return "'" + String(word).replace(/'/g, "'\\''") + "'"; }
function wkJudge(command, cwd) {
  process.env.HOME = cwd;
  var extra = require("./risk-extra").riskExtra;
  function floor(text) { return extra("Bash", { command: text }, cwd, shellSegments); }
  var why = require("./lite-pre-risk").risk(command, cwd) || floor(command) ||
    // riskExtra does not look inside $( ) or backquotes: the harness's own reader finds those commands for it.
    require("./shell-judge").judge(command, function (words) { return floor(words.map(__quoted).join(" ")); });
  return String(why || "");
}
"""

with urllib.request.urlopen(URL, timeout=45) as response:
    package = response.read(24 * 1024 * 1024 + 1)
if len(package) > 24 * 1024 * 1024 or hashlib.sha512(package).hexdigest() != PACKAGE_SHA512:
    raise SystemExit("wkappbot-code package integrity check failed")
with tarfile.open(fileobj=io.BytesIO(package), mode="r:gz") as tgz:
    harness = tgz.extractfile("package/harness/wk-harness-min.tar.gz").read()
with tarfile.open(fileobj=io.BytesIO(harness), mode="r:gz") as tgz:
    hook = tgz.extractfile("./tools/wkharness-lite.sh").read()
    companion = tgz.extractfile("./tools/wkharness-lite-gate.sh").read()
    # The long-command judge: the harness's own JS risk floor, for the app's QuickJS (no node on the phone).
    rules = {name: tgz.extractfile("./tools/wkjs/%s.js" % name).read().decode()
             for name in ("lite-pre-risk", "shell-judge", "shell-read", "risk-extra")}
with tarfile.open(fileobj=io.BytesIO(package), mode="r:gz") as tgz:
    wk_hook = tgz.extractfile("package/lib/wk-hook.js").read().decode()
if hashlib.sha256(hook).hexdigest() != HOOK_SHA256:
    raise SystemExit("wkappbot-code hook integrity check failed")
if hashlib.sha256(companion).hexdigest() != COMPANION_SHA256:
    raise SystemExit("wkappbot-code hook companion integrity check failed")

def long_judge():
    """One script for QuickJS: the pinned rule files as they are, a small require(), and wkJudge(command, cwd).

    There is no filesystem or process here: a rule that has to look at one throws, and the gate refuses the command.
    """
    start = wk_hook.index("const SHELL_NAME_RE")
    body = wk_hook.index("export function shellSegments", start)
    segments = wk_hook[start:wk_hook.index("\n}\n", body) + 3].replace("export function", "function")
    parts = [LOADER]
    for name, source in rules.items():
        if source.startswith("#!"):
            source = source[source.index("\n") + 1:]
        parts.append('__def("./%s", function (module, exports, require) {\n%s\n});\n' % (name, source))
    parts.append(segments)
    parts.append(ENTRY)
    return "".join(parts)


target = pathlib.Path(sys.argv[1])
target.mkdir(parents=True, exist_ok=True)
(target / "wkharness-lite.sh").write_bytes(hook)
(target / "wkharness-lite-gate.sh").write_bytes(companion)
(target / "wkharness-long.js").write_text(long_judge(), encoding="utf-8")
print("PASS: pinned wkappbot-code 1.2.10 shell guard integrity")
