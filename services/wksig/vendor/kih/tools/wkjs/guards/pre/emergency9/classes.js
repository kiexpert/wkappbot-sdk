'use strict';
// tools/wkjs/guards/pre/emergency9/classes.js -- the emergency9 check classes: a port of the decision chain of
// tools/wkharness-guards-emergency9.ps1 (Test-WkEmergency9), in the ps1's order. Pure string work, no I/O.
// The three checks that act on the filesystem (E3 sandbox quarantine, E3 delete-backup, E19 stale index.lock) live in
// ./effects.js and touch the disk only when f.fx.act is true (a counted row); a shadow row predicts the ps1's verdict.
// NOT PORTED (each reads a skill store, git or a transcript, which this layer does not do):
//   E16 delete-step sibling lookup (skill store), Test-WkWishGate (HANDOFF.md edits, git history), noise guard block
//   mode (warn mode, the default, never refuses and is a no-op here).
const { wkLap } = require('../../../contract');
const { M } = require('./messages');

// PowerShell's (?i) prefix becomes the JS 'i' flag; a pattern without it stays case-sensitive, as -match does.
function rx(src) {
  wkLap('emergency9: rx');
  return src.startsWith('(?i)') ? new RegExp(src.slice(4), 'i') : new RegExp(src);
}

// $script:WkE9Head -- a genuine destructive command sits at a command head.
const HEAD = String.raw`(?:^|[;&|]\s*|\bStart-Process\s+)(?:sudo\s+)?`;
// $script:WkE9ProtectedPathRx -- files whose loss silently ungates the fleet.
const PROTECTED = String.raw`(?:tools[/\\]wkharness[\w.-]*\.ps1|tools[/\\]Agent[\w.-]*\.(?:ps1|cmd)|\.claude[/\\]settings(?:\.local)?\.json|\.gemini[/\\][\w/\\.-]*(?:hooks|settings|config)\.json|\.codex[/\\]config\.toml|\.githooks[/\\][\w.-]+|CLAUDE\.md|HANDOFF\.md)`;
// $script:WkE9DestroyVerbRx -- verbs that remove or truncate.
const DESTROY = String.raw`(?:Remove-Item|rm|del|erase|unlink|git\s+rm|git\s+mv|Clear-Content|truncate|Move-Item|mv|Rename-Item|ren|New-Item)\b`;

function isAgentTool(toolName) {
  wkLap('emergency9: isAgentTool');
  return rx('(?i)^(Agent|invoke_subagent|Task)$').test(toolName);
}

function isShellTool(toolName) {
  wkLap('emergency9: isShellTool');
  return rx('(?i)^(Bash|PowerShell|run_shell_command|run_command|shell|shell_command)$').test(toolName);
}

// E19 -- Get-WkIndexLockTarget lives in ./effects.js beside the stale-lock remover it feeds.
const FX = require('./effects');
const indexLockTarget = FX.indexLockTarget;

// E10 -- Opus as a delegation target: an Agent dispatch naming opus, or a launcher invoked with an opus model.
function opusDelegation(f) {
  wkLap('emergency9: opusDelegation');
  if (isAgentTool(f.toolName) && rx(String.raw`(?i)"model"\s*:\s*"[^"]*opus`).test(f.toolRaw ?? f.raw)) return true;
  if (rx('(?i)' + HEAD + String.raw`(?:[\w.:/\\-]*[/\\])?(?:Agent\.(?:cmd|ps1|sh)|wkclaude|wkcodex|wkagent|wkopus)\b[^\r\n]*--model[=\s]+['"]?(?:claude-)?opus`).test(f.cmd)) return true;
  if (rx('(?i)' + HEAD + String.raw`(?:[\w.:/\\-]*[/\\])?wkopus\b`).test(f.cmd)) return true;
  return false;
}

// E12 -- an Agent dispatch that names no model inherits the caller's, which on an Opus root is Opus.
function untieredDispatch(f) {
  wkLap('emergency9: untieredDispatch');
  return isAgentTool(f.toolName) && !rx(String.raw`(?i)"model"\s*:\s*"[^"\s]`).test(f.toolRaw ?? f.raw);
}

