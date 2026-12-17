'use strict';
// tools/wkjs/guards/pre/heart-v2/writetarget.js -- port of wkharness-write-target.ps1 (Get-WkWriteTargets) and of
// wkharness-write-target/Get-WkGitMoveTarget.ps1. Returns the destination paths of a write, or the '?:UNRESOLVED'
// sentinel when the write form cannot be resolved (fail-closed). The heart uses only one question of the answer:
// does the list contain '?:UNRESOLVED'.
const { wkLap } = require('../../../contract');
const { rx, ciEq, ciIn, trimEndChars, splitTokens, fileNameWithoutExt } = require('./ps');
const { stripExecWrappers } = require('./execwrap'), { stripTimeoutPrefix } = require('./timeoutprefix');

const UNRESOLVED = '?:UNRESOLVED';
const NO_REDIRECT = '__NO_REDIRECT__';

const PURE_READ_VERBS = ['cat', 'head', 'tail', 'less', 'more', 'type', 'get-content', 'read-host', 'write-host', 'write-output',
  'write-error', 'grep', 'rg', 'findstr', 'select-string', 'ls', 'dir', 'find', 'get-childitem', 'echo', 'printf', 'git', 'gh', 'wkappbot'];
const RO_PIPE_READ = ['Get-Content', 'Get-ChildItem', 'ConvertFrom-Json', 'ConvertFrom-Csv', 'ConvertFrom-Xml',
  'ConvertTo-Json', 'ConvertTo-Csv', 'Select-Object', 'Select-String', 'Where-Object',
  'Sort-Object', 'Measure-Object', 'Group-Object', 'Foreach-Object', 'ForEach', 'ForEach-Object',
  'Write-Host', 'Write-Output', 'Write-Error', 'Format-Table', 'Format-List', 'Format-Wide',
  'Join-String', 'Split-Path', 'Resolve-Path', 'Test-Path', 'Compare-Object', 'Find-Object',
  'Get-Member', 'Get-Type', 'Get-Help', 'Get-Date', 'Get-Unique', 'Out-Default', 'Out-String',
  'Out-GridView', 'Tee-Object'];
const RO_PIPE_WRITE = ['Set-Content', 'Out-File', 'Add-Content', 'Export-Csv', 'Export-Clixml', 'New-Item',
  'Remove-Item', 'Move-Item', 'Copy-Item', 'Rename-Item', 'Clear-Content', 'Set-ItemProperty'];

const TIER_A = rx(String.raw`^(Edit|Write|Update|MultiEdit|NotebookEdit|write_file|edit_file|create_file|replace|apply_patch|write_to_file|replace_file_content|multi_replace_file_content|WriteFile|EditFile|CreateFile|multi_edit|str_replace|str_replace_editor|wkedit)$`);
const TIER_B = rx(String.raw`^(Glob|Grep|Read)$`);
const TIER_C = rx(String.raw`^(Bash|PowerShell|shell_command|shell)$`);
const TEE_VERB = rx(String.raw`^tee(-object)?$`);
const TEE_FILE_HIT = rx(String.raw`Tee-Object.*-FilePath`);
const TEE_FILE_HIT2 = rx(String.raw`tee.*-FilePath`);
const RO_VERB_HEAD = rx(String.raw`^(\|+|>&|>>|>|@|@\(|\$|\{|\(|if|else|then)`);
const SHELL_NESTED_PS = rx(String.raw`^(pwsh|powershell)$`);
const SHELL_NESTED_SH = rx(String.raw`^(bash|sh|zsh)$`);
const SED_INPLACE_ARG = rx(String.raw`^(-i|--in-place)`);
const SED_I_PREFIX = rx(String.raw`^-i`);
const SED_SQ = rx(String.raw`^'[^']*'$`);
const SED_DQ = rx(String.raw`^"[^"]*"$`);

// Split-WkTokens and Get-WkParamValue live on the shared tokenizer; the parameter scanner is here.
// Get-WkParamValue -Tokens -Names: the value after a named parameter, or the --Param=Value tail, else null.
function paramValue(tokens, names) {
  wkLap('heart-v2: paramValue');
  for (let i = 0; i < tokens.length; i++) {
    for (const n of names) {
      if (ciEq(tokens[i], n) && i + 1 < tokens.length) return tokens[i + 1];
      const eq = new RegExp('^' + escapeForRx(n) + '=(.+)$', 'i').exec(tokens[i]);
      if (eq) return eq[1];
    }
  }
  return null;
}

