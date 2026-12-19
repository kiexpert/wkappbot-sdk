'use strict';
// tools/wkjs/guards/pre/agent-evidence.js -- PROTO port of eleven ps1-only PreToolUse refusals (census rows 1-4, 6-8, 10-12, 15).
// Each export is ONE guard object; a registry row names it with "export". Every function opens with wkLap.
// Shadow mode only: nothing here changes the live ps1 hub until ROOT promotes the rows.
//
// PORTED (tag -> export -> ps1 source; the live call site in brackets):
//   agent-debrief-gate     agentDebriefGate       tools/wkharness-guards-agent.ps1:181-198 (Agent only), :350 (cross-family, non-Agent)
//   agent-brief            agentBrief             tools/wkharness-guards-agent.ps1:234-259, Get-WkAgentBriefState tools/wkharness-common-skillscore.ps1:1-86
//   reflex-pulse-gate      reflexPulseGate        tools/wkharness-guards-agent.ps1:262-290 (NOT Agent-gated in the ps1)
//   dialectic-incomplete   dialecticIncomplete    tools/wkharness-guards-evidence.ps1:352-374 (LIVE; -dietwire-sonnet.ps1 is a PROTO, not ported)
//   brief-ref-tier-score   briefRefTierScore      tools/wkharness-guards-evidence.ps1:376-416 (LIVE; -dietwire-sonnet.ps1 is a PROTO)
//   claude-md-diet-score   claudeMdDietScore      tools/wkharness-guards-evidence.ps1:135-197 [dispatch call :420 passes -WarnOnly]
//   harness:slow           harnessSlow           tools/wkharness.ps1:1297-1301
//   watchdog               watchdog              tools/wkharness-guards-infra.ps1:80-104
//   pending-protect        pendingProtect        tools/wkharness-guards-infra.ps1:107-121
//   bg-task                bgTask                tools/wkharness-guards-infra.ps1:256-296
//   harness:block          harnessBlock          tools/wkharness-guards-rules.ps1:45-157 + tools/wkharness-guards-outoffolder-edit.ps1:1-21
//
// INJECTED STATE (ctx). The JS side cannot read these itself. A missing key takes the default in brackets.
//   ctx.debrief {decision, needsCreate, model, reason, reflectionSkillId, rootNote}  [none: no reactive block]   Get-WkAfgVerdict
//   ctx.freshness {stale, skillId, model, score}, ctx.freshnessWaived bool           [none]                      Test-WkReflectionFreshnessVerdict
//   ctx.freshnessCross {stale, skillId, score}, ctx.opusParallelTarget bool          [none / false]              cross-family site, RootModel-scoped verdict
//   ctx.lastModel string                                                             ['']                        $lastModel
//   ctx.pulse {block, reason}, ctx.forcedLikeNote string, ctx.wkappbotShim bool      [none / '' / false]         Test-WkReflexPulseGate, Get-WkForcedLikeDebtNote, shim probe
//   ctx.internalSpawn bool, ctx.stallExempt bool, ctx.recentCounts {haiku, sonnet}  [false / false / 0,0]        Test-WkInternalSpawn, Test-WkOpusBudgetExempt, Get-WkRecentModelCount
//   ctx.skillScore(id) -> number|null, ctx.priorRefCount(id) -> number               [null = no judgement / 0]   Get-WkSkillBaseScore, Get-WkEvidencePriorRefCount
//   ctx.briefRefBlock bool                                                           [env WKHARNESS_BRIEF_REF_BLOCK === '1']  (caller-settable env gate: see GAPS)
//   ctx.dietScore number|null, ctx.claudeMdLines number, ctx.dietWarnOnly bool, ctx.paceNote string
//                                                                                    [no dietScore: allow / 0 / true / '']   Get-WkDietScoreForRepo, pace co-note
//   ctx.elapsedMs number, ctx.harnessFlags bool, ctx.slowExempt bool, ctx.hotspotText string
//                                                                                    [no elapsedMs: allow]       $script:_harnessSw, -Status/-Test/-Friction, Test-WkSlowBlockExempt
//   ctx.ramLoadPct number, ctx.watchdogGatePct number, ctx.recoveryCommand bool     [-1 unknown / env or 88 / false]  RAM probe, Test-WkPrefixCommand|SkillCommand|GitCommand
//   ctx.pendingMark {sessionId, maxCount, mdText}                                    [none: allow]               pending_baseline.json + the Pending section text
//   ctx.bgPending [{outputFile}]                                                     [none: allow]               $TEMP\claude_bg_pending.json, read by the runner
//   ctx.ruleTexts [string]                                                           [read CLAUDE.md, REFLEX.md, family MD, ~/.claude copies]
//   ctx.family string                                                                [''] onloadFamily
//   ctx.cleanCommand string                                                          [command]                   $_cleanCmd
//
// GAPS (named, not silently dropped):
//   1. Side effects are NOT ported: pending-protect's maxCount ratchet write and bg-task's clearing write. The runner owns them.
//   2. harness:block 'allow' rules: the ps1 exit-0 skips every later guard; here the verdict is allow for THIS guard only.
//   3. harness:block 'warn' rules print to stderr in the ps1; here they return a context verdict.
//   4. harness:block: a rule whose pattern needs an inline flag other than (?i), or that JS rejects, is skipped (fail-open).
//   5. agent-brief: Get-WkBriefImprovementTip (an optional tip appended when loaded) is not ported; the base text is byte-identical.
//   6. agent-brief: the reflection-id static map is a COPY of REFL_MAP in tools/wkjs/guards/pre/agent-brief.js (its dynamic candidates are not ported).
//   7. reflex-pulse-gate: Test-WkReflexPulseGate (transcript scan) is not ported; the runner supplies ctx.pulse.
//   8. claude-md-diet-score: the scorer Get-WkDietScoreForRepo is not ported; with no ctx.dietScore this guard allows.
//      The live ps1 only warns at dispatch; the block branch runs only when ctx.dietWarnOnly === false.
//      The -dietwire-sonnet.ps1 PROTO (WKHARNESS_MD_DIET_OK bypass) is deliberately NOT ported.
//   9. harness:slow: the ps1 threshold in code is 4000 ms (its message says 3000 ms). Ported as code. ctx.elapsedMs must be the hub wall time.
//  10. ENV GATES mirrored for parity, flagged for ROOT: WKHARNESS_BRIEF_REF_BLOCK, WKHARNESS_WATCHDOG_GATE_PCT, WKHARNESS_TEST_RAM_PCT,
//      WK_PULSE_SECTOR_EXEMPT, WKHARNESS_SELFTEST. Caller-settable gate vars are a backdoor under the ENV VAR REFLEX.
//  11. RAM: the ps1 probe is disabled (the "0 -and" branch), so only ctx.ramLoadPct or the test env can set a load.
//  12. harness:block out-of-folder edit (Test-WkOutOfFolderEdit) IS ported in full.
//  13. Rule-file parsing: the ps1 .+ keeps a trailing CR on CRLF files; JS . does not, so the expr text can differ by that CR.

