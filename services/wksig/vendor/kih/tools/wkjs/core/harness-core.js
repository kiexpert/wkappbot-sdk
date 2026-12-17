'use strict';
// tools/wkjs/core/harness-core.js -- the decision logic of the PreToolUse guards that judge a tool call by NAME and ARGS alone, in
// ONE pure module (owner order 2026-12-12, seat 1212): the same file runs in the AppBot app, in the Cloudflare Worker (services/wksig)
// and in the VM hook, so the three cannot drift.
// PURE: no fs, no process, no child_process, no require, no clock, no network. Time arrives as an argument (now), history as rows.
// FORMAT: one UMD file. require() takes it synchronously on any node (the guards load it that way); a Worker bundle imports it
// (import core from './harness-core.js'); harness-core.mjs is the three-line ES facade for a strict import.
// Slice 1 (this file): the comms rule of busy-fleet and the singlewrite rule of heart-v2, with the PowerShell-regex shim and the
// quote-aware command splitter they stand on. Each guard keeps its I/O shell and calls this module for its decision.
// Verified by tools/wkjs/core/harness-core.selftest.js, which replays harness-verdict-fixture.json (the Worker and the Kotlin port replay it too).
(function (root, factory) {
  if (typeof module === 'object' && module.exports) module.exports = factory();
  else root.HarnessCore = factory();
}(typeof globalThis !== 'undefined' ? globalThis : this, function () {
  // ---- PowerShell semantics (heart-v2/ps.js): -match and -in are case-insensitive, \w and \b are Unicode-aware ----
  const WORD = '\\w\\u0080-\\uFFFF';

  function netToJs(src) {
    let out = '';
    let flags = 'i';
    let inCls = false;
    for (let i = 0; i < src.length; i++) {
      const c = src[i];
      if (!inCls && src.startsWith('(?i)', i)) { i += 3; continue; }
      if (!inCls && src.startsWith('(?s)', i)) { flags += 's'; i += 3; continue; }
      if (c === '\\') {
        const n = src[i + 1];
        i++;
        if (n === 'w') { out += inCls ? WORD : '[' + WORD + ']'; continue; }
        if (n === 'b' && !inCls) { out += '(?:(?<=[' + WORD + '])(?![' + WORD + '])|(?<![' + WORD + '])(?=[' + WORD + ']))'; continue; }
        if (n === 'z' && !inCls) { out += '$'; continue; }
        out += '\\' + (n === undefined ? '' : n);
        continue;
      }
      if (c === '[' && !inCls) { inCls = true; out += c; continue; }
      if (c === ']' && inCls) { inCls = false; out += c; continue; }
      out += c;
    }
    return { source: out, flags };
  }

  function rx(src, extra) {
    const t = netToJs(src);
    return new RegExp(t.source, t.flags + (extra || ''));
  }

  function ciIn(x, list) {
    const low = String(x).toLowerCase();
    return list.some((a) => String(a).toLowerCase() === low);
  }

  // ---- quote-aware command splitting (heart-v2/decompose.js) ----
  const WRITE_TOOL_NAMES = ['Edit', 'Write', 'Update', 'NotebookEdit', 'write_to_file', 'replace_file_content', 'multi_replace_file_content'];
  const SHELL_TOOLS = ['Bash', 'PowerShell', 'shell_command'];
  const WRITE_PATTERNS = [
    rx(String.raw`(?i)(?:^|[\s;|&])wkappbot(?:-core)?\s+file\s+(?:edit|write)\b`),
    rx(String.raw`(?i)(?:^|[\s;|&])wkedit\b`),
    rx(String.raw`(?i)(?:^|[\s;|&])(?:Set-Content|Add-Content|Out-File)\b`),
    rx(String.raw`(?i)(?:^|[\s;|&])sed\s+(?:-\w*i|-i)\b`),
    rx(String.raw`(?i)(?:^|[\s;|&])tee\b`),
    rx(String.raw`(?i)(?:^|[\s;|&])git(?:\s+-[A-Za-z]\s+\S+|\s+--[A-Za-z][\w-]*(?:=\S+)?)*\s+(?:add|commit|push|pull|fetch|rm|mv|merge|rebase|cherry-pick|reset|restore|checkout|switch|clean)\b`),
  ];
  const REDIRECT_PATTERN = rx(String.raw`(?:(?:^|[^<>])>>?\s*(?!&)\S)`);
  const MANAGEMENT_PATTERNS = [
    rx(String.raw`(?i)(?:^|[\s;|&])(?:cp|mv|copy|move|Copy-Item|Move-Item|Rename-Item)\b`),
    rx(String.raw`(?i)(?:^|[\s;|&])(?:rm\b|del\b|Remove-Item\b)`),
  ];

  // Replaces every quoted span, quote characters included, with '_'.
  function blankQuoted(segment) {
    let out = '';
    let sq = false;
    let dq = false;
    let esc = false;
    let dqStart = 0;
    let dqOut = 0;
    for (let i = 0; i < segment.length; i++) {
      const c = segment[i];
      const quoted = sq || dq;
      if (esc) { out += quoted ? '_' : c; esc = false; continue; }
      if (c === '\\' && !sq) { out += quoted ? '_' : c; esc = true; continue; }
      if (c === "'" && !dq) { sq = !sq; out += '_'; continue; }
      if (c === '"' && !sq) {
        dq = !dq;
        out += '_';
        if (dq) { dqStart = i; dqOut = out.length - 1; }
        else if (/\$\(|`/.test(segment.slice(dqStart, i + 1))) out = out.slice(0, dqOut) + segment.slice(dqStart, i + 1);
        continue;
      }
      out += quoted ? '_' : c;
    }
    return out;
  }

  // Quote-aware splitter on ; newline && || | outside quotes, backticks and $( ) groups. Fails closed on a heredoc or an unbalanced quote.
  function splitCommandLine(command) {
    const result = { ok: true, segments: [], failReason: '' };
    if (command === null || command === undefined || command === '') return result;
    if (command.indexOf('<<') >= 0) {
      result.ok = false;
      result.failReason = 'heredoc';
      result.segments = [command];
      return result;
    }
    const segments = [];
    let cur = '';
    let sq = false;
    let dq = false;
    let bt = false;
    let paren = 0;
    let esc = false;
    for (let i = 0; i < command.length; i++) {
      const c = command[i];
      if (esc) { cur += c; esc = false; continue; }
      if (c === '`' && !sq) { bt = !bt; cur += c; continue; }
      if (c === '\\' && !sq) { cur += c; esc = true; continue; }
      if (c === "'" && !dq && !bt) { sq = !sq; cur += c; continue; }
      if (c === '"' && !sq && !bt) { dq = !dq; cur += c; continue; }
      if (!sq && !dq && !bt) {
        if (c === '$' && i + 1 < command.length && command[i + 1] === '(') {
          paren++; cur += '$('; i++; continue;
        }
        if (c === '(' && paren > 0) { paren++; cur += c; continue; }
        if (c === ')' && paren > 0) { paren--; cur += c; continue; }
        if (paren === 0) {
          if (c === ';' || c === '\n') { segments.push(cur); cur = ''; continue; }
          if (c === '&' && i + 1 < command.length && command[i + 1] === '&') { segments.push(cur); cur = ''; i++; continue; }
          if (c === '|' && i + 1 < command.length && command[i + 1] === '|') { segments.push(cur); cur = ''; i++; continue; }
          if (c === '|') { segments.push(cur); cur = ''; continue; }
        }
      }
      cur += c;
    }
    segments.push(cur);
    const balanced = !sq && !dq && !bt && paren === 0 && !esc;
    if (!balanced) {
      result.ok = false;
      result.failReason = 'unbalanced: sq=' + sq + ' dq=' + dq + ' bt=' + bt + ' paren=' + paren + ' esc=' + esc;
    }
    result.segments = segments.map((s) => s.trim()).filter((s) => s !== '');
    return result;
  }

  function segmentWriteCapable(segment, toolName) {
    if (toolName && WRITE_TOOL_NAMES.some((n) => n.toLowerCase() === String(toolName).toLowerCase())) return true;
    for (const p of WRITE_PATTERNS) { if (p.test(segment)) return true; }
    if (REDIRECT_PATTERN.test(blankQuoted(segment))) return true;
    for (const p of MANAGEMENT_PATTERNS) { if (p.test(segment)) return true; }
    return false;
  }

  function segmentManagementCapable(segment) {
    for (const p of MANAGEMENT_PATTERNS) { if (p.test(segment)) return true; }
    return false;
  }

  // -> { ok, segments, isWriteCapable, isManagementCapable, failReason }
  function getWkDecomposed(toolName, cmd) {
    const c = cmd === undefined || cmd === null ? '' : String(cmd);
    if (WRITE_TOOL_NAMES.some((n) => n.toLowerCase() === String(toolName).toLowerCase())) {
      return { ok: true, segments: c ? [c] : [], isWriteCapable: true, isManagementCapable: false, failReason: '' };
    }
    if (!SHELL_TOOLS.some((n) => n.toLowerCase() === String(toolName).toLowerCase())) {
      return { ok: true, segments: [], isWriteCapable: false, isManagementCapable: false, failReason: '' };
    }
    const parsed = splitCommandLine(c);
    if (!parsed.ok) {
      return { ok: false, segments: parsed.segments, isWriteCapable: true, isManagementCapable: false, failReason: parsed.failReason };
    }
    let writeCapable = false;
    let managementCapable = false;
    for (const seg of parsed.segments) {
      if (segmentWriteCapable(seg, '')) writeCapable = true;
      if (segmentManagementCapable(seg)) managementCapable = true;
    }
    return { ok: true, segments: parsed.segments, isWriteCapable: writeCapable, isManagementCapable: managementCapable, failReason: '' };
  }

  // ---- singlewrite (heart-v2/singlewrite.js): a write-capable command is ONE command unless every segment is safe to chain ----
  const SW_WRITE_TOOL_NAMES = ['Edit', 'Write', 'Update', 'MultiEdit', 'NotebookEdit', 'write_file', 'replace', 'str_replace_editor'];
  const SAFE_CHAIN_GIT_SUBS = ['add', 'commit', 'push', 'status', 'diff', 'log', 'show', 'fetch', 'stash', 'branch', 'tag'];
  const SW_WRITE_PATTERNS = [
    rx(String.raw`(?i)(?:^|[\s;|&])(?:Set-Content|Add-Content|Out-File)\b`),
    rx(String.raw`(?i)(?:^|[\s;|&])wkedit\b`),
    rx(String.raw`(?i)(?:^|[\s;|&])wkappbot(?:-core)?\s+file\s+(?:edit|write)\b`),
    rx(String.raw`(?i)(?:^|[\s;|&])sed\s+(?:-\w*i|-i)\b`),
    rx(String.raw`(?i)(?:^|[\s;|&])(?:cp|mv|copy|move)\b`),
    rx(String.raw`(?i)(?:^|[\s;|&])(?:rm\b|del\b|Remove-Item\b)`),
    rx(String.raw`(?i)(?:^|[\s;|&])tee\b`),
    rx(String.raw`(?:(?:^|[^<>])>>?(?!\s*&\s*[\d-])\s*\S)`),
    rx(String.raw`(?i)(?:^|[\s;|&])git(?:\s+-[A-Za-z]\s+\S+|\s+--[A-Za-z][\w-]*(?:=\S+)?)*\s+(?:add|commit|push|pull|fetch|rm|mv|merge|rebase|cherry-pick|reset|restore|checkout|switch|clean)\b`),
  ];
  const SW_REDIRECT = rx(String.raw`(?:(?:^|[^<>])>>?(?!\s*&\s*[\d-])\s*\S)`);
  const SW_NULL_SINK = rx(String.raw`(?i)\d?>>?\s*(?:/dev/null|NUL)(?=\s|$)`, 'g');
  const SW_TEE = rx(String.raw`(?i)(?:^|[\s;|&])tee\b`);
  const SW_GIT_SUB = rx(String.raw`(?i)^\s*git(?:\s+-[A-Za-z]\s+\S+|\s+--[A-Za-z][\w-]*(?:=\S+)?)*\s+([a-z][a-z-]*)\b`);

  function isWriteCapable(toolName, cmd) {
    if (ciIn(toolName, SW_WRITE_TOOL_NAMES)) return true;
    if (!ciIn(toolName, SHELL_TOOLS)) return false;
    const c = cmd === undefined || cmd === null ? '' : String(cmd);
    for (const p of SW_WRITE_PATTERNS) {
      if (p.test(c)) return true;
    }
    return false;
  }

  // A redirect that creates nothing (to /dev/null or NUL) is not a write.
  function isSafeChainableSegment(segment) {
    if (segment === null || segment === undefined || String(segment).trim() === '') return true;
    const probe = String(segment).replace(SW_NULL_SINK, ' ');
    if (SW_REDIRECT.test(blankQuoted(probe))) return false;
    if (SW_TEE.test(segment)) return false;
    if (!isWriteCapable('Bash', probe)) return true;
    const m = SW_GIT_SUB.exec(segment);
    if (!m) return false;
    return ciIn(m[1], SAFE_CHAIN_GIT_SUBS);
  }

  // -> { verdict: 'allow' | 'block', reason }  (reason is null on allow)
  function singleWriteVerdict(toolName, segments, decomposeOk, cmd) {
    const segs = segments || [];
    if (ciIn(toolName, SW_WRITE_TOOL_NAMES)) {
      if (!decomposeOk) {
        return { verdict: 'block', reason: 'the command could not be parsed into segments, so a direct write-capable tool call (' + toolName + ') is refused fail-closed -- this is a parse failure, not a multi-segment or special-character command.' };
      }
      if (segs.length > 1) {
        return { verdict: 'block', reason: 'a direct write-capable tool call (' + toolName + ') was analyzed as ' + segs.length + ' separate command segments -- a write TOOL call must be exactly one command.' };
      }
      return { verdict: 'allow', reason: null };
    }
    if (!ciIn(toolName, SHELL_TOOLS)) return { verdict: 'allow', reason: null };
    if (!decomposeOk) {
      if (isWriteCapable(toolName, cmd || '')) {
        return { verdict: 'block', reason: 'the command could not be parsed into segments AND its text matches a write-capable pattern (e.g. Set-Content, Out-File, rm, a mutating git subcommand) -- refused fail-closed because an unparseable write-shaped command cannot be proven safe.' };
      }
      return { verdict: 'allow', reason: null };
    }
    const writable = segs.filter((s) => isWriteCapable('Bash', s));
    if (writable.length === 0) return { verdict: 'allow', reason: null };
    if (segs.length <= 1) return { verdict: 'allow', reason: null };
    const unsafe = segs.filter((s) => !isSafeChainableSegment(s));
    if (unsafe.length > 0) {
      const unsafeList = unsafe.slice(0, 3).join(' | ');
      return { verdict: 'block', reason: 'this is a multi-segment command (' + segs.length + ' segments) containing a write-capable segment that is not one of the safe-chainable git subcommands (add/commit/push/status/diff/log/show/fetch/stash/branch/tag) -- the unsafe segment(s): ' + unsafeList };
    }
    return { verdict: 'allow', reason: null };
  }

  // ---- comms (busy-fleet-comms.js): talking between intelligences, and a GitHub comment, is never typing ----
  const COMMS_SHELL = /^(?:Bash|PowerShell|run_shell_command|shell_command)$/;
  const MCP_COMMS = /^mcp__claude-code-remote__(?:send_message|subscribe_pr_activity|unsubscribe_pr_activity)$/;
  const PATH_OK = /^\/?repos\/[\w.-]+\/[\w.-]+\/(?:issues\/\d+\/comments|issues\/comments\/\d+|pulls\/\d+\/comments|pulls\/\d+\/reviews|pulls\/\d+\/comments\/\d+\/replies)$/;
  const FIELD_OK = /^(?:body|event|commit_id|path|line|position|side|start_line|start_side|in_reply_to)$/;
  const WK_COMMS = /^\s*(?:[\w.\/\\-]*[\/\\])?wkappbot(?:-core)?(?:\.exe)?\s+(?:suggest|speak)\b/;

  function tokens(cmd) {
    const out = [];
    let cur = ''; let has = false; let q = '';
    for (const ch of String(cmd)) {
      if (q) { if (ch === q) q = ''; else cur += ch; continue; }
      if (ch === '"' || ch === "'") { q = ch; has = true; continue; }
      if (/\s/.test(ch)) { if (has || cur) { out.push(cur); cur = ''; has = false; } continue; }
      cur += ch; has = true;
    }
    if (q) return null;
    if (has || cur) out.push(cur);
    return out;
  }

  function unchained(cmd) {
    const c = String(cmd || '');
    if (/\$\(|`|\$\{/.test(c)) return false;
    const flat = c.replace(/"[^"]*"|'[^']*'/g, '""');
    return !/(?:&&|\|\||;|\||[<>]|[\r\n])/.test(flat);
  }

  function isGhCommentPost(cmd) {
    if (!unchained(cmd)) return false;
    const t = tokens(cmd);
    if (!t || t.length < 3) return false;
    if (!/^(?:[\w.\/\\-]*[\/\\])?gh(?:\.exe)?$/.test(t[0]) || t[1] !== 'api') return false;
    let method = null; let pathArg = null; let hasBody = false; let hasField = false;
    for (let i = 2; i < t.length; i++) {
      const a = t[i];
      if (a === '-X' || a === '--method') { method = String(t[++i] || '').toUpperCase(); continue; }
      if (/^--method=/.test(a)) { method = a.slice(9).toUpperCase(); continue; }
      if (a === '-f' || a === '-F' || a === '--field' || a === '--raw-field') {
        const f = String(t[++i] || ''); const eq = f.indexOf('=');
        const name = eq < 0 ? f : f.slice(0, eq);
        if (!FIELD_OK.test(name)) return false;
        if (name === 'event' && f.slice(eq + 1).toUpperCase() !== 'COMMENT') return false;
        if (name === 'body') hasBody = true;
        hasField = true;
        continue;
      }
      if (a === '--input') { i++; hasBody = true; hasField = true; continue; }
      if (a === '--jq' || a === '-q' || a === '--template' || a === '-t') { i++; continue; }
      if (a === '--silent' || a === '--include' || a === '-i' || a === '--verbose') continue;
      if (a.startsWith('-')) return false;
      if (pathArg !== null) return false;
      pathArg = a;
    }
    if (!pathArg || !PATH_OK.test(pathArg) || !hasBody) return false;
    const m = method || (hasField ? 'POST' : 'GET');
    return m === 'POST' || m === 'PATCH';
  }

  function isCommsCall(toolName, cmd) {
    const t = String(toolName || '');
    if (MCP_COMMS.test(t) || t === 'ReadNotifications') return true;
    if (!COMMS_SHELL.test(t)) return false;
    const c = String(cmd || '');
    if (WK_COMMS.test(c)) return unchained(c);
    return isGhCommentPost(c);
  }

  // ---- slice 2: the size and transcript judgement of the largefile guard, pure ----
  // input: { targets: [{ path, full, real? }], facts: { files: [{ path, bytes }] }, home, limit, transcriptDirs }
  // The caller (hook, Worker, app) resolves each target path and fills facts from its own stat; this function never touches a file system.
  // Returns { verdict: 'allow'|'block', path, size }. A target with no facts entry is skipped (allow), as an unreadable file was before.
  function sizeCapVerdict(input) {
    const i = input || {};
    const targets = Array.isArray(i.targets) ? i.targets : [];
    const files = (i.facts && Array.isArray(i.facts.files)) ? i.facts.files : [];
    const limit = typeof i.limit === 'number' ? i.limit : 32768;
    const norm = (s) => String(s).replace(/\\/g, '/');
    const home = norm(i.home || '');
    const dirs = (Array.isArray(i.transcriptDirs) ? i.transcriptDirs : ['.claude/projects', '.codex/sessions', '.gemini'])
      .map((d) => home + '/' + norm(d) + '/');
    const inDir = (p) => dirs.some((d) => norm(p).startsWith(d));
    for (const tg of targets) {
      const p = String(tg.path);
      const at = p.search(/[*?[]/);
      if (at >= 0 && inDir(p.slice(0, at))) return { verdict: 'block', path: p, size: 0 };
      const fact = files.find((f) => f && f.path === p);
      if (!fact) continue;
      const size = Number(fact.bytes);
      const jsonl = /\.jsonl$/i.test(p) && (inDir(p) || (typeof tg.real === 'string' && inDir(tg.real)));
      if (jsonl || (tg.full && size > limit)) return { verdict: 'block', path: p, size };
    }
    return { verdict: 'allow', path: '', size: 0 };
  }

  // ---- slice 3: the byte-budget judgement of the skill-bytecap guard, pure ----
  // input: { id, verb, growth, before, stepCount, cap, defaultBudget }. The caller parses the skill edit command and measures the step bytes
  // (growth = bytes added by the edit, before = bytes the steps hold now, stepCount = how many steps the skill has); this function never reads a skill.
  // Returns { verdict: 'allow'|'block', text }. Only a GROWING edit of a CORE skill (no -howto/-ref suffix) that crosses the cap is refused.
  function skillByteCapVerdict(input) {
    const i = input || {};
    const growth = Number(i.growth);
    const before = Number(i.before);
    const cap = Number(i.cap);
    const def = typeof i.defaultBudget === 'number' ? i.defaultBudget : 7777;
    const id = String(i.id || '');
    const allow = { verdict: 'allow', text: '' };
    if (!(growth > 0) || /-(?:howto|ref)(?:-[a-z0-9]+)?$/i.test(id)) return allow;
    if (!(Number(i.stepCount) > 0)) return allow;
    const after = before + growth;
    if (!(after > cap && after > before)) return allow;
    return { verdict: 'block', text: '[skilledit-bytecap-guard] BLOCKED: core skill \'' + id + '\' holds ' + before + ' bytes of steps, and this ' + i.verb + ' would take it to ' + after +
      ' bytes, over the ' + cap + '-byte output budget (WKAPPBOT_OUTPUT_BUDGET, default ' + def + '). Core skills hold reflexes only. ' +
      'ESCAPE PATHS: (1) move the step to the howto sibling with: wkappbot skill edit ' + id + ' --find <verbatim fragment of the step> --move-to ' + id + '-howto ; ' +
      '(2) a find-replace that shrinks the skill, or a --like, still passes. -> wkappbot skill read harness-tier-score-guard' };
  }

  // ---- slice 4: the move-to-why rule, pure ----
  // A `wkappbot skill edit ID ... --move-to DEST` is refused unless the same command carries --why with six or more distinct words.
  // input: { command }; the whole judgement is a function of the command text, so the core needs no facts.
  // Returns { verdict: 'allow'|'block', text }. Flags are judged outside quotes only: a --find or --replace text may itself mention --move-to.
  function distinctWords(text) {
    const words = String(text || '').toLowerCase().match(/[\p{L}\p{N}][\p{L}\p{N}'-]*/gu) || [];
    return new Set(words).size;
  }

  function moveToWhyVerdict(input) {
    const command = String((input && input.command) || '');
    const editRx = /\bwkappbot(?:-core)?(?:\.exe)?(?:\s+--\S+(?:\s+\S+)?)*\s+skill\s+edit\s+([A-Za-z0-9][A-Za-z0-9._-]*)\s*([\s\S]*)$/i;
    const allow = { verdict: 'allow', text: '' };
    const m = editRx.exec(command);
    if (!m) return allow;
    const rest = m[2] || '';
    const bare = rest.replace(/"(?:[^"\\]|\\.)*"|'[^']*'/g, '""');
    if (!/--move-to\b/.test(bare)) return allow;
    const w = new RegExp('--why\\s+(?:"((?:[^"\\\\]|\\\\.)*)"|\'([^\']*)\'|(\\S+))').exec(rest);
    const why = w ? String(w[1] !== undefined ? w[1] : (w[2] !== undefined ? w[2] : w[3])) : null;
    if (why !== null && distinctWords(why) >= 6) return allow;
    return { verdict: 'block', text: '[move-to-why] a --move-to needs --why with six or more words naming why that step belongs in the destination -> wkappbot skill read harness-tier-score-guard-howto' };
  }

  // ---- slice 5: the kill-guard rule, pure ----
  // A PowerShell Stop-Process or Kill-Process that names a protected wkappbot process (by name in the command, or by a PID the caller resolved) is refused.
  // killPidsOf(tool, command) lists the PIDs the caller must resolve to process names, and only when a PID lookup can matter (PowerShell tool,
  // a kill trigger, no protected name already in the command). killGuardVerdict({ tool, command, facts: { processNames: { "<pid>": "<name>" } } })
  // judges with those names; a PID with no name is not protected (fail-open, as the Get-Process lookup was).
  function killPidsOf(tool, command) {
    if (!/^powershell$/i.test(String(tool || ''))) return [];
    const cmd = String(command || '');
    if (!/(Stop-Process|Kill-Process)/i.test(cmd)) return [];
    if (/(wkappbot-core|wkchat|wkappbot|wka11y)/i.test(cmd)) return [];
    const m = /(Stop-Process|Kill-Process)[^|&;]*-Id\s+([\d, ]+)/i.exec(cmd);
    if (!m) return [];
    return m[2].split(/[,\s]+/).filter((s) => /^\d+$/.test(s)).map((s) => parseInt(s, 10));
  }

  function killGuardVerdict(input) {
    const i = input || {};
    const allow = { verdict: 'allow', text: '' };
    if (!/^powershell$/i.test(String(i.tool || ''))) return allow;
    const cmd = String(i.command || '');
    if (!/(Stop-Process|Kill-Process)/i.test(cmd)) return allow;
    const wk = /(wkappbot-core|wkchat|wkappbot|wka11y)/i;
    const tail = ' TRY: wkappbot taskkill /IM <exe>. -> wkappbot skill read harness-kill-guard';
    if (wk.test(cmd)) return { verdict: 'block', text: '[KILL-GUARD] Direct wkappbot kill blocked.' + tail };
    const names = (i.facts && i.facts.processNames && typeof i.facts.processNames === 'object') ? i.facts.processNames : {};
    for (const p of killPidsOf(i.tool, cmd)) {
      const name = names[String(p)];
      if (name && wk.test(String(name))) return { verdict: 'block', text: '[KILL-GUARD] PID ' + p + ' (' + name + ') is protected.' + tail };
    }
    return allow;
  }

  // ---- slice 6: the skill-delete-guard rule, pure ----
  // A Bash-class command that deletes a skill (`wkappbot skill delete` at a command position, or rm and friends aimed at a .skill.json) is refused.
  // input: { tool, command }; the whole judgement is a function of those two strings, so the core needs no facts.
  // Returns { verdict: 'allow'|'block', text }; skillDeleteMessages holds the two refusal texts for hosts that export them.
  const SKILL_DELETE_MESSAGES = {
    early: "[skill-delete-guard] BLOCKED: deleting a skill is forbidden. A reflection or skill file is the accumulated record of what earlier sessions got wrong, and a -howto/-ref sibling is load-bearing -- removing one collapses its parent tier score and can hard-block delegation fleet-wide (measured 2026-07-26: 112 lines lost, score fell to 54). Wrong content: correct it in place with 'wkappbot skill edit <id> --find <old text> --replace <new text>'. Obsolete content: archive it, never remove it. -> wkappbot skill read harness-skill-delete-guard",
    old: '[skill-delete-guard] Skill delete forbidden; use archive. TRY: wkappbot skill archive <id>. -> wkappbot skill read harness-skill-delete-guard',
  };

  function skillDeleteVerdict(input) {
    const i = input || {};
    const allow = { verdict: 'allow', text: '' };
    if (!/^(?:Bash|PowerShell|run_shell_command)$/i.test(String(i.tool || ''))) return allow;
    const cmd = String(i.command || '');
    if (!cmd) return allow;
    const deleteVerb = /(?:^|[;&|]\s*)(?:[\w./\\-]*[/\\])?wkappbot(?:-core(?:\.exe)?)?\s+skill\s+delete\b/i;
    const deleteFile = /(?:^|[;&|]\s*)(?:sudo\s+)?(?:Remove-Item|rm|del|erase|git\s+rm|Clear-Content)\b[^\r\n]*\.skill\.json/i;
    const oldForm = /(?:^|[;&|]{1,2})\s*(?:^|[;&|]{1,2})\s*wkappbot(-core\.exe)?\s+skill\s+delete\s+/i;
    if (deleteVerb.test(cmd) || deleteFile.test(cmd)) return { verdict: 'block', text: SKILL_DELETE_MESSAGES.early };
    if (oldForm.test(cmd)) return { verdict: 'block', text: SKILL_DELETE_MESSAGES.old };
    return allow;
  }

  // ---- slice 7: two skill-protection rules, pure ----
  // skillGuardVerdict({ tool, filePath }): a direct edit of a .skill.json file or of a .claude|.codex|.agents/skills/ID/SKILL.md file is refused.
  // isSkillTarget(filePath) is its path test; the base name is read with either separator, so a Windows path judges the same on any host.
  // agentSkillUpdateVerdict({ tool, facts: { needsSkillUpdate } }): an Agent dispatch is refused while the session carries the needs-skill-update
  // flag (an Edit, Write or wkedit happened and no skill was recorded since); the caller reads the flag from its own ledger and passes it as a fact.
  const SKILL_GUARD_TOOLS = ['Edit', 'Write', 'Update', 'replace_file_content', 'write_to_file', 'multi_replace_file_content', 'apply_patch'];
  const SKILL_GUARD_MESSAGE = '[skill-guard] direct .skill.json or SKILL.md edit forbidden -- it bypasses catalog registration + encoding normalization. Use: wkappbot skill edit <id> OR wkappbot skill contribute. -> wkappbot skill read skill-contribute-edit';
  const AGENT_SKILL_UPDATE_MESSAGE = "[agent-skill-update-guard] You modified files using Edit/Write/wkedit but did not update any skill! You MUST run 'wkappbot skill edit' or 'wkappbot skill contribute' to persist the new knowledge before delegating to another agent. -> wkappbot skill read skill-contribute-edit";

  function isSkillTarget(filePath) {
    const p = String(filePath || '');
    const base = p.replace(/[\\/]+$/, '').split(/[\\/]/).pop().toLowerCase();
    return /\.skill\.json$/i.test(base) || /(^|[\\/])\.(claude|codex|agents)[\\/]skills[\\/][^\\/]+[\\/]SKILL\.md$/i.test(p);
  }

  function skillGuardVerdict(input) {
    const i = input || {};
    const allow = { verdict: 'allow', text: '' };
    const tool = String(i.tool || '');
    const filePath = String(i.filePath || '');
    if (SKILL_GUARD_TOOLS.indexOf(tool) < 0 || !filePath) return allow;
    return isSkillTarget(filePath) ? { verdict: 'block', text: SKILL_GUARD_MESSAGE } : allow;
  }

  function agentSkillUpdateVerdict(input) {
    const i = input || {};
    if (i.tool !== 'Agent') return { verdict: 'allow', text: '' };
    return (i.facts && i.facts.needsSkillUpdate === true) ? { verdict: 'block', text: AGENT_SKILL_UPDATE_MESSAGE } : { verdict: 'allow', text: '' };
  }

  // ---- the one entry point every host calls: decide({ tool, args, caller, recentRows, now }) -> { verdict, text, skill } ----
  // tool: the tool name; args: the tool input (args.command for a shell tool); caller, recentRows and now are accepted for the rules of
  // later slices (a rule that needs history reads recentRows, a rule that needs time reads now; nothing here reads a clock).
  function decide(req) {
    const r = req || {};
    const tool = String(r.tool || '');
    const args = (r.args && typeof r.args === 'object') ? r.args : {};
    const cmd = typeof args.command === 'string' ? args.command : '';
    if (isCommsCall(tool, cmd)) return { verdict: 'allow', text: 'comms: talking is never typing', skill: 'harness-busy-fleet-guard' };
    const d = getWkDecomposed(tool, cmd);
    const sw = singleWriteVerdict(tool, d.segments, d.ok, cmd);
    if (sw.verdict === 'block') return { verdict: 'block', text: sw.reason, skill: 'harness-guard-exemption-ladder-spec' };
    return { verdict: 'allow', text: '', skill: '' };
  }

  return {
    decide, sizeCapVerdict, skillByteCapVerdict, moveToWhyVerdict, distinctWords, killGuardVerdict, killPidsOf, skillDeleteVerdict, skillDeleteMessages: SKILL_DELETE_MESSAGES, skillGuardVerdict, isSkillTarget, skillGuardMessage: SKILL_GUARD_MESSAGE, skillGuardTools: SKILL_GUARD_TOOLS, agentSkillUpdateVerdict, isCommsCall, isGhCommentPost, singleWriteVerdict, isWriteCapable, isSafeChainableSegment,
    getWkDecomposed, splitCommandLine, blankQuoted, rx, netToJs, ciIn,
  };
}));
