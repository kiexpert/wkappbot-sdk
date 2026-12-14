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
  if (a0 === "a11y" && a1 === "type") {
    // exact identity (6 words) = the strict write; `a11y type <text> [target]` = the undirected path (types the unique match, asks for a ref when several match)
    if (argv.length === 6 && /^\d+$/.test(argv[5])) return fromHost("a11y.type", { text: argv[2], target: argv[3], packageName: argv[4], windowId: Number(argv[5]) });
    if (argv.length === 3 || argv.length === 4) return fromHost("a11y.type", argv.length === 4 ? { text: argv[2], target: argv[3] } : { text: argv[2] });
    return reply("usage: a11y type <text> [target] | a11y type <text> <exact-target> <package-name> <window-id>", true);
  }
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

// BEGIN harness-review (generated by scripts/sync-harness-core.py from services/wksig/src/harness-review.js; do not edit here)
var harnessReview = (function () {
// harness-review: the harness looks BACK over a caller's earlier tool calls and WARNS when one of them matches a harness block rule.
// Owner order 2026-12-14: every time an AI calls the AppBot MCP, the harness evaluates that caller's past tool-call records; prototype stage = warn only
// (no block, no discipline). The host keeps the offset of the last record it evaluated per record stream and sends only the rows after it, so an old
// record is never evaluated or warned about twice.
// Pure (no fs, no process, no clock, no TextEncoder) so it runs inside the QuickJS core: android-appbot/scripts/sync-harness-core.py embeds this file
// in the signed JS core, and the app only routes to core.review (no Kotlin port of the matching: the core is the one implementation).
//   review({ rows, ruleTexts, platform, maxListed }) -> { evaluated, matched, warnings: [{ toolUseId, tool, call, type, rule, note }], text }
// rows: Claude-Code-transcript rows (the AppBot session JSONL, or rows a future export of Duet/helper sessions supplies); every tool_use block is one call.
// RULES ARE THE HARNESS'S OWN: the `## harness:<type> <regex>` lines the harness reads from CLAUDE.md / REFLEX.md, matched exactly the way the kih
// port does it (tools/wkjs/guards/pre/agent-evidence.js ruleVerdict, itself a port of tools/wkharness-guards-rules.ps1): the call is rendered
// as `Tool(arg)`, a leading bullet in a rule is a no-op, `clean:` rules match the cleaned text, the first `allow` stops, the first `block` decides,
// `warn` rules collect. `safe`, `skill` and `done` rules do nothing here, as there. Here a `block` match is reported as a WARNING, never enforced.
// DEFAULT_RULES is a verbatim copy of the generic rules of the harness rule files (no machine paths); the host may add more rule texts.
const HARNESS_REVIEW_VERSION = "review-1";

const DEFAULT_RULES = [
  "## harness:block (?i)core\\.hooksPath(?:=(?:\"\"|''|\\s)|\\s+(?:\"\"|''|/dev/null))|--unset(?:-all)?\\s+core\\.hooksPath",
  "Git hook security: core.hooksPath must never be empty or unset -- the pre-push hooks block secret exposure.",
  "",
  "## harness:block (?i)● Bash\\(\\s*zzreflexprobe\\b",
  "REFLEX.md LIVENESS PROBE. This rule exists to be TRIGGERED.",
  "",
  "## harness:block (?i)● (?:Bash|PowerShell)\\(.*(?:Remove-Item|\\brm\\b|\\bdel\\b|Move-Item|Set-Content|Out-File|Clear-Content|New-Item)[^)]*[\\\\/]\\.git[\\\\/]",
  "Never touch files inside a .git folder. Only git itself may write under .git.",
  "",
  "## harness:block (?i)^● Monitor\\(",
  "The Monitor tool raises an approval prompt that halts the session.",
  "",
  "## harness:block (?i)● (?:Bash|PowerShell|shell_command)\\(\\s*wkappbot\\s+skill\\s+edit\\b[^)]*--step\\s+\\d+\\s+--content\\b",
  "Blind-index step edit BLOCKED. Use `--find`/`--replace` -- content-anchored, cannot hit a shifted index.",
  "",
  "## harness:block (?i)● (?:Bash|PowerShell)\\(.*\\b(?:cd|Set-Location|pushd)\\s+[^\\s;&|)]+\\s*(?:&&|;|\\|\\|)\\s*\\S",
  "CD RULE: a cd chained with another command in one call hops repos inside one call. Name the target instead: git -C <repo> <cmd> or an absolute path.",
  "",
  "## harness:warn (?i)● Bash\\(\\s*wkappbot\\s+skill\\s+contribute\\b.*--tags\\b",
  "TAG FIRST AID: --tags REPLACES the skill's whole tag list; copy its full Tags line first, then append.",
  "",
  "## harness:block (?i)● (?:Bash|PowerShell)\\(\\s*wkappbot\\s+skill\\s+search(?:\\s+(?![^\\s)]*=)[^\\s)-][^\\s)]*){0,2}(?:\\s+--[^)]*)?\\s*\\)",
  "SKILL SEARCH NEEDS THREE OR MORE KEYWORDS WRITTEN LIKE A SHORT SENTENCE.",
  "",
  "## harness:block (?i)● Bash\\(.*(?:powershell\\.exe|pwsh\\.exe|powershell\\s+-|pwsh\\s+-)",
  "Use PowerShell tool directly",
  "",
  "## harness:block (?i)(?:Bash|PowerShell)\\(.*(?:>>?|\\btee\\b)\\s*['\"]?(?:\\$|[\\w./\\\\:-]*\\.(?:cs|csproj|sln|csx|py|pyw|ps1|psm1|psd1|c|cc|cpp|cxx|h|hh|hpp|hxx|vb|fs|fsx|go|rs|java|kt|ts|tsx|js|jsx|rb|php|swift|m|mm)\\b)",
  "Shell redirect/tee write to a SOURCE file is blocked. Edit source via the Edit/Write tool or 'wkappbot file edit'.",
  "",
  "## harness:warn wkedit.*--line.*\\\\",
].join("\n");

const RULE_LINE = /^##[ \t]+harness:(\w+)[ \t]+(.+)$/;
const SHELL_TOOLS = ["Bash", "PowerShell", "shell_command"];
const FILE_TOOLS = ["Edit", "Write", "MultiEdit", "NotebookEdit", "Read"];

// One rule per `## harness:<type> <expr>` line; the next non-empty, non-rule line is kept as its note (display only, never matched).
function parseRules(text) {
  const out = [];
  const lines = String(text || "").split(/\r?\n/);
  for (let i = 0; i < lines.length; i++) {
    const m = RULE_LINE.exec(lines[i]);
    if (!m) continue;
    let note = "";
    for (let j = i + 1; j < lines.length; j++) {
      const s = lines[j].trim();
      if (!s) continue;
      if (!s.startsWith("#")) note = s;
      break;
    }
    out.push({ type: m[1].toLowerCase(), expr: m[2], note });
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

function review(input) {
  const i = input || {};
  const rows = Array.isArray(i.rows) ? i.rows : [];
  const platform = typeof i.platform === "string" ? i.platform : "";
  const maxListed = Number.isInteger(i.maxListed) && i.maxListed > 0 ? i.maxListed : 5;
  const seen = {};
  const rules = [];
  const texts = [DEFAULT_RULES].concat(Array.isArray(i.ruleTexts) ? i.ruleTexts : []);
  for (let t = 0; t < texts.length; t++) {
    const rs = parseRules(texts[t]);
    for (let k = 0; k < rs.length; k++) { const key = rs[k].type + " " + rs[k].expr; if (!seen[key]) { seen[key] = true; rules.push(rs[k]); } }
  }
  const warnings = [];
  let evaluated = 0;
  for (let r = 0; r < rows.length; r++) {
    const row = rows[r];
    const content = row && row.message && Array.isArray(row.message.content) ? row.message.content : [];
    for (let b = 0; b < content.length; b++) {
      const block = content[b];
      if (!block || block.type !== "tool_use") continue;
      evaluated++;
      const call = callOf(block);
      const v = ruleVerdict(rules, call, platform);
      if (v.type !== "block" && v.type !== "warn") continue;
      warnings.push({ toolUseId: strOr(block.id), tool: call.toolName, call: short(call.toolName + "(" + (call.command || call.filePath || call.content) + ")", 160),
        type: v.type, rule: "[harness:" + v.type + "] " + v.rule.expr, note: v.rule.note || "" });
    }
  }
  let text = "";
  if (warnings.length) {
    const blocks = warnings.filter(w => w.type === "block").length;
    const lines = ["[harness:review] " + warnings.length + " earlier tool call" + (warnings.length === 1 ? "" : "s") + " in this session matched harness rules (" +
      blocks + " block, " + (warnings.length - blocks) + " warn). This is a warning only: nothing was blocked and this call ran."];
    for (let w = 0; w < warnings.length && w < maxListed; w++) {
      const x = warnings[w];
      lines.push("- " + x.call + " -> [harness:" + x.type + "] " + short(x.note || x.rule, 200));
    }
    if (warnings.length > maxListed) lines.push("- and " + (warnings.length - maxListed) + " more");
    text = lines.join("\n");
  }
  return { evaluated, matched: warnings.length, warnings, text };
}
return { review: review, version: HARNESS_REVIEW_VERSION };
})();
// END harness-review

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
  // The past-call review (owner order 2026-12-14, warn only): the host sends {rows,ruleTexts,platform} -- only the rows after its saved offset -- and gets
  // {evaluated,matched,warnings,text,reviewVersion}. The app only routes here; a core update replaces harnessReview with no APK release.
  review: function (inputJson) {
    var r = harnessReview.review(JSON.parse(inputJson));
    return JSON.stringify({ evaluated: r.evaluated, matched: r.matched, warnings: r.warnings, text: r.text, reviewVersion: harnessReview.version });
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
