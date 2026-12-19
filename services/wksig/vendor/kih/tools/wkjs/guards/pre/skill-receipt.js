// VERIFIED 2026-11-12 (kih ROOT 3): node tools/wkjs/parity.js --guard skill-receipt reads RESULT 47/47 on origin/main plus the ROOT 3 branch.
// tools/wkjs/guards/pre/skill-receipt.js -- JS port of the RECEIPT-STEP guard of tools/wkharness-guards-skilledit.ps1 (lines 129-137, 184-193)
// and of Test-WkSkillStepIsReceipt (tools/wkharness-common-receipt-checker.ps1, 49 lines). Mode: shadow (registry row).
// Owner order 2026-11-08 via the kih spokesman: a no-pwsh seat accepted a "Stall reset ..." add-step on any skill, because
// tools/wkjs had no receipt check (agent-on-load holds 178 such steps of 291).
// Oracle: oracle/skill-receipt.ps1 (dot-sources the real receipt checker). Corpus: corpus/skill-receipt.jsonl.
//
// EVERY INPUT THE PS1 READS: only the shell command text (ps1 line 130 extracts the skill id and the --add-step text) and the
// step text itself. The skilledit guard runs a tier-floor check (lines 143-163) and a step-count check (lines 165-182) BEFORE the
// receipt check; both read the skill store and are NOT PORTED here (they are separate guards), so this row judges the receipt
// rule alone. No env switch, no state file, no subagent flag. The ps1 has no user-install gate, so none is applied.
//
// .NET versus JS (parity cases s42 and s43): .NET \b, \d and \s are Unicode, JS ones are ASCII or differ (JS \s also matches
// U+FEFF, .NET does not), so every regex below spells them out with the u flag:
//   \w = [\p{L}\p{Mn}\p{Nd}\p{Pc}], \b = a boundary between that class and its complement, \d = \p{Nd}, \s = [\f\n\r\t\v\u0085\p{Z}].
"use strict";
const { wkLap } = require("../../contract");

const W = "\\p{L}\\p{Mn}\\p{Nd}\\p{Pc}";
const B = "(?:(?<=[" + W + "])(?![" + W + "])|(?<![" + W + "])(?=[" + W + "]))";   // .NET \b
const S = "[\\f\\n\\r\\t\\v\\u0085\\p{Z}]";                                          // .NET \s
const NS = "[^\\f\\n\\r\\t\\v\\u0085\\p{Z}]";                                        // .NET \S
const D = "\\p{Nd}";                                                                // .NET \d

// ps1 line 130: skill\s+edit\s+(id)\b[^\r\n]*?--add-step[=\s]+("text"|'text')
const RE_ADD_STEP = new RegExp("skill" + S + "+edit" + S + "+([A-Za-z0-9_.-]+)" + B + "[^\\r\\n]*?--add-step(?:=|" + S + ")+(?:\"([^\"]*)\"|'([^']*)')", "iu");
// checker line 34
const RE_RECEIPT_HEAD = new RegExp("^(stall[- ]?(guard )?reset|score boost|tier[- ]gate (compliance )?score boost|boost score|reflex measured|fleet (unlock|reset|unblock)|session check pass|touch stall guard|subagent verified|additional high quality score step|insight:?|unblock|unblocking)" + B, "iu");
// checker line 39
const RE_CMD_ARROW = new RegExp("^(cmd|test|done)" + S + "*=>" + S + "*" + NS + "+$", "iu");
// checker line 44
const RE_DATE = new RegExp(B + "20" + D + D + "-" + D + D + "-" + D + D + B, "u");
const RE_TEACH = new RegExp(B + "(because|why|when|how|rule|never|always|must)" + B, "iu");
// checker line 31
const RE_NUM_PREFIX = new RegExp("^" + D + "+\\." + S + "*", "u");
// .NET Trim and IsNullOrWhiteSpace use char.IsWhiteSpace: it keeps U+FEFF and adds U+0085 and U+001C-U+001F.
const WS = "[\\t\\n\\v\\f\\r\\u001c-\\u001f\\u0020\\u0085\\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000]";
const RE_TRIM = new RegExp("^" + WS + "+|" + WS + "+$", "gu");

const DENY_TEXT = "[skilledit-guard] BLOCKED: step text is a receipt (Stall reset, Unblock, Insight, score-boost receipts are deleted on sight per owner directive 2026-09-17). Write the lesson that should persist, not the action that cleared a gate.";

function netTrim(text) {
  wkLap("skill-receipt: netTrim");
  return String(text).replace(RE_TRIM, "");
}

// Test-WkSkillStepIsReceipt: true when a proposed step records an action and teaches nothing.
function isReceipt(text) {
  wkLap("skill-receipt: isReceipt");
  if (text === null || text === undefined || netTrim(text) === "") return true;
  const t = netTrim(text).replace(RE_NUM_PREFIX, "");
  if (RE_RECEIPT_HEAD.test(t)) return true;
  if (RE_CMD_ARROW.test(t)) return true;
  if (t.length < 90 && RE_DATE.test(t) && !RE_TEACH.test(t)) return true;
  return false;
}

// ps1 lines 129-141: the id and the add-step text of a skill edit command, or null when the command is no add-step.
function addStepOf(cmd) {
  wkLap("skill-receipt: addStepOf");
  const m = RE_ADD_STEP.exec(String(cmd || ""));
  if (!m) return null;
  const id = m[1];
  const text = m[2] !== undefined ? m[2] : (m[3] !== undefined ? m[3] : "");
  if (!id || !text) return null;
  return { id, text };
}

module.exports = {
  name: "skill-receipt",
  event: "pre",
  tag: "skilledit-guard",
  order: 31,
  isReceipt,
  addStepOf,
  check(ctx) {
    wkLap("skill-receipt: check");
    try {
      const step = addStepOf(ctx && ctx.command);
      if (!step) return { verdict: "allow" };
      if (isReceipt(step.text)) return { verdict: "deny", text: DENY_TEXT };
      return { verdict: "allow" };
    } catch (e) {
      return { verdict: "allow" };
    }
  },
};
