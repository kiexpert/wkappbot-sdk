// WKAppBot core: the MCP tool registry and the tool logic. It runs in the app's embedded JS engine and may call only
// host.call(op, jsonArgs) and host.apiVersion(); every native capability is a host op (HostApi.kt). Replacing this script
// updates the tools without reinstalling the APK. Contract with the host: core.selftest() -> "ok", core.toolsList() -> JSON
// array of MCP tool objects, core.callTool(name, argsJson) -> JSON {"content":[{"type":"text","text":...}],"isError":bool}.
var CORE_VERSION = "1.0.0";

var GLOBAL_ACTIONS = ["back", "home", "recents", "notifications", "quick_settings", "power_dialog", "lock_screen"];
var PORTAL_URLS = ["https://chatgpt.com/plugins", "https://platform.openai.com/apps", "https://platform.openai.com/plugins"];

function str(description) {
  return description ? { type: "string", description: description } : { type: "string" };
}

var LABEL = str("Folder label: documents (default), downloads, or any name you choose");

// name, description, input properties, and the host op the tool maps to (a tool with a HANDLERS entry needs no op).
var TOOLS = [
  { name: "wkappbot_cli", description: "Run a wkappbot command line (everything after `wkappbot`) on the phone AppBot, e.g. `a11y tree`, `a11y click \"Settings\"`, `a11y type <text> <target> <package> <window-id>`, `global back`, `skill search android a11y`. Accepts a string or an argv array.",
    props: { args: { oneOf: [{ type: "string" }, { type: "array", items: { type: "string" } }] } } },
  { name: "a11y_tree", description: "Dump the active window as a JSON tree", props: {}, op: "a11y.tree" },
  { name: "a11y_find", description: "Find nodes by text, desc or id", props: { query: str() }, op: "a11y.find" },
  { name: "a11y_click", description: "Click the first clickable node matching text", props: { query: str() }, op: "a11y.click" },
  { name: "a11y_type", description: "Set text on one exact editable node after inspecting packageName and windowId", props: { text: str(), target: str(), packageName: str(), windowId: { type: "integer" } }, op: "a11y.type" },
  { name: "a11y_scroll", description: "Scroll the first scrollable node", props: { forward: { type: "boolean" } }, op: "a11y.scroll" },
  { name: "global_action", description: "System action: back, home, recents, notifications, quick_settings, power_dialog, lock_screen",
    props: { name: { type: "string", enum: GLOBAL_ACTIONS } }, op: "a11y.global" },
  { name: "open_portal", description: "Open the official ChatGPT Plugins or OpenAI Platform Apps registration page",
    props: { url: { type: "string", enum: PORTAL_URLS } }, op: "a11y.portal" },
  { name: "ime_type", description: "Type text via AppBot IME (requires IME to be active keyboard)",
    props: { text: str(), compose: { type: "boolean", default: false } }, op: "ime.type" },
  { name: "ime_key", description: "Send a key event via AppBot IME (ENTER, DEL, TAB, SPACE, BACK, DPAD_UP, DPAD_DOWN, DPAD_LEFT, DPAD_RIGHT) or a numeric keycode",
    props: { key: str() }, op: "ime.key" },
  { name: "saf_grant", description: "Open the system folder picker once so the owner grants a folder (Documents or Download); the grant persists",
    props: { label: LABEL }, op: "saf.grant" },
  { name: "saf_revoke", description: "Revoke a persisted folder grant; the next saf call asks for a new grant", props: { label: LABEL }, op: "saf.revoke" },
  { name: "saf_list", description: "List a granted folder, or the saved grants when no label is given; needsGrant true means call saf_grant",
    props: { label: LABEL, path: str("Slash path below the granted folder; empty = its root") }, op: "saf.list" },
  { name: "saf_read", description: "Read a text file (UTF-8, first 256 KiB) from a granted folder; a binary file (PNG, JPEG, GIF, WebP, PDF, ...) answers ok:false error:\"binary_file\" with format, mime, bytes, image width/height and a media_ocr / media_read hint",
    props: { label: LABEL, path: str("Slash path of the file") }, op: "saf.read" },
  { name: "saf_write", description: "Write a text file (UTF-8) into a granted folder, creating folders; replaces existing content",
    props: { label: LABEL, path: str("Slash path of the file"), text: str("File content") }, op: "saf.write" },
  { name: "perm_status", description: "Show granted, denied or not_required for notifications and media read permissions", props: {}, op: "perm.status" },
  { name: "perm_request", description: "Open the one-tap system dialog for a runtime permission: notifications, media_images, media_video, media_audio",
    props: { name: str("notifications, media_images, media_video or media_audio") }, op: "perm.request" },
  { name: "core_status", description: "Show the host API version, the running core version and where it came from, and the last update check", props: {}, op: "core.status" },
  { name: "core_check", description: "Check for a signed core update now; it is switched to atomically, or refused with the reason and the running core stays",
    props: { url: str("Debug builds only: base URL holding manifest.json"), trustKey: str("Debug builds only: base64 DER public key to trust for this run") }, op: "core.check" }
];

