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

HANDLERS.wkappbot_cli = function (args) {
  var argv = argvOf(args.args);
  var a0 = (argv[0] || "").toLowerCase();
  var a1 = (argv[1] || "").toLowerCase();
  var rest = argv.slice(2).join(" ");
  if (a0 === "a11y" && a1 === "tree") return fromHost("a11y.tree", {});
  if (a0 === "a11y" && a1 === "find") return fromHost("a11y.find", { query: rest });
  if (a0 === "a11y" && a1 === "click") return fromHost("a11y.click", { query: rest });
  if (a0 === "a11y" && a1 === "type") return fromHost("a11y.type", argv.length === 6 && /^\d+$/.test(argv[5]) ? {
    text: argv[2], target: argv[3], packageName: argv[4], windowId: Number(argv[5])
  } : {});
  if (a0 === "a11y" && a1 === "scroll") return fromHost("a11y.scroll", { forward: (argv[2] || "").toLowerCase() !== "back" });
  if (a0 === "global" && argv[1] !== undefined) return fromHost("a11y.global", { name: argv[1] });
  if (a0 === "portal" && argv[1] !== undefined) return fromHost("a11y.portal", { url: argv[1] });
  if (a0 === "skill") {
    return reply("skill search|read|list is answered by the gateway (/skills/mcp or /mcp); update the gateway if you see this.", true);
  }
  return reply("unsupported command: " + argv.join(" ") + ". Supported: a11y tree|find|click|type|scroll, global <action>, portal <url>, skill ...", true);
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
