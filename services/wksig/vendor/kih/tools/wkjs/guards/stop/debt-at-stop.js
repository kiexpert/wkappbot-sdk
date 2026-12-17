// wkappbot skill read harness-stop-guard  # Usage: the Stop gates this file ports, and their order
// wkappbot skill read proto-to-live-wiring  # Impl: module plus one seam; ROOT wires canonical
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: selftest and ps1-vs-js parity run from canonical
// debt-at-stop.js -- JS port of the Stop-time debt check (shadow, phase 2).
// Ported from:
//   tools/wkharness-claude-stop/Get-WkStopDebtVerdict.ps1   (debtVerdict, check)
//   tools/wkharness-common-forcedlike/Get-WkNamedSkillDebtNote.ps1   (namedSkillDebtNote)
// Arm 1 (forced like) is live. Arm 2 (reflex pulse) and arm 3 (intent lock) are stubs.
// Breaker files use the prefix wkjs-stopdebt- so this shadow never touches the ps1
// breaker state (wkstop-debtbreaker-*).
// Matching is case-insensitive to match PowerShell -match and -replace semantics.
// Fail open on every error. ASCII only.
let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const fs = require('fs');
const os = require('os');
const path = require('path');
const { spawnSync } = require('child_process');

const TAIL_BYTES_DEFAULT = 600000;
const BREAKER_WINDOW_MIN = 20;
const BREAKER_MAX = 4;
// seat 1124 (owner 2026-11-24): a refusal whose own remedy is a dispatch or a search re-checks itself; it never mints a skill debt.
const OWN_REMEDY_TAG = /\[(?:busy-fleet-guard|intent-lock|named-skill-debt)\]/;
// wkhippo --rows stores the same refusal as "busy-fleet-guard: Bash ...", without brackets (seat 1126: the hippo path, which runs first, minted the debt live).
const OWN_REMEDY_ROW = /^\s*(?:busy-fleet-guard|intent-lock|named-skill-debt):/;

function readTail(transcriptPath, tailBytes) {
  wkLap('readTail');
  const fd = fs.openSync(transcriptPath, 'r');
  try {
    const size = fs.fstatSync(fd).size;
    const n = Math.min(tailBytes, size);
    const buf = Buffer.alloc(n);
    let got = 0;
    while (got < n) {
      const r = fs.readSync(fd, buf, got, n - got, size - n + got);
      if (r <= 0) break;
      got += r;
    }
    return buf.subarray(0, got).toString('utf8');
  } finally {
    fs.closeSync(fd);
  }
}

// wkhippo rows first (owner 2026-11-12). mode 'blocked' = refusals only, 'all' = adds reflex (skill read) and
// reflex-edit (skill edit --like) rows. Returns the stdout text, or null when the call errors, times out or is absent.
function hippoRows(sid, mode, ctx) {
  wkLap('hippoRows');
  try {
    if (ctx && typeof ctx.hippoRows === 'function') return ctx.hippoRows(sid, mode);
    if (!sid) return null;
    const args = ['reflex', sid, '--rows', '--show-all']; // seat 1209: collapsed rows hid the like row and re-minted a paid debt
    if (mode === 'blocked') args.push('--i-really-want-to-waste-tokens-via-blocked-log-noise');
    const r = spawnSync('wkhippo', args, { encoding: 'utf8', timeout: 3000, windowsHide: true });
    if (r.error || r.status !== 0 || !r.stdout) return null;
    return r.stdout;
  } catch (_) {
    return null;
  }
}

function parseHippo(text) {
  wkLap('parseHippo');
  return String(text || '').split('\n').filter((l) => l.indexOf('|') >= 0).map((l) => {
    const f = l.split('|');
    return { ts: f[0], sid: f[1] || '', kind: f[2] || '', detail: f.slice(5).join('|') };
  });
}

function namedDebtText(named) {
  wkLap('namedDebtText');
  return '[named-skill-debt] the refusal above named wkappbot skill read ' + named + '. Open it and like one sentence of it before any other call: wkappbot skill read ' + named + ' , then wkappbot skill edit ' + named + ' --like with a verbatim fragment and --why with six new words. A refusal is never answered with only a retry.';
}