var DESTRUCTIVE = { a11y_click: 1, a11y_type: 1, global_action: 1, wkappbot_cli: 1, ime_type: 1, ime_key: 1, saf_write: 1, saf_revoke: 1 };

function annotations(name) {
  var readOnly = name === "a11y_tree" || name === "a11y_find";
  return { readOnlyHint: readOnly, destructiveHint: DESTRUCTIVE[name] === 1, openWorldHint: !readOnly };
}

function reply(text, isError) {
  return { text: String(text), isError: isError === true };
}

function fromHost(op, args) {
  var r = JSON.parse(host.call(op, JSON.stringify(args || {})));
  return { text: r.text, isError: r.isError === true };
}

function findTool(name) {
  for (var i = 0; i < TOOLS.length; i++) {
    if (TOOLS[i].name === name) return TOOLS[i];
  }
  return null;
}

// The shell-like tokenizer of the wkappbot_cli tool: quotes group words, an argv array passes through.
function argvOf(raw) {
  if (Array.isArray(raw)) return raw.map(String);
  var out = [];
  var cur = "";
  var q = "";
  var has = false;
  var s = raw === undefined || raw === null ? "" : String(raw);
  for (var i = 0; i < s.length; i++) {
    var ch = s.charAt(i);
    if (q !== "") {
      if (ch === q) q = ""; else cur += ch;
    } else if (ch === '"' || ch === "'") {
      q = ch;
      has = true;
    } else if (/\s/.test(ch)) {
      if (cur.length > 0 || has) out.push(cur);
      cur = "";
      has = false;
    } else {
      cur += ch;
    }
  }
  if (cur.length > 0 || has) out.push(cur);
  return out;
}

// name -> function(args) returning {text, isError}. A core update adds a tool here, or replaces one.
var HANDLERS = {};

// The CLI surface the core answers, one line per verb, for `help`. Verbs the app answers itself come from host op cli.verbs.
var CORE_CLI_VERBS = [
  "a11y tree|find <text>|click <text>|type <text> [target]|scroll [back]",
  "global <back|home|recents|notifications|quick_settings|power_dialog|lock_screen>",
  "portal <url>",
  "file list [dir] | read <path> | write <path> <text> | glob <pattern> | grep <regex> <file-or-dir>   [--label name, default documents]",
  "suggest <text> | suggest list   (pending suggestions in documents/wkappbot.hq/suggestions.jsonl)",
  "exec python3 -c <code> | exec node -e <code> | exec python3|node <script>   (run by the app, 30 s limit; python3 and node: arm64 builds)",
  "git <verb>   (owner Git and Actions are answered by the app; see their usage with `git`)",
  "skill search <words> | read <id> [--keep FRAGMENT] | list [app]   (answered by the gateway)",
  "reflex <words>   (reflex lookup over skill steps; answered by the gateway)",
  "help, version"
];

var HQ_LABEL = "documents";
var SUGGEST_PATH = "wkappbot.hq/suggestions.jsonl";
var READ_CAP = 4 * 1024 * 1024;

