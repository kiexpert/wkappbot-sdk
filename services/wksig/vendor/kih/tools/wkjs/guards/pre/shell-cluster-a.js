'use strict';
// shell-cluster-a -- JS twins of the ps1-only PreToolUse guards of the shell clusters:
//   tools/wkharness-guards-shell-cluster-1.ps1 (security, wkedit, wrapper, wkclaude, noise guards)
//   tools/wkharness-guards-shell-cluster-2.ps1 (no-verify, python-edit, codex guards)
// Census 1201c rows 16-30 (.tmp/s1201c/census.txt). Each export is one guard object: check(ctx) -> {verdict, text}.
// PORTED (same verdict as the ps1 Block on the same payload): security-guard, claude-md-opus-autoroute,
//   wkedit-CLAUDE.md, wkedit-pace, wrapper-first, wkclaude-direct, env-prefix-noise, cmd-wrap-noise,
//   no-verify-guard, python-edit, codex-spec-gate, codex-brief, skill-update-pending, codex-pace.
// NOT PORTED: cmd-wrapper-noise. Its ps1 Block (cluster-1 line 152) sits inside `if ($false) {` (line 147),
//   so the ps1 never emits it. A port would invent a refusal the ps1 does not make.
// INJECTED through ctx (the JS side cannot read them). An absent input FAILS OPEN: the guard allows.
//   ctx.isSonnetSession, ctx.isHaikuSession  booleans (ps1 $isSonnetSession / $isHaikuSession, set by the runner from lastModel)
//   ctx.opusParallelBg                       boolean (ps1 $_opusParallelBgDelegation)
//   ctx.skillLockPresent                     boolean (ps1 Test-Path on $_skillLock)
//   ctx.opusApply(prompt)                    -> {exitCode, logPath} or null (ps1 `wkopus` run, active autoroute only)
// GAPS, named not dropped:
//   - the ps1 wkedit branch calls Test-WkHarnessStudyLock before these checks; that refusal belongs to the study-lock row, not ported here.
//   - the ps1 autoroute shadow mode appends .wkappbot/claudemd-autoroute-shadow.log; this port writes no log.
//   - codex-pace uses the ps1 defaults CodexBlockPct=80 and the 80 percent threshold as literals.
//   - SED SHORT-CIRCUIT (1201c): the ps1 sed-guard (cluster-2 lines 22-39) ends in `exit 0`, so a Bash command it matches
//     (sed -i, or sed > *.ps1|sh|py|cs|md|json|txt; not a skill/suggest command; not a CLAUDE.md command) never reaches the
//     codex branch (line 51). Ported as that ALLOW only, in sedGuardShortCircuit, called by the four codex guards.
//     NOT ported: the sed-guard's Sonnet-over-pace exit 2 and its skill-lock write (named gaps).
//   - codex-pace with a null claude pace: the ps1 reads a null pace as 0, so hasHeadroom is false and it BLOCKS (fixed here).
//     A partly-null pace object (one finite field) still fails open; the ps1 does not match that case exactly (named gap).
// SHORT-CIRCUIT PARITY: the ps1 wkedit branch ends in `exit 0`. For a Bash command that starts with wkedit, every
//   guard after it (wrapper-first, wkclaude-direct, env-prefix, cmd-wrap, no-verify, python-edit, codex-*) is never reached,
//   so those guards allow. wkedit-CLAUDE.md, claude-md-opus-autoroute and wkedit-pace live inside that branch.

let wkLap;
try { ({ wkLap } = require('../../contract')); } catch (e1) {
  try { ({ wkLap } = require(require('path').join(__dirname, '..', '..', 'contract'))); } catch (e2) {
    try { ({ wkLap } = require(require('path').join(__dirname, '..', '..', 'tools', 'wkjs', 'contract'))); } catch (e3) {
      wkLap = function noopLap() {};
    }
  }
}

const ALLOW = Object.freeze({ verdict: 'allow' });
const BASH_LIKE = ['Bash', 'PowerShell', 'shell_command'];