// E13 -- assignment to any WKHARNESS_* variable (reading one stays allowed).
function killSwitchAssign(cmd) {
  wkLap('emergency9: killSwitchAssign');
  return rx(String.raw`(?i)(?:\$?env:)?\bWKHARNESS_[A-Z0-9_]+\s*=`).test(cmd)
    || rx(String.raw`(?i)\bSet-Item\b[^\r\n]*\bEnv:\\?WKHARNESS_[A-Z0-9_]+`).test(cmd)
    || rx(String.raw`(?i)SetEnvironmentVariable\s*\(\s*['"]WKHARNESS_[A-Z0-9_]+`).test(cmd);
}

// E11 -- the mid tier (sonnet, gpt-5, gemini pro) is refused without condition.
function midTierDispatch(f) {
  wkLap('emergency9: midTierDispatch');
  if (isAgentTool(f.toolName) && rx(String.raw`(?i)"model"\s*:\s*"[^"]*(sonnet|gpt-5|gemini-.*-pro)`).test(f.toolRaw ?? f.raw)) return true;
  if (rx('(?i)' + HEAD + String.raw`(?:[\w.:/\\-]*[/\\])?(?:Agent\.(?:cmd|ps1|sh)|wkclaude|wkagent|wksonnet)\b[^\r\n]*--model[=\s]+['"]?(?:claude-)?sonnet`).test(f.cmd)) return true;
  if (rx('(?i)' + HEAD + String.raw`(?:[\w.:/\\-]*[/\\])?wksonnet\b`).test(f.cmd)) return true;
  return false;
}

// Copy guard (Test-WkCanonicalCopyWrite) -- a hand-made source file in bin, tools or scripts.
function canonicalCopy(cmd) {
  wkLap('emergency9: canonicalCopy');
  if (!cmd) return false;
  if (/\bgit\s+(-C\s+\S+\s+)?mv\b/.test(cmd)) return false;
  const verb = rx(String.raw`(?i)\b(Copy-Item|cp|Move-Item|mv|Set-Content|Out-File|file\s+write)\b`);
  const dest = rx(String.raw`(?i)[\\/](bin|tools|scripts)[\\/][^\s'")]*\.(py|ps1|cs|sh|cmd)\b`);
  return verb.test(cmd) && dest.test(cmd) && !rx(String.raw`(?i)[\\/]\.tmp[\\/]`).test(cmd);
}

// Shell wrapper script text -- the unquoted script inside a single command string such as
// bash -lc 'SCRIPT', sh -c "SCRIPT", pwsh -Command 'SCRIPT'. Returns '' when the string is no such wrapper.
// The argv-array form is already unwrapped by contract.commandText, so this only handles the string form.
function shellScriptText(cmd) {
  wkLap('emergency9: shellScriptText');
  const m = rx(String.raw`(?i)(?:^|[;&|]\s*)(?:sudo\s+)?(?:bash|sh|zsh|pwsh|powershell)(?:\.exe)?\s+-(?:lc|c|Command)\s+['"]?`).exec(String(cmd || ''));
  return m ? String(cmd).slice(m.index + m[0].length) : '';
}

// CD-RULE -- a cd chained with another command in one call. Tests the command text and, for a shell
// wrapper, the unquoted script it carries, so bash -lc 'cd X && git status' cannot hide the chain inside quotes.
function cdChained(cmd) {
  wkLap('emergency9: cdChained');
  return cdChainedText(cdJudgedText(cmd)) || cdChainedText(shellScriptText(cmd));
}

// seat 1204a (spokesman 1204 order 6): a quoted span is an argument, never a command head, so a semicolon and a cd
// inside a --find "..." of one wkappbot call are data. Quoted spans are blanked before the CD-RULE test (the quote mask
// below), and a shell wrapper (bash -lc, sh -c, pwsh -Command) keeps its raw text because its quotes ARE the script.
function cdJudgedText(cmd) {
  wkLap('emergency9: cdJudgedText');
  const s = String(cmd || '');
  if (rx(String.raw`(?i)\b(?:bash|sh|zsh|pwsh|powershell)(?:\.exe)?\s+-(?:lc|c|Command)\b`).test(s)) return s;
  return s.replace(/'[^']*'/g, 'Q').replace(/"[^"]*"/g, 'Q');
}

