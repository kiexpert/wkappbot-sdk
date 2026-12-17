'use strict';
// tools/wkjs/guards/pre/emergency-edit.js -- the emergency-edit door, translated from PowerShell to JavaScript.
// Source of truth (translated, never interpreted):
//   tools/wkharness-claude-main/Invoke-WkEmergencyEditDoor.ps1      Invoke-WkEmergencyEditDoor (the grant), Add-WkEmergencyEditStamp (the stamp)
//   tools/wkharness-claude-main/Invoke-WkEmergencyEditEarly.ps1     payload tool-name table (nativeMap)
//   tools/wkharness-common-emergencyedit/Test-WkEmergencyEditAllow.ps1          tail window, leaf match, Add-WkEmergencyEditEntry
//   tools/wkharness-common-emergencyedit/Test-WkEmergencyEditPathIsHarness.ps1  containment: tools/ and .githooks/ only
//   tools/wkharness-write-target.ps1 + wkharness-write-target/Get-WkGitMoveTarget.ps1   Get-WkWriteTargets (the whole resolver)
// A grant is returned ONLY where the ps1 door would grant. Every other path returns "allow": a door that refuses is another gate.
// ROOT ONLY: a subagent call is never granted. In parity runs (ctx.parity) the case's state.allowList stands in for the list
// file, and nothing is ever written. FAIL DIRECTION: any throw allows.
const fs = require('fs');
const path = require('path');
const C = require('../../contract');

const { wkLap } = C;
const UNRESOLVED = '?:UNRESOLVED';
const NO_REDIRECT = '__NO_REDIRECT__';
const LIST_LEAF = 'wk-emergency-edit-allow.txt';
const TAIL = 9;
const NATIVE_TOOL = { run_shell_command: 'Bash', write_file: 'Write', replace: 'Edit', replace_file_content: 'Edit', edit_file: 'Edit', create_file: 'Write', read_file: 'Read', list_directory: 'Glob', grep_search: 'Grep' };
const PURE_READ_VERBS = ['cat', 'head', 'tail', 'less', 'more', 'type', 'get-content', 'read-host', 'write-host', 'write-output', 'write-error', 'grep', 'rg', 'findstr', 'select-string', 'ls', 'dir', 'find', 'get-childitem', 'echo', 'printf', 'git', 'gh', 'wkappbot'];
const RO_READ_PATTERNS = ['Get-Content', 'Get-ChildItem', 'ConvertFrom-Json', 'ConvertFrom-Csv', 'ConvertFrom-Xml', 'ConvertTo-Json', 'ConvertTo-Csv', 'Select-Object', 'Select-String', 'Where-Object', 'Sort-Object', 'Measure-Object', 'Group-Object', 'Foreach-Object', 'ForEach', 'ForEach-Object', 'Write-Host', 'Write-Output', 'Write-Error', 'Format-Table', 'Format-List', 'Format-Wide', 'Join-String', 'Split-Path', 'Resolve-Path', 'Test-Path', 'Compare-Object', 'Find-Object', 'Get-Member', 'Get-Type', 'Get-Help', 'Get-Date', 'Get-Unique', 'Out-Default', 'Out-String', 'Out-GridView', 'Tee-Object'];
const RO_WRITE_PATTERNS = ['Set-Content', 'Out-File', 'Add-Content', 'Export-Csv', 'Export-Clixml', 'New-Item', 'Remove-Item', 'Move-Item', 'Copy-Item', 'Rename-Item', 'Clear-Content', 'Set-ItemProperty'];
const GRANT_TEXT = '[emergency-edit] GRANTED -- this source is on the repair list, so every other harness gate is skipped for this call.\n'
  + '[emergency-edit] REPAIR IT, DO NOT REMOVE IT. Deleting the check, widening an exemption or adding an override env var is a violation, not a fix. If a block keeps firing unfairly, ask the owner.';

