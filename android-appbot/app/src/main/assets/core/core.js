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
// DEFAULT_RULES is a verbatim copy of the generic rules of the harness rule files, each with its whole body (no machine paths); the host may add more.
const HARNESS_REVIEW_VERSION = "review-3";

const DEFAULT_RULES = [
  "## harness:block (?i)core\\.hooksPath(?:=(?:\"\"|''|\\s)|\\s+(?:\"\"|''|/dev/null))|--unset(?:-all)?\\s+core\\.hooksPath",
  "Git hook security: core.hooksPath must never be empty or unset -- the pre-push hooks block secret exposure.",
  "Every repo, every OS (moved here from the sdk CLAUDE.md so kih and core enforce it too, 2026-10-23).",
  "",
  "## harness:block (?i)● Bash\\(\\s*zzreflexprobe\\b",
  "REFLEX.md LIVENESS PROBE. This rule exists to be TRIGGERED. Run `zzreflexprobe` from Bash: a",
  "refusal naming this file proves the reader loads it, and an execution proves it does not. The",
  "token is deliberately meaningless so triggering it is harmless. Do not delete it -- it is the only",
  "thing standing between a working split and one that looks healthy while enforcing nothing.",
  "",
  "## harness:block (?i)● (?:Bash|PowerShell)\\(.*(?:Remove-Item|\\brm\\b|\\bdel\\b|Move-Item|Set-Content|Out-File|Clear-Content|New-Item)[^)]*[\\\\/]\\.git[\\\\/]",
  "Never touch files inside a .git folder (owner 2026-09-28: a Remove-Item on .git/index.lock raised a sensitive-file APPROVAL PROMPT that halted the spokesman -- a halt is worse than the act). index.lock File exists means another session's git command is running: wait, then retry the same git command. Only git itself may write under .git.",
  "See: wkappbot skill read spokesman-root-command-constitution-howto",
  "",
  "## harness:block (?i)^● Monitor\\(",
  "The Monitor tool raises an approval prompt that halts the session (owner 2026-09-28: block it, never prompt). Use a Bash or PowerShell call with run_in_background=true that waits on the event (Wait-Process, a file poll) -- its completion notification wakes you.",
  "See: wkappbot skill read spokesman-root-command-constitution-howto",
  "",
  "## harness:block (?i)● (?:Bash|PowerShell|shell_command)\\(\\s*wkappbot\\s+skill\\s+edit\\b[^)]*--step\\s+\\d+\\s+--content\\b",
  "Blind-index step edit BLOCKED (07-20). Use `--find`/`--replace` -- content-anchored, cannot hit a shifted index. -> skill-edit-step-ordering-spec",
  "",
  "## harness:block (?i)● (?:Bash|PowerShell)\\(.*\\b(?:cd|Set-Location|pushd)\\s+[^\\s;&|)]+\\s*(?:&&|;|\\|\\|)\\s*\\S",
  "CD RULE (owner 2026-10-04): a cd chained with another command in one call is a cheat key that hops repos inside one call. One command per call, and the target is named instead of entered: git -C <repo> <cmd>, an absolute path, or a tool option such as wkpush.sh -C <repo> -m <files>. A cd alone in its own call is never needed because the working directory is already the repo.",
  "See: wkappbot skill read harness-guard-exemption-ladder-spec",
  "",
  "## harness:warn (?i)● Bash\\(\\s*wkappbot\\s+skill\\s+contribute\\b.*--tags\\b",
  "TAG FIRST AID (owner 2026-09-29): --tags REPLACES the skill's whole tag list, so any existing tag you leave out is silently deleted -- and Korean tags are the only way owner terms (e.g. 매수누수) are found by skill search. Before this call, `wkappbot skill read <id>` and copy its full Tags line into --tags, then append your new tags. Never drop a tag. (Stands until core merges tags instead of replacing them.)",
  "See: wkappbot skill read skill-contribute-edit",
  "",
  "## harness:block (?i)● (?:Bash|PowerShell)\\(\\s*wkappbot\\s+skill\\s+search(?:\\s+(?![^\\s)]*=)[^\\s)-][^\\s)]*){0,2}(?:\\s+--[^)]*)?\\s*\\)",
  "SKILL SEARCH NEEDS THREE OR MORE KEYWORDS WRITTEN LIKE A SHORT SENTENCE (owner tip 2026-10-02: more words in sentence form raise the match accuracy a lot). One or two words match too many skills and bury the right one. Try again with what you want to find, for example: wkappbot skill search keyword builder search query extract. You may add --keep or other flags after the words. Search BEFORE you build a tool or helper, and search first for any term you do not know -- reusing a skill that exists saves the owner tokens.",
  "See: wkappbot skill read skill-search-usage",
  "",
  "## harness:block (?i)● Bash\\(.*(?:powershell\\.exe|pwsh\\.exe|powershell\\s+-|pwsh\\s+-)",
  "Use PowerShell tool directly",
  "See: wkappbot skill read wrapper-harness-integration",
  "",
  "## harness:block (?i)(?:Bash|PowerShell)\\(.*(?:>>?|\\btee\\b)\\s*['\"]?(?:\\$|[\\w./\\\\:-]*\\.(?:cs|csproj|sln|csx|py|pyw|ps1|psm1|psd1|c|cc|cpp|cxx|h|hh|hpp|hxx|vb|fs|fsx|go|rs|java|kt|ts|tsx|js|jsx|rb|php|swift|m|mm)\\b)",
  "Shell redirect/tee write to a SOURCE file is blocked (covers > >> tee, hidden $var/$() targets, and all important code extensions). Edit source via the Edit/Write tool or 'wkappbot file edit' -- those go through harness:skill review.",
  "",
  "## harness:warn wkedit.*--line.*\\\\",
].join("\n");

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