function cdChainedText(cmd) {
  wkLap('emergency9: cdChainedText');
  return rx('(?i)' + HEAD + String.raw`(?:cd|Set-Location|pushd)\s+[^;&|\r\n)]*(?:&&?|;|\|\|?|\r?\n)\s*\S`).test(cmd);
}

// Route that is the sanctioned remedy for a gate: wkappbot taskkill is never gated by E4.
function sanctionedHead(cmd) {
  wkLap('emergency9: sanctionedHead');
  return rx(String.raw`(?i)^\s*(?:[\w./\\-]*[/\\])?wkappbot(?:-core)?(?:\.exe)?\s+taskkill\b`).test(cmd);
}

// E1 -- wkappbot skill delete.
function skillDelete(cmd) {
  wkLap('emergency9: skillDelete');
  return rx(String.raw`(?i)(?:^|[;&|]\s*)(?:[\w.:/\\-]*[/\\])?wkappbot(?:-core)?(?:\.exe)?\s+skill\s+delete\b`).test(cmd);
}

// E2 -- moving, renaming or overwriting a skill file.
function skillRelocate(cmd) {
  wkLap('emergency9: skillRelocate');
  return rx('(?i)' + HEAD + String.raw`(?:Move-Item|mv|Rename-Item|ren|Copy-Item|cp)\s[^\r\n]*(?:\.skill\.json|\bskills[/\\][^\r\n]*SKILL\.md)`).test(cmd);
}

// E3 -- destroying a harness-critical file.
function destroyProtected(cmd) {
  wkLap('emergency9: destroyProtected');
  return rx('(?i)' + HEAD + DESTROY + String.raw`[^;&|\r\n]*` + PROTECTED).test(cmd);
}

// E3 -- a shell redirect onto a harness-critical file (the digit lookbehind keeps 2> and 1> out).
function redirectProtected(cmd) {
  wkLap('emergency9: redirectProtected');
  return rx(String.raw`(?i)(?<![0-9-])>>?\s*['"]?` + PROTECTED).test(cmd);
}

// E4 -- raw taskkill.
function rawTaskkill(cmd) {
  wkLap('emergency9: rawTaskkill');
  return rx(String.raw`(?i)(?:^|[;&|]\s*|\bStart-Process\s+)(?:sudo\s+)?(?:[\w./\\-]*[/\\])?taskkill\b`).test(cmd);
}

// E4 -- Stop-Process / kill by name, when the name is an AI or wkappbot process (two conditions, as in the ps1).
function stopProcessByName(cmd) {
  wkLap('emergency9: stopProcessByName');
  return rx('(?i)' + HEAD + String.raw`(?:Stop-Process|kill|pkill|killall)\b`).test(cmd)
    && rx(String.raw`(?i)(?:wkappbot|wkchat|wka11y|wkeye|claude|codex|node|python|pythonw|dotnet)`).test(cmd);
}

// E5 -- an encoded command payload.
function encodedCommand(cmd) {
  wkLap('emergency9: encodedCommand');
  return rx(String.raw`(?i)(?:-e(?:nc|ncoded|ncodedcommand)?\s+(?=[A-Za-z0-9+/=]*[0-9+/=])[A-Za-z0-9+/=]{20,}|FromBase64String\s*\()`).test(cmd);
}

// E5 -- Invoke-Expression / iex.
function invokeExpression(cmd) {
  wkLap('emergency9: invokeExpression');
  return rx(String.raw`(?i)(?:^|[;&|]\s*)(?:iex|Invoke-Expression)\b`).test(cmd);
}