const os = require('os');
const fs = require('fs');
const path = require('path');

let wkLap;
try { ({ wkLap } = require('../../contract')); } catch (e1) {
  try { ({ wkLap } = require(path.join(__dirname, '..', '..', 'contract'))); } catch (e2) {
    wkLap = function noopLap() {};
  }
}

// ---- constants (regexes copied from the ps1 sources; ps1 -match is case-insensitive, so 'i' where the ps1 is) ----
const SHELL_TOOLS = ['Bash', 'PowerShell', 'shell_command'];
const READONLY_TOOLS = ['Read', 'view_file', 'read_file', 'Glob', 'Grep', 'LS', 'TodoRead', 'TaskGet', 'TaskList', 'TaskOutput', 'WebSearch', 'WebFetch', 'ToolSearch']; // classify.ps1:83-87
const EDIT_TOOLS = ['Edit', 'Write', 'Update', 'MultiEdit', 'NotebookEdit', 'write_to_file', 'replace_file_content']; // outoffolder-edit.ps1:12
const FAMILY_MD = { gemini: 'GEMINI.md', codex: 'AGENTS.md', agy: 'AGY.md', grok: 'GROK.md' }; // rules.ps1:56-62

// Get-WkAfgReflectionSkillId static map, debrief.ps1:10-21 (COPY of agent-brief.js REFL_MAP, see GAPS 6).
const REFL_MAP = {
  haiku: 'haiku-reflection', sonnet: 'sonnet-reflection', codex: 'gpt-reflection', gpt: 'gpt-reflection',
  'codex-mini': 'gpt-mini-reflection', 'gpt-mini': 'gpt-mini-reflection', gemini: 'gemini-flash-reflection',
  flash: 'gemini-flash-reflection', opus: 'opus-self-reflection',
};

