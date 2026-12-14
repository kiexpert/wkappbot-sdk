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
export const HARNESS_REVIEW_VERSION = "review-1";

export const DEFAULT_RULES = [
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
export function parseRules(text) {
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

export function review(input) {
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