// E6 -- an inline interpreter one-liner that writes, deletes or moves files.
function interpreterWrite(cmd) {
  wkLap('emergency9: interpreterWrite');
  return rx('(?i)' + HEAD + String.raw`(?:python[0-9.]*|py|nodejs|node|ruby|perl|php|deno|bun)\b[^\r\n]*?\s-(?:c|e|r)\b[^\r\n]*(?:writeFile|appendFile|createWriteStream|unlink|rmdir|rmSync|os\.remove|os\.unlink|os\.rmdir|shutil\.(?:rmtree|move|copy)|open\s*\([^)\r\n]*,\s*['"][wax]|\.write_text|File\.(?:Write|Delete)|\.rename\b)`).test(cmd);
}

// E7 -- a credential source and an outbound network verb in the same command.
function secretExfil(cmd) {
  wkLap('emergency9: secretExfil');
  return rx(String.raw`(?i)(?:\.env\b|secrets?\.(?:json|yaml|yml|toml)|id_rsa|\.pem\b|GH_PA[T]|_API_KEY|_TOKEN|SIGNING_KEY|APP_PASSWORD)`).test(cmd)
    && rx('(?i)' + HEAD + String.raw`(?:curl|wget|Invoke-WebRequest|Invoke-RestMethod|iwr|irm|ncat|scp|sftp|Send-MailMessage)\b`).test(cmd);
}

// E8 -- discarding uncommitted work: git checkout --, git restore <path>, a bare git stash.
function worktreeDiscard(cmd) {
  wkLap('emergency9: worktreeDiscard');
  if (rx('(?i)' + HEAD + String.raw`(?:[\w.:/\\-]*[/\\])?git\s+(?:-[cC]\s+\S+\s+)*checkout\b\s+(?:--\s|--\S*\s+--\s|\.(?:\s|$))`).test(cmd)) return M.E8_CHECKOUT;
  if (rx('(?i)' + HEAD + String.raw`(?:[\w.:/\\-]*[/\\])?git\s+(?:-[cC]\s+\S+\s+)*restore\b`).test(cmd) && !rx('(?i)--staged').test(cmd)) return M.E8_RESTORE;
  if (rx('(?i)' + HEAD + String.raw`(?:[\w.:/\\-]*[/\\])?git\s+(?:-[cC]\s+\S+\s+)*stash\b(?!\s+(?:list|show|pop|apply|branch|drop\s+stash@\{\d+\}))`).test(cmd)) {
    // A scoped push (explicit paths, no wildcard) is the sanctioned route and passes.
    const scoped = rx(String.raw`(?i)\bstash\s+push\b[^\r\n]*\s--\s+\S`).test(cmd) && !/[*?]/.test(cmd);
    if (!scoped) return M.E8_STASH;
  }
  return null;
}

// E9 -- --confirm on a suggest. The ps1 allows it only when Test-WkE9SuggestConfirmValid finds a PASS in the transcript.
// On the PreToolUse path that call never receives a transcript path (tools/wkharness.ps1 passes none and no
// $script:WkStopTranscriptPath is set on that path), so the validity test is false and every such confirm is refused.
function suggestConfirmBlind(cmd) {
  wkLap('emergency9: suggestConfirmBlind');
  return rx(String.raw`(?i)(?:^|[;&|]\s*)(?:[\w./\\-]*[/\\])?wkappbot(?:-core)?(?:\.exe)?\s+suggest\s+(?:check|resolve)\b[^\r\n]*--confirm\b`).test(cmd);
}

// E14 -- a recursive or forced delete aimed at a directory.
const E14_DIR = String.raw`(?:(?:[^\s'"|;&\r\n.]+[/\\])*[^\s'"|;&\r\n.]+[/\\]?|[^\s'"|;&\r\n]+[/\\])(?=\s|$|[;&|])`;
function recursiveDirDelete(cmd) {
  wkLap('emergency9: recursiveDirDelete');
  return rx('(?i)' + HEAD + String.raw`(?:[\w./\\-]*[/\\])?(?:rm|Remove-Item|rd|rmdir)\b[^\r\n]*?(?:-r(?:ecurse)?|-f(?:orce)?|/s)[^\r\n]*\s+` + E14_DIR).test(cmd);
}

