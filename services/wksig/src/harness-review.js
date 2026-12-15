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
export const HARNESS_REVIEW_VERSION = "review-3";

export const DEFAULT_RULES = [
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
export function parseRules(text) {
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
export function callOf(block) {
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
export function ruleVerdict(rules, call, platform) {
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
export function namedSkills(text) {
  const out = [];
  const re = /(?:wkappbot\s+skill\s+read|->)\s+([a-z0-9][a-z0-9-]*[a-z0-9])\b/g;
  let m;
  while ((m = re.exec(String(text || "")))) if (out.indexOf(m[1]) < 0) out.push(m[1]);
  return out;
}

// The road that pays a debt stays open while blocked (as the harness named-skill-debt guard): one plain `wkappbot skill ...` or `wkappbot file read` command.
const KNOWLEDGE_RE = /^\s*wkappbot(?:-core)?(?:\.exe)?\s+(?:skill|file\s+read)\b/i;
export function isKnowledgeCall(call) {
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

export function review(input) {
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