// Only recognize the recorded command shape; do not reinterpret arbitrary shell
// commands in the rule engine. In argv form the quoted fragment is already one token.
function studyCallOf(block, call) {
  const name = String(block && block.name || "");
  const input = block && block.input || {};
  if (/^(?:functions\.)?(?:exec_command|shell_command)$/.test(name)) {
    return { toolName: "Bash", command: strOr(input.cmd) || strOr(input.command) };
  }
  if (name === "wkappbot_cli" && Array.isArray(input.args) && input.args[0] === "skill" &&
      input.args.every(x => typeof x === "string")) {
    return Object.assign({}, call, { studyArgv: ["wkappbot"].concat(input.args) });
  }
  return call;
}
function studyPayment(call) {
  if (!isKnowledgeCall(call)) return null;
  const raw = String(call.command || "").trim();
  let argv = call.studyArgv;
  if (!argv) {
    // Match quoted values without interpreting shell expansions; reject unmatched
    // quotes, split tokens, redirects and operators by requiring a full tokenization.
    const tokens = raw.match(/(?:'[^']*'|"[^"\\$`]*"|[^\s'"\\$`#]+)(?=\s|$)/g) || [];
    if (tokens.join(" ").replace(/\s+/g," ") !== raw.replace(/\s+/g," ")) return null;
    argv = tokens.map(t => /^['"]/.test(t) ? t.slice(1,-1) : t);
  }
  if (argv[1] !== "skill" || !/^[a-z0-9][a-z0-9-]*$/i.test(argv[3] || "")) return null;
  const verb = argv[2];
  const accepted = verb === "read" ? ["--keep","--app","--budget","--if-newer"] :
    verb === "edit" ? ["--like","--why","--app"] : [];
  if (!accepted.length) return null;
  let like = false;
  for (let j = 4; j < argv.length; j++) {
    const opt = argv[j];
    if (!accepted.includes(opt)) return null;
    if (opt === "--if-newer") continue;
    const value = argv[++j];
    if (!value || !value.trim() || value.startsWith("--")) return null;
    if (opt === "--like") {
      if (like) return null;
      like = true;
    }
  }
  return verb === "read" || like ? { skill: argv[3].toLowerCase(), field: verb === "read" ? "read" : "liked" } : null;
}

// Like the Codex Reflex projection, a tool invocation is not evidence of success.
// Persist only the small remediation ticket; tool arguments and result text are not needed.
const MAX_REMEDIATIONS = 64;
function rememberPayment(debt, call, stream, id) {
  if (!debt || !isKnowledgeCall(call) || typeof id !== "string" || !id || id.length > 160 ||
      typeof stream !== "string" || stream.length > 200) return;
  const payment = studyPayment(call);
  if (!payment) return;
  const sk = debt.skills.find(x => x.id === payment.skill);
  if (!sk || sk[payment.field]) return;
  const pending = debt.pending || (debt.pending = []);
  if (!pending.some(p => p.stream === stream && p.id === id)) {
    pending.push({ stream, id, skill: sk.id, field: payment.field });
    if (pending.length > MAX_REMEDIATIONS) pending.shift();
  }
}
function settlePayment(debt, stream, result) {
  if (!debt || !Array.isArray(debt.pending) || !result || typeof result.is_error !== "boolean") return;
  const i = debt.pending.findIndex(p => p.stream === stream && p.id === result.tool_use_id);
  if (i < 0) return;
  const [p] = debt.pending.splice(i, 1);
  if (result.is_error !== false) return;
  const sk = debt.skills.find(x => x.id === p.skill);
  if (sk) sk[p.field] = true;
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
  const pending = Array.isArray(d.pending) ? d.pending.slice(-MAX_REMEDIATIONS).filter(p =>
    p && typeof p.stream === "string" && p.stream.length <= 200 &&
    typeof p.id === "string" && p.id.length > 0 && p.id.length <= 160 &&
    (p.field === "read" || p.field === "liked") && skills.some(sk => sk.id === p.skill)) : [];
  return messages.length || skills.length ? { messages, skills, pending } : null;
}

function refusalText(messages, debt, why) {
  const lines = messages.slice();
  const left = owed(debt);
  let tail = "[harness:review] Refused before the tool ran (block mode): " + why + ". The tool did not run.";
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
  const texts = [DEFAULT_RULES].concat(Array.isArray(i.ruleTexts) ? i.ruleTexts : []);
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
    const stream = Array.isArray(i.rowStreams) ? i.rowStreams[r] : "";
    const content = row && row.message && Array.isArray(row.message.content) ? row.message.content : [];
    for (let b = 0; b < content.length; b++) {
      const blk = content[b];
      if (!blk) continue;
      if (row.type === "user" && blk.type === "tool_result") { settlePayment(debt, stream, blk); continue; }
      if (row.type !== "assistant" || blk.type !== "tool_use") continue;
      evaluated++;
      const w = judge(rules, blk, platform, false);
      if (!w || w.type !== "block") rememberPayment(debt, studyCallOf(blk, callOf(blk)), stream, blk.id);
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
    const call = studyCallOf(blk, callOf(blk));
    current = judge(rules, blk, platform, true);
    if (current) {
      warnings.unshift(current);
      if (mode === "block" && current.type === "block") { debt = mint(debt, current); fresh.unshift(current); }
    }
    if (mode === "block") {
      if (current && current.type === "block") { refused = true; why = "this call matched a harness block rule"; }
      else if (fresh.length) { refused = true; why = "an earlier call in this session matched a harness block rule"; }
      else if (owed(debt).length && !isKnowledgeCall(callOf(blk)) && !studyPayment(call)) { refused = true; why = "guard skills named by an earlier refusal are still owed"; }
    }
    if (mode === "block" && !refused && cur.recorded !== false) {
      rememberPayment(debt, call, typeof cur.stream === "string" ? cur.stream : "", cur.id);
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
    const lines = ["[harness:review] Checked before the tool ran (" + mode + " mode): " + warnings.length + " call" + (warnings.length === 1 ? "" : "s") +
      " matched harness rules" + counts + ". This is a warning only: nothing was blocked and the tool ran; its result follows."];
    for (let w = 0; w < warnings.length && w < maxListed; w++) lines.push(line(warnings[w]));
    if (warnings.length > maxListed) lines.push("- and " + (warnings.length - maxListed) + " more");
    text = lines.join("\n");
  }
  return { mode, block: refused, evaluated, matched: warnings.length, debt,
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
        // An exported row can contain both already-judged and new calls. Deduplicate per
        // block instead of the whole row, preserving assistant text and genuinely new calls.
        if (typeof row.uuid === "string" && row.uuid) {
          const uuidKey = results(row).length ? "r:" + JSON.stringify([id, row.uuid]) : "u:" + row.uuid;
          if (seen.indexOf(uuidKey) >= 0) continue;
          seen.push(uuidKey);
        }
        const blocks = content(row);
        const filtered = blocks.filter(b => {
          if (!b) return false;
          if (b.type === "tool_result") return dropped.indexOf(String(b.tool_use_id)) < 0;
          if (b.type !== "tool_use") return true;
          const ix = skip.indexOf(String(b.id));
          if (ix >= 0) { skip.splice(ix, 1); return false; }
          const key = callKey(b);
          if (key && seen.indexOf("t:" + key) >= 0) { dropped.push(String(b.id)); return false; }
          if (key) seen.push("t:" + key);
          return true;
        });
        if (blocks.length && !filtered.length) continue;
        const record = filtered.length === blocks.length ? row :
          Object.assign({}, row, { message: Object.assign({}, row.message, { content: filtered }) });
        picked.push({ stream: id, row: record, ts, n: n++ });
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
    const answer = review({ rows: picked.map(p => p.row), rowStreams: picked.map(p => p.stream),
      current: cur ? { id: String(cur.id), name: cur.name, input: cur.input, stream: cur.stream, recorded: cur.recorded } : null, mode,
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
  // The pre-call harness gate (owner orders 2026-12-14): the host sends {current,now,mode,ruleTexts,platform}; the core reads the caller session's
  // hippo-format trajectory through the read-only trail.* host ops, keeps its judge state through trail.state.*, judges, measures closed turns and
  // answers {mode,block,evaluated,matched,debt,current,warnings,text,sources,measure,reviewVersion}. The app only routes here; a core update
  // replaces the judge with no APK release. No answer (an io failure inside the gate) is {} and the call runs: fail open.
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
    return JSON.stringify({ mode: r.mode, block: r.block, evaluated: r.evaluated, matched: r.matched, debt: r.debt, current: r.current, warnings: r.warnings,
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