function hostJson(op, args) {
  var r = fromHost(op, args);
  var j = null;
  try { j = JSON.parse(r.text); } catch (e) { j = null; }
  return { r: r, j: j };
}

// Whole text of one file through saf.read pages; {text} or {error} (the saf answer as text, needsGrant kept).
function readAll(label, path) {
  var out = "";
  var offset = 0;
  for (var guard = 0; guard < 64; guard++) {
    var h = hostJson("saf.read", { label: label, path: path, offset: offset });
    if (!h.j || h.j.ok !== true) return { error: h.r.text };
    out += h.j.text || "";
    if (h.j.truncated !== true || out.length > READ_CAP) return { text: out, cut: h.j.truncated === true };
    offset = h.j.nextOffset;
  }
  return { text: out, cut: true };
}

// `--label name` anywhere in argv: returns {label, rest} with the flag removed.
function takeLabel(argv) {
  var rest = [];
  var label = HQ_LABEL;
  for (var i = 0; i < argv.length; i++) {
    if (argv[i].toLowerCase() === "--label" && i + 1 < argv.length) { label = argv[i + 1].toLowerCase(); i++; }
    else rest.push(argv[i]);
  }
  return { label: label, rest: rest };
}

function globRegex(pattern) {
  var s = "^";
  for (var i = 0; i < pattern.length; i++) {
    var ch = pattern.charAt(i);
    if (ch === "*") s += ".*";
    else if (ch === "?") s += ".";
    else s += ch.replace(/[.+^${}()|[\]\\\/-]/g, "\\$&");
  }
  return new RegExp(s + "$", "i");
}

function splitDir(p) {
  var i = p.lastIndexOf("/");
  return i >= 0 ? { dir: p.substring(0, i), name: p.substring(i + 1) } : { dir: "", name: p };
}

function grepText(re, path, text, hits) {
  var lines = text.split(/\r?\n/);
  for (var i = 0; i < lines.length && hits.length < 500; i++) {
    if (re.test(lines[i])) hits.push(path + ":" + (i + 1) + ": " + lines[i]);
  }
}

var FILE_USAGE = "usage: file list [dir] | read <path> | write <path> <text> | glob <pattern> | grep <regex> <file-or-dir>   [--label name]";

function fileCli(argv) {
  var t = takeLabel(argv.slice(1));
  var verb = (t.rest[0] || "").toLowerCase();
  var a = t.rest.slice(1);
  var label = t.label;
  if (verb === "list") return fromHost("saf.list", { label: label, path: a[0] || "" });
  if (verb === "read") {
    if (!a[0]) return reply(FILE_USAGE, true);
    var rd = readAll(label, a[0]);
    if (rd.error !== undefined) return reply(rd.error, true);
    return reply(rd.cut ? rd.text + "\n[file cut at " + READ_CAP + " characters]" : rd.text, false);
  }
  if (verb === "write") {
    if (!a[0] || a.length < 2) return reply(FILE_USAGE, true);
    return fromHost("saf.write", { label: label, path: a[0], text: a.slice(1).join(" ") });
  }
  if (verb === "glob") {
    if (!a[0]) return reply(FILE_USAGE, true);
    var g = splitDir(a[0]);
    var ls = hostJson("saf.list", { label: label, path: g.dir });
    if (!ls.j || ls.j.ok !== true) return reply(ls.r.text, true);
    var re = globRegex(g.name);
    var matched = (ls.j.entries || []).filter(function (e) { return re.test(e.name || ""); });
    return reply(JSON.stringify({ ok: true, label: label, path: g.dir, pattern: g.name, entries: matched }), false);
  }
  if (verb === "grep") {
    if (!a[0] || !a[1]) return reply(FILE_USAGE, true);
    var rx;
    try { rx = new RegExp(a[0], "i"); } catch (e) { return reply("bad regex: " + e.message, true); }
    var hits = [];
    var dir = hostJson("saf.list", { label: label, path: a[1] });
    if (dir.j && dir.j.ok === true) {
      var files = (dir.j.entries || []).filter(function (e) { return e.dir !== true; }).slice(0, 50);
      for (var i = 0; i < files.length; i++) {
        var p = a[1].replace(/\/+$/, "") + "/" + files[i].name;
        var f = readAll(label, p);
        if (f.text !== undefined) grepText(rx, p, f.text, hits);
      }
    } else {
      var one = readAll(label, a[1]);
      if (one.error !== undefined) return reply(one.error, true);
      grepText(rx, a[1], one.text, hits);
    }
    return reply(hits.length ? hits.join("\n") : "no match", false);
  }
  return reply(FILE_USAGE, true);
}

