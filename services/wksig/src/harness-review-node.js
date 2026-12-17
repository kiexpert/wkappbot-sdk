// harness-review-node: the FULL judge for hosts that have node: it runs the kih trajectory judge (tools/wkjs/judge/trajectory.js, vendored byte-identical at the
// pinned kih sha in services/wksig/vendor/kih, proved by MANIFEST.json) over the recorded rows, so a verdict here is the Claude PreToolUse hook's own verdict (same guard
// modules, same refusal text), not a copy of its rules. Not embedded in the QuickJS core (it needs fs and require): the phone core runs the pure regex fallback of
// harness-review.js, whose every verdict says judge "regex-fallback". Every verdict here says judge "full". When the vendored judge cannot load, this falls back to the pure
// review and says so; it never reports "full" for a fallback.
//   reviewNode({ rows, current: { name, input, id }, skillId, offset, sid, repoRoot, mode, ... }, { vendorDir })
//     current set      -> the incoming call is judged like a pre hook, then every row since `offset` is batch-reviewed (gate)
//     skillId set      -> the skill-read checkpoint: the batch review runs first, a violation is served as a forced-like debt before the skill text
//     -> { judge: "full", block, phase, text, nextOffset, violations } | the pure review result ({ judge: "regex-fallback", ... })
import { createRequire } from "node:module";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { callOf, review } from "./harness-review.js";

const here = path.dirname(fileURLToPath(import.meta.url));
export const VENDOR_DIR = path.resolve(here, "../vendor/kih");
const req = createRequire(import.meta.url);

export function loadJudge(vendorDir) {
  try { return req(path.join(vendorDir || VENDOR_DIR, "tools/wkjs/judge/trajectory.js")); } catch (e) { return null; }
}

function toJudgeCall(block) {
  const c = callOf(block);
  if (c.command || c.toolName === "Bash" || c.toolName === "PowerShell" || c.toolName === "shell_command") return { tool: c.toolName, input: { command: c.command } };
  return { tool: c.toolName, input: { file_path: c.filePath, content: c.content } };
}

// Claude-transcript rows (the AppBot session JSONL) -> the judge's rows
export function judgeRows(rows) {
  const out = [];
  for (const row of Array.isArray(rows) ? rows : []) {
    const m = row && row.message;
    const content = m && Array.isArray(m.content) ? m.content : [];
    for (const b of content) {
      if (!b) continue;
      if (b.type === "tool_use") { const c = toJudgeCall(b); out.push({ role: "assistant", tool: c.tool, input: c.input, id: b.id }); }
      else if (b.type === "tool_result") out.push({ role: "tool_result", id: b.tool_use_id, text: typeof b.content === "string" ? b.content : JSON.stringify(b.content || "") });
      else if (b.type === "text") out.push({ role: m.role === "user" ? "user" : "assistant", text: String(b.text || "") });
    }
  }
  return out;
}

export async function reviewNode(input, opts) {
  const i = input || {};
  const o = opts || {};
  const J = o.judge || loadJudge(o.vendorDir);
  if (!J || !i.repoRoot) return review(i); // honest fallback: the pure result already says "regex-fallback"
  const rows = judgeRows(i.rows);
  const common = { rows, offset: Number(i.offset) || 0, sid: i.sid, repoRoot: i.repoRoot, cwd: i.cwd || i.repoRoot, dir: o.tmpDir };
  if (i.skillId) {
    const r = await J.skillCheckpoint({ ...common, skillId: String(i.skillId) });
    return { judge: "full", block: !r.allowed, phase: r.phase, text: r.text, nextOffset: r.nextOffset, violations: r.violations, named: r.named, rows: r.rows };
  }
  const cur = i.current && typeof i.current.name === "string" ? i.current : null;
  const call = cur ? toJudgeCall({ name: cur.name, input: cur.input }) : { tool: "Bash", input: { command: "true" } };
  const r = await J.gate({ ...common, call });
  return { judge: "full", block: !r.allowed, phase: r.phase, text: r.text, nextOffset: r.nextOffset, violations: r.violations, rows: r.rows };
}