// ---- containment (Test-WkEmergencyEditPathIsHarness.ps1) -------------------------------------------------------------
function normPath(p) {
  wkLap('emergency-edit: normPath');
  let s = String(p == null ? '' : p).trim().replace(/^"+|"+$/g, '').replace(/^'+|'+$/g, '');
  if (!s.trim()) return '';
  s = s.replace(/\\/g, '/');
  // drive prefix: D:/a/x and /d/a/x are the same folder (Git Bash vs native spelling)
  if (/^[A-Za-z]:\//.test(s)) s = s.slice(2);
  else if (/^\/[A-Za-z]\//.test(s)) s = s.slice(2);
  if (/(^|\/)\.\.(\/|$)/.test(s)) return '';
  while (s.endsWith('/')) s = s.slice(0, -1);
  if (!s.trim()) return '';
  return s.toLowerCase();
}

function underBase(p, base) {
  wkLap('emergency-edit: underBase');
  const a = normPath(p);
  const b = normPath(base);
  if (!a || !b) return false;
  return a === b || a.startsWith(b + '/');
}

function isHarnessPath(p, toolsRoot) {
  wkLap('emergency-edit: isHarnessPath');
  const pn = normPath(p);
  const t = normPath(toolsRoot);
  if (!pn || !t) return false;
  if (underBase(pn, t)) return true;
  const parent = path.posix.dirname(t);
  if (parent === '.') return false;
  return underBase(pn, normPath(parent) + '/.githooks');
}

// ---- list entries and leaf match (Test-WkEmergencyEditAllow.ps1) -----------------------------------------------------
function leafOf(p) {
  wkLap('emergency-edit: leafOf');
  const n = String(p == null ? '' : p).replace(/\\/g, '/').replace(/\/+$/, '');
  const i = n.lastIndexOf('/');
  const leaf = i >= 0 ? n.slice(i + 1) : n;
  return leaf ? leaf.toLowerCase() : '';
}

function readEntries(lines, tail) {
  wkLap('emergency-edit: readEntries');
  const kept = [];
  for (const line of lines || []) {
    let t = String(line == null ? '' : line).trim();
    if (!t || t.startsWith('#')) continue;
    t = t.split('\t')[0].trim();
    if (!t) continue;
    kept.push(t);
  }
  if (!kept.length || tail < 1) return [];
  return kept.slice(Math.max(0, kept.length - tail));
}

function allowsByList(cmd, filePath, entries, targets) {
  wkLap('emergency-edit: allowsByList');
  const hay = (String(cmd || '') + ' ' + String(filePath || '')).toLowerCase().replace(/\\/g, '/');
  const candidates = entries.filter((e) => {
    const leaf = leafOf(e);
    return !!leaf && (hay.includes(leaf) || hay.includes("/" + leaf.replace(/\.[^.]+$/, "") + "/"));
  });
  if (!candidates.length) return false;
  const candLeaves = candidates.map(leafOf);
  for (const target of targets) {
    const t = String(target);
    if (!t || /UNRESOLVED/i.test(t)) return false;
    const tl = leafOf(t);
    if (!tl) return false;
    if (!candLeaves.includes(tl) && !candLeaves.some((c) => t.replace(/\\/g, "/").toLowerCase().includes("/" + c.replace(/\.[^.]+$/, "") + "/"))) return false;
  }
  return true;
}

// ---- the write-target resolver (wkharness-write-target.ps1, whole) ---------------------------------------------------
function fileStem(token) {
  wkLap('emergency-edit: fileStem');
  const lower = String(token).toLowerCase();
  const name = lower.slice(Math.max(lower.lastIndexOf('/'), lower.lastIndexOf('\\')) + 1);
  const dot = name.lastIndexOf('.');
  if (dot === 0) return '';
  return dot > 0 ? name.slice(0, dot) : name;
}

function escapeRe(s) {
  wkLap('emergency-edit: escapeRe');
  return s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

function splitTokens(cmd) {
  wkLap('emergency-edit: splitTokens');
  const out = [];
  let cur = '';
  let inS = false;
  let inD = false;
  for (let i = 0; i < cmd.length; i++) {
    const ch = cmd[i];
    if (ch === "'" && !inD) inS = !inS;
    else if (ch === '"' && !inS) inD = !inD;
    else if (!inS && !inD && (ch === ' ' || ch === '\t')) { if (cur.length) { out.push(cur); cur = ''; } }
    else cur += ch;
  }
  if (cur.length) out.push(cur);
  return out;
}

function paramValue(tokens, names) {
  wkLap('emergency-edit: paramValue');
  for (let i = 0; i < tokens.length; i++) {
    for (const n of names) {
      if (tokens[i].toLowerCase() === n.toLowerCase() && i + 1 < tokens.length) return tokens[i + 1];
      const m = tokens[i].match(new RegExp('^' + escapeRe(n) + '=(.+)$', 'i'));
      if (m) return m[1];
    }
  }
  return null;
}

function redirectTarget(cmd) {
  wkLap('emergency-edit: redirectTarget');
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
      let fInner = false;
      let fSingle = false;
      let sb = '';
      while (j < cmd.length) {
        const fc = cmd[j];
        if (fc === '"' && !fSingle) { fInner = !fInner; j++; continue; }
        if (fc === "'" && !fInner) { fSingle = !fSingle; j++; continue; }
        if (!fInner && !fSingle && (fc === ' ' || fc === '\t')) break;
        sb += fc;
        j++;
      }
      if (sb === '') return UNRESOLVED;
      const r = sb.replace(/[;)]+$/, '');
      if (r.toLowerCase() === '/dev/null' || /^&\d*$/.test(r)) return '';
      return r;
    }
    i++;
  }
  return NO_REDIRECT;
}