function suggestRows() {
  var rd = readAll(HQ_LABEL, SUGGEST_PATH);
  if (rd.error !== undefined) {
    var j = null;
    try { j = JSON.parse(rd.error); } catch (e) { j = null; }
    // A missing file is an empty list; a missing grant or any other failure is reported as it is.
    if (j && j.needsGrant !== true && /not found|no such|missing|does not exist/i.test(String(j.error || ""))) return { rows: [], raw: "" };
    return { error: rd.error };
  }
  var rows = [];
  var lines = rd.text.split(/\r?\n/);
  for (var i = 0; i < lines.length; i++) {
    if (!lines[i].trim()) continue;
    try { rows.push(JSON.parse(lines[i])); } catch (e) { /* a broken line is kept in the file, skipped here */ }
  }
  return { rows: rows, raw: rd.text };
}

function pending(rows) {
  return rows.filter(function (r) { return r && r.status !== "done" && r.status !== "archived" && r.review_status !== "done"; });
}

function suggestCli(argv) {
  var sub = (argv[1] || "").toLowerCase();
  if (argv.length < 2) return reply("usage: suggest <text> | suggest list", true);
  var s = suggestRows();
  if (s.error !== undefined) return reply(s.error, true);
  if (argv.length === 2 && (sub === "list" || sub === "ls")) {
    var p = pending(s.rows);
    if (!p.length) return reply("no pending suggestions", false);
    return reply(p.map(function (r, i) { return (i + 1) + ". [" + (r.ts || "?") + "] " + String(r.text || "").split("\n")[0]; }).join("\n"), false);
  }
  var text = argv.slice(1).join(" ").trim();
  if (!text) return reply("usage: suggest <text> | suggest list", true);
  var row = JSON.stringify({ ts: new Date().toISOString(), from: "android", text: text, status: "pending" });
  var body = s.raw && !/\n$/.test(s.raw) ? s.raw + "\n" + row + "\n" : s.raw + row + "\n";
  var w = hostJson("saf.write", { label: HQ_LABEL, path: SUGGEST_PATH, text: body });
  if (!w.j || w.j.ok !== true) return reply(w.r.text, true);
  return reply("suggestion " + (pending(s.rows).length + 1) + " added to " + HQ_LABEL + "/" + SUGGEST_PATH, false);
}

function helpText() {
  var host = fromHost("cli.verbs", {});
  var lines = ["wkappbot_cli verbs (the core):"].concat(CORE_CLI_VERBS.map(function (l) { return "  " + l; }));
  if (!host.isError && host.text) lines = lines.concat(["verbs the app answers itself:"], host.text.split("\n").map(function (l) { return "  " + l; }));
  return lines.join("\n");
}