function escapeForRx(s) {
  wkLap('heart-v2: escapeForRx');
  return String(s).replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

// _ExtractRedirectTarget: '' for a discard sink (/dev/null or a descriptor duplication), UNRESOLVED for a redirect with
// no target, NO_REDIRECT when there is no redirect, else the file path.
function extractRedirectTarget(cmd) {
  wkLap('heart-v2: extractRedirectTarget');
  let inS = false;
  let inD = false;
  let i = 0;
  while (i < cmd.length) {
    const ch = cmd[i];
    if (ch === "'" && !inD) { inS = !inS; i++; continue; }
    if (ch === '"' && !inS) { inD = !inD; i++; continue; }
    if (!inS && !inD && ch === '>') {
      let j = i + 1;
      if (j < cmd.length && cmd[j] === '>') j++;
      while (j < cmd.length && (cmd[j] === ' ' || cmd[j] === '\t')) j++;
      if (j >= cmd.length) return UNRESOLVED;
      let fileInner = false;
      let fileSingle = false;
      let sb = '';
      while (j < cmd.length) {
        const fc = cmd[j];
        if (fc === '"' && !fileSingle) { fileInner = !fileInner; j++; continue; }
        if (fc === "'" && !fileInner) { fileSingle = !fileSingle; j++; continue; }
        if (!fileInner && !fileSingle && (fc === ' ' || fc === '\t')) break;
        sb += fc;
        j++;
      }
      if (sb === '') return UNRESOLVED;
      const result = trimEndChars(sb, ';)');
      if (ciEq(result, '/dev/null') || /^&\d*$/.test(result)) return '';
      return result;
    }
    i++;
  }
  return NO_REDIRECT;
}

// _ExtractTeeTarget: scan every unquoted-pipe segment for a tee verb. Returns a list, or null when there is none.
function extractTeeTarget(cmd) {
  wkLap('heart-v2: extractTeeTarget');
  const segments = [];
  let seg = '';
  let inS = false;
  let inD = false;
  for (let i = 0; i < cmd.length; i++) {
    const ch = cmd[i];
    if (ch === "'" && !inD) { inS = !inS; seg += ch; continue; }
    if (ch === '"' && !inS) { inD = !inD; seg += ch; continue; }
    if (ch === '|' && !inS && !inD) { segments.push(seg.trim()); seg = ''; continue; }
    seg += ch;
  }
  if (seg.length > 0) segments.push(seg.trim());
  for (const s of segments) {
    const toks = splitTokens(s);
    if (toks.length === 0) continue;
    if (TEE_VERB.test(toks[0])) {
      const p = paramValue(toks, ['-FilePath', '-Path']);
      if (p !== null) return [p];
      for (let i = 1; i < toks.length; i++) {
        if (!toks[i].startsWith('-')) return [toks[i]];
      }
      return [UNRESOLVED];
    }
  }
  return null;
}

// The $tokens[1..($tokens.Count-1)] idiom. With ONE token the range is 1..0: index 1 is out of range and reads as $null,
// and in this host $null.StartsWith('-') is silently $null (not an error), so -not $null keeps the null element. Measured
// against pwsh 2026-11-06 (parity case rm): positionals become [$null, 'rm'], not UNRESOLVED.
function operandsAfterVerb(tokens) {
  wkLap('heart-v2: operandsAfterVerb');
  if (tokens.length === 1) return [null, tokens[0]];
  return tokens.slice(1).filter((t) => !t.startsWith('-'));
}

// Get-WkGitMoveTarget: the destination of a git mv / git move, '' when it is not one or it is a proto promotion.
function gitMoveTarget(cmd) {
  wkLap('heart-v2: gitMoveTarget');
  const c = String(cmd).trim();
  if (!/^git\s+/i.test(c)) return '';
  if (!/^git\s+(mv|move)\b/i.test(c)) return '';
  const rest = c.replace(/^git\s+(mv|move)\s+/i, '');
  const tokens = [];
  let i = 0;
  while (i < rest.length) {
    while (i < rest.length && /\s/.test(rest[i])) i++;
    if (i >= rest.length) break;
    if (rest[i] === '"') {
      i++;
      let token = '';
      while (i < rest.length && rest[i] !== '"') { token += rest[i]; i++; }
      if (i < rest.length) i++;
      tokens.push(token);
    } else {
      let token = '';
      while (i < rest.length && !/\s/.test(rest[i])) { token += rest[i]; i++; }
      tokens.push(token);
    }
  }
  const operands = [];
  let skipFlags = false;
  for (const token of tokens) {
    if (token === '--') { skipFlags = true; continue; }
    if (!skipFlags && token.startsWith('-')) continue;
    operands.push(token);
  }
  if (operands.length >= 2) {
    const src = operands[0].replace(/\\/g, '/');
    if (/(^|\/)\.tmp\//i.test(src) && /-(proto|probe)/i.test(src)) return '';
    return operands[operands.length - 1];
  }
  return '';
}

// Test-WkReadOnlyPipeline: every segment of a pipeline is a read-only cmdlet and no write cmdlet appears.
function readOnlyPipeline(cmd) {
  wkLap('heart-v2: readOnlyPipeline');
  if (cmd === null || cmd === undefined || String(cmd).trim() === '') return false;
  if (TEE_FILE_HIT.test(cmd)) return false;
  if (TEE_FILE_HIT2.test(cmd)) return false;
  const lower = String(cmd).toLowerCase();
  for (const p of RO_PIPE_WRITE) {
    if (lower.indexOf(p.toLowerCase()) >= 0) return false;
  }
  const segments = [];
  let current = '';
  let inS = false;
  let inD = false;
  for (let i = 0; i < cmd.length; i++) {
    const ch = cmd[i];
    if (ch === "'" && !inD) { inS = !inS; continue; }
    if (ch === '"' && !inS) { inD = !inD; continue; }
    if (ch === '|' && !inS && !inD) {
      if (current.length > 0) { segments.push(current.trim()); current = ''; }
      continue;
    }
    current += ch;
  }
  if (current.length > 0) segments.push(current.trim());
  if (segments.length === 0) return false;
  for (const seg of segments) {
    if (seg === '') continue;
    const verb = seg.replace(/^\s*(\S+).*/, '$1');
    if (verb === '') continue;
    const vlow = verb.toLowerCase();
    const found = RO_PIPE_READ.some((p) => vlow.indexOf(p.toLowerCase()) >= 0);
    if (!found) {
      if (RO_VERB_HEAD.test(verb)) continue;
      return false;
    }
  }
  return true;
}

// _ResolveShellWriteTargets: the destination of one shell command line.
function resolveShellWriteTargets(cmd) {
  wkLap('heart-v2: resolveShellWriteTargets');
  if (cmd === null || cmd === undefined || String(cmd).trim() === '') return [];
  cmd = stripTimeoutPrefix(cmd); const tokens = splitTokens(String(cmd).trim()); // timeout N only bounds run time: judge the command it runs
  if (tokens.length === 0) return [];
  // A leading NAME=value env assignment (GIT_INDEX_FILE=... git commit, the owner's stale-lock road) is not the verb: judge the command after it.
  if (tokens.length > 1 && /^[A-Za-z_][A-Za-z0-9_]*=[^\s'"`$;&|<>]*$/.test(tokens[0])) return resolveShellWriteTargets(String(cmd).trim().slice(tokens[0].length));
  const verb = fileNameWithoutExt(tokens[0].toLowerCase());

  if (SHELL_NESTED_PS.test(verb)) {
    const nested = paramValue(tokens, ['-Command', '-c', '/Command']);
    if (nested !== null) return resolveShellWriteTargets(nested);
    const scriptPath = paramValue(tokens, ['-File', '-f', '/File']);
    if (scriptPath !== null) return [UNRESOLVED];
    if (tokens.length > 1) return [UNRESOLVED];
    return [];
  }
  if (SHELL_NESTED_SH.test(verb)) {
    const nested = paramValue(tokens, ['-c']);
    if (nested !== null) return resolveShellWriteTargets(nested);
    if (tokens.length > 1) return [UNRESOLVED];
    return [];
  }
  if (ciEq(verb, 'cmd')) {
    const nested = paramValue(tokens, ['/c', '/k']);
    if (nested !== null) return resolveShellWriteTargets(nested);
  }

  if (ciEq(verb, 'wkroot')) {
    const sub = tokens.length >= 2 ? tokens[1].toLowerCase() : '';
    if ((sub === 'tell' || sub === 'send') && tokens.length >= 3) return ['.tmp/wkroot-inbox/' + tokens[2] + '.txt'];
    if (sub === 'launch') {
      const resumeIdx = tokens.indexOf('-resume');
      if (resumeIdx >= 0 && resumeIdx + 1 < tokens.length) return ['.tmp/wkroot-inbox/' + tokens[resumeIdx + 1] + '.txt'];
    }
    return [];
  }

  if (ciEq(verb, 'wkappbot') && tokens.length >= 4) {
    if (ciEq(tokens[1], 'file') && ciEq(tokens[2], 'edit')) {
      // --path VALUE names the destination whenever present (wkharness-write-target.ps1, same rule): in the flag form
      // a long --old-string value would otherwise be counted as a positional.
      const pathIdx = tokens.findIndex((t) => ciEq(t, '--path'));
      if (pathIdx >= 3 && pathIdx + 1 < tokens.length) return [tokens[pathIdx + 1]];
      const positionals = [];
      for (let i = 3; i < tokens.length; i++) { if (!tokens[i].startsWith('-')) positionals.push(tokens[i]); }
      if (positionals.length >= 3) return [positionals[2]];
      if (positionals.length >= 1) return [positionals[positionals.length - 1]];
      return [UNRESOLVED];
    }
    if (ciEq(tokens[1], 'file') && ciEq(tokens[2], 'write')) {
      for (let i = 3; i < tokens.length; i++) { if (!tokens[i].startsWith('-')) return [tokens[i]]; }
      return [UNRESOLVED];
    }
  }

  if (ciEq(verb, 'wkedit')) {
    if (tokens.length < 2) return [UNRESOLVED];
    const paths = [];
    let k = 1;
    while (k < tokens.length) {
      if (tokens[k].startsWith('-')) { k += 2; } else { paths.push(tokens[k]); k++; }
    }
    if (paths.length > 0) return paths;
    return [UNRESOLVED];
  }

  if (ciIn(verb, ['set-content', 'add-content', 'out-file'])) {
    const p = paramValue(tokens, ['-Path', '-LiteralPath', '-FilePath']);
    if (p !== null) return [(p === '' || p.startsWith('$') || p.indexOf('$(') >= 0) ? UNRESOLVED : p];
    for (let i = 1; i < tokens.length; i++) {
      if (!tokens[i].startsWith('-')) {
        const t = tokens[i];
        return [(t === '' || t.startsWith('$') || t.indexOf('$(') >= 0) ? UNRESOLVED : t];
      }
    }
    return [UNRESOLVED];
  }

  const redirectTarget = extractRedirectTarget(cmd);
  if (redirectTarget === UNRESOLVED) return [UNRESOLVED];
  if (redirectTarget === NO_REDIRECT) {
    // no redirect: fall through to the verb checks below
  } else if (redirectTarget === '') {
    return [];
  } else {
    return [redirectTarget];
  }

  const teeResult = extractTeeTarget(cmd);
  if (teeResult !== null) return teeResult;

  if (TEE_VERB.test(verb)) {
    const p = paramValue(tokens, ['-FilePath', '-Path']);
    if (p !== null) return [p];
    for (let i = 1; i < tokens.length; i++) { if (!tokens[i].startsWith('-')) return [tokens[i]]; }
    return [UNRESOLVED];
  }

  if (verb === 'sed') {
    if (!tokens.some((t) => SED_INPLACE_ARG.test(t))) return [];
    const candidates = [];
    let i = 1;
    while (i < tokens.length) {
      const t = tokens[i];
      if (SED_I_PREFIX.test(t)) { i++; continue; }
      if (SED_SQ.test(t)) { i++; continue; }
      if (SED_DQ.test(t)) { i++; continue; }
      if (t.startsWith('-')) { i += 2; continue; }
      candidates.push(t);
      i++;
    }
    if (candidates.length > 0) return [candidates[candidates.length - 1]];
    return [UNRESOLVED];
  }

  if (ciIn(verb, ['cp', 'copy-item', 'mv', 'move-item'])) {
    const p = paramValue(tokens, ['-Destination', '-d']);
    if (p !== null) return [p];
    const positionals = operandsAfterVerb(tokens);
    if (positionals.length >= 2) return [positionals[positionals.length - 1]];
    return [UNRESOLVED];
  }

  if (ciIn(verb, ['rm', 'del', 'erase', 'remove-item'])) {
    const p = paramValue(tokens, ['-Path', '-LiteralPath']);
    if (p !== null) return [p];
    const positionals = operandsAfterVerb(tokens);
    if (positionals.length >= 1) return positionals;
    return [UNRESOLVED];
  }

  if (ciIn(verb, ['mkdir', 'md'])) {
    if (tokens.length >= 2) {
      const positionals = operandsAfterVerb(tokens);
      if (positionals.length >= 1) return positionals;
    }
    return [UNRESOLVED];
  }

  if (ciIn(verb, PURE_READ_VERBS)) {
    const gmt = gitMoveTarget(cmd);
    if (gmt) return [gmt];
    return [];
  }

  if (readOnlyPipeline(cmd)) return [];

  return [UNRESOLVED];
}

// Get-WkWriteTargets -ToolName -Cmd -FilePath -> array of destination paths (or ['?:UNRESOLVED']).
function getWkWriteTargets(toolName, cmd, filePath) {
  wkLap('heart-v2: getWkWriteTargets');
  const tn = toolName === undefined || toolName === null ? '' : String(toolName);
  if (TIER_A.test(tn)) {
    if (filePath !== '' && filePath !== undefined && filePath !== null) return [filePath];
    return [UNRESOLVED];
  }
  if (TIER_B.test(tn)) return [];
  if (TIER_C.test(tn) || tn === '') return resolveShellWriteTargets(cmd);
  return [UNRESOLVED];
}

// ---- classifyForRead (largefile proto): read-side classification, built on the predicates above -------------------------
// Every read target is either FULL (refused when over 32768 bytes OR when a session transcript) or TRANSCRIPT-ONLY
// (refused only when a session transcript: a grep whose output carries no file content, e.g. -c, -l, -q, or a
// pattern that is not match-all and not -v). classifyForRead returns { cls, readTargets (FULL), transcriptTargets }.
const READ_TOOL = rx(String.raw`^(Read|Glob|view_file|read_file|NotebookRead|LS|read|glob)$`);
const GREP_TOOL = rx(String.raw`^(Grep|grep)$`);
const SHELL_RUN = rx(String.raw`^(Bash|PowerShell|shell_command|shell|run_command|bash)$`);
const READ_PATH_KEYS = ['file_path', 'filePath', 'path', 'absolute_path', 'filepath', 'target_file'];
const NON_PATH_KEYS = rx(String.raw`^(body|message|text|content|prompt|description|old_string|new_string|command|CommandLine)$`);
// Verbs that never put file content into context: listing, metadata, comparison, syntax checks, echo, sleep, wkpush.
const META_VERBS = ['ls', 'stat', 'wc', 'du', 'file', 'test', '[', 'chmod', 'touch', 'mkdir', 'diff', 'cmp', 'comm',
  'echo', 'printf', 'sleep', 'wkpush', 'wkpush.sh', 'true', 'false', 'exit'];
const KEYWORDS = ['until', 'while', 'do', 'done', 'then', 'else', 'elif', 'if', 'fi', '!', '{', '}'];
const HEAD_TAIL = ['head', 'tail'];
const GREP_VERBS = ['grep', 'egrep', 'fgrep', 'rg', 'ag'];
const PATTERN_VERBS = GREP_VERBS.concat(['findstr', 'select-string', 'awk', 'sed']);
const NO_OPERAND_VERBS = ['echo', 'printf', 'write-host', 'write-output', 'write-error', 'read-host', 'git', 'gh', 'wkappbot', 'wkhippo'];
const READ_SEG_VERBS = PURE_READ_VERBS.concat(RO_PIPE_READ, ['sed', 'awk']).map((v) => v.toLowerCase());
const INTERPRETERS = ['pwsh', 'powershell', 'bash', 'sh', 'node', 'python', 'python3'];
const GREP_VALUE_FLAGS = ['-m', '-A', '-B', '-C', '-e', '-f', '-g', '-t', '--max-count', '--context', '--glob', '--type'];
const GREP_NO_TARGET_LONG = ['--count', '--files-with-matches', '--files-without-match', '--quiet', '--silent',
  '--only-matching', '--max-count'];
const MATCH_ALL = ['', '.', '.*', '^', '^.*'];

function splitSegments(cmd) {
  wkLap('largefile: splitSegments');
  const s = String(cmd === undefined || cmd === null ? '' : cmd);
  const out = [];
  let cur = '';
  let inS = false;
  let inD = false;
  for (let i = 0; i < s.length; i++) {
    const ch = s[i];
    // A backslash escapes the next character outside single quotes: \" inside double quotes and \| in a pattern are
    // literal, not a quote toggle or a separator.
    if (ch === '\\' && !inS && i + 1 < s.length) { cur += ch + s[i + 1]; i++; continue; }
    if (ch === "'" && !inD) { inS = !inS; cur += ch; continue; }
    if (ch === '"' && !inS) { inD = !inD; cur += ch; continue; }
    if (!inS && !inD && (ch === '|' || ch === ';' || ch === '\n' || (ch === '&' && s[i + 1] === '&'))) {
      if (ch === '&') i++;
      if (cur.trim() !== '') out.push(cur.trim());
      cur = '';
      continue;
    }
    cur += ch;
  }
  if (cur.trim() !== '') out.push(cur.trim());
  return out;
}

function unquote(t) {
  wkLap('largefile: unquote');
  const m = /^(['"])([\s\S]*)\1$/.exec(String(t));
  return m ? m[2] : String(t);
}

// Drops loop and block keywords (until, while, do, done, then, if, ...) in front of a segment. A for-loop head names
// no file, so a segment starting with for is empty; its body segments are classified on their own.
function stripKeywords(seg) {
  wkLap('largefile: stripKeywords');
  let s = String(seg).trim();
  for (;;) {
    const m = /^(\S+)\s*/.exec(s);
    if (!m) return '';
    if (m[1] === 'for') return '';
    if (KEYWORDS.indexOf(m[1]) < 0) return s;
    s = s.slice(m[0].length);
  }
}

// Meta: ls stat wc du file test [ chmod touch mkdir, or head/tail/sed -n with an explicit count or range of 200 or less.
function isMetaSeg(seg) {
  wkLap('largefile: isMetaSeg');
  const toks = splitTokens(seg);
  if (!toks.length) return false;
  const verb = fileNameWithoutExt(toks[0]).toLowerCase();
  if (META_VERBS.indexOf(verb) >= 0) return true;
  if (verb === 'sort') return toks.indexOf('-c') >= 0;
  if (HEAD_TAIL.indexOf(verb) >= 0) {
    for (let i = 1; i < toks.length; i++) {
      if (/^-\d+$/.test(toks[i])) return Number(toks[i].slice(1)) <= 200;
      if (toks[i] === '-n' && i + 1 < toks.length) return /^\d+$/.test(toks[i + 1]) && Number(toks[i + 1]) <= 200;
    }
    return false;
  }
  if (verb === 'sed') {
    const i = toks.indexOf('-n');
    if (i < 0 || i + 1 >= toks.length) return false;
    const m = /^(\d+)(?:,(\d+))?p$/.exec(toks[i + 1]);
    if (!m) return false;
    const lo = Number(m[1]);
    const hi = m[2] !== undefined ? Number(m[2]) : lo;
    return hi >= lo && hi - lo + 1 <= 200;
  }
  return false;
}

// Operand paths of a non-grep read verb: flags and their numeric values skipped; the pattern of sed and awk is skipped.
function segmentOperands(seg) {
  wkLap('largefile: segmentOperands');
  const toks = splitTokens(seg);
  if (toks.length < 2) return [];
  const verb = fileNameWithoutExt(toks[0]).toLowerCase();
  if (NO_OPERAND_VERBS.indexOf(verb) >= 0) return [];
  const out = [];
  let patternSkipped = PATTERN_VERBS.indexOf(verb) < 0;
  for (let i = 1; i < toks.length; i++) {
    const t = toks[i];
    if (['-Path', '-LiteralPath', '-FilePath'].some((f) => ciEq(f, t)) && i + 1 < toks.length) { out.push(toks[++i]); continue; }
    if (HEAD_TAIL.indexOf(verb) >= 0 && (t === '-n' || t === '-c')) { i++; continue; }
    if (t.startsWith('-')) continue;
    if (!patternSkipped) { patternSkipped = true; continue; }
    out.push(t);
  }
  return out;
}

// grep, egrep, fgrep, rg, ag: the pattern is never a path. The file is a size target only when the output can carry
// its content: a match-all pattern, or -v. Flags -c -l -L -q -m -o (and --count, --files-with-matches, ...) never do.
function grepOperands(toks) {
  wkLap('largefile: grepOperands');
  let pattern = null;
  const ops = [];
  for (let i = 1; i < toks.length; i++) {
    const t = toks[i];
    if (GREP_VALUE_FLAGS.indexOf(t) >= 0) {
      if (t === '-e' && i + 1 < toks.length) pattern = unquote(toks[i + 1]);
      i++;
      continue;
    }
    if (t.startsWith('-') && t.length > 1) continue;
    if (pattern === null) { pattern = unquote(t); continue; }
    ops.push(t);
  }
  const flags = toks.slice(1);
  const noTarget = flags.some((t) => GREP_NO_TARGET_LONG.indexOf(t) >= 0 || (/^-[A-Za-z]+$/.test(t) && /[clLqom]/.test(t.slice(1))));
  const invert = flags.some((t) => t === '--invert-match' || /^-[A-Za-z]*v[A-Za-z]*$/.test(t));
  const matchAll = pattern !== null && MATCH_ALL.indexOf(pattern) >= 0;
  const sized = !noTarget && (matchAll || invert);
  return { full: sized ? ops : [], transOnly: ops };
}

// Unknown shell verb: every non-flag token after the verb is a candidate path (stat is fail-open, so a non-path is harmless).
function unknownShellTargets(segs) {
  wkLap('largefile: unknownShellTargets');
  const out = [];
  for (const s of segs) {
    const toks = splitTokens(s);
    for (let i = 1; i < toks.length; i++) if (!toks[i].startsWith('-')) out.push(toks[i]);
  }
  return out;
}

// One shell segment -> { full, transOnly }. Interpreter runs of a file (pwsh -File X, node X, bash X) execute it and do not
// read it into context; node --check, bash -n, python -m py_compile are syntax checks; diff and cmp compare.
function analyseSeg(rawSeg) {
  wkLap('largefile: analyseSeg');
  const none = { full: [], transOnly: [] };
  let s = stripKeywords(rawSeg);
  s = s.replace(/^timeout\s+\S+\s+/, '');
  s = stripExecWrappers(s);
  const wrapped = /^(?:bash|sh)\s+-c\s+(['"])([\s\S]*)\1\s*$/.exec(s);
  if (wrapped) return analyseCmd(wrapped[2]);
  const toks = splitTokens(s);
  if (!toks.length) return none;
  const verb = fileNameWithoutExt(toks[0]).toLowerCase();
  if (META_VERBS.indexOf(verb) >= 0 || NO_OPERAND_VERBS.indexOf(verb) >= 0) return none;
  if (isMetaSeg(s)) return none;
  if (INTERPRETERS.indexOf(verb) >= 0) {
    const f = toks.slice(1);
    if (f.indexOf('--check') >= 0) return none;
    if ((verb === 'bash' || verb === 'sh') && f.indexOf('-n') >= 0) return none;
    if (/^python/.test(verb) && f.indexOf('py_compile') >= 0) return none;
    // Inline-code flags count only BEFORE the first operand (script, module or code token); later args belong to the script.
    const firstOperand = f.findIndex((t) => !t.startsWith('-'));
    const lead = firstOperand < 0 ? f : f.slice(0, firstOperand);
    if (f.some((t) => ciEq('-File', t)) || (!lead.some((t) => ['-c', '-e', '-m', '-command', '-encodedcommand'].indexOf(String(t).toLowerCase()) >= 0) && f.some((t) => !t.startsWith('-')))) return none;
  }
  if (GREP_VERBS.indexOf(verb) >= 0) return grepOperands(toks);
  if (isReadSeg(verb)) return { full: segmentOperands(s), transOnly: [] };
  return { full: unknownShellTargets([s]), transOnly: [] };
}

function isReadSeg(verb) {
  wkLap('largefile: isReadSeg');
  return READ_SEG_VERBS.indexOf(verb) >= 0;
}

function analyseCmd(cmd) {
  wkLap('largefile: analyseCmd');
  const out = { full: [], transOnly: [] };
  for (const seg of splitSegments(String(cmd === undefined || cmd === null ? '' : cmd))) {
    const r = analyseSeg(seg);
    for (const x of r.full) out.full.push(x);
    for (const x of r.transOnly) out.transOnly.push(x);
  }
  return out;
}

function classifyShell(cmd) {
  wkLap('largefile: classifyShell');
  const c = String(cmd === undefined || cmd === null ? '' : cmd).trim();
  if (c === '') return { cls: 'meta', readTargets: [], transcriptTargets: [] };
  let resolved;
  try { resolved = resolveShellWriteTargets(c); } catch (e) { resolved = [UNRESOLVED]; }
  if (resolved.length > 0 && resolved.indexOf(UNRESOLVED) < 0) return { cls: 'write', readTargets: [], transcriptTargets: [] };
  const r = analyseCmd(c);
  const cls = r.full.length > 0 || r.transOnly.length > 0 ? 'read' : 'meta';
  return { cls, readTargets: r.full, transcriptTargets: r.transOnly };
}

function looksLikePath(v) {
  wkLap('largefile: looksLikePath');
  const s = String(v);
  if (s.length > 4096 || /[\r\n]/.test(s)) return false;
  return /^(~|\/|\.{1,2}[\\/]|\$HOME|[A-Za-z]:[\\/])/.test(s) || /[\\/]/.test(s);
}

// The Grep tool: its file is a size target only when the output can carry content (match-all pattern, or -v, and no
// count/list/quiet mode); a transcript is always a target.
function grepToolTargets(ti) {
  wkLap('largefile: grepToolTargets');
  let p = null;
  for (const k of READ_PATH_KEYS) {
    if (typeof ti[k] === 'string' && ti[k] !== '') { p = ti[k]; break; }
  }
  if (p === null) return { cls: 'read', readTargets: [], transcriptTargets: [] };
  const pattern = typeof ti.pattern === 'string' ? ti.pattern : null;
  const mode = ti.output_mode;
  const noTarget = mode === 'count' || mode === 'files_with_matches' || ti['-c'] === true || ti['-l'] === true
    || ti['-q'] === true || ti.count === true;
  const invert = ti['-v'] === true || ti['-v'] === 'true' || ti.invert === true;
  const matchAll = pattern !== null && MATCH_ALL.indexOf(pattern) >= 0;
  const sized = !noTarget && (matchAll || invert);
  return { cls: 'read', readTargets: sized ? [p] : [], transcriptTargets: [p] };
}

// classifyForRead(toolName, toolInput) -> { cls: 'read'|'write'|'meta'|'unknown', readTargets: [FULL], transcriptTargets: [TRANSCRIPT-ONLY] }
function classifyForRead(toolName, toolInput) {
  wkLap('largefile: classifyForRead');
  const tn = toolName === undefined || toolName === null ? '' : String(toolName);
  const ti = toolInput && typeof toolInput === 'object' ? toolInput : {};
  if (TIER_A.test(tn)) return { cls: 'write', readTargets: [], transcriptTargets: [] };
  if (GREP_TOOL.test(tn)) return grepToolTargets(ti);
  if (READ_TOOL.test(tn)) {
    for (const k of READ_PATH_KEYS) {
      if (typeof ti[k] === 'string' && ti[k] !== '') return { cls: 'read', readTargets: [ti[k]], transcriptTargets: [] };
    }
    return { cls: 'read', readTargets: [], transcriptTargets: [] };
  }
  if (SHELL_RUN.test(tn)) {
    const cmd = ti.command !== undefined ? ti.command : ti.CommandLine !== undefined ? ti.CommandLine : ti.cmd;
    return classifyShell(cmd);
  }
  const out = [];
  for (const k of Object.keys(ti)) {
    const v = ti[k];
    if (typeof v !== 'string' || v === '' || NON_PATH_KEYS.test(k)) continue;
    if (looksLikePath(v)) out.push(v);
  }
  return { cls: 'unknown', readTargets: out, transcriptTargets: [] };
}

module.exports = { getWkWriteTargets, resolveShellWriteTargets, extractRedirectTarget, readOnlyPipeline, gitMoveTarget, UNRESOLVED, classifyForRead, splitSegments };