const RE_SKILL_READ_ALL = /\bwkappbot(?:-core(?:\.exe)?)?\s+skill\s+read\b/gi;           // Get-WkAgentBriefState:20
const RE_AGENT_ON_LOAD = /wkappbot(?:-core(?:\.exe)?)?\s+skill\s+read\s+agent-on-load\b/i; // skillscore:23
const RE_LABEL_BOUNDARY = /\s+(?=(?:[1-5][.)]\s*)?(?:Goal|Files|Approach|Constraints|Exit(?:\s*criterion)?)\b[^\r\n:]{0,40}:)/gi; // skillscore:18
const LABELS = [ // skillscore:40-46, order Goal Files Approach Constraints Exit
  ['Goal', /(?:^|\r?\n)\s*[#>*_\-]{0,4}\s*(?:1[.)]\s*)?(?:Goal|Objective|Purpose)\b[^\r\n:=\-*]{0,40}\**(?:[:=\-]|$)/im],
  ['Files', /(?:^|\r?\n)\s*[#>*_\-]{0,4}\s*(?:2[.)]\s*)?(?:Files?|Scope)\b[^\r\n:=\-*]{0,40}\**(?:[:=\-]|$)/im],
  ['Approach', /(?:^|\r?\n)\s*[#>*_\-]{0,4}\s*(?:3[.)]\s*)?(?:Approach|Plan|Method|Steps)\b[^\r\n:=\-*]{0,40}\**(?:[:=\-]|$)/im],
  ['Constraints', /(?:^|\r?\n)\s*[#>*_\-]{0,4}\s*(?:4[.)]\s*)?(?:Constraints?|Rules)\b[^\r\n:=\-*]{0,40}\**(?:[:=\-]|$)/im],
  ['Exit', /(?:^|\r?\n)\s*[#>*_\-]{0,4}\s*(?:5[.)]\s*)?(?:Exit(?:\s+criteria?)?|Done|Deliverables?)\b[^\r\n:=\-*]{0,40}\**(?:[:=\-]|$)/im],
];
const RE_GOAL_BODY = /(?:^|\r?\n)\s*[#>*_\-]{0,4}\s*(?:1[.)]\s*)?(?:Goal|Objective|Purpose)\b[^\r\n:=\-*]{0,40}\**(?:[:=\-]|$)\s*([\s\S]*?)(?=(?:\r?\n\s*[#>*_\-]{0,4}\s*(?:2[.)]\s*)?(?:Files?|Scope)\b[^\r\n:=\-*]{0,40}\**(?:[:=\-]))|(?![\s\S]))/im; // skillscore:74
const RE_ID_READ_TOKEN = /wkappbot(?:-core(?:\.exe)?)?\s+skill\s+read\s+\S+/gi;             // skillscore:60
const RE_ID_FILE = /\b[\w][\w./\\-]*\.(?:ps1|psm1|psd1|py|pyw|cs|csx|csproj|sln|ts|tsx|js|jsx|json|jsonl|md|cmd|sh|bash|yml|yaml|toml|txt|log)\b/i; // skillscore:61
const RE_ID_TS = /\b\d{9,10}\.\d{3,9}\b|\b\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?\b/;  // skillscore:62
const RE_ID_HASH = /\b[0-9a-f]{7,40}\b/i;                                                    // skillscore:63
const RE_MINI_FLASH_HAIKU = /mini|flash|haiku/i;                                             // guards-agent.ps1:234
const RE_OPUS = /opus/i;
const RE_SONNET = /sonnet/i;
const RE_CHEAP = /(haiku|codex|gemini|flash|gpt-mini|groq|cerebras|ask-)/i;                 // evidence.ps1:337
const RE_BRIEF_ID = /\bwkappbot\s+skill\s+read\s+([A-Za-z0-9_.][A-Za-z0-9_.-]*)\b/gi;                     // evidence.ps1:382
const RE_CD_ROOT = /^\s*cd\s+["']?([^\s;&|"']+)["']?\s*$/i;                                 // guards-agent.ps1:277
const RE_PENDING_SECTION = /##\s+Pending([\s\S]*?)(?=\n##\s|$)/;                             // infra.ps1:114
const RE_PENDING_ITEM = /^- \[[ xX]\]/gm;                                                    // infra.ps1:115
const RE_HARNESS_RULE = /^##\s+harness:(\w+)\s+(.+)$/gim;                                    // rules.ps1:25
const RE_OUT_SETTINGS = /[\\/]\.claude[\\/]settings(\.local)?\.json$/i;                     // outoffolder-edit.ps1:15

// ---- small helpers (every one opens with wkLap) ----
function allow() {
  wkLap('agent-evidence: allow');
  return { verdict: 'allow' };
}
function deny(text) {
  wkLap('agent-evidence: deny');
  return { verdict: 'deny', text };
}
function note(text) {
  wkLap('agent-evidence: note');
  return { verdict: 'context', text };
}
function escapeRe(s) {
  wkLap('agent-evidence: escapeRe');
  return String(s).replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}
function namesSkill(prompt, id) {
  wkLap('agent-evidence: namesSkill');
  return new RegExp('wkappbot(?:-core(?:\\.exe)?)?\\s+skill\\s+read\\s+' + escapeRe(id) + '\\b', 'i').test(prompt);
}
function reflIdFor(model) {
  wkLap('agent-evidence: reflIdFor');
  if (!model || !String(model).trim()) return null;
  const lower = String(model).toLowerCase();
  let bestLen = -1;
  let bestId = null;
  for (const key of Object.keys(REFL_MAP)) {
    if (lower.includes(key) && key.length > bestLen) { bestLen = key.length; bestId = REFL_MAP[key]; }
  }
  return bestId;
}
function intOr(v, dflt) {
  wkLap('agent-evidence: intOr');
  const n = Number(v);
  return (v !== undefined && v !== null && v !== '' && Number.isFinite(n)) ? n : dflt;
}
function fold(p) {
  wkLap('agent-evidence: fold');
  return process.platform === 'win32' ? String(p).toLowerCase() : String(p);
}

// ---- agent-debrief-gate ----  (guards-agent.ps1:181-198, :350)
function debriefText(v) {
  wkLap('agent-evidence: debriefText');
  const id = v.reflectionSkillId || '';
  const root = v.rootNote || '';
  if (v.needsCreate) {
    return `[agent-debrief-gate] The last delegated agent (model: ${v.model}) appears to have FAILED its mission (${v.reason}) and NO reflection skill exists for this model yet. Before the next Agent dispatch, CREATE one: wkappbot skill contribute --id ${id} --title "${v.model} reflection" --desc "<failure modes>" --steps "<the failure reflex + fix>" --requirement "<cmd> => <expected>" (repeat --requirement 3x).${root} -> wkappbot skill read agent-debrief-gate`;
  }
  return `[agent-debrief-gate] The last delegated agent (model: ${v.model}) appears to have FAILED its mission (${v.reason}) and ${id} has not recorded it yet. Before the next Agent dispatch, record the REAL lesson in that model's own core or -howto tier: wkappbot skill edit ${id}-howto --add-step (the lesson). If that tier refuses for a low score, HEAL IT FIRST by moving its dated steps to the -ref tier: wkappbot skill edit ${id}-howto --find '<fragment>' --move-to ${id}-ref -- then add the lesson (VERIFIED 2026-09-15, fix 91ce03c96: a -howto id now finds its own -howto-ref archive as a sibling, so this move-to route is reliable). NEVER open a new -tN-archive tier and never write a round receipt just to clear this gate (owner ruling 2026-09-14, agent-debrief-gate step 1).\n  THEN VERIFY, DO NOT TAKE ITS WORD: re-run its commands and open the files. A report is intent; the artifact is fact. Green checklists have arrived while the code did nothing at all.\n  FIX THE BRIEF, NOT THE BLAME -- a sharper criterion beats a different model. Give it: a NONCE echoed before each command, an EVIDENCE FILE at a path YOU name, the FAILING HALF (show it broken without the change, then working with it), and the EXACT command including the wrapper.\n  Then dispatch again, and keep going until it passes.\n  An honest 'I could not, here is where it broke' IS a good round -- say so, and never claim done without the line the mechanism prints about itself. Unverified success is the most expensive outcome: a visible failure costs one round, a false pass costs every round built on top of it.${root} -> wkappbot skill read agent-debrief-gate`;
}
function freshnessText(f, cross) {
  wkLap('agent-evidence: freshnessText');
  const tag = cross ? 'PROACTIVE FRESHNESS CHECK (cross-family)' : 'PROACTIVE FRESHNESS CHECK';
  const who = cross ? '' : ` (model ${f.model})`;
  return `[agent-debrief-gate] ${tag}: reflection skill ${f.skillId}${who} has decayed to score ${f.score}/100 (below 70) -- this reflex is no longer fit to govern a delegation. If it is a FAT skill (over 10 steps, no -howto/-ref tiers), a simple add-step will NOT raise the score -- it needs a genuine 3-tier split. Fix: wkappbot skill read knowledge-ification-procedure-jisikhwa then split ${f.skillId}. -> wkappbot skill read agent-debrief-gate`;
}
function agentDebriefCheck(ctx) {
  wkLap('agent-evidence: agentDebriefCheck');
  const v = ctx.debrief;
  if (ctx.toolName === 'Agent') {
    if (v && v.decision === 'block') return deny(debriefText(v));
    const f = ctx.freshness;
    if (f && f.stale && !ctx.freshnessWaived) return deny(freshnessText(f, false));
    return allow();
  }
  const fc = ctx.freshnessCross;
  if (ctx.opusParallelTarget && fc && fc.stale && !ctx.freshnessWaived) return deny(freshnessText(fc, true));
  return allow();
}

// ---- agent-brief ----  (guards-agent.ps1:233-259; Get-WkAgentBriefState)
function briefState(prompt, model) {
  wkLap('agent-evidence: briefState');
  const st = { skillRefs: 0, missingFixed: [], missingBrief: [], hasPrecise: false, descWords: 0 };
  if (!prompt || !prompt.trim()) return st;
  const scan = prompt.replace(RE_LABEL_BOUNDARY, '\n');
  st.skillRefs = (prompt.match(RE_SKILL_READ_ALL) || []).length;
  if (!RE_AGENT_ON_LOAD.test(prompt)) st.missingFixed.push('agent-on-load');
  const reflId = reflIdFor(model);
  if (reflId && !namesSkill(prompt, reflId)) st.missingFixed.push(reflId);
  for (const [name, re] of LABELS) {
    if (!re.test(scan)) st.missingBrief.push(name);
  }
  const stripped = prompt.replace(RE_ID_READ_TOKEN, ' ');
  st.hasPrecise = RE_ID_FILE.test(stripped) || RE_ID_TS.test(stripped) || RE_ID_HASH.test(stripped);
  const goal = RE_GOAL_BODY.exec(scan);
  st.descWords = goal ? goal[1].split(/\s+/).filter((w) => /\w/.test(w)).length : 0;
  return st;
}
function agentBriefCheck(ctx) {
  wkLap('agent-evidence: agentBriefCheck');
  const ti = ctx.toolInput || {};
  const model = String(ti.model || '');
  if (ctx.toolName !== 'Agent' || RE_MINI_FLASH_HAIKU.test(model)) return allow();
  if (process.env.WKHARNESS_SELFTEST === '1') return allow();
  const st = briefState(String(ti.prompt || ''), model);
  if (st.skillRefs < 3) return deny(`[agent-brief] An agent starts with ZERO context -- the 3 skill reads ARE its only briefing. Found only ${st.skillRefs}/3; add the rest (one 'wkappbot skill read <id>' per line, include agent-on-load and this model own reflection skill). Use: Agent.cmd --model haiku. -> wkappbot skill read harness-agent-brief-guard`);
  if (st.missingFixed.length) return deny(`[agent-brief] Brief is missing REQUIRED-BY-ROLE skill(s): ${st.missingFixed.join(', ')}. Every dispatch brief must name-check agent-on-load (house rules) AND this model own reflection skill (self-correction) by id, not just any 3 skill reads -- add: wkappbot skill read ${st.missingFixed.join(', ')} . -> wkappbot skill read harness-agent-brief-guard`);
  if (st.missingBrief.length) return deny(`[agent-brief] Brief missing: ${st.missingBrief.join(', ')}. Add the 5 labels Goal/Files/Approach/Constraints/Exit -- a contract-complete brief beats N guard-blocked retries (each retry re-sends your whole context). Use: Agent.cmd. -> wkappbot skill read harness-agent-brief-guard`);
  if (!st.hasPrecise) return deny("[agent-brief] Brief has no PRECISE identifier -- name a real file (example: tools/foo.ps1), a suggest timestamp, or a commit hash so the brief cannot vaguely say 'the file' or 'the bug' without naming it. The mandatory skill-read lines above do not count toward this. -> wkappbot skill read harness-agent-brief-guard");
  if (st.descWords < 9) return deny('[agent-brief] Goal description is too thin -- explain WHY and WHAT the task is for more thoroughly and sincerely, not a bare label. -> wkappbot skill read harness-agent-brief-guard');
  return allow();
}

// ---- reflex-pulse-gate ----  (guards-agent.ps1:262-290; not Agent-gated in the ps1)
function pulseCheck(ctx) {
  wkLap('agent-evidence: pulseCheck');
  const sectorExempt = (!!ctx.isSubagent || (process.env.wkharness_AGENT_MODEL || '') !== '') && process.env.WK_PULSE_SECTOR_EXEMPT !== '0';
  if (sectorExempt) return allow();
  const cmd = String(ctx.command || (ctx.toolInput && ctx.toolInput.command) || '');
  const cd = RE_CD_ROOT.exec(cmd);
  if (SHELL_TOOLS.includes(ctx.toolName) && cd && fs.existsSync(path.join(path.resolve(String(ctx.cwd || process.cwd()), cd[1]), '.git'))) return allow();
  if (ctx.wkappbotShim === true) return allow();
  if (!ctx.pulse || !ctx.pulse.block) return allow();
  const flNote = ctx.forcedLikeNote ? String(ctx.forcedLikeNote) : '';
  return deny(`[reflex-pulse-gate] ${ctx.pulse.reason} -> wkappbot skill read delegation-completion-reflex-like-spec${flNote}`);
}

// ---- dialectic-incomplete ----  (guards-evidence.ps1:352-374)
function dialecticCheck(ctx) {
  wkLap('agent-evidence: dialecticCheck');
  const model = String((ctx.toolInput && ctx.toolInput.model) || '');
  if (ctx.toolName !== 'Agent' || !RE_OPUS.test(model)) return allow();
  if (ctx.internalSpawn || ctx.stallExempt || process.env.WKHARNESS_SELFTEST === '1') return allow();
  const c = ctx.recentCounts || {};
  const haiku = intOr(c.haiku, 0);
  let sonnet = intOr(c.sonnet, 0);
  if (RE_SONNET.test(String(ctx.lastModel || ''))) sonnet = Math.max(sonnet, 1);
  if (haiku >= 2 && sonnet >= 1) return allow();
  return deny(`[dialectic-incomplete] Before an Opus dispatch, gather the cheap dialectic first -- one-sided Opus delegation is wasteful. Need 2 CHEAP perspectives (thesis FOR + antithesis AGAINST) + 1 MID synthesis; you have ${haiku}/2 Haiku + ${sonnet}/1 Sonnet. Run: Agent.cmd --model haiku 'argue FOR ...' then 'argue AGAINST ...', then Agent.cmd --model sonnet 'synthesize'. -> wkappbot skill read agent-cmd`);
}

// ---- brief-ref-tier-score ----  (guards-evidence.ps1:376-416)
function briefRefCheck(ctx) {
  wkLap('agent-evidence: briefRefCheck');
  const ti = ctx.toolInput || {};
  if (ctx.toolName !== 'Agent' || RE_CHEAP.test(String(ti.model || ''))) return allow();
  const text = String(ti.prompt || ti.command || ctx.command || '');
  const ids = [];
  for (const m of text.matchAll(RE_BRIEF_ID)) {
    if (!ids.some((x) => x.toLowerCase() === m[1].toLowerCase())) ids.push(m[1]);
  }
  const briefRefBlock = ctx.briefRefBlock !== undefined ? !!ctx.briefRefBlock : process.env.WKHARNESS_BRIEF_REF_BLOCK === '1';
  const warns = [];
  for (const id of ids) {
    const raw = typeof ctx.skillScore === 'function' ? ctx.skillScore(id) : null;
    if (raw === null || raw === undefined || !Number.isFinite(Number(raw))) continue;
    const s = Number(raw);
    if (s < 80) warns.push(`[brief-ref-tier-score] '${id}' score=${s} (<80): split into 3-tier to unblock. -> wkappbot skill read harness-tier-score-guard`);
    if (s < 30) {
      const prior = typeof ctx.priorRefCount === 'function' ? intOr(ctx.priorRefCount(id), 0) : 0;
      if (prior >= 1 && briefRefBlock) return deny(`[brief-ref-tier-score] '${id}' score=${s} (<30, used ${prior} times): split required before dispatch. Run: Agent.cmd --model haiku 'wkappbot skill read skill-migration-3tier; split ${id}'. -> wkappbot skill read harness-tier-score-guard`);
    }
  }
  return warns.length ? note(warns.join('\n')) : allow();
}

// ---- claude-md-diet-score ----  (guards-evidence.ps1:135-197, Invoke-WkDietBlock)
// Actionable size hint (live JS context only; fixtures without dietBytes print nothing): bytes dominate, one point ~ 683 bytes.
function dietHint(ctx) {
  wkLap('agent-evidence: dietHint');
  const b = Number(ctx.dietBytes);
  if (!Number.isFinite(b) || b <= 0) return '';
  return ` [${b} bytes / ${intOr(ctx.claudeMdLines, 0)} lines; budget 12288 bytes / 200 lines; ~${intOr(ctx.dietBytesPerPoint, 683)} bytes = 1 point]`;
}
function dietCheck(ctx) {
  wkLap('agent-evidence: dietCheck');
  const isAgentCmd = ctx.toolName === 'Bash' && /^\s*\S*Agent\.cmd\b/i.test(String(ctx.command || ''));
  if ((ctx.toolName !== 'Agent' && !isAgentCmd) || ctx.dietScore === undefined) return allow();
  const warnOnly = ctx.dietWarnOnly !== false;
  const emit = (text) => {
    wkLap('agent-evidence: dietCheck.emit');
    return warnOnly ? note(text) : deny(text);
  };
  if (ctx.dietScore === null) return emit('[claude-md-diet-score] score calc FAILED (null) -- fix the calculator (git revert/rollback it if this just regressed; no override env var, per user 2026-07-07 -- no more backdoors). -> wkappbot skill read harness-diet-score-guard');
  const s = Number(ctx.dietScore);
  const lines = intOr(ctx.claudeMdLines, 0);
  if (s >= 80 && lines > 300) return emit(`[claude-md-diet-score] score=${s} but lines=${lines} (>300) -- calculator appears defective (stub regression?). -> wkappbot skill read harness-diet-score-guard`);
  if (s < 60) {
    if (warnOnly) return note(`[claude-md-diet-score] CLAUDE.md score=${s} (<60) -- noted, NOT blocking this dispatch${dietHint(ctx)}. Trim it before you stop; the Stop hook collects this. -> wkappbot skill read harness-diet-score-guard`);
    return deny(`[claude-md-diet-score] CLAUDE.md score=${s} (<60): BLOATED. Sweep the finished entries -- every [x] DONE line older than about a week becomes one line plus a CLAUDE-ref pointer, which is this file's own convention and loses nothing. Do NOT shorten prose instead: that was measured 53-55-58-59 then stalled dead, twice, in different sessions. Edit on CLAUDE.md is harness:safe so you can always do it by hand. -> wkappbot skill read harness-diet-score-guard${ctx.paceNote || ''}`);
  }
  if (s < 80) return note(`[claude-md-diet-score] score=${s} (<80 warn): CLAUDE.md heavy, slim soon. -> wkappbot skill read harness-diet-score-guard`);
  return allow();
}

// ---- harness:slow ----  (wkharness.ps1:1297-1301)
function slowCheck(ctx) {
  wkLap('agent-evidence: slowCheck');
  const ms = Number(ctx.elapsedMs);
  if (ctx.elapsedMs === undefined || !Number.isFinite(ms)) return allow();
  if (String(ctx.lastModel || '').toUpperCase() !== 'ROOT') return allow();
  if (ctx.harnessFlags || ctx.slowExempt) return allow();
  if (!(Math.trunc(ms) > 4000)) return allow();
  return deny(`[harness:slow] Harness execution took ${Math.trunc(ms)}ms. ROOT sessions must fix performance issues before proceeding. (interim threshold bumped 1000->3000ms 2026-07-01 for tracing; target still < 1000ms)${ctx.hotspotText || ''}`);
}

// ---- watchdog ----  (guards-infra.ps1:80-104)
function ramLoad(ctx) {
  wkLap('agent-evidence: ramLoad');
  if (ctx.ramLoadPct !== undefined) return intOr(ctx.ramLoadPct, -1);
  return intOr(process.env.WKHARNESS_TEST_RAM_PCT, -1);
}
function watchdogGate(ctx) {
  wkLap('agent-evidence: watchdogGate');
  if (ctx.watchdogGatePct !== undefined) return intOr(ctx.watchdogGatePct, 88);
  return intOr(process.env.WKHARNESS_WATCHDOG_GATE_PCT, 88);
}
function watchdogCheck(ctx) {
  wkLap('agent-evidence: watchdogCheck');
  const load = ramLoad(ctx);
  if (load <= watchdogGate(ctx)) return allow();
  if (READONLY_TOOLS.includes(ctx.toolName)) return allow();
  if (SHELL_TOOLS.includes(ctx.toolName) && ctx.recoveryCommand === true) return allow();
  return deny(`[watchdog] RAM ${load}% above gate -- emergency mode, recovery ops only.\n  Read-only tools and skill cmds still work. Delegate heavy work via Agent.cmd.\n  KNOWLEDGE: wkappbot skill read/edit is always free.\n  -> wkappbot skill read harness-watchdog-guard`);
}

// ---- pending-protect ----  (guards-infra.ps1:107-121)
function pendingCount(mdText) {
  wkLap('agent-evidence: pendingCount');
  const m = RE_PENDING_SECTION.exec(String(mdText || ''));
  if (!m) return 0;
  return (m[1].match(RE_PENDING_ITEM) || []).length;
}
function pendingCheck(ctx) {
  wkLap('agent-evidence: pendingCheck');
  const mk = ctx.pendingMark;
  if (!mk || String(mk.sessionId).toLowerCase() !== String(ctx.sid).toLowerCase() || typeof mk.mdText !== 'string') return allow();
  if (process.env.WKHARNESS_SELFTEST === '1') return allow();
  if (['Read', 'Glob', 'Grep', 'LS'].includes(ctx.toolName)) return allow();
  const n = pendingCount(mk.mdText);
  if (n < intOr(mk.maxCount, 0)) return deny('[pending-protect] Pending count dropped -- add a new item before acting.\n  Delegate the edit via Agent.cmd so the agent adds its finding to Pending first.\n  -> wkappbot skill read harness-pending-protect');
  return allow();
}

// ---- bg-task ----  (guards-infra.ps1:256-296)
function bgOutputsLeft(ctx) {
  wkLap('agent-evidence: bgOutputsLeft');
  const list = Array.isArray(ctx.bgPending) ? ctx.bgPending : [];
  const cmd = String(ctx.command || '');
  return list.filter((e) => {
    wkLap('agent-evidence: bgOutputsLeft.filter');
    const f = String((e && e.outputFile) || '');
    if (ctx.toolName === 'Read' && ctx.filePath) return f !== ctx.filePath;
    if (SHELL_TOOLS.includes(ctx.toolName) && cmd && f) return !cmd.includes(f);
    return true;
  });
}
function bgCheck(ctx) {
  wkLap('agent-evidence: bgCheck');
  if (!Array.isArray(ctx.bgPending) || (ctx.bgPending.length > 0 && bgOutputsLeft(ctx).length === 0)) return allow();
  if (ctx.toolName === 'Read') return allow();
  return deny('[bg-task] Unread background output -- read the output file first to clear.\n  Use the Read tool on the output file path shown when the task was launched.\n  KNOWLEDGE: wkappbot skill read/edit is always free.\n  -> wkappbot skill read harness-bg-task-guard');
}

// ---- harness:block ----  (rules.ps1:45-157; outoffolder-edit.ps1:1-21)
function outOfFolderEdit(toolName, filePath, repoRoot) {
  wkLap('agent-evidence: outOfFolderEdit');
  try {
    if (!filePath || !EDIT_TOOLS.includes(toolName)) return false;
    const abs = path.resolve(String(filePath));
    if (RE_OUT_SETTINGS.test(abs)) return true;
    if (!repoRoot) return false;
    const root = path.resolve(String(repoRoot)).replace(/[\\/]+$/, '') + path.sep;
    return !fold(abs).startsWith(fold(root));
  } catch (e) {
    return false;
  }
}
function parseRules(text) {
  wkLap('agent-evidence: parseRules');
  const out = [];
  for (const m of String(text || '').matchAll(RE_HARNESS_RULE)) out.push({ type: m[1].toLowerCase(), expr: m[2] });
  return out;
}
function loadRules(ctx) {
  wkLap('agent-evidence: loadRules');
  if (Array.isArray(ctx.ruleTexts)) return ctx.ruleTexts.flatMap((t) => parseRules(t));
  const root = String(ctx.repoRoot || '');
  const files = [];
  if (root) {
    files.push(path.join(root, 'CLAUDE.md'), path.join(root, 'REFLEX.md'));
    if (FAMILY_MD[ctx.family]) files.push(path.join(root, FAMILY_MD[ctx.family]));
  }
  const home = process.env.USERPROFILE || process.env.HOME || '';
  if (home) {
    const g1 = path.join(home, '.claude', 'CLAUDE.md');
    const g2 = path.join(home, '.claude', 'REFLEX.md');
    if (!root || path.join(root, 'CLAUDE.md') !== g1) files.push(g1);
    if (!root || path.join(root, 'REFLEX.md') !== g2) files.push(g2);
  }
  const rules = [];
  for (const f of files) {
    try { if (fs.existsSync(f)) rules.push(...parseRules(fs.readFileSync(f, 'utf8'))); } catch (e) { /* fail-open */ }
  }
  return rules;
}
function toRegExp(src) {
  wkLap('agent-evidence: toRegExp');
  try { return new RegExp(String(src).replace(/^\(\?i\)/, ''), 'i'); } catch (e) { return null; }
}
function ruleVerdict(rules, ctx) {
  wkLap('agent-evidence: ruleVerdict');
  const tool = String(ctx.toolName || '');
  const cmd = String(ctx.command || '');
  const fp = String(ctx.filePath || '');
  const content = String((ctx.toolInput && ctx.toolInput.content) || '');
  const cleanCmd = String(ctx.cleanCommand || cmd);
  const raw = `${tool}(${cmd || fp || content})`;
  const clean = `${tool}(${cleanCmd || fp || content})`;
  const warns = [];
  for (const r of rules) {
    if (r.type === 'skill' || r.type === 'done') continue;
    const cm = /^clean:(.+)$/.exec(r.expr);
    const target = cm ? clean : raw;
    const src = (cm ? cm[1] : r.expr).replace(new RegExp(String.fromCharCode(0x25CF) + String.fromCharCode(92) + 's*', 'g'), '');
    if (r.type === 'block' && process.platform !== 'win32' && /pwsh/i.test(src)) continue;
    const re = toRegExp(src);
    if (!re) continue;
    if (!(re.test(target) || (!cm && re.test(clean)))) continue;
    if (r.type === 'allow') return allow();
    if (r.type === 'block') return deny(`[harness:block] ${r.expr}`);
    if (r.type === 'warn') warns.push(`[harness:warn] ${r.expr}`);
  }
  return warns.length ? note(warns.join('\n')) : allow();
}
function harnessBlockCheck(ctx) {
  wkLap('agent-evidence: harnessBlockCheck');
  if (outOfFolderEdit(ctx.toolName, ctx.filePath, ctx.cwd || ctx.repoRoot) && !require('./emergency-edit-granted').isGrantedPath(ctx, ctx.filePath)) {
    return deny(`[harness:block] OUT-OF-WORKING-FOLDER EDIT: ${ctx.toolName} targets '${ctx.filePath}', outside this session working folder (${ctx.cwd || ctx.repoRoot}). Out-of-folder edits must use wkappbot file edit (wkedit) -- it backs up to .bak and needs no approval; Edit/Write here would not. Use: wkappbot file edit '<old>' '<new>' '${ctx.filePath}'  (new file: wkappbot file write '${ctx.filePath}' --source-file <contentfile>). (owner 2026-09-28)`);
  }
  const rules = loadRules(ctx);
  if (!rules.length) return allow();
  return ruleVerdict(rules, ctx);
}

// ---- guard objects (registry row "export" names one of these) ----
module.exports = {
  agentDebriefGate: { name: 'agent-debrief-gate', event: 'pre', tag: 'agent-debrief-gate', order: 11.1, check(ctx) { wkLap('agent-evidence: agentDebriefGate.check'); return agentDebriefCheck(ctx); } },
  agentBrief: { name: 'agent-evidence-brief', event: 'pre', tag: 'agent-brief', order: 11.11, check(ctx) { wkLap('agent-evidence: agentBrief.check'); return agentBriefCheck(ctx); } },
  reflexPulseGate: { name: 'reflex-pulse-gate', event: 'pre', tag: 'reflex-pulse-gate', order: 11.12, check(ctx) { wkLap('agent-evidence: reflexPulseGate.check'); return pulseCheck(ctx); } },
  dialecticIncomplete: { name: 'dialectic-incomplete', event: 'pre', tag: 'dialectic-incomplete', order: 11.13, check(ctx) { wkLap('agent-evidence: dialecticIncomplete.check'); return dialecticCheck(ctx); } },
  briefRefTierScore: { name: 'brief-ref-tier-score', event: 'pre', tag: 'brief-ref-tier-score', order: 11.14, check(ctx) { wkLap('agent-evidence: briefRefTierScore.check'); return briefRefCheck(ctx); } },
  claudeMdDietScore: { name: 'claude-md-diet-score', event: 'pre', tag: 'claude-md-diet-score', order: 11.15, check(ctx) { wkLap('agent-evidence: claudeMdDietScore.check'); return dietCheck(ctx); } },
  harnessSlow: { name: 'harness-slow', event: 'pre', tag: 'harness:slow', order: 11.16, check(ctx) { wkLap('agent-evidence: harnessSlow.check'); return slowCheck(ctx); } },
  watchdog: { name: 'watchdog', event: 'pre', tag: 'watchdog', order: 11.17, check(ctx) { wkLap('agent-evidence: watchdog.check'); return watchdogCheck(ctx); } },
  pendingProtect: { name: 'pending-protect', event: 'pre', tag: 'pending-protect', order: 11.18, check(ctx) { wkLap('agent-evidence: pendingProtect.check'); return pendingCheck(ctx); } },
  bgTask: { name: 'bg-task', event: 'pre', tag: 'bg-task', order: 11.19, check(ctx) { wkLap('agent-evidence: bgTask.check'); return bgCheck(ctx); } },
  harnessBlock: { name: 'harness-block', event: 'pre', tag: 'harness:block', order: 11.2, check(ctx) { wkLap('agent-evidence: harnessBlock.check'); return harnessBlockCheck(ctx); } },
  _internal: { briefState, parseRules, ruleVerdict, outOfFolderEdit, pendingCount, bgOutputsLeft, reflIdFor },
};