HANDLERS.wkappbot_cli = function (args) {
  var argv = argvOf(args.args);
  var a0 = (argv[0] || "").toLowerCase();
  var a1 = (argv[1] || "").toLowerCase();
  var rest = argv.slice(2).join(" ");
  if (a0 === "a11y" && a1 === "tree") return fromHost("a11y.tree", {});
  if (a0 === "a11y" && a1 === "find") return fromHost("a11y.find", { query: rest });
  if (a0 === "a11y" && a1 === "click") return fromHost("a11y.click", { query: rest });
  if (a0 === "a11y" && a1 === "type") {
    // exact identity (6 words) = the strict write; `a11y type <text> [target]` = the undirected path (types the unique match, asks for a ref when several match)
    if (argv.length === 6 && /^\d+$/.test(argv[5])) return fromHost("a11y.type", { text: argv[2], target: argv[3], packageName: argv[4], windowId: Number(argv[5]) });
    if (argv.length === 3 || argv.length === 4) return fromHost("a11y.type", argv.length === 4 ? { text: argv[2], target: argv[3] } : { text: argv[2] });
    return reply("usage: a11y type <text> [target] | a11y type <text> <exact-target> <package-name> <window-id>", true);
  }
  if (a0 === "a11y" && a1 === "scroll") return fromHost("a11y.scroll", { forward: (argv[2] || "").toLowerCase() !== "back" });
  if (a0 === "global" && argv[1] !== undefined) return fromHost("a11y.global", { name: argv[1] });
  if (a0 === "portal" && argv[1] !== undefined) return fromHost("a11y.portal", { url: argv[1] });
  if (a0 === "file") return fileCli(argv);
  if (a0 === "suggest") return suggestCli(argv);
  if (a0 === "help" || a0 === "--help" || a0 === "-h") return reply(helpText(), false);
  if (a0 === "git") {
    return reply("git on the phone is answered by the app: git login | branch-create [BRANCH] | file-write FILE CONTENT | file-edit FILE OLD NEW | commit FILE MESSAGE | push [BRANCH] (owner Git, after owner opt-in), git actions status|wait kiexpert/wkappbot-sdk RUN_ID [--expect-sha SHA], git pr search OWNER/REPO QUERY [--state open|closed|all] [--limit N] (public PR search via Android host). Not on the core: " + argv.join(" "), true);
  }
  if (a0 === "skill" || a0 === "reflex") {
    return reply(a0 + " is answered by the gateway (/skills/mcp or /mcp); update the gateway if you see this.", true);
  }
  return reply("unsupported command: " + argv.join(" ") + ". Run `help` for the verb list.", true);
};

// BEGIN harness-core (generated by scripts/sync-harness-core.py from services/wksig/src/harness-core.js; do not edit here)
var harnessCore = (function () {
// harness-core: the tool-call guard decisions as one pure function (no fs, no process, no clock), so the same module runs where the call lands:
// the Cloudflare Worker, and the AppBot app (embedded in the signed JS core, so a core OTA updates the gate without an APK release).
// STUB until the kih extraction (1211a) lands: this file is the ONE source; android-appbot/scripts/sync-harness-core.py copies it into core.js and a
// unit test fails when they differ. Replace this file with the real module; the call contract below is fixed.
//   decide({ tool, args, caller, recentRows }) -> { verdict: "allow" | "warn" | "block", text: string, skill: string | null }
// Rules of the stub: (1) test-only block: any call with args.__harness_test_block === true; (2) the ONE warn: a write-like call whose path argument
// sits in a place Android may purge or replace (cacheDir, cacheDir/tmp, the install dir). No folder layout is enforced anywhere else.
const HARNESS_CORE_VERSION = "stub-1";
const PURGEABLE = /(^|\/)(cache|code_cache)(\/|$)|\/data\/app\/|\/data\/(user\/\d+|data)\/[^/]+\/(cache|code_cache)(\/|$)|^cacheDir(\/|$)|\/Android\/data\/[^/]+\/cache(\/|$)/;
const WRITE_LIKE = /(write|clone|git|save|create|mkdir|download|init|commit|checkout|push|pull|touch|copy|move|install|extract|unzip|store)/i;
function stringsOf(v, out) {
  if (typeof v === "string") out.push(v);
  else if (Array.isArray(v)) v.forEach(x => stringsOf(x, out));
  else if (v && typeof v === "object") Object.values(v).forEach(x => stringsOf(x, out));
  return out;
}
function decide({ tool, args }) {
  if (args && args.__harness_test_block === true) return { verdict: "block", text: "harness-core test rule: this call is blocked.", skill: "harness-test" };
  const all = stringsOf(args ?? {}, []);
  const writeLike = WRITE_LIKE.test(String(tool || "")) || all.some(s => /^(clone|init|git|commit|push|pull|checkout)$/i.test(s));
  if (writeLike && all.some(s => PURGEABLE.test(s))) {
    return { verdict: "warn", text: "Repo or work files written here may be purged or replaced by Android (cacheDir, cacheDir/tmp or the install dir) and be lost. Documents, Download or any folder of your own is safer. This call is not blocked.", skill: "storage-purgeable-path" };
  }
  return { verdict: "allow", text: "", skill: null };
}
return { decide: decide, version: HARNESS_CORE_VERSION };
})();
// END harness-core