// Returns null when hippo gives no usable answer (the caller falls back to the raw tail), else the debt note ('' = settled).
function hippoDebtNote(sid, ctx) {
  wkLap('hippoDebtNote');
  const blocked = hippoRows(sid, 'blocked', ctx);
  if (!blocked) return null;
  const rows = parseHippo(blocked);
  let named = '';
  let refTs = '';
  let refDetail = '';
  for (let i = rows.length - 1; i >= 0; i--) {
    // C3 (owner 2026-11-22): a sector's refusal (sid tagged '/sector') is never ROOT's named-skill debt.
    if (rows[i].kind !== 'blocked-call' || /\/sector/.test(rows[i].sid)) continue;
    // A [harness:warn] segment is advice, not a refusal: strip it as the raw-tail path does (spokesman 1114 2026-11-14: an intent-lock warn minted a debt on every call).
    const det = String(rows[i].detail || '').replace(/\[harness:warn\][^\n]*?(?:\\n|\n|$)/gi, '');
    if (OWN_REMEDY_TAG.test(det) || OWN_REMEDY_ROW.test(det)) continue;
    const m = /-> wkappbot skill read ([a-z0-9][a-z0-9-]*)/.exec(det);
    if (m) { named = m[1]; refTs = rows[i].ts; refDetail = det; break; }
  }
  // No refusal that names a skill: hippo cannot judge, so the raw tail decides.
  if (!named) return null;
  const all = hippoRows(sid, 'all', ctx);
  if (!all) return null;
  const allRows = parseHippo(all);
  const esc = named.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  // Real rows: a read is kind 'reflex' with detail 'skill read ID'; a paid like is kind 'reflex-edit' with detail 'skill edit ID why=... like=...'.
  const readRe = new RegExp('^skill read ' + esc + '(\\s|$)', 'i');
  const likeRe = new RegExp('^skill edit ' + esc + '(\\s|$).*\\blike=', 'i'); // kih 1204: a --desc-only edit row carries no like= and pays nothing
  let read = false;
  let liked = false;
  for (const r of allRows) {
    if (/\/sector/.test(r.sid)) continue;
    if (r.ts > refTs && r.kind === 'reflex' && readRe.test(r.detail)) read = true;
    if (r.kind === 'reflex-edit' && likeRe.test(r.detail)) liked = true;
  }
  if (read && liked) return '';
  if (/reflex-pulse-gate/i.test(refDetail)) {
    const pulseLikeRe = /^skill edit [a-z0-9-]*reflection(\s|$).*\blike=/i;
    for (const r of allRows) {
      if (r.ts > refTs && r.kind === 'reflex-edit' && pulseLikeRe.test(r.detail)) return '';
    }
  }
  return namedDebtText(named);
}