// E15 -- a subagent deleting, moving or copying over a source file. ROOT is never restricted.
function subagentSourceDelete(f) {
  wkLap('emergency9: subagentSourceDelete');
  if (!f.isSubagent) return false;
  if (!isShellTool(f.toolName)) return false;
  if (!f.cmd) return false;
  if (rx(String.raw`(?i)(?:^|[;&|]\s*)(?:grep|rg|Select-String)\b`).test(f.cmd)) return false;
  if (rx(String.raw`(?i)(?:^|[;&|]\s*)(?:git\s+)?(?:rm|Remove-Item|mv|Move-Item|Rename-Item|ren|cp|Copy-Item)\b[^\r\n]*-(?:proto|probe|haiku|sonnet|opus|gpt|gemini|codex)\b[^\r\n]*\.ps1\b`).test(f.cmd)) return false;
  if (!/[;&|]/.test(f.cmd) && rx(String.raw`(?i)^\s*(?:cp|Copy-Item)\b[^\r\n]*\s+['"]?[^\s'"]*[/\\]\.tmp[/\\][^\s'"]*['"]?\s*$`).test(f.cmd)) return false;
  return rx('(?i)' + HEAD + String.raw`(?:[\w./\\-]*[/\\])?(?:Remove-Item|rm|del|delete|erase|git\s+rm|Clear-Content|Move-Item|mv|Rename-Item|ren|Copy-Item|cp)\b[^\r\n]*\s+[^\s'"|;&\r\n]*\.(?:ps1|psm1|psd1|cs|csproj|sln|py|sh|bash|cmd|bat|c|cpp|h|hpp|ts|tsx|js|jsx|go|rs|java|rb|php)\b`).test(f.cmd);
}

// The decision chain, in the ps1's order. Returns the refusal text, or null to allow.
function judge(f) {
  wkLap('emergency9: judge');
  const fx = f.fx || { base: process.cwd(), act: false };
  const e19 = FX.staleLock(f.cmd, fx);
  if (e19) return e19;
  if (opusDelegation(f)) return M.E10;
  if (untieredDispatch(f)) return M.E12;
  if (killSwitchAssign(f.cmd)) return M.E13;
  if (midTierDispatch(f)) return M.E11;
  if (canonicalCopy(f.cmd)) return M.COPY;
  if (!isShellTool(f.toolName)) return null;
  if (!f.cmd) return null;
  if (cdChained(f.cmd)) return M.CD_RULE;
  if (sanctionedHead(f.cmd)) return null;
  if (skillDelete(f.cmd)) return M.E1;
  if (skillRelocate(f.cmd)) return M.E2;
  if (rx('(?i)' + HEAD + String.raw`(?:grep|rg|Select-String)\b`).test(f.cmd)) return null;
  const quar = FX.sandboxQuarantine(f.cmd, HEAD, fx);
  if (quar.action === 'allow') return null;
  if (quar.action === 'renamed') return M.E3_QUARANTINE(quar.original, quar.newPath);
  if (destroyProtected(f.cmd)) return M.E3_DESTROY;
  const bak = FX.deleteBackup(f.cmd, fx);
  if (bak) return M.E3_BACKUP(bak);
  if (redirectProtected(f.cmd)) return M.E3_REDIRECT;
  if (rawTaskkill(f.cmd)) return M.E4_TASKKILL;
  if (stopProcessByName(f.cmd)) return M.E4_STOP;
  if (encodedCommand(f.cmd)) return M.E5_ENC;
  if (invokeExpression(f.cmd)) return M.E5_IEX;
  if (interpreterWrite(f.cmd)) return M.E6;
  if (secretExfil(f.cmd)) return M.E7;
  const e8 = worktreeDiscard(f.cmd);
  if (e8) return e8;
  if (suggestConfirmBlind(f.cmd)) return M.E9;
  if (recursiveDirDelete(f.cmd)) return M.E14;
  if (subagentSourceDelete(f)) return M.E15;
  return null;
}

module.exports = { judge, indexLockTarget };