// BEGIN budget-core (generated by scripts/sync-harness-core.py from services/wksig/src/budget-core.js; do not edit here)
var budgetCore = (function () {
// budget-core: the tool-output budget as one pure function (no fs, no process, no clock, no TextEncoder: it runs inside the QuickJS core).
// ONE source: android-appbot/scripts/sync-harness-core.py embeds it in the signed JS core, so a core OTA updates the output stage without an APK release.
//   budget({ text, budget, keep }) -> { text, truncated, bytes, dropped }
// text is one tool result text. `budget` (UTF-8 bytes, default 6000, clamped 200..4000000) is what the KEPT content may use; the dropped marker is on top
// of it (at most MARKER_ALLOWANCE bytes). `keep` is a list of terms (case-insensitive): parts containing a term are kept first.
// JSON text stays JSON: long strings are shortened, long arrays/objects lose their lowest-value items, each cut marked in place. Anything else is
// cut into parts (lines, long lines at , ; } ] or every 160 chars): the first part, the last part and keep-term parts win, the rest by position.
const BUDGET_CORE_VERSION = "budget-1";
const DEFAULT_BUDGET = 6000;
const MARKER_ALLOWANCE = 240;

function bytesOf(s) {
  let n = 0;
  for (let i = 0; i < s.length; i++) {
    const c = s.charCodeAt(i);
    if (c < 0x80) n += 1;
    else if (c < 0x800) n += 2;
    else if (c >= 0xd800 && c <= 0xdbff) { n += 4; i++; }
    else n += 3;
  }
  return n;
}
// the longest prefix of s that fits in max bytes, never splitting a code point
function headBytes(s, max) {
  let n = 0, out = "";
  for (const ch of s) {
    const b = bytesOf(ch);
    if (n + b > max) break;
    n += b; out += ch;
  }
  return out;
}
function clampBudget(b) {
  const n = typeof b === "number" && isFinite(b) ? Math.floor(b) : DEFAULT_BUDGET;
  return Math.min(4000000, Math.max(200, n));
}
function normKeep(keep) {
  const list = typeof keep === "string" ? [keep] : Array.isArray(keep) ? keep : [];
  return list.filter(k => typeof k === "string" && k.length > 0).map(k => k.toLowerCase()).slice(0, 32);
}
function hits(s, terms) {
  if (!terms.length) return false;
  const l = s.toLowerCase();
  return terms.some(t => l.indexOf(t) >= 0);
}

// A value small enough to be part of an item's identity or contract (ids, flags, counts, short names): a cut never drops these from a kept item.
function isSmallScalar(v) {
  return v === null || typeof v === "boolean" || typeof v === "number" || (typeof v === "string" && bytesOf(v) <= 48);
}

// lim = { str: max bytes of one string, arr: max items of one array, obj: max NON-small keys of one object (Infinity = keep all) }
function shrink(v, lim, terms, stat) {
  if (typeof v === "string") {
    if (bytesOf(v) <= lim.str) return v;
    stat.strings++;
    const low = v.toLowerCase();
    let at = -1;
    for (const t of terms) { const i = low.indexOf(t); if (i >= 0 && (at < 0 || i < at)) at = i; }
    if (at > lim.str / 2) {
      const start = Math.max(0, at - Math.floor(lim.str / 4));
      const piece = headBytes(v.slice(start), lim.str);
      return "…[" + start + " chars]" + piece + "…[+" + (v.length - start - piece.length) + "]";
    }
    const piece = headBytes(v, lim.str);
    return piece + "…[+" + (v.length - piece.length) + "]";
  }
  if (Array.isArray(v)) {
    const chosen = new Set();
    if (v.length > lim.arr) {
      v.forEach((x, i) => { if (chosen.size < lim.arr && hits(JSON.stringify(x), terms)) chosen.add(i); });
      for (let i = 0; i < v.length && chosen.size < lim.arr; i++) chosen.add(i);
    }
    const out = [];
    let gap = 0;
    v.forEach((x, i) => {
      if (v.length <= lim.arr || chosen.has(i)) {
        if (gap) { out.push("…[" + gap + " items dropped]"); stat.items += gap; gap = 0; }
        out.push(shrink(x, lim, terms, stat));
      } else gap++;
    });
    if (gap) { out.push("…[" + gap + " items dropped]"); stat.items += gap; }
    return out;
  }
  if (v && typeof v === "object") {
    const keys = Object.keys(v);
    const chosen = new Set(keys.filter(k => isSmallScalar(v[k])));
    let room = lim.obj;
    keys.forEach(k => { if (!chosen.has(k) && room > 0 && hits(k + JSON.stringify(v[k]), terms)) { chosen.add(k); room--; } });
    keys.forEach(k => { if (!chosen.has(k) && room > 0) { chosen.add(k); room--; } });
    const out = {};
    let dropped = 0;
    keys.forEach(k => {
      if (chosen.has(k)) out[k] = shrink(v[k], lim, terms, stat);
      else dropped++;
    });
    if (dropped) { out["_dropped_keys"] = dropped; stat.items += dropped; }
    return out;
  }
  return v;
}

// Cut order: shorten long strings and drop trailing array items first; only when that is not enough drop the big (non-small) keys of objects.
function jsonBudget(parsed, limit, terms, total) {
  const lim = { str: 4000, arr: 400, obj: Infinity };
  for (let round = 0; round < 24; round++) {
    const stat = { strings: 0, items: 0 };
    const shrunk = shrink(parsed, lim, terms, stat);
    const bare = JSON.stringify(shrunk);
    if (bytesOf(bare) <= limit) {
      const note = { cut: { strings: stat.strings, items: stat.items, from: total, limit: limit }, hint: "pass budget=<bytes> or keep=[terms] for more" };
      if (Array.isArray(shrunk)) shrunk.push(note); else shrunk["_budget"] = note;
      return { text: JSON.stringify(shrunk), truncated: true, dropped: { strings: stat.strings, items: stat.items } };
    }
    lim.str = Math.max(8, lim.str >> 1);
    lim.arr = Math.max(1, lim.arr >> 1);
    if (round >= 8) lim.obj = lim.obj === Infinity ? 64 : Math.max(0, lim.obj >> 1);
  }
  return null;
}

function partsOf(text) {
  const out = [];
  for (const line of text.split("\n")) {
    const withNl = line + "\n";
    if (line.length <= 160) { out.push(withNl); continue; }
    let cur = "";
    for (const ch of withNl) {
      cur += ch;
      if (cur.length >= 160 || (cur.length >= 60 && ",;}]".indexOf(ch) >= 0)) { out.push(cur); cur = ""; }
    }
    if (cur) out.push(cur);
  }
  return out;
}

function textBudget(text, limit, terms, total) {
  const parts = partsOf(text);
  const size = parts.map(bytesOf);
  const GAP = "⋯\n", GAPB = bytesOf(GAP);
  const order = parts.map((p, i) => i).sort((a, b) => score(b) - score(a) || a - b);
  function score(i) {
    return (hits(parts[i], terms) ? 1e6 : 0) + (i === 0 ? 5e5 : 0) + (i === parts.length - 1 ? 1e5 : 0) + 1000 / (1 + i);
  }
  let room = limit, keptSet = null, outText = "";
  for (let attempt = 0; attempt < 8; attempt++) {
    keptSet = new Set();
    let used = 0;
    for (const i of order) { if (used + size[i] <= room) { keptSet.add(i); used += size[i]; } }
    outText = ""; let gaps = 0, prev = -1;
    for (let i = 0; i < parts.length; i++) {
      if (!keptSet.has(i)) continue;
      if (i !== prev + 1 && (prev >= 0 || i > 0)) { outText += GAP; gaps++; }
      outText += parts[i]; prev = i;
    }
    if (prev !== parts.length - 1) { outText += GAP; gaps++; }
    const over = bytesOf(outText) - limit;
    if (over <= 0) break;
    room -= over + GAPB;
    if (room < 0) { room = 0; }
  }
  if (bytesOf(outText) > limit) outText = headBytes(outText, limit);
  const droppedParts = parts.length - keptSet.size;
  const droppedBytes = total - bytesOf(outText.split(GAP).join(""));
  const footer = "[budget: kept " + keptSet.size + " of " + parts.length + " parts, dropped " + Math.max(0, droppedBytes) + " bytes; pass budget=<bytes> or keep=[terms] for more]";
  return { text: outText + footer, truncated: true, dropped: { parts: droppedParts, bytes: Math.max(0, droppedBytes) } };
}

function budget({ text, budget: b, keep }) {
  const s = typeof text === "string" ? text : String(text);
  const limit = clampBudget(b);
  const terms = normKeep(keep);
  const total = bytesOf(s);
  if (total <= limit) return { text: s, truncated: false, bytes: total, dropped: null };
  let parsed;
  try { parsed = JSON.parse(s); } catch (e) { parsed = undefined; }
  if (parsed !== null && typeof parsed === "object") {
    const r = jsonBudget(parsed, limit, terms, total);
    if (r) return { text: r.text, truncated: true, bytes: bytesOf(r.text), dropped: r.dropped };
  }
  const r = textBudget(s, limit, terms, total);
  return { text: r.text, truncated: true, bytes: bytesOf(r.text), dropped: r.dropped };
}
return { budget: budget, version: BUDGET_CORE_VERSION };
})();
// END budget-core