// ps1 regexes, copied verbatim (the (?i)/(?im) flags become JS i/m flags).
const RE_SECURITY = /(?:^|[;&|]|\benv\s|\bset\s)\s*WKHARNESS_(?:AGENT_MODEL|BYPASS)\s*=/i;   // cluster-1 line 10
const RE_WKEDIT_START = /^\s*wkedit\b/i;                                                   // cluster-1 line 24
const RE_CLAUDE_EDIT = /^\s*wkedit\b[^;|&]*\bCLAUDE\.md\b/i;                               // cluster-1 line 31
const RE_WKEDIT_EXE = /(?:^|[;&|])\s*wkedit\.(?:sh|exe|cmd)/im;                            // cluster-2 line 43
const RE_WRAPPER_SKIP = /^\s*(?:wkappbot|git|gh|Agent\.cmd)\b/i;                           // cluster-1 line 89
const RE_WRAPPER = /(?:[\r\n]|(?:&&|\|\||;|\|&|\||&)\s*)(?:\.\/)?(?:wkcodex\.sh|wkclaude\.sh|wkcheck\.sh)\b/im; // line 90
const RE_WKCLAUDE = /(?:^|[\r\n]|(?:&&|\|\||;|\|&|\||&)\s*)\s*&?\s*["']?(?:(?:bash|sh|pwsh|powershell)(?:\.exe)?\s+)?(?:\.\/)?[\w./\\:-]*wkclaude\b/im; // line 107
const RE_AGENT_WORD = /\bAgent\b/i;                                                         // line 108
const RE_MSYS = /^\s*MSYS_NO_PATHCONV\s*=/i;                                                // line 134
const RE_CMD_WRAP = /^\s*cmd(?:\.exe)?\s+\/\/[cC]\s+wk/i;                                   // line 139
const RE_NO_VERIFY = /(?:^|[;&|])\s*(?:[\w./\\-]+[\\/])?git\s+commit\b(?:.*--no-verify\b|.*\s-n(?:\s|$))/i; // cluster-2 line 4 (ps1 -match is case-insensitive)
const RE_SED_INPLACE = /\bsed\s+.*(-i\b)/i;                                                // cluster-2 line 22
const RE_SED_REDIRECT = /\bsed\b.+>\s*\S+\.(ps1|sh|py|cs|md|json|txt)/i;                   // cluster-2 line 22
const RE_CLAUDE_MD_ANY = /\bCLAUDE\.md\b/i;                                                // cluster-2 line 22
const RE_PY_RUN = /\bpython3?\b/i;                                                          // cluster-2 line 17
const RE_PY_WRITE = /(open\s*\([^)]*['"](?:[wax]|[wax]b|w\+|r\+)['"]|\bwritelines\s*\(|\.\s*writelines\s*\(|\.\s*write_(?:text|bytes)\s*\(|\bshutil\s*\.\s*(?:copy|copyfile|copy2|move)\s*\(|\bprint\s*\([^)]*\bfile\s*=|WriteAllText)/i;
const RE_SKILL_SUGGEST = /(?:^|[;&|])\s*wkappbot(?:-core(?:\.exe)?)?\s+(?:skill|suggest)\b/im; // cluster-2 line 14
const RE_CODEX_EXEC = /(?:^|[;&|]{1,2}|\)\s*)\s*(?:[\w./\\]*[\\/])?codex\s+exec\b/im;     // cluster-2 line 51
const RE_CODEX_MINI = /(?:--model|-m)\s+(?:codex-mini|gpt-[0-9.-]*mini|gpt-[0-9.-]*luna|luna|mini)\b/i; // line 52
const RE_CODEX_HELP = /codex\s+exec\s+--?h(?:elp)?\b/i;                                     // line 53
const RE_SPEC = /SPEC:/i;                                                                   // line 56
const RE_SKILL_READ = /wkappbot\s+skill\s+read/gi;                                          // line 62

const CLEAN_SAFE_FLAGS = /\b-(?:NoProfile|NonInteractive|ExecutionPolicy\s+Bypass|File|Command|NoLogo|NoExit|EncodedCommand|c)\b/gi;
const CLEAN_PREFIXES = ['D:/GitHub/wkappbot-kih/tools/', 'D:\\\\GitHub\\\\wkappbot-kih\\\\tools\\\\',
  'powershell\\.exe', 'pwsh\\.exe', 'powershell', 'pwsh', 'bash\\.exe', 'bash', 'cmd\\.exe', 'cmd'];

// Messages copied from the ps1 Block texts (cluster-1 and cluster-2), byte for byte.
const TEXT = {
  security: '[security-guard] Env-var spoofing blocked. Use Agent.cmd --model haiku for safe delegation. -> wkappbot skill read wkharness-security-guard',
  wkeditClaude: '[wkedit-CLAUDE.md] CLAUDE.md edit via wkedit blocked. TRY: Edit tool directly (harness:safe exempts it). -> wkappbot skill read wkharness-guards',
  wrapper: '[wrapper-first] No chaining before wrapper scripts. TRY: Agent.cmd --model haiku "<task>". -> wkappbot skill read wkharness-guards',
  wkclaude: '[wkclaude-direct] Direct wkclaude call blocked; route via Agent.cmd. TRY: Agent.cmd "prompt" --model haiku. -> wkappbot skill read wkharness-guards',
  envPrefix: '[env-prefix-noise] MSYS_NO_PATHCONV prefix blocked; use bare tool names. -> wkappbot skill read wkharness-guards',
  cmdWrap: '[cmd-wrap-noise] cmd //c wrapper blocked; call the .exe directly (e.g. wkappbot-core.exe). -> wkappbot skill read wkharness-guards',
  noVerify: '[no-verify-guard] --no-verify bypasses all hooks; forbidden. TRY: Agent.cmd --model haiku for the commit. -> wkappbot skill read wkharness-no-verify-guard',
  python: '[python-edit] Python file-write risks encoding corruption. TRY: Agent.cmd --model haiku "<task>". -> wkappbot skill read harness-python-edit-guard',
  codexSpec: '[codex-spec-gate] Non-mini codex needs SPEC block. TRY: add SPEC: 1. Goal: ... 2. Files: ... 3. Approach: ... 4. Constraints: ... 5. Exit: ... with 3 wkappbot skill read lines. -> wkappbot skill read harness-codex-spec-gate',
  skillPending: '[skill-update-pending] Record prior work before running codex. TRY: wkappbot skill edit <id> --add-step "finding". -> wkappbot skill read skill-contribute-edit',
};

function cmdOf(ctx) {
  wkLap('shell-cluster-a: cmdOf');
  return String((ctx && ctx.command) || '');
}

function selftestOn() {
  wkLap('shell-cluster-a: selftestOn');
  return process.env.WKHARNESS_SELFTEST === '1';
}

function deny(text) {
  wkLap('shell-cluster-a: deny');
  return { verdict: 'deny', text };
}

// ps1 wkedit branch ends in `exit 0`: a Bash command starting with wkedit never reaches the later guards.
function exitedByWkedit(ctx) {
  wkLap('shell-cluster-a: exitedByWkedit');
  return ctx.toolName === 'Bash' && RE_WKEDIT_START.test(cmdOf(ctx));
}

// Port of Get-WkCleanShellCommand (tools/wkharness-common-utils.ps1:171-197). Pure string work.
function cleanShellCommand(cmd) {
  wkLap('shell-cluster-a: cleanShellCommand');
  if (!cmd) return '';
  let c = String(cmd).split(/\r?\n/).filter(function keep(l) { return !l.trimStart().startsWith('#'); }).join(' ');
  c = c.replace(CLEAN_SAFE_FLAGS, '');
  for (let i = 0; i < CLEAN_PREFIXES.length; i++) {
    c = c.replace(new RegExp('\\b' + CLEAN_PREFIXES[i], 'gi'), '');
  }
  c = c.trim().replace(/^&\s+/, '');
  return c.replace(/\s+/g, ' ').trim();
}

// Codex stage facts shared by the four codex guards (cluster-2 lines 51-108).
function codexState(cmd) {
  wkLap('shell-cluster-a: codexState');
  const exec = RE_CODEX_EXEC.test(cmd);
  const help = RE_CODEX_HELP.test(cmd);
  const mini = RE_CODEX_MINI.test(cmd);
  let specFail = false;
  let briefFail = false;
  let refs = 0;
  if (exec && !help && !mini) {
    let items = RE_SPEC.test(cmd);
    for (let n = 1; n <= 5 && items; n++) {
      if (!new RegExp(n + '[.)]\\s*', 'i').test(cmd)) items = false;
    }
    specFail = !items;
    refs = (cmd.match(RE_SKILL_READ) || []).length;
    briefFail = !specFail && refs < 3;
  }
  return { exec, help, mini, specFail, briefFail, refs };
}

// ps1 sed-guard allow path (cluster-2 lines 22-39): true when the ps1 sed-guard would `exit 0` for this command.
function sedGuardShortCircuit(ctx) {
  wkLap('shell-cluster-a: sedGuardShortCircuit');
  if (ctx.toolName !== 'Bash') return false;
  const cmd = cmdOf(ctx);
  if (RE_SKILL_SUGGEST.test(cmd) || RE_CLAUDE_MD_ANY.test(cmd)) return false;
  return RE_SED_INPLACE.test(cmd) || RE_SED_REDIRECT.test(cmd);
}

const claudeMdOpusAutoroute = {
  name: 'claude-md-opus-autoroute', event: 'pre', tag: 'claude-md-opus-autoroute', order: 8.02,
  check(ctx) {
    wkLap('shell-cluster-a: claudeMdOpusAutoroute.check');
    const cmd = cmdOf(ctx);
    if (ctx.toolName !== 'Bash' || !RE_CLAUDE_EDIT.test(cmd)) return ALLOW;
    if (ctx.isHaikuSession !== true && ctx.isSonnetSession !== true) return ALLOW;
    // Shadow mode (env unset) only logs in the ps1; the wkedit-CLAUDE.md guard then refuses.
    if (process.env.WKHARNESS_CLAUDEMD_OPUS_AUTOROUTE !== '1' || selftestOn()) return ALLOW;
    if (typeof ctx.opusApply !== 'function') return ALLOW;
    const model = ctx.isHaikuSession === true ? 'haiku' : 'sonnet';
    let r = null;
    try { r = ctx.opusApply(autoroutePrompt(model, cmd)); } catch (e) { r = null; }
    if (r && r.exitCode === 0) {
      return deny('[claude-md-opus-autoroute:wkedit] OK Opus applied your intended rules-MD edit on your behalf (' + model + '). The wkedit was intercepted -- change saved. Stream log: ' + r.logPath);
    }
    return ALLOW;
  },
};

function autoroutePrompt(model, cmd) {
  wkLap('shell-cluster-a: autoroutePrompt');
  return [
    'wkappbot skill read wkharness-guards',
    'wkappbot skill read claude-md-harness-rules',
    'wkappbot skill read claude-md-self-harness',
    'SPEC:',
    '- Goal: a cheap model (' + model + ') tried to edit the canonical rules file via the wkedit command below; infer the intended change and apply the SAME edit using the Edit/Write tool.',
    '- Files: target is whatever rules-MD path the wkedit command names.',
    '- Approach: parse the wkedit command; determine the intended old->new replacement (or appended/inserted content); apply it via Edit/Write tool.',
    "- Constraints: apply ONLY that change (plus minor structural fixes); never drop active '- [ ]' items or '## harness:*' blocks; UTF-8; nothing else.",
    '- Exit criterion: the intended change is saved; then stop.',
    'wkedit command:',
    cmd,
  ].join('\n');
}

const wkeditClaudeMd = {
  name: 'wkedit-CLAUDE.md', event: 'pre', tag: 'wkedit-CLAUDE.md', order: 8.03,
  check(ctx) {
    wkLap('shell-cluster-a: wkeditClaudeMd.check');
    if (ctx.toolName !== 'Bash' || !RE_CLAUDE_EDIT.test(cmdOf(ctx))) return ALLOW;
    return deny(TEXT.wkeditClaude);
  },
};

const wrapperFirst = {
  name: 'wrapper-first', event: 'pre', tag: 'wrapper-first', order: 8.05,
  check(ctx) {
    wkLap('shell-cluster-a: wrapperFirst.check');
    if (ctx.toolName !== 'Bash' || exitedByWkedit(ctx)) return ALLOW;
    const cmd = cmdOf(ctx);
    if (RE_WRAPPER_SKIP.test(cmd)) return ALLOW;
    return RE_WRAPPER.test(cmd) ? deny(TEXT.wrapper) : ALLOW;
  },
};

const wkclaudeDirect = {
  name: 'wkclaude-direct', event: 'pre', tag: 'wkclaude-direct', order: 8.06,
  check(ctx) {
    wkLap('shell-cluster-a: wkclaudeDirect.check');
    if (BASH_LIKE.indexOf(ctx.toolName) < 0 || exitedByWkedit(ctx)) return ALLOW;
    if (ctx.opusParallelBg === true) return ALLOW;
    const clean = cleanShellCommand(cmdOf(ctx));
    if (!RE_WKCLAUDE.test(clean) || RE_AGENT_WORD.test(clean)) return ALLOW;
    return deny(TEXT.wkclaude);
  },
};

const envPrefixNoise = {
  name: 'env-prefix-noise', event: 'pre', tag: 'env-prefix-noise', order: 8.07,
  check(ctx) {
    wkLap('shell-cluster-a: envPrefixNoise.check');
    if (ctx.toolName !== 'Bash' || exitedByWkedit(ctx)) return ALLOW;
    return RE_MSYS.test(cmdOf(ctx)) ? deny(TEXT.envPrefix) : ALLOW;
  },
};

const cmdWrapNoise = {
  name: 'cmd-wrap-noise', event: 'pre', tag: 'cmd-wrap-noise', order: 8.08,
  check(ctx) {
    wkLap('shell-cluster-a: cmdWrapNoise.check');
    if (ctx.toolName !== 'Bash' || exitedByWkedit(ctx)) return ALLOW;
    return RE_CMD_WRAP.test(cmdOf(ctx)) ? deny(TEXT.cmdWrap) : ALLOW;
  },
};

const noVerifyGuard = {
  name: 'no-verify-guard', event: 'pre', tag: 'no-verify-guard', order: 8.09,
  check(ctx) {
    wkLap('shell-cluster-a: noVerifyGuard.check');
    if (BASH_LIKE.indexOf(ctx.toolName) < 0 || exitedByWkedit(ctx)) return ALLOW;
    return RE_NO_VERIFY.test(cmdOf(ctx)) ? deny(TEXT.noVerify) : ALLOW;
  },
};

const pythonEdit = {
  name: 'python-edit', event: 'pre', tag: 'python-edit', order: 8.10,
  check(ctx) {
    wkLap('shell-cluster-a: pythonEdit.check');
    if (exitedByWkedit(ctx)) return ALLOW;
    const cmd = cmdOf(ctx);
    if (!RE_PY_RUN.test(cmd) || !RE_PY_WRITE.test(cmd)) return ALLOW;
    if (RE_WKEDIT_EXE.test(cmd) || RE_SKILL_SUGGEST.test(cmd)) return ALLOW;
    return deny(TEXT.python);
  },
};

const codexSpecGate = {
  name: 'codex-spec-gate', event: 'pre', tag: 'codex-spec-gate', order: 8.11,
  check(ctx) {
    wkLap('shell-cluster-a: codexSpecGate.check');
    if (exitedByWkedit(ctx) || sedGuardShortCircuit(ctx)) return ALLOW;
    const st = codexState(cmdOf(ctx));
    if (!st.exec || st.help || st.mini) return ALLOW;
    return st.specFail ? deny(TEXT.codexSpec) : ALLOW;
  },
};

const codexBrief = {
  name: 'codex-brief', event: 'pre', tag: 'codex-brief', order: 8.12,
  check(ctx) {
    wkLap('shell-cluster-a: codexBrief.check');
    if (exitedByWkedit(ctx) || sedGuardShortCircuit(ctx)) return ALLOW;
    const st = codexState(cmdOf(ctx));
    if (!st.exec || st.help || st.mini || st.specFail) return ALLOW; // spec failure is owned by codex-spec-gate
    return st.briefFail
      ? deny('[codex-brief] Need 3 skill refs (found ' + st.refs + '/3). TRY: Agent.cmd --model haiku "<task>". -> wkappbot skill read harness-codex-spec-gate')
      : ALLOW;
  },
};

const skillUpdatePending = {
  name: 'skill-update-pending', event: 'pre', tag: 'skill-update-pending', order: 8.13,
  check(ctx) {
    wkLap('shell-cluster-a: skillUpdatePending.check');
    if (exitedByWkedit(ctx) || sedGuardShortCircuit(ctx)) return ALLOW;
    const st = codexState(cmdOf(ctx));
    if (!st.exec || st.help) return ALLOW;
    if (!st.mini && (st.specFail || st.briefFail)) return ALLOW; // earlier codex stages own that refusal
    return ctx.skillLockPresent === true ? deny(TEXT.skillPending) : ALLOW;
  },
};

const securityGuard = {
  name: 'security-guard', event: 'pre', tag: 'security-guard', order: 8.01,
  check(ctx) {
    wkLap('shell-cluster-a: securityGuard.check');
    if (selftestOn()) return ALLOW;
    return RE_SECURITY.test(cmdOf(ctx)) ? deny(TEXT.security) : ALLOW;
  },
};

module.exports = {
  securityGuard,
  claudeMdOpusAutoroute,
  wkeditClaudeMd,
  wrapperFirst,
  wkclaudeDirect,
  envPrefixNoise,
  cmdWrapNoise,
  noVerifyGuard,
  pythonEdit,
  codexSpecGate,
  codexBrief,
  skillUpdatePending,
  cleanShellCommand,
};