function namedSkillDebtNote(transcriptPath, tailBytes = TAIL_BYTES_DEFAULT, ctx) {
  wkLap('namedSkillDebtNote');
  try {
    if (process.env.WK_NAMED_SKILL_DEBT === '0') return '';
    const input0 = (ctx && ctx.input) || {};
    const hn = hippoDebtNote(String((ctx && ctx.sid) || input0.session_id || ''), ctx);
    if (hn !== null) return hn;
    if (!transcriptPath || !fs.existsSync(transcriptPath)) return '';
    const lines = readTail(transcriptPath, tailBytes).split('\n');
    let named = '';
    let idx = -1;
    for (let i = lines.length - 1; i >= 0; i--) {
      // An assistant row is the model's own text, never a refusal (ps1 twin, 2026-11-06).
      if (/"type"\s*:\s*"assistant"/i.test(lines[i])) continue;
      // A [harness:warn] segment is advice, not a refusal: strip it before reading the pointer.
      const lr = lines[i].replace(/\[harness:warn\][^\n]*?(?:\\n|$)/gi, '');
      // Only a real PreToolUse refusal (a tool_result whose content STARTS with the hook prefix) mints a debt, case-sensitive;
      // Stop feedback rows and a Write/Read echo of a file holding that text named 'ID' or a fixture skill (owner 2026-11-12).
      if (/(?:^|"(?:content|text)"\s*:\s*")PreToolUse:[A-Za-z_]+ hook error/.test(lr)) {
        if (OWN_REMEDY_TAG.test(lr)) continue;
        const m = /-> wkappbot skill read ([a-z0-9][a-z0-9-]*)/.exec(lr);
        if (m) { named = m[1]; idx = i; break; }
      }
      // token-waste arm (owner 2026-11-19): a PostToolUse row carrying the [token-waste] tag mints the same named-skill debt; other PostToolUse advice stays advice.
      const tw = /(?:^|"(?:content|text)"\s*:\s*")PostToolUse:[A-Za-z_]+ hook[^\n]*?\[token-waste\][^\n]*?-> wkappbot skill read ([a-z0-9][a-z0-9-]*)/.exec(lr);
      if (tw) { named = tw[1]; idx = i; break; }
    }
    if (!named) return '';
    const esc = named.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    const readRe = new RegExp('skill read ' + esc + '(\\s|"|\\\\|$)', 'i');
    const likeRe = new RegExp('skill edit ' + esc + '\\s+(?:--like|--find|--replace|--add-step)\\b', 'i');
    let read = false;
    let liked = false;
    for (let j = 0; j < lines.length; j++) {
      const l = lines[j];
      if (j > idx && readRe.test(l)) read = true;
      if (likeRe.test(l)) liked = true;
    }
    if (read && liked) return '';
    // A paid reflex-pulse settles the debt its own refusal pointer minted (owner RULE ONE 2026-10-23).
    if (/reflex-pulse-gate/i.test(lines[idx]) && idx < lines.length - 1) {
      const pulseLikeRe = /skill edit [a-z0-9-]*reflection\s+--like/i;
      for (let k = idx + 1; k < lines.length; k++) {
        if (pulseLikeRe.test(lines[k])) return '';
      }
    }
    return '[named-skill-debt] the refusal above named wkappbot skill read ' + named + '. Open it and like one sentence of it before any other call: wkappbot skill read ' + named + ' , then wkappbot skill edit ' + named + ' --like with a verbatim fragment and --why with six new words. A refusal is never answered with only a retry.';
  } catch (_) {
    return '';
  }
}

function armForcedLike(ctx) {
  wkLap('armForcedLike');
  const input = (ctx && ctx.input) || {};
  let note = namedSkillDebtNote(input.transcript_path, undefined, ctx).trim();
  if (note.length > 260) note = note.substring(0, 260);
  return note.length > 0 ? 'forced like unpaid: ' + note : '';
}

function armPulse(ctx) {
  wkLap('armPulse');
  // Get-WkStopDebtVerdict.ps1 lines 29-37: the read-only wkappbot shim can never pay a pulse, so the arm skips there.
  try {
    if (wkappbotIsShim()) return '';
    const rp = require('./reflex-pulse.js');
    const input = (ctx && ctx.input) || {};
    const r = rp.reflexPulseGate(input.transcript_path, 'claude');
    if (r && r.block) {
      let why = String(r.reason || '');
      if (why.length > 300) why = why.substring(0, 300);
      return 'pulse owed: ' + why;
    }
  } catch (_) {}
  return '';
}

function wkappbotIsShim() {
  wkLap('wkappbotIsShim');
  try {
    for (const d of String(process.env.PATH || '').split(path.delimiter)) {
      if (!d) continue;
      const p = path.join(d, 'wkappbot');
      let st;
      try { st = fs.lstatSync(p); } catch (_) { continue; }
      if (st.isSymbolicLink()) return /wkappbot-shim\.py$/i.test(fs.readlinkSync(p));
      return false;
    }
  } catch (_) {}
  return false;
}

function armIntentLock(ctx) {
  wkLap('armIntentLock');
  // Get-WkStopDebtVerdict.ps1 lines 42-49: the stop is judged as a work call by the same intent lock (Claude only).
  try {
    const input = (ctx && ctx.input) || {};
    const sid = String((ctx && ctx.sid) || input.session_id || '');
    if (!sid) return '';
    const il = require('./intent-lock.js');
    let r = String(il.intentLockReason({ toolName: 'Bash', command: 'stop', jsonlPath: input.transcript_path, sessionId: sid, skillRoots: [] }) || '').trim();
    if (!r) return '';
    if (r.length > 900) r = r.substring(0, 900);
    return 'intent lock unreleased: ' + r;
  } catch (_) {}
  return '';
}

const ARMS = [armForcedLike, armPulse, armIntentLock];

function breakerPath(opts, sid) {
  wkLap('breakerPath');
  if (!sid) return '';
  const dir = opts.breakerDir || os.tmpdir();
  const prefix = opts.breakerPrefix || 'wkjs-stopdebt-';
  return path.join(dir, prefix + sid + '.json');
}

function removeQuiet(bf) {
  wkLap('removeQuiet');
  try { if (bf && fs.existsSync(bf)) fs.unlinkSync(bf); } catch (_) {}
}

function readBreaker(bf, now) {
  wkLap('readBreaker');
  // Returns the live breaker state {count, first} when inside the window, else null.
  try {
    if (!bf || !fs.existsSync(bf)) return null;
    const b = JSON.parse(fs.readFileSync(bf, 'utf8'));
    const f = new Date(String(b.firstUtc));
    const c = Number(b.count);
    if (isNaN(f.getTime()) || !Number.isFinite(c)) return null;
    if ((now.getTime() - f.getTime()) / 60000 <= BREAKER_WINDOW_MIN) return { count: c + 1, first: f };
  } catch (_) {}
  return null;
}

function writeBreaker(bf, count, first) {
  wkLap('writeBreaker');
  try {
    if (bf) fs.writeFileSync(bf, JSON.stringify({ count: count, firstUtc: first.toISOString() }), 'utf8');
  } catch (_) {}
}

function debtVerdict(ctx, opts) {
  wkLap('debtVerdict');
  try {
    opts = opts || {};
    if (process.env.WK_STOP_DEBT_GATE === '0') return { block: false, reason: '' };
    const input = (ctx && ctx.input) || {};
    const tp = input.transcript_path;
    if (!tp || !fs.existsSync(tp)) return { block: false, reason: '' };
    const parts = [];
    for (const arm of ARMS) {
      const part = arm(ctx);
      if (part) parts.push(part);
    }
    const sid = String((ctx && ctx.sid) || input.session_id || '');
    const bf = breakerPath(opts, sid);
    if (parts.length === 0) {
      removeQuiet(bf);
      return { block: false, reason: '' };
    }
    const now = opts.now instanceof Date ? opts.now : new Date();
    const live = readBreaker(bf, now);
    const count = live ? live.count : 1;
    const first = live ? live.first : now;
    if (count >= BREAKER_MAX) {
      removeQuiet(bf);
      return { block: false, reason: '' };
    }
    writeBreaker(bf, count, first);
    return {
      block: true,
      reason: '[debt-at-stop] ' + parts.join(' | ') + ' PAY EACH DEBT, then stop again (block ' + count + ' of 3): for the intent lock run its RETRY LINE with the placeholders filled; for a like run wkappbot skill edit <your-model-reflection> --like "<verbatim step fragment>" --why "<six or more new words>" -> wkappbot skill read delegation-completion-reflex-like-spec'
    };
  } catch (_) {
    return { block: false, reason: '' };
  }
}

// A user install is marked by .wk-user-install at the harness root (the folder that holds tools/).
function isUserInstall(ctx) {
  wkLap('isUserInstall');
  try {
    const root = (ctx && ctx.harnessRoot) || path.resolve(__dirname, '..', '..', '..', '..');
    return fs.existsSync(path.join(root, '.wk-user-install'));
  } catch (_) {
    return false;
  }
}

function check(ctx) {
  wkLap('check');
  try {
    const input = (ctx && ctx.input) || {};
    if (input.hook_event_name === 'SubagentStop' || input.agent_id) return null;
    // fleet stop gates do not bind a user install (spokesman 2026-11-06); the lite harness owns the user-facing rules.
    if (isUserInstall(ctx)) return null;
    const v = debtVerdict(ctx, (ctx && ctx.debtOpts) || {});
    return v.block ? { deny: v.reason } : null;
  } catch (_) {
    return null;
  }
}

module.exports = { name: 'debt-at-stop', event: 'stop', tag: 'debt-at-stop', order: 90, check, debtVerdict, namedSkillDebtNote, ARMS };