var core = {
  version: function () {
    return CORE_VERSION;
  },
  toolsList: function () {
    var out = [];
    for (var i = 0; i < TOOLS.length; i++) {
      var t = TOOLS[i];
      out.push({ name: t.name, description: t.description, inputSchema: { type: "object", properties: t.props || {} }, annotations: annotations(t.name) });
    }
    return JSON.stringify(out);
  },
  callTool: function (name, argsJson) {
    var args = {};
    try {
      args = argsJson ? JSON.parse(argsJson) : {};
    } catch (e) {
      return JSON.stringify({ content: [{ type: "text", text: "bad arguments: " + e.message }], isError: true });
    }
    var r;
    if (HANDLERS[name]) {
      r = HANDLERS[name](args);
    } else {
      var t = findTool(name);
      r = t && t.op ? fromHost(t.op, args) : reply("unknown tool: " + name, true);
    }
    return JSON.stringify({ content: [{ type: "text", text: r.text }], isError: r.isError });
  },
  // The harness gate: the host sends {tool,args,caller,recentRows} and gets {verdict,text,skill,harnessVersion}. A core update replaces harnessCore with no APK release.
  harness: function (inputJson) {
    var i = JSON.parse(inputJson);
    var v = harnessCore.decide(i) || { verdict: "allow", text: "", skill: null };
    return JSON.stringify({ verdict: v.verdict, text: v.text || "", skill: v.skill || null, harnessVersion: harnessCore.version });
  },
  // The output budget: the host sends {text,budget,keep} for one read tool result and gets {text,truncated,bytes,dropped,budgetVersion}. A core update replaces budgetCore with no APK release.
  budget: function (inputJson) {
    var i = JSON.parse(inputJson);
    var r = budgetCore.budget(i);
    return JSON.stringify({ text: r.text, truncated: r.truncated, bytes: r.bytes, dropped: r.dropped, budgetVersion: budgetCore.version });
  },
  selftest: function () {
    if (typeof host === "undefined" || typeof host.call !== "function") return "no host object";
    if (host.apiVersion() < 1) return "host API is older than 1";
    var list = JSON.parse(core.toolsList());
    var seen = {};
    for (var i = 0; i < list.length; i++) {
      if (seen[list[i].name] === 1) return "duplicate tool " + list[i].name;
      seen[list[i].name] = 1;
    }
    return "ok";
  }
};
