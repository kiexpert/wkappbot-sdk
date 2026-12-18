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
  { name: "saf_read", description: "Read a text file (UTF-8, first 256 KiB) from a granted folder",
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
    return reply("git on the phone is answered by the app: git login | branch-create [BRANCH] | file-write FILE CONTENT | file-edit FILE OLD NEW | commit FILE MESSAGE | push [BRANCH] (owner Git, after owner opt-in), git actions status|wait kiexpert/wkappbot-sdk RUN_ID [--expect-sha SHA]. Not on the phone: " + argv.join(" "), true);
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

// BEGIN harness-rules.gen (generated by scripts/sync-harness-core.py from services/wksig/src/harness-rules.gen.js; do not edit here)
var harnessRulesGen = (function () {
// GENERATED by android-appbot/scripts/sync-harness-core.py from services/wksig/vendor/kih/{REFLEX.md,CLAUDE.md}; do not edit.
// The pure regex FALLBACK rule table: the harness:block and harness:warn rules of the kih rule files at the pinned kih sha, verbatim.
const GENERATED_FROM = "f8f788571b54ffd2f44c9942cb053a3051fd069f";
const GENERATED_RULES = "## harness:block (?i)core\\.hooksPath(?:=(?:\"\"|''|\\s)|\\s+(?:\"\"|''|/dev/null))|--unset(?:-all)?\\s+core\\.hooksPath\nGit hook security: core.hooksPath must never be empty or unset -- the pre-push hooks block secret exposure.\nEvery repo, every OS (moved here from the sdk CLAUDE.md so kih and core enforce it too, 2026-10-23).\n\n## harness:block (?i)\u25cf Bash\\(\\s*zzreflexprobe\\b\nREFLEX.md LIVENESS PROBE. This rule exists to be TRIGGERED. Run `zzreflexprobe` from Bash: a\nrefusal naming this file proves the reader loads it, and an execution proves it does not. The\ntoken is deliberately meaningless so triggering it is harmless. Do not delete it -- it is the only\nthing standing between a working split and one that looks healthy while enforcing nothing.\n\n## harness:warn wkedit.*--line.*\\\\\n\n## harness:block (?i)\u25cf (?:Edit|Write|MultiEdit|NotebookEdit)\\(.*[\\\\/]+Users[\\\\/]+kiexp[\\\\/]+\\.claude[\\\\/]+[^\\\\/)]*\\.md\nGlobal md (%USERPROFILE%/.claude/*.md) is edited ONLY with wkappbot file edit (owner first-aid 2026-09-28: the built-in Edit/Write reached it unrefused). Use: wkappbot file edit --old-file .tmp/old.txt --new-file .tmp/new.txt %USERPROFILE%/.claude/CLAUDE.md\nSee: wkappbot skill read wkedit\n\n## harness:block (?i)\u25cf (?:Bash|PowerShell)\\(.*(?:Remove-Item|\\brm\\b|\\bdel\\b|Move-Item|Set-Content|Out-File|Clear-Content|New-Item)[^)]*[\\\\/]\\.git[\\\\/]\nNever touch files inside a .git folder (owner 2026-09-28: a Remove-Item on .git/index.lock raised a sensitive-file APPROVAL PROMPT that halted the spokesman -- a halt is worse than the act). index.lock File exists means another session's git command is running: wait, then retry the same git command. Only git itself may write under .git.\nSee: wkappbot skill read spokesman-root-command-constitution-howto\n\n## harness:block (?i)\u25cf (?:Bash|PowerShell)\\(.*(?:Copy-Item|Get-Content|\\bcp\\b|\\bcat\\b|Move-Item)[^)]*[\\\\/]Users[\\\\/]kiexp[\\\\/]\\.claude[\\\\/]\nA shell command touching %USERPROFILE%/.claude raises a sensitive-file APPROVAL PROMPT that halts the session (owner 2026-09-29: block it, never prompt). To read it use the Read tool; to copy the global CLAUDE.md to the kih mirror use: wkappbot file write D:/GitHub/wkappbot-kih/global-CLAUDE.md --source-file %USERPROFILE%/.claude/CLAUDE.md\nSee: wkappbot skill read wkedit\n\n## harness:block (?i)^\u25cf Monitor\\(\nThe Monitor tool raises an approval prompt that halts the session (owner 2026-09-28: block it, never prompt). Use a Bash or PowerShell call with run_in_background=true that waits on the event (Wait-Process, a file poll) -- its completion notification wakes you.\nSee: wkappbot skill read spokesman-root-command-constitution-howto\n\n## harness:block (?i)\u25cf (?:Bash|PowerShell|shell_command)\\(\\s*wkappbot\\s+skill\\s+edit\\b[^)]*--step\\s+\\d+\\s+--content\\b\nBlind-index step edit BLOCKED (07-20). Use `--find`/`--replace` -- content-anchored, cannot hit a shifted index. -> skill-edit-step-ordering-spec\n\n## harness:block (?i)\u25cf Bash\\(\\s*wkedit\\b[^);|]*CLAUDE\\.md\n\n## harness:block (?i)(?:Agent(?:\\.cmd)?|wkcodex(?:\\.sh|\\.cmd)?|wkclaude|wkagy|codex)\\b[^\\n]*model[=:\\s\"']+(?:claude-)?(?:sonnet|opus|gpt-[45](?![\\w.]*-(?:luna|mini)\\b)|o[34]\\b|[\\w.-]*-pro\\b)\n\n## harness:block (?i)\u25cf (?:Bash|PowerShell|shell_command)\\(\\s*(?:wkopus|wksonnet)\\b\n\n## harness:block (?i)WKHARNESS_CODEX_DELEGATION\\s*=\n\n## harness:block (?i)(?:env\\s+)?WKHARNESS_BUSYFLEET\\s*=\nLive kill switch for busy-fleet-guard, never authorized. Delegate to open the fleet window, never disable the guard.\n\n## harness:block (?i)(?:env\\s+)?WKHARNESS_MD_DIET_OK\\s*=\nBypass of the <60 BLOATED block. If the scorer breaks, git revert it -- no override env var.\n\n## harness:block (?i).*wkappbot\\s+skill\\s+edit\\s+tier-gate\\b.*--title\\b\n\n## harness:block (?i)\u25cf (?:Bash|PowerShell|shell_command)\\(\\s*(?:Rename-Item|Move-Item|\\bmv\\b|git\\s+mv)\\b(?![^)]*\\.tmp[/\\\\][^)]*-(?:proto|probe))[^)]*\\btools[/\\\\][^)]*\\.(?:ps1|psm1|psd1|py|cs|sh|cmd)\\b\nA study-locked source cannot be renamed. SANDBOX PROMOTION IS EXEMPT (owner 09-11): the lookahead lets a move through when a `.tmp/...-proto` or `.tmp/...-probe` SOURCE appears in the same command, because that move is the sanctioned promotion route this repo prescribes, and refusing it left a verified fix stranded while the plain rename it was aimed at stayed blocked. BOTH SUFFIXES, and `-probe` is the one that actually fires: the harness RENAMES any new source a cheap tier creates to `<name>-haiku-probe`, so a delegated fix arrives as a probe and a proto-only exemption would miss the common case entirely. -> wkappbot skill read claude-md-harness-rules ; wkappbot skill read proto-to-live-wiring\n\n## harness:block (?i)\u25cf (?:Bash|PowerShell|shell_command)\\([^)]*(?:Remove-Item|\\brm\\b|\\bdel\\b|\\berase\\b|Clear-Content|Move-Item|\\bmv\\b)[^)]*[/\\\\]?\\.tmp[/\\\\]forced-(?:like|study)-\nA forced-LIKE or forced-STUDY ledger is a DEBT, and a debt you can delete is not a debt (owner 2026-09-06). The file is the block: while it names an unpaid id, edits stay refused. Pay it -- wkappbot skill edit <id> --like '<verbatim fragment>' --why '<takeaway>' -- and the recorder clears the id. Deleting the ledger to get moving is the same class as an override env var. -> delegation-completion-reflex-like-spec\n\n## harness:block (?i)(?:Bash|PowerShell|shell_command)\\((?!\\s*wkappbot\\s+skill\\s+search\\b)[^)]*(?:(?<!\\bgit\\s+)\\brm\\b(?!(?:\\s+-[a-zA-Z]+)*(?:\\s+/(?:var/)?tmp/(?![^\\s)]*\\.\\.)[\\w.*-][\\w./*-]*)+\\s*\\))|Remove-Item|git\\s+clean)\\b\nSAFE ROAD: commit only your own paths; a /tmp-only rm passes.\nPROOF 1: git status --short\n\n## harness:block (?i)(?:Bash|PowerShell|shell_command)\\([^)]*(?:\\brm\\b|Remove-Item|del|erase)\\b[^)]*\\.git[/\\\\](?:[^)]*lock)\\b\nSAFE ROAD: never delete a lock file; wait for the owning git process to finish, then retry the same git command.\nPROOF 1: Get-Process git -ErrorAction SilentlyContinue\nPROOF 2: git status --short\n\n## harness:block (?i)(?:Bash|PowerShell|shell_command)\\([^)]*git\\s+push\\b[^)]*(?:\\bmain\\b|refs[/\\\\]heads[/\\\\]main)\\b\nSAFE ROAD: fetch origin main, prove the branch is not diverged, and use the sanctioned path-scoped push only after the proof is clean.\nPROOF 1: git fetch origin main\nPROOF 2: git rev-list --left-right --count main...origin/main\n\n## harness:block (?i)(?:env\\s+)?WK_ALLOW_FAT_GROWTH\\s*=\nBACKDOOR. Never add an escape env var; extract the concern instead. -> harness-no-verify-guard\nINERT as a declarative ban (measured 09-13); emergency9:E13 enforces it.\n\n## harness:block (?i)(?:Bash|PowerShell)\\(.*(?:>>?|\\btee\\b)\\s*['\"]?(?:\\$|[\\w./\\\\:-]*\\.(?:cs|csproj|sln|csx|py|pyw|ps1|psm1|psd1|c|cc|cpp|cxx|h|hh|hpp|hxx|vb|fs|fsx|go|rs|java|kt|ts|tsx|js|jsx|rb|php|swift|m|mm)\\b)\nShell redirect/tee write to a SOURCE file is blocked (covers > >> tee, hidden $var/$() targets, and all important code extensions). Edit source via the Edit/Write tool or 'wkappbot file edit' -- those go through harness:skill review.\n\n## harness:block (?i)\u25cf (?:Bash|PowerShell|shell_command)\\(\\s*(?:wk)?appbot\\s+a11y\\s+(?:maximize|minimize|resize|move)\\b\nNever resize or move the owner's windows (owner directive 2026-09-20). The owner's screen is his workspace, not the agent's. a11y reads and presses controls by NAME off-screen, so window width and position were never part of the contract. If a control will not resolve, read the tree again and take its printed name; never widen the window to find it.\nSee: wkappbot skill read wk-cdp\n\n## harness:block (?i)^\u25cf (?:Edit|Write|MultiEdit|NotebookEdit)\\(.*[\\\\/]+Users[\\\\/]+kiexp[\\\\/]+\\.claude[\\\\/]+[^\\\\/)]*\\.md\nGlobal md (C:/Users/kiexp/.claude/*.md) is edited ONLY with wkappbot file edit (owner first-aid 2026-09-28: the built-in Edit/Write reached it unrefused). Use ONE call, multiline allowed, no temp files: wkappbot.exe file edit --old-string @'<NL>OLD LINES<NL>'@ --text @'<NL>NEW LINES<NL>'@ --path C:/Users/kiexp/.claude/CLAUDE.md (PowerShell here-strings; call wkappbot.exe by name, since the wkappbot.cmd shim cuts arguments at the first newline)\nSee: wkappbot skill read wkedit\n\n## harness:block (?i)\u25cf (?:Bash|PowerShell)\\(.*(?:Remove-Item|\\brm\\b|\\bdel\\b|Move-Item|Set-Content|Out-File|Clear-Content|New-Item)[^)]*[\\\\/]\\.git[\\\\/]\nNever touch files inside a .git folder (owner 2026-09-28: a Remove-Item on .git/index.lock raised a sensitive-file APPROVAL PROMPT that halted the spokesman -- a halt is worse than the act). index.lock File exists means another session's git command is running: wait, then retry your git command. Only git itself may write under .git.\nSee: wkappbot skill read spokesman-root-command-constitution-howto\n\n## harness:block (?i)\u25cf (?:Bash|PowerShell)\\(.*(?:Copy-Item|Get-Content|\\bcp\\b|\\bcat\\b|Move-Item)[^)]*[\\\\/]Users[\\\\/]kiexp[\\\\/]\\.claude[\\\\/]\nA shell command touching C:/Users/kiexp/.claude raises a sensitive-file APPROVAL PROMPT that halts the session (owner 2026-09-29: block it, never prompt). To read it use the Read tool; to copy the global CLAUDE.md to the kih mirror use: wkappbot file write D:/GitHub/wkappbot-kih/global-CLAUDE.md --source-file C:/Users/kiexp/.claude/CLAUDE.md\nSee: wkappbot skill read wkedit\n\n## harness:block (?i)^\u25cf Monitor\\(\nThe Monitor tool raises an approval prompt that halts the session (owner 2026-09-28: block it, never prompt). Use a Bash or PowerShell call with run_in_background=true that waits on the event (Wait-Process, a file poll) -- its completion notification wakes you.\nSee: wkappbot skill read spokesman-root-command-constitution-howto\n\n## harness:block (?i)\u25cf (?:Bash|PowerShell)\\(.*\\b(?:cd|Set-Location|pushd)\\s+[^\\s;&|)]+\\s*(?:&&|;|\\|\\|)\\s*\\S\nCD RULE (owner 2026-10-04): a cd chained with another command in one call is a cheat key that hops repos inside one call. One command per call, and the target is named instead of entered: git -C <repo> <cmd>, an absolute path, or a tool option such as wkpush.sh -C <repo> -m <files>. A cd alone in its own call is never needed because the working directory is already the repo.\nSee: wkappbot skill read harness-guard-exemption-ladder-spec\n\n## harness:warn (?i)\u25cf Bash\\(\\s*wkappbot\\s+skill\\s+contribute\\b.*--tags\\b\nTAG FIRST AID (owner 2026-09-29): --tags REPLACES the skill's whole tag list, so any existing tag you leave out is silently deleted -- and Korean tags are the only way owner terms (e.g. \ub9e4\uc218\ub204\uc218) are found by skill search. Before this call, `wkappbot skill read <id>` and copy its full Tags line into --tags, then append your new tags. Never drop a tag. (Stands until core merges tags instead of replacing them.)\nSee: wkappbot skill read skill-contribute-edit\n\n## harness:block (?i)\u25cf (?:Bash|PowerShell)\\(\\s*wkappbot\\s+skill\\s+search(?:\\s+(?![^\\s)]*=)[^\\s)-][^\\s)]*){0,2}(?:\\s+--[^)]*)?\\s*\\)\nSKILL SEARCH NEEDS THREE OR MORE KEYWORDS WRITTEN LIKE A SHORT SENTENCE (owner tip 2026-10-02: more words in sentence form raise the match accuracy a lot). One or two words match too many skills and bury the right one. Try again with what you want to find, for example: wkappbot skill search keyword builder search query extract. You may add --keep or other flags after the words. Search BEFORE you build a tool or helper, and search first for any term you do not know -- reusing a skill that exists saves the owner tokens.\nSee: wkappbot skill read skill-search-usage\n\n## harness:block (?i)\u25cf Bash\\(.*(?:powershell\\.exe|pwsh\\.exe|powershell\\s+-|pwsh\\s+-)\nUse PowerShell tool directly\nSee: wkappbot skill read wrapper-harness-integration\n\n## harness:block (?i)(?:Bash|PowerShell)\\(.*(?:>>?|\\btee\\b)\\s*['\"]?(?:\\$|[\\w./\\\\:-]*\\.(?:cs|csproj|sln|csx|py|pyw|ps1|psm1|psd1|c|cc|cpp|cxx|h|hh|hpp|hxx|vb|fs|fsx|go|rs|java|kt|ts|tsx|js|jsx|rb|php|swift|m|mm)\\b)\nShell redirect/tee write to a SOURCE file is blocked (covers > >> tee, hidden $var/$() targets, and all important code extensions). Edit source via the Edit/Write tool or 'wkappbot file edit' -- those go through harness:skill review.\n\n## harness:warn (?i)\u25cf (?:Bash|PowerShell)\\(\\s*&?\\s*[\"']?[A-Za-z]:[\\\\/][^)]*WKAppBot[\\\\/]bin[\\\\/]wk[\\w.-]*\\.(?:ps1|cmd|sh)\\b\nWKAppBot/bin is on PATH -- use the bare name (e.g. wkjobs), not the absolute path or '&'. Prettier, and the bare wk-prefix passes the pace-gate; the absolute-path form is not wk-prefixed and gets pace-blocked over budget.\n\n## harness:block (?i)\u25cf Bash\\(.*(?:powershell\\.exe|pwsh\\.exe|powershell\\s+-|pwsh\\s+-)\nUse PowerShell tool directly\nSee: wkappbot skill read wrapper-harness-integration\n";
return { GENERATED_RULES: GENERATED_RULES, version: GENERATED_FROM };
})();
// END harness-rules.gen

// BEGIN harness-review (generated by scripts/sync-harness-core.py from services/wksig/src/harness-review.js; do not edit here)
var harnessReview = (function () {
// harness-review: the harness gate that judges a caller's tool calls BEFORE the requested tool runs, against the harness's own rules.
// Owner orders 2026-12-14: every time an AI calls the AppBot MCP, the harness evaluates that caller's past tool-call records; the warning must come
// BEFORE the tool call, and the gate must be ready to block. So one call judges two things: the rows recorded after the host's saved offset (each
// record is evaluated once; the host keeps the offset per record stream) and the incoming call itself (`current`, not yet recorded).
// MODE is a switch the host owns, never the caller: "warn" (default) reports matches and lets the call run; "block" refuses the call, before the tool
// runs, when the incoming call or a newly evaluated earlier call matches a `block` rule. `warn` rules only ever warn.
// BLOCK MODE IS A DEBT (owner 2026-12-14): the refusal shows the harness's own block message verbatim (the `[harness:block] <expr>` line its hook
// prints, then the rule's whole body as written), and every later call stays refused until each guard skill that message names was read
// (`wkappbot skill read ID`) and liked (`wkappbot skill edit ID ... --like`), the same two records the harness named-skill-debt guard counts.
// `wkappbot skill ...` and `wkappbot file read` calls still run, so the road that pays stays open. The host keeps the open debt per caller session.
// Pure (no fs, no process, no clock, no TextEncoder) so it runs inside the QuickJS core: android-appbot/scripts/sync-harness-core.py embeds this file
// in the signed JS core, and the app only routes to core.review (no Kotlin port of the matching: the core is the one implementation).
//   review({ rows, current: { name, input, id }, mode, debt, ruleTexts, platform, maxListed })
//     -> { mode, block, evaluated, matched, debt: { messages, skills: [{ id, read, liked }] } | null, current: { call, type, rule, note } | null,
//          warnings: [{ toolUseId, tool, call, type, rule, note, current }], text }
// rows: Claude-Code-transcript rows (the AppBot session JSONL, or rows a future export of Duet/helper sessions supplies); every tool_use block is one call.
// RULES ARE THE HARNESS'S OWN: the `## harness:<type> <regex>` lines the harness reads from CLAUDE.md / REFLEX.md, matched exactly the way the kih
// port does it (tools/wkjs/guards/pre/agent-evidence.js ruleVerdict, itself a port of tools/wkharness-guards-rules.ps1): the call is rendered
// as `Tool(arg)`, a leading bullet in a rule is a no-op, `clean:` rules match the cleaned text, the first `allow` stops, the first `block` decides,
// `warn` rules collect. `safe`, `skill` and `done` rules do nothing here, as there.
// The rule table is GENERATED (android-appbot/scripts/sync-harness-core.py) from the kih REFLEX.md and CLAUDE.md at the pinned kih sha in
// services/wksig/vendor/kih/MANIFEST.json; nothing here is hand-copied. This pure path is the regex FALLBACK judge: every verdict names it.
var GENERATED_RULES = harnessRulesGen.GENERATED_RULES;
const HARNESS_REVIEW_VERSION = "review-3";
const JUDGE = "regex-fallback"; // the full judge (kih trajectory.js) runs only in harness-review-node.js, and says "full"


const RULE_LINE = /^##[ \t]+harness:(\w+)[ \t]+(.+)$/;
const SHELL_TOOLS = ["Bash", "PowerShell", "shell_command"];
const FILE_TOOLS = ["Edit", "Write", "MultiEdit", "NotebookEdit", "Read"];

// One rule per `## harness:<type> <expr>` line; the next non-empty, non-rule line is kept as its note (display only, never matched).
function parseRules(text) {
  // A rule's message is its whole body as written: every line under the heading up to a blank line or the next heading (`#`).
  const out = [];
  const lines = String(text || "").split(/\r?\n/);
  for (let i = 0; i < lines.length; i++) {
    const m = RULE_LINE.exec(lines[i]);
    if (!m) continue;
    const body = [];
    for (let j = i + 1; j < lines.length; j++) {
      const s = lines[j].replace(/\s+$/, "");
      if (!s.trim() || s.trim().startsWith("#")) break;
      body.push(s);
    }
    out.push({ type: m[1].toLowerCase(), expr: m[2], note: body.join("\n") });
  }
  return out;
}

function toRegExp(src) {
  try { return new RegExp(String(src).replace(/^\(\?i\)/, ""), "i"); } catch (e) { return null; }
}

function strOr(v) { return typeof v === "string" ? v : ""; }

function argvOf(v) {
  if (Array.isArray(v)) return v.map(x => String(x));
  if (typeof v === "string") return v.trim() ? v.trim().split(/\s+/) : [];
  return [];
}

// A recorded tool_use block -> the fields the rule engine reads (kih ctx: toolName, command, filePath, content).
// AppBot's wkappbot_cli is the wkappbot command line, so it is shown as the Bash call it stands for; `exec bash -c <cmd>` is that bash command.
function callOf(block) {
  const name = strOr(block && block.name);
  const input = (block && block.input && typeof block.input === "object") ? block.input : {};
  if (SHELL_TOOLS.indexOf(name) >= 0) return { toolName: name, command: strOr(input.command), filePath: "", content: "" };
  if (FILE_TOOLS.indexOf(name) >= 0) return { toolName: name, command: "", filePath: strOr(input.file_path) || strOr(input.notebook_path) || strOr(input.path), content: strOr(input.content) };
  if (name === "wkappbot_cli") {
    const argv = argvOf(input.args !== undefined ? input.args : input.command);
    if (argv.length >= 4 && argv[0].toLowerCase() === "exec" && argv[2] === "-c") return { toolName: "Bash", command: argv.slice(3).join(" "), filePath: "", content: "" };
    return { toolName: "Bash", command: ("wkappbot " + argv.join(" ")).trim(), filePath: "", content: "" };
  }
  let text = "";
  try { text = JSON.stringify(input); } catch (e) { text = ""; }
  return { toolName: name, command: text === "{}" ? "" : text, filePath: "", content: "" };
}

// The kih ruleVerdict, verbatim in behaviour: returns { type: "allow" | "block" | "warn" | "none", rule }.
function ruleVerdict(rules, call, platform) {
  const tool = call.toolName, cmd = call.command, fp = call.filePath, content = call.content;
  const raw = tool + "(" + (cmd || fp || content) + ")";
  const clean = raw; // the cleaned command (quote/stderr stripping) is the live hook's; a record has only the raw text
  const bullet = new RegExp(String.fromCharCode(0x25CF) + "\\s*", "g");
  let firstWarn = null;
  for (let i = 0; i < rules.length; i++) {
    const r = rules[i];
    if (r.type !== "block" && r.type !== "warn" && r.type !== "allow") continue;
    const cm = /^clean:(.+)$/.exec(r.expr);
    const target = cm ? clean : raw;
    const src = (cm ? cm[1] : r.expr).replace(bullet, "");
    if (r.type === "block" && platform !== "win32" && /pwsh/i.test(src)) continue;
    const re = toRegExp(src);
    if (!re) continue;
    if (!(re.test(target) || (!cm && re.test(clean)))) continue;
    if (r.type === "allow") return { type: "allow", rule: r };
    if (r.type === "block") return { type: "block", rule: r };
    if (!firstWarn) firstWarn = r;
  }
  return firstWarn ? { type: "warn", rule: firstWarn } : { type: "none", rule: null };
}

function short(s, n) { s = String(s); return s.length > n ? s.slice(0, n - 3) + "..." : s; }

function judge(rules, block, platform, isCurrent) {
  const call = callOf(block);
  const v = ruleVerdict(rules, call, platform);
  if (v.type !== "block" && v.type !== "warn") return null;
  return { toolUseId: strOr(block.id), tool: call.toolName, call: short(call.toolName + "(" + (call.command || call.filePath || call.content) + ")", 160),
    type: v.type, rule: "[harness:" + v.type + "] " + v.rule.expr, note: v.rule.note || "", current: isCurrent };
}

function firstLine(s) { const i = s.indexOf("\n"); return i < 0 ? s : s.slice(0, i); }
function line(w) { return "- " + (w.current ? "this call: " : "earlier: ") + w.call + " -> [harness:" + w.type + "] " + short(firstLine(w.note) || w.rule, 200); }

// The harness's own refusal text for a block rule, verbatim: the line its hook prints, then the rule's whole body as written in the rule file.
function blockMessage(w) { return w.rule + (w.note ? "\n" + w.note : ""); }

// The guard skills a block message names: `wkappbot skill read ID` (the harness pointer form) and a bare `-> ID` pointer.
function namedSkills(text) {
  const out = [];
  const re = /(?:wkappbot\s+skill\s+read|->)\s+([a-z0-9][a-z0-9-]*[a-z0-9])\b/g;
  let m;
  while ((m = re.exec(String(text || "")))) if (out.indexOf(m[1]) < 0) out.push(m[1]);
  return out;
}

// The road that pays a debt stays open while blocked (as the harness named-skill-debt guard): one plain `wkappbot skill ...` or `wkappbot file read` command.
const KNOWLEDGE_RE = /^\s*wkappbot(?:-core)?(?:\.exe)?\s+(?:skill|file\s+read)\b/i;
function isKnowledgeCall(call) {
  if (!call || call.toolName !== "Bash") return false;
  const c = String(call.command || "");
  if (!KNOWLEDGE_RE.test(c)) return false;
  const bare = c.replace(/"(?:[^"\\]|\\.)*"|'[^']*'/g, '""');
  return !/[;&|<>`\n]|\$\(/.test(bare);
}

function escRe(s) { return s.replace(/[.*+?^${}()|[\]\\]/g, "\\$&"); }

// A call pays toward a debt the way the harness counts it: `wkappbot skill read ID` is the read, `wkappbot skill edit ID ... --like` is the like.
function pay(debt, call) {
  if (!debt || !isKnowledgeCall(call)) return;
  for (let k = 0; k < debt.skills.length; k++) {
    const sk = debt.skills[k], id = escRe(sk.id);
    if (new RegExp("\\bskill\\s+read\\s+" + id + "(?:\\s|$)", "i").test(call.command)) sk.read = true;
    if (new RegExp("\\bskill\\s+edit\\s+" + id + "(?:\\s|$).*--like\\b", "i").test(call.command)) sk.liked = true;
  }
}

function owed(debt) { return debt ? debt.skills.filter(x => !(x.read && x.liked)) : []; }

// Adds a block hit to the session's debt: its message (verbatim, once) and every guard skill it names.
function mint(debt, w) {
  const d = debt || { messages: [], skills: [] };
  const msg = blockMessage(w);
  if (d.messages.indexOf(msg) < 0 && d.messages.length < 8) d.messages.push(msg);
  const ids = namedSkills(w.note);
  for (let k = 0; k < ids.length; k++) if (!d.skills.some(x => x.id === ids[k])) d.skills.push({ id: ids[k], read: false, liked: false });
  return d;
}

function cleanDebt(d) {
  if (!d || typeof d !== "object") return null;
  const messages = Array.isArray(d.messages) ? d.messages.filter(m => typeof m === "string" && m).slice(0, 8) : [];
  const skills = Array.isArray(d.skills) ? d.skills.filter(x => x && typeof x.id === "string" && /^[a-z0-9][a-z0-9-]*$/.test(x.id))
    .map(x => ({ id: x.id, read: x.read === true, liked: x.liked === true })) : [];
  return messages.length || skills.length ? { messages, skills } : null;
}

function refusalText(messages, debt, why) {
  const lines = messages.slice();
  const left = owed(debt);
  let tail = "[harness:review] (judge: " + JUDGE + ") Refused before the tool ran (block mode): " + why + ". The tool did not run.";
  if (left.length) {
    tail += " Every tool call stays refused until each guard skill named above is read and liked; `wkappbot skill ...` and `wkappbot file read` calls still run. Owed: " +
      left.map(x => x.id + " (" + (x.read ? "read" : "not read") + ", " + (x.liked ? "liked" : "not liked") + ")").join(", ") +
      ". For each: wkappbot skill read ID , then wkappbot skill edit ID --like with a verbatim fragment and --why with six new words.";
  }
  lines.push(tail);
  return lines.join("\n");
}

function review(input) {
  const i = input || {};
  const rows = Array.isArray(i.rows) ? i.rows : [];
  const platform = typeof i.platform === "string" ? i.platform : "";
  const maxListed = Number.isInteger(i.maxListed) && i.maxListed > 0 ? i.maxListed : 5;
  const mode = i.mode === "block" ? "block" : "warn"; // anything else is the safe default
  const seen = {};
  const rules = [];
  const texts = [GENERATED_RULES].concat(Array.isArray(i.ruleTexts) ? i.ruleTexts : []);
  for (let t = 0; t < texts.length; t++) {
    const rs = parseRules(texts[t]);
    for (let k = 0; k < rs.length; k++) { const key = rs[k].type + " " + rs[k].expr; if (!seen[key]) { seen[key] = true; rules.push(rs[k]); } }
  }
  // block mode carries the session's open debt in and out; warn mode never refuses, so it keeps none
  let debt = mode === "block" ? cleanDebt(i.debt) : null;
  const warnings = [];
  const fresh = []; // block hits that refuse this call: the new ones, in order
  let evaluated = 0;
  for (let r = 0; r < rows.length; r++) {
    const row = rows[r];
    const content = row && row.message && Array.isArray(row.message.content) ? row.message.content : [];
    for (let b = 0; b < content.length; b++) {
      const blk = content[b];
      if (!blk || blk.type !== "tool_use") continue;
      evaluated++;
      pay(debt, callOf(blk));
      const w = judge(rules, blk, platform, false);
      if (!w) continue;
      warnings.push(w);
      if (mode === "block" && w.type === "block") { debt = mint(debt, w); fresh.push(w); }
    }
  }
  let current = null;
  let refused = false;
  let why = "";
  const cur = i.current && typeof i.current === "object" && typeof i.current.name === "string" && i.current.name ? i.current : null;
  if (cur) {
    evaluated++;
    const blk = { type: "tool_use", id: cur.id, name: cur.name, input: cur.input };
    const call = callOf(blk);
    pay(debt, call); // this call runs unless refused below; a read or a like it carries counts now (its own row is not judged again)
    current = judge(rules, blk, platform, true);
    if (current) {
      warnings.unshift(current);
      if (mode === "block" && current.type === "block") { debt = mint(debt, current); fresh.unshift(current); }
    }
    if (mode === "block") {
      if (current && current.type === "block") { refused = true; why = "this call matched a harness block rule"; }
      else if (fresh.length) { refused = true; why = "an earlier call in this session matched a harness block rule"; }
      else if (owed(debt).length && !isKnowledgeCall(call)) { refused = true; why = "guard skills named by an earlier refusal are still owed"; }
    }
  } else if (mode === "block" && fresh.length) {
    refused = true; why = "an earlier call in this session matched a harness block rule";
  }
  if (debt && !owed(debt).length) debt = null; // every named skill read and liked: the debt is paid
  const blocks = warnings.filter(w => w.type === "block").length;
  let text = "";
  if (refused) {
    text = refusalText(fresh.length ? fresh.map(blockMessage) : (debt ? debt.messages : []), debt, why);
  } else if (warnings.length) {
    const counts = " (" + blocks + " block, " + (warnings.length - blocks) + " warn)";
    const lines = ["[harness:review] (judge: " + JUDGE + ") Checked before the tool ran (" + mode + " mode): " + warnings.length + " call" + (warnings.length === 1 ? "" : "s") +
      " matched harness rules" + counts + ". This is a warning only: nothing was blocked and the tool ran; its result follows."];
    for (let w = 0; w < warnings.length && w < maxListed; w++) lines.push(line(warnings[w]));
    if (warnings.length > maxListed) lines.push("- and " + (warnings.length - maxListed) + " more");
    text = lines.join("\n");
  }
  return { judge: JUDGE, mode, block: refused, evaluated, matched: warnings.length, debt,
    current: current ? { call: current.call, type: current.type, rule: current.rule, note: current.note } : null, warnings, text };
}
return { review: review, version: HARNESS_REVIEW_VERSION };
})();
// END harness-review

// BEGIN harness-trail (generated by scripts/sync-harness-core.py from services/wksig/src/harness-trail.js; do not edit here)
var harnessTrail = (function () {
// harness-trail: the core judges each caller session's reflex trajectory before the requested tool runs, and measures every closed turn.
// Owner orders 2026-12-14: a Duet seat has no hooks, so the harness must judge the caller's whole reflex trajectory: every user message, every
// assistant text turn and every tool call, raw and in order. All of it is collected, recorded and pushed under the hippo tool's control (wkhippo
// in wkappbot-kih; secrets are masked only at hippo's push step, never on write). The core is the JUDGE, never a recorder: it keeps no copy of
// the trajectory, only its judge state (a cursor per stream, the incoming calls it already judged, an open refusal debt, the open turn).
// From the trajectory it measures, per closed turn, (a) stop-blocking: did the agent end a turn where the harness says it must not stop, and
// (b) intent-lock planning: did it state the intent and a plan (and run the intent-lock skill search) before acting. Both are reported at warn
// level only; they never refuse a call.
// The host exposes read capabilities only, scoped to the caller session in flight:
//   io.streams()                      -> ["<stream id>", ...]      the hippo-format record streams of this caller session the host can reach
//   io.read(stream, cursor, maxBytes) -> { rows, cursor }        complete transcript rows after an opaque cursor (null: from the start)
//   io.stateGet() -> object|null, io.statePut(object)            this session's judge state
// Any io call may throw; gate() then returns null (no warning, nothing refused, state unchanged): the same fail-open as the harness core gate.
// Pure apart from io (no fs, no clock): android-appbot/scripts/sync-harness-core.py embeds this file in the signed JS core.
//   gate(io, { current: { stream, id, name, input, recorded, claudeToolUseId }, now, mode, ruleTexts, platform, maxBytes }, review)
//     -> review()'s answer plus { sources, measure }, or null.  `review` is harness-review.js review(), passed in because embedded modules
//     do not import each other.
const HARNESS_TRAIL_VERSION = "trail-3";

const STATE_V = 3;
const MAX_GATED = 32;
const MAX_SEEN = 1024;
const MAX_DROPPED = 64;
const MAX_BYTES = 512 * 1024;
const PLAN_TOOLS = /^(?:update_status|TodoWrite|TaskCreate|TaskUpdate|mcp__hearthbot__update_status)$/;

function content(row) { return row && row.message && Array.isArray(row.message.content) ? row.message.content : []; }
function toolUses(row) { return content(row).filter(b => b && b.type === "tool_use"); }
function results(row) { return content(row).filter(b => b && b.type === "tool_result"); }

// What a row is to a turn: a person's message, assistant text, tool calls, tool results, or nothing (meta and harness-injected rows).
function textOf(row) {
  const m = row && row.message;
  if (!m) return "";
  if (typeof m.content === "string") return m.content;
  return content(row).filter(b => b && b.type === "text" && typeof b.text === "string").map(b => b.text).join("\n");
}
function isUserMessage(row) {
  if (!row || row.type !== "user" || row.isMeta === true) return false;
  if (results(row).length) return false;
  const t = textOf(row).trim();
  return !!t && !/^<(?:system-reminder|local-command|command-|task-notification)/.test(t);
}

function freshState(s) {
  const o = s && typeof s === "object" && s.v === STATE_V ? s : {};
  return {
    v: STATE_V,
    cursors: o.cursors && typeof o.cursors === "object" ? o.cursors : {},
    gated: o.gated && typeof o.gated === "object" ? o.gated : {},
    dropped: o.dropped && typeof o.dropped === "object" ? o.dropped : {},
    seen: Array.isArray(o.seen) ? o.seen.slice(-MAX_SEEN) : [],
    debt: o.debt && typeof o.debt === "object" ? o.debt : null,
    turn: o.turn && typeof o.turn === "object" ? o.turn : null,
  };
}

// The same call can reach the core through two streams (the AppBot record and a pulled transcript): its Claude tool_use id names it in both.
function callKey(b) {
  if (typeof b.claudeToolUseId === "string" && b.claudeToolUseId) return b.claudeToolUseId;
  return typeof b.id === "string" && /^toolu_/.test(b.id) ? b.id : "";
}

function callText(b) {
  const i = b && b.input && typeof b.input === "object" ? b.input : {};
  return [i.command, i.args, i.cmd, i.query].filter(x => typeof x === "string").join(" ");
}
const INTENT_LOCK = /\bwkappbot\s+skill\s+search\b[^\n]*=/; // kih intent-lock reflex: ONE token per owner sentence, ORIGINAL=CORRECTED=STRENGTHENED=english

// ---- turn measurement -------------------------------------------------------------------------------------------------------------------
function openTurn(ts) {
  return { start: ts || "", calls: 0, acted: false, intentChars: 0, planText: false, plan: false, intentLock: false, asking: false, promise: false,
    last: "", resultError: false, texts: 0 };
}

// The judge keeps no text: only what each text shows (counted before the first action, asking or promising at the end of the turn so far).
function feedText(turn, text) {
  if (!turn || !text) return;
  turn.texts++;
  if (!turn.acted) { turn.intentChars += text.replace(/\s+/g, " ").trim().length; if (PLAN_TEXT.test(text)) turn.planText = true; }
  const t = text.trim();
  turn.asking = ASKING.test(t.slice(-160));
  turn.promise = !turn.asking && PROMISE.test(t.slice(-200));
  turn.last = "text";
}
function feedCall(turn, b) {
  if (!turn) return;
  turn.calls++;
  const name = String(b.name || "");
  if (PLAN_TOOLS.test(name)) { if (!turn.acted) turn.plan = true; }
  else if (INTENT_LOCK.test(callText(b))) { if (!turn.acted) turn.intentLock = true; }
  else turn.acted = true;
  turn.resultError = false;
  turn.asking = false;
  turn.promise = false;
  turn.last = "call";
}
function feedResult(turn, r) {
  if (!turn) return;
  turn.resultError = r.is_error === true;
  turn.last = "result";
}

const PLAN_TEXT = /(?:^|\n)\s*(?:\d+[.)]|[-*\u2022]|\u2713|\u2731|\u25cb)\s+\S|\b(?:first|then|next|plan|steps?)\b|\uba3c\uc800|\ub2e4\uc74c|\uacc4\ud68d|\ub2e8\uacc4/i;
const ASKING = /(?:\?|\uff1f)\s*$|\b(?:should i|shall i|want me to|do you want|would you like)\b|(?:\ud560\uae4c\uc694|\ub4dc\ub9b4\uae4c\uc694|\ud558\uc2e4\ub798\uc694|\uad1c\ucc2e\uc744\uae4c\uc694|\uc6d0\ud558\uc2dc\ub098\uc694)/i;
const PROMISE = /\b(?:i'll|i will|let me|next,? i)\b|(?:\ud558\uaca0\uc2b5\ub2c8\ub2e4|\ud560\uac8c\uc694|\uc9c4\ud589\ud560\uac8c|\ud574\ubcfc\uac8c|\uc774\uc5b4\uc11c \ud558)/i;

// A closed turn's two measures. intent-lock planning (0..100, scored only for a turn that made calls): 40 for intent stated in text before the
// first action, 30 for a plan (plan markers in that text, or a plan tool before acting), 30 for the intent-lock skill search before acting.
// stop-blocking: the harness stop rules a turn's ending broke (harness-stop-guard: stopping when blocked is forbidden; a promise, or a question
// to an owner who already approved, is a stop that should not have happened; a refusal debt still owed; a turn that ended with no report).
function closeTurn(turn, end, debtOwed) {
  const stops = [];
  if (turn.calls || turn.texts) {
    if (turn.resultError && turn.last !== "call") stops.push("ended right after a failed tool call without retrying");
    if (turn.last === "call" || (turn.last === "result" && turn.calls)) stops.push("ended with no closing report");
    if (turn.last === "text" && turn.asking) stops.push("ended on a question to the user");
    else if (turn.last === "text" && turn.promise) stops.push("ended promising more work instead of doing it");
    if (debtOwed) stops.push("ended with guard skills still owed");
  }
  let plan = null;
  if (turn.calls) {
    const intent = turn.intentChars >= 20;
    const planned = turn.plan || turn.planText;
    const missing = [];
    if (!intent) missing.push("no intent stated before acting");
    if (!planned) missing.push("no plan before acting");
    if (!turn.intentLock) missing.push("no intent-lock skill search");
    plan = { score: (intent ? 40 : 0) + (planned ? 30 : 0) + (turn.intentLock ? 30 : 0), intent, plan: planned, intentLock: turn.intentLock, missing };
  }
  return { start: turn.start, end: end || "", calls: turn.calls, plan, stops };
}

function measureText(turns, maxListed) {
  const bad = turns.filter(t => t.stops.length || (t.plan && t.plan.score < 70));
  if (!bad.length) return "";
  const lines = ["[harness:measure] Warning only, nothing was refused: " + turns.length + " turn" + (turns.length === 1 ? "" : "s") +
    " closed since the last check, " + bad.length + " below the bar (intent-lock planning under 70/100, or a stop the harness forbids)."];
  for (let k = 0; k < bad.length && k < maxListed; k++) {
    const t = bad[k];
    const parts = [];
    if (t.plan) parts.push("intent-lock planning " + t.plan.score + "/100" + (t.plan.missing.length ? " (" + t.plan.missing.join(", ") + ")" : ""));
    if (t.stops.length) parts.push("stop: " + t.stops.join("; "));
    lines.push("- turn from " + (t.start || "?") + ": " + parts.join("; "));
  }
  if (bad.length > maxListed) lines.push("- and " + (bad.length - maxListed) + " more");
  return lines.join("\n");
}

function owedCount(debt) { return debt && Array.isArray(debt.skills) ? debt.skills.filter(x => !(x.read && x.liked)).length : 0; }

// ---- the gate ---------------------------------------------------------------------------------------------------------------------------
function gate(io, input, review) {
  try {
    const i = input || {};
    const mode = i.mode === "block" ? "block" : "warn";
    const maxBytes = Number.isInteger(i.maxBytes) && i.maxBytes > 0 ? i.maxBytes : MAX_BYTES;
    const state = freshState(io.stateGet());
    const cursors = {};
    const sources = {};
    const picked = []; // { stream, row, ts, n }
    const seen = state.seen.slice();
    const streams = io.streams();
    let n = 0;
    for (let s = 0; s < streams.length; s++) {
      const id = streams[s];
      const r = io.read(id, state.cursors[id] || null, maxBytes);
      cursors[id] = r.cursor;
      const rows = Array.isArray(r.rows) ? r.rows : [];
      sources[id] = rows.length;
      const skip = Array.isArray(state.gated[id]) ? state.gated[id].slice() : [];
      const dropped = Array.isArray(state.dropped[id]) ? state.dropped[id].slice() : [];
      let ts = "";
      for (let k = 0; k < rows.length; k++) {
        const row = rows[k];
        if (!row || typeof row !== "object") continue;
        if (typeof row.timestamp === "string" && row.timestamp) ts = row.timestamp;
        const uses = toolUses(row);
        // the incoming call the gate already judged: its own recorded tool_use row is skipped once (its result row is kept)
        if (uses.length && uses.every(b => skip.indexOf(String(b.id)) >= 0)) { uses.forEach(b => skip.splice(skip.indexOf(String(b.id)), 1)); continue; }
        if (typeof row.uuid === "string" && row.uuid) { if (seen.indexOf("u:" + row.uuid) >= 0) continue; seen.push("u:" + row.uuid); }
        if (uses.length) {
          const keys = uses.map(callKey);
          if (keys.every(x => x && seen.indexOf("t:" + x) >= 0)) { uses.forEach(b => dropped.push(String(b.id))); continue; }
          keys.forEach(x => { if (x) seen.push("t:" + x); });
        }
        const res = results(row);
        if (res.length && res.every(b => dropped.indexOf(String(b.tool_use_id)) >= 0)) continue;
        picked.push({ stream: id, row, ts, n: n++ });
      }
      state.gated[id] = skip;
      state.dropped[id] = dropped.slice(-MAX_DROPPED);
    }
    // one trajectory across the streams, in time order; a row with no timestamp takes the last one before it in its stream
    picked.sort((a, b) => a.ts < b.ts ? -1 : a.ts > b.ts ? 1 : a.n - b.n);
    const cur = i.current && typeof i.current === "object" && i.current.name ? i.current : null;
    if (!cur && !picked.length) {
      state.cursors = Object.assign({}, state.cursors, cursors);
      state.seen = seen.slice(-MAX_SEEN);
      io.statePut(state);
      return null;
    }
    if (cur && cur.claudeToolUseId) seen.push("t:" + String(cur.claudeToolUseId));
    const answer = review({ rows: picked.map(p => p.row), current: cur ? { id: cur.id, name: cur.name, input: cur.input } : null, mode,
      debt: state.debt, ruleTexts: i.ruleTexts, platform: i.platform });
    const debtAfter = mode === "block" ? answer.debt : state.debt; // warn mode leaves a saved debt as it is
    // walk the new rows through the open turn; a person's message closes the turn before it
    const closed = [];
    let turn = state.turn;
    for (let p = 0; p < picked.length; p++) {
      const row = picked[p].row;
      if (isUserMessage(row)) {
        if (turn) closed.push(closeTurn(turn, picked[p].ts, owedCount(debtAfter) > 0));
        turn = openTurn(picked[p].ts);
        continue;
      }
      if (!turn) turn = openTurn(picked[p].ts);
      if (row.type === "assistant") feedText(turn, textOf(row));
      toolUses(row).forEach(b => feedCall(turn, b));
      results(row).forEach(r => feedResult(turn, r));
    }
    if (cur) {
      if (!turn) turn = openTurn(typeof i.now === "string" ? i.now : "");
      feedCall(turn, cur);
    }
    if (cur && cur.recorded !== false && cur.stream) {
      const g = Array.isArray(state.gated[cur.stream]) ? state.gated[cur.stream] : [];
      g.push(String(cur.id));
      while (g.length > MAX_GATED) g.shift();
      state.gated[cur.stream] = g;
    }
    state.cursors = Object.assign({}, state.cursors, cursors);
    state.seen = seen.slice(-MAX_SEEN);
    state.debt = debtAfter;
    state.turn = turn;
    io.statePut(state);
    const mText = measureText(closed, 5);
    answer.text = [answer.text, mText].filter(Boolean).join("\n");
    answer.sources = sources;
    answer.measure = { turns: closed };
    return answer;
  } catch (e) {
    return null;
  }
}
return { gate: gate, version: HARNESS_TRAIL_VERSION };
})();
// END harness-trail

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
  review: function (inputJson) {
    function op(name, args) {
      var r = JSON.parse(host.call(name, JSON.stringify(args || {})));
      if (r.isError === true) throw new Error(name + ": " + r.text);
      return r.text ? JSON.parse(r.text) : null;
    }
    var io = {
      streams: function () { return op("trail.streams") || []; },
      read: function (stream, cursor, maxBytes) { return op("trail.read", { stream: stream, cursor: cursor, maxBytes: maxBytes }) || { rows: [], cursor: cursor }; },
      stateGet: function () { return op("trail.state.get"); },
      statePut: function (state) { op("trail.state.put", { state: state }); }
    };
    var r = harnessTrail.gate(io, JSON.parse(inputJson), harnessReview.review);
    if (!r) return "{}";
    return JSON.stringify({ judge: r.judge, mode: r.mode, block: r.block, evaluated: r.evaluated, matched: r.matched, debt: r.debt, current: r.current, warnings: r.warnings,
      text: r.text, sources: r.sources, measure: r.measure, reviewVersion: harnessReview.version + "+" + harnessTrail.version });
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