function teeSegmentTarget(cmd) {
  wkLap('emergency-edit: teeSegmentTarget');
  const segs = [];
  let seg = '';
  let inS = false;
  let inD = false;
  for (let i = 0; i < cmd.length; i++) {
    const ch = cmd[i];
    if (ch === "'" && !inD) inS = !inS;
    else if (ch === '"' && !inS) inD = !inD;
    else if (ch === '|' && !inS && !inD) { segs.push(seg.trim()); seg = ''; }
    else seg += ch;
  }
  if (seg.length > 0) segs.push(seg.trim());
  for (const s of segs) {
    const toks = splitTokens(s);
    if (!toks.length) continue;
    if (/^tee(-object)?$/i.test(toks[0])) {
      const p = paramValue(toks, ['-FilePath', '-Path']);
      if (p !== null) return [p];
      for (let i = 1; i < toks.length; i++) if (!toks[i].startsWith('-')) return [toks[i]];
      return [UNRESOLVED];
    }
  }
  return null;
}

function isReadOnlyPipeline(cmd) {
  wkLap('emergency-edit: isReadOnlyPipeline');
  if (!cmd || !cmd.trim()) return false;
  if (/Tee-Object.*-FilePath/i.test(cmd)) return false;
  if (/tee.*-FilePath/i.test(cmd)) return false;
  const low = cmd.toLowerCase();
  for (const p of RO_WRITE_PATTERNS) if (low.includes(p.toLowerCase())) return false;
  const segs = [];
  let cur = '';
  let inS = false;
  let inD = false;
  for (let i = 0; i < cmd.length; i++) {
    const ch = cmd[i];
    if (ch === "'" && !inD) inS = !inS;
    else if (ch === '"' && !inS) inD = !inD;
    else if (ch === '|' && !inS && !inD) { if (cur.length) { segs.push(cur.trim()); cur = ''; } }
    else cur += ch;
  }
  if (cur.length) segs.push(cur.trim());
  if (!segs.length) return false;
  for (const seg of segs) {
    if (seg === '') continue;
    const m = seg.match(/^\s*(\S+)/);
    const verb = m ? m[1] : seg;
    if (verb === '') continue;
    const vl = verb.toLowerCase();
    const found = RO_READ_PATTERNS.some((p) => vl.includes(p.toLowerCase()));
    if (!found) {
      if (/^(\|+|>&|>>|>|@|@\(|\$|\{|\(|if|else|then)/i.test(verb)) continue;
      return false;
    }
  }
  return true;
}

function gitMoveTarget(cmd) {
  wkLap('emergency-edit: gitMoveTarget');
  const c = String(cmd || '').trim();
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
      let tok = '';
      while (i < rest.length && rest[i] !== '"') { tok += rest[i]; i++; }
      if (i < rest.length) i++;
      tokens.push(tok);
    } else {
      let tok = '';
      while (i < rest.length && !/\s/.test(rest[i])) { tok += rest[i]; i++; }
      tokens.push(tok);
    }
  }
  const operands = [];
  let skip = false;
  for (const t of tokens) {
    if (t === '--') { skip = true; continue; }
    if (!skip && t.startsWith('-')) continue;
    operands.push(t);
  }
  if (operands.length >= 2) {
    const src = operands[0].replace(/\\/g, '/');
    if (/(^|\/)\.tmp\//i.test(src) && /-(proto|probe)/i.test(src)) return '';
    return operands[operands.length - 1];
  }
  return '';
}

function unresolvedIfBad(p) {
  wkLap('emergency-edit: unresolvedIfBad');
  if (p === '' || p.startsWith('$') || p.includes('$(')) return UNRESOLVED;
  return p;
}

function resolveShell(cmd) {
  wkLap('emergency-edit: resolveShell');
  if (!cmd || !String(cmd).trim()) return [];
  const tokens = splitTokens(String(cmd).trim());
  if (!tokens.length) return [];
  const verb = fileStem(tokens[0]);

  if (/^(pwsh|powershell)$/i.test(verb)) {
    const nested = paramValue(tokens, ['-Command', '-c', '/Command']);
    if (nested !== null) return resolveShell(nested);
    if (paramValue(tokens, ['-File', '-f', '/File']) !== null) return [UNRESOLVED];
    if (tokens.length > 1) return [UNRESOLVED];
    return [];
  }
  if (/^(bash|sh|zsh)$/i.test(verb)) {
    const nested = paramValue(tokens, ['-c']);
    if (nested !== null) return resolveShell(nested);
    if (tokens.length > 1) return [UNRESOLVED];
    return [];
  }
  if (verb === 'cmd') {
    const nested = paramValue(tokens, ['/c', '/k']);
    if (nested !== null) return resolveShell(nested);
  }

  if (verb === 'wkroot') {
    const sub = tokens.length >= 2 ? tokens[1].toLowerCase() : '';
    if ((sub === 'tell' || sub === 'send') && tokens.length >= 3) return ['.tmp/wkroot-inbox/' + tokens[2] + '.txt'];
    if (sub === 'launch') {
      const ri = tokens.indexOf('-resume');
      if (ri >= 0 && ri + 1 < tokens.length) return ['.tmp/wkroot-inbox/' + tokens[ri + 1] + '.txt'];
    }
    return [];
  }

  if (verb === 'wkappbot' && tokens.length >= 4) {
    if (tokens[1].toLowerCase() === 'file' && tokens[2].toLowerCase() === 'edit') {
      const pos = tokens.slice(3).filter((t) => !t.startsWith('-'));
      if (pos.length >= 3) return [pos[2]];
      if (pos.length >= 1) return [pos[pos.length - 1]];
      return [UNRESOLVED];
    }
    if (tokens[1].toLowerCase() === 'file' && tokens[2].toLowerCase() === 'write') {
      const pos = tokens.slice(3).filter((t) => !t.startsWith('-'));
      return pos.length ? [pos[0]] : [UNRESOLVED];
    }
  }

  if (verb === 'wkedit') {
    if (tokens.length < 2) return [UNRESOLVED];
    const paths = [];
    let k = 1;
    while (k < tokens.length) {
      if (tokens[k].startsWith('-')) k += 2;
      else { paths.push(tokens[k]); k++; }
    }
    return paths.length ? paths : [UNRESOLVED];
  }

  if (/^(set-content|add-content|out-file)$/i.test(verb)) {
    const p = paramValue(tokens, ['-Path', '-LiteralPath', '-FilePath']);
    if (p !== null) return [unresolvedIfBad(p)];
    for (let i = 1; i < tokens.length; i++) if (!tokens[i].startsWith('-')) return [unresolvedIfBad(tokens[i])];
    return [UNRESOLVED];
  }

  const rt = redirectTarget(cmd);
  if (rt === UNRESOLVED) return [UNRESOLVED];
  if (rt === '') return [];
  if (rt !== NO_REDIRECT) return [rt];

  const tee = teeSegmentTarget(cmd);
  if (tee !== null) return tee;
  if (/^tee(-object)?$/i.test(verb)) {
    const p = paramValue(tokens, ['-FilePath', '-Path']);
    if (p !== null) return [p];
    for (let i = 1; i < tokens.length; i++) if (!tokens[i].startsWith('-')) return [tokens[i]];
    return [UNRESOLVED];
  }

  if (verb === 'sed') {
    if (!tokens.some((t) => /^(-i|--in-place)/i.test(t))) return [];
    const cands = [];
    let i = 1;
    while (i < tokens.length) {
      const t = tokens[i];
      if (/^-i/i.test(t)) { i++; continue; }
      if (/^'[^']*'$/.test(t)) { i++; continue; }
      if (/^"[^"]*"$/.test(t)) { i++; continue; }
      if (t.startsWith('-')) { i += 2; continue; }
      cands.push(t);
      i++;
    }
    return cands.length ? [cands[cands.length - 1]] : [UNRESOLVED];
  }

  if (/^(cp|copy-item|mv|move-item)$/i.test(verb)) {
    const p = paramValue(tokens, ['-Destination', '-d']);
    if (p !== null) return [p];
    const pos = tokens.slice(1).filter((t) => !t.startsWith('-'));
    if (pos.length >= 2) return [pos[pos.length - 1]];
    return [UNRESOLVED];
  }

  if (/^(rm|del|erase|remove-item)$/i.test(verb)) {
    const p = paramValue(tokens, ['-Path', '-LiteralPath']);
    if (p !== null) return [p];
    const pos = tokens.slice(1).filter((t) => !t.startsWith('-'));
    return pos.length ? pos : [UNRESOLVED];
  }

  if (/^(mkdir|md)$/i.test(verb)) {
    if (tokens.length >= 2) {
      const pos = tokens.slice(1).filter((t) => !t.startsWith('-'));
      if (pos.length) return pos;
    }
    return [UNRESOLVED];
  }

  if (PURE_READ_VERBS.some((v) => v === verb)) {
    const mv = gitMoveTarget(cmd);
    return mv ? [mv] : [];
  }

  if (isReadOnlyPipeline(cmd)) return [];
  return [UNRESOLVED];
}

function writeTargets(toolName, cmd, filePath) {
  wkLap('emergency-edit: writeTargets');
  const tn = String(toolName || '');
  if (/^(Edit|Write|Update|MultiEdit|NotebookEdit|write_file|edit_file|create_file|replace|apply_patch|write_to_file|replace_file_content|multi_replace_file_content|WriteFile|EditFile|CreateFile)$/i.test(tn)) {
    return filePath !== '' ? [filePath] : [UNRESOLVED];
  }
  if (/^(Glob|Grep|Read)$/i.test(tn)) return [];
  if (/^(Bash|PowerShell|shell_command|shell)$/i.test(tn) || tn === '') return resolveShell(String(cmd || ''));
  return [UNRESOLVED];
}

// ---- the door (Invoke-WkEmergencyEditDoor) --------------------------------------------------------------------------
function listLines(ctx, root) {
  wkLap('emergency-edit: listLines');
  if (ctx.parity) {
    const st = ctx.caseState;
    return st && Array.isArray(st.allowList) ? st.allowList.map(String) : null;
  }
  const file = path.join(root, '.tmp', LIST_LEAF);
  try {
    if (!fs.statSync(file).isFile()) return null;
    return fs.readFileSync(file, 'utf8').split(/\r?\n/);
  } catch (e) {
    return null;
  }
}

// ---- the stamp half (Add-WkEmergencyEditStamp / Add-WkEmergencyEditEntry) ---------------------------------------------
function blockerSource(root, event, guardName, toolsRoot) {
  wkLap('emergency-edit: blockerSource');
  if (!guardName) return [];
  const regFile = path.join(root, 'tools', 'wkjs', 'registry.json');
  try {
    const reg = JSON.parse(fs.readFileSync(regFile, 'utf8'));
    const rows = (reg.events && reg.events[event]) || [];
    const row = rows.find((r) => r && r.name === guardName && r.path);
    if (!row) return [];
    const sources = [];
    const jsPath = path.resolve(path.dirname(regFile), row.path);
    sources.push(jsPath);
    if (Array.isArray(row.ps1Source)) {
      for (const ps1Path of row.ps1Source) {
        const fullPath = path.resolve(root, ps1Path);
        if (isHarnessPath(fullPath, toolsRoot)) {
          sources.push(fullPath);
        }
      }
    }
    return sources;
  } catch (e) {
    return [];
  }
}

// Notice text. The FULL body prints once per granted file per session; a repeat grant of that file in the same session prints one short line.
const NOTICE_FULL = (source) => '[emergency-edit] GRANTED: ' + source + ' is now editable. Only the newest few entries stay reachable, so repair it before the next grant pushes it out.\n'
  + '[emergency-edit] REPAIR IT, DO NOT REMOVE IT. Deleting the check, widening an exemption or adding an override env var is a violation, not a fix. If the same block keeps firing unjustly, that is a DEFECT: fix it here and commit. Do not ask, and do not route around it.';
const NOTICE_SHORT = (source) => '[emergency-edit] GRANTED again: ' + source + ' (rules unchanged: repair it, never remove or widen the check)';

function noticedFileFor(root, sid) {
  wkLap('emergency-edit: noticedFileFor');
  const safe = String(sid == null ? '' : sid).replace(/[^A-Za-z0-9._-]/g, '_').slice(0, 120);
  return safe ? path.join(root, '.tmp', 'emergency-edit-noticed-' + safe + '.txt') : '';
}

// The ALLOWED-call text: the full GRANT_TEXT once per granted file per session, then a pointer line under 160 bytes.
// Same state file and key as the GRANTED-again notice, so one file is "seen" once whichever text printed first.
const POINTER_TEXT = (source) => '[emergency-edit] GRANTED, repeat: ' + source + ' (full rules shown earlier this session)';

// Returns null when there is no session key, true when the file was already noticed, false after recording it now.
// A read error other than ENOENT throws, so every caller decides its own fail-open text.
function noticeSeen(root, sid, source, record) {
  wkLap('emergency-edit: noticeSeen');
  const file = noticedFileFor(root, sid);
  if (!file) return null;
  const want = String(source).trim().toLowerCase();
  let seen = [];
  try {
    seen = fs.readFileSync(file, 'utf8').split(/\r?\n/).map((l) => l.trim().toLowerCase());
  } catch (e) {
    if (e.code !== 'ENOENT') throw e;
  }
  if (seen.includes(want)) return true;
  if (record) {
    fs.mkdirSync(path.dirname(file), { recursive: true });
    fs.appendFileSync(file, String(source).trim() + '\n');
  }
  return false;
}

function grantNotice(root, sid, source) {
  wkLap('emergency-edit: grantNotice');
  try {
    const seen = noticeSeen(root, sid, source, true);
    if (seen === null) return NOTICE_FULL(source);
    return seen ? NOTICE_SHORT(source) : NOTICE_FULL(source);
  } catch (e) {
    return NOTICE_FULL(source); // fail open: the full body, as before this change
  }
}

// One allowed call over its harness targets: each file prints the full GRANT_TEXT on its first grant this session, a pointer after.
function allowedNotice(root, sid, targets, record) {
  wkLap('emergency-edit: allowedNotice');
  let full = false;
  const pointers = [];
  for (const t of targets) {
    try {
      const seen = noticeSeen(root, sid, t, record);
      if (seen) pointers.push(POINTER_TEXT(t));
      else full = true; // null (no session key) or first sighting: the full text, fail open
    } catch (e) {
      full = true;
    }
  }
  return [full ? GRANT_TEXT : ''].concat(pointers).filter(Boolean).join('\n');
}

function appendGrant(root, list, source, note, sid) {
  wkLap('emergency-edit: appendGrant');
  fs.mkdirSync(path.dirname(list), { recursive: true });
  const want = String(source).toLowerCase();
  let wasListed = false;
  const kept = [];
  let existing = null;
  try { existing = fs.readFileSync(list, 'utf8'); } catch (e) { existing = null; }
  if (existing !== null) {
    const lines = existing.split(/\r?\n/);
    if (lines.length && lines[lines.length - 1] === '') lines.pop();
    for (const line of lines) {
      const e = line.trim();
      const p = e && !e.startsWith('#') ? e.split('\t')[0].trim() : '';
      if (p && p.toLowerCase() === want) { wasListed = true; continue; }
      kept.push(line);
    }
    if (wasListed) fs.writeFileSync(list, kept.map((l) => l + '\n').join(''));
  }
  // (owner 2026-11-09: the door opens on a user install too -- the old .wk-user-install silence here is removed)
  const stamp = new Date().toISOString();
  fs.appendFileSync(list, (note ? `${source}\t${stamp}\t${note}` : `${source}\t${stamp}`) + '\n');
  // Returned, not written: contract.js prints an onDeny note AFTER the refusal, so the reason leads as in the ps1 hub.
  return grantNotice(root, sid, source);
}

function stampFromDenial(ctx, denial) {
  wkLap('emergency-edit: stampFromDenial');
  const root = fs.existsSync(path.join(__dirname, '..', '..', 'registry.json')) ? path.resolve(__dirname, '..', '..', '..', '..') : C.findRepoRoot(ctx.cwd);  // the harness holding this guard (owner 2026-11-09: wherever it is installed), not the cwd repo
  if (!root) return '';
  const toolsRoot = path.join(root, 'tools');
  const list = path.join(root, '.tmp', LIST_LEAF);
  const blockers = blockerSource(root, ctx.event, denial && denial.guard, toolsRoot);
  if (blockers.length) {
    const notes = [];
    for (const blocker of blockers.slice(1, TAIL).concat(blockers.slice(0, 1))) {  // ps1 origins first, the js guard last (newest), never past TAIL so no grant pushes another out
      notes.push(appendGrant(root, list, blocker, 'blocker', ctx.sid));
    }
    return notes.filter(Boolean).join('\n');
  }
  const toolName = NATIVE_TOOL[ctx.toolName] || ctx.toolName;
  const notes = [];
  for (const t of writeTargets(toolName, ctx.command, ctx.filePath)) {
    if (!t || /UNRESOLVED/i.test(t)) continue;
    if (!isHarnessPath(t, toolsRoot)) continue;
    notes.push(appendGrant(root, list, t, 'blocked', ctx.sid));
  }
  return notes.filter(Boolean).join('\n');
}

const guard = {
  name: 'emergency-edit',
  event: 'pre',
  tag: 'emergency-edit',
  order: 0,
  check(ctx) {
    wkLap('emergency-edit: check');
    try {
      if (ctx.isSubagent) return { verdict: "allow", text: '' };
      const root = fs.existsSync(path.join(__dirname, '..', '..', 'registry.json')) ? path.resolve(__dirname, '..', '..', '..', '..') : C.findRepoRoot(ctx.cwd);  // same harness root as stampFromDenial
      if (!root) return { verdict: "allow", text: '' };
      const lines = listLines(ctx, root);
      if (lines === null) return { verdict: "allow", text: '' };
      const entries = readEntries(lines, TAIL);
      if (!entries.length) return { verdict: "allow", text: '' };
      const toolsRoot = path.join(root, 'tools');
      const toolName = NATIVE_TOOL[ctx.toolName] || ctx.toolName;
      const targets = writeTargets(toolName, ctx.command, ctx.filePath);
      if (!targets.length) return { verdict: "allow", text: '' };
      if (!targets.every((t) => isHarnessPath(t, toolsRoot))) return { verdict: "allow", text: '' };
      if (!allowsByList(ctx.command, ctx.filePath, entries, targets)) return { verdict: "allow", text: '' };
      // Parity runs never touch the notice file: they keep the full text, as the ps1 parity cases expect.
      return { verdict: "grant", text: ctx.parity ? GRANT_TEXT : allowedNotice(root, ctx.sid, targets, true) };
    } catch (e) {
      return { verdict: "allow", text: '' };
    }
  },
  onDeny(ctx, denial) {
    wkLap('emergency-edit: onDeny');
    if (ctx.parity) return '';
    try { return stampFromDenial(ctx, denial) || ''; } catch (e) { return ''; /* fail open: a stamp failure never refuses */ }
  },
};

// Exposed for the selftest only (a temp root can be passed; the hub never calls these).
guard._internal = { appendGrant, allowsByList, readEntries, GRANT_TEXT, allowedNotice, POINTER_TEXT, listLines, isHarnessPath, TAIL };

module.exports = guard;
