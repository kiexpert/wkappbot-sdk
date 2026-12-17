'use strict';
// wkappbot skill read harness-stop-guard  # Usage: the stop lint this guard applies to a send_message report
// wkappbot skill read proto-to-live-wiring  # Impl: one module plus a registry row
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: send-message-lint.selftest.js, RED with a pass-through stub
// tools/wkjs/guards/pre/send-message-lint.js -- a report a ROOT sends to its parent (the spokesman) through
// mcp__claude-code-remote__send_message is linted like a final reply (owner 2026-11-18: "the lint is only judged on the final Stop reply;
// a report sent by send_message was never linted, so the report carried no Reflex-reinforce paragraph and no evidence lines").
// ONE ROAD in the refusal: write the report to .tmp/draft.md, run wk-stop-lint.ps1 on it until it prints LINT CLEAN, send that draft unchanged.
// WHO: a ROOT seat (not a sector, not a customer install) whose send_message targets "@parent", or a session id its own launch brief names
// (the first owner rows of its transcript). A spokesman seat sending an order to a root names an id its own first message never holds, so
// it is untouched. FAIL DIRECTION: any missing file, parse trouble or throw allows (the contract rule for guards).
const fs = require('fs');
const path = require('path');
const { wkLap } = require('../../contract');
const { isUserInstall } = require('./userinstall');

const TOOL = 'mcp__claude-code-remote__send_message';
const RE_LINT_CMD = /wk-stop-lint\.ps1/i;
const RE_DRAFT = /-DraftFile\s+("[^"]+"|\S+)/;
const RE_LINT_CLEAN = /LINT CLEAN/i;

const str = (x) => (x == null ? '' : String(x));
const norm = (t) => str(t).replace(/\s+/g, ' ').trim();
const toArray = (x) => (x == null ? [] : Array.isArray(x) ? x : [x]);
const tryParse = (line) => { try { const v = JSON.parse(line); return v && typeof v === 'object' ? v : null; } catch (_) { return null; } };

function textOf(content) {
  wkLap('send-message-lint: textOf');
  if (typeof content === 'string') return content;
  const parts = [];
  for (const b of toArray(content)) {
    if (b == null) continue;
    if (b.type === 'text') parts.push(str(b.text));
    else if (b.type === 'tool_result') parts.push(textOf(b.content));
  }
  return parts.join(' ');
}

function notLinted(root, sid) {
  wkLap('send-message-lint: notLinted');
  return '[send-message-lint] a report to the spokesman is linted like a final reply: it must end with a Reflex-reinforce: paragraph and its evidence line. ONE ROAD: write the report to .tmp/draft.md, run pwsh -NoProfile -File ' + str(root) + '/tools/wkharness-claude-stop/wk-stop-lint.ps1 -DraftFile .tmp/draft.md -SessionId ' + str(sid) + ' until it prints LINT CLEAN, then send that draft unchanged with send_message. -> wkappbot skill read harness-stop-guard';
}

function differs() {
  wkLap('send-message-lint: differs');
  return '[send-message-lint] the message differs from the linted draft (.tmp/draft.md). Send the linted text exactly, without splitting or rewording; edit the draft and lint again if you must change it. -> wkappbot skill read harness-stop-guard';
}

// ids the launch brief names: session ids in the first user rows of the transcript (the order that launched this seat).
function launchBriefIds(transcriptPath) {
  wkLap('send-message-lint: launchBriefIds');
  const ids = new Set();
  const fd = fs.openSync(transcriptPath, 'r');
  let head = '';
  try { const buf = Buffer.alloc(262144); const n = fs.readSync(fd, buf, 0, buf.length, 0); head = buf.subarray(0, n).toString('utf8'); } finally { fs.closeSync(fd); }
  let seen = 0;
  for (const line of head.split(/\r?\n/)) {
    if (!line || !/"type"\s*:\s*"user"/.test(line)) continue;
    const r = tryParse(line);
    if (!r) continue;
    const t = textOf(r.message && r.message.content);
    for (const m of t.matchAll(/session_[0-9A-Za-z]{10,}/g)) ids.add(m[0]);
    if (++seen >= 6) break;
  }
  return ids;
}

// Newest lint RUN (an assistant Bash tool_use naming wk-stop-lint.ps1) and whether its tool_result printed LINT CLEAN.
function newestLint(transcriptPath, base) {
  wkLap('send-message-lint: newestLint');
  const lines = fs.readFileSync(transcriptPath, 'utf8').replace(/^﻿/, '').split(/\r\n|\r|\n/);
  let use = null; let useAt = -1;
  for (let i = lines.length - 1; i >= 0 && !use; i--) {
    const line = lines[i];
    if (!line || !/wk-stop-lint\.ps1/i.test(line) || !/"type"\s*:\s*"assistant"/.test(line)) continue;
    const r = tryParse(line);
    if (!r) continue;
    for (const b of toArray(r.message && r.message.content)) {
      if (b && b.type === 'tool_use' && b.name === 'Bash' && RE_LINT_CMD.test(str(b.input && b.input.command))) { use = b; useAt = i; }
    }
  }
  if (!use) return null;
  let clean = false;
  for (let i = useAt + 1; i < lines.length; i++) {
    const line = lines[i];
    if (!line || !/"type"\s*:\s*"user"/.test(line) || !line.includes(use.id)) continue;
    const r = tryParse(line);
    if (!r) continue;
    for (const b of toArray(r.message && r.message.content)) {
      if (b && b.type === 'tool_result' && b.tool_use_id === use.id && RE_LINT_CLEAN.test(textOf(b.content))) clean = true;
    }
  }
  const m = RE_DRAFT.exec(str(use.input && use.input.command));
  // no -DraftFile on the run: prefer the Markdown draft when it exists, else the plain-text draft
  const fallback = fs.existsSync(path.join(base, '.tmp', 'draft.md')) ? '.tmp/draft.md' : '.tmp/draft.txt';
  return { clean, draftRel: m ? m[1].replace(/^"+|"+$/g, '') : fallback };
}

function refusalFor(ctx) {
  wkLap('send-message-lint: refusalFor');
  const input = ctx.input || {};
  const tp = str(input.transcript_path);
  if (!tp || !fs.existsSync(tp)) return '';
  const target = str(ctx.toolInput && ctx.toolInput.session_id);
  const toParent = target === '@parent' || (target !== '' && launchBriefIds(tp).has(target));
  if (!toParent) return '';
  const base = str(ctx.repoRoot || ctx.cwd);
  const lint = newestLint(tp, base);
  if (!lint || !lint.clean) return notLinted(base, ctx.sid);
  const draftPath = path.isAbsolute(lint.draftRel) ? lint.draftRel : path.join(base, lint.draftRel);
  if (!fs.existsSync(draftPath)) return '';
  if (norm(fs.readFileSync(draftPath, 'utf8')) !== norm(ctx.toolInput && ctx.toolInput.message)) return differs();
  return '';
}

module.exports = {
  name: 'send-message-lint',
  event: 'pre',
  tag: 'send-message-lint',
  order: 28.7,
  check(ctx) {
    wkLap('send-message-lint: check');
    try {
      if (!ctx || ctx.toolName !== TOOL) return { verdict: 'allow' };
      if (ctx.isSubagent || isUserInstall(ctx)) return { verdict: 'allow' };
      const text = refusalFor(ctx);
      return text ? { verdict: 'deny', text } : { verdict: 'allow' };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
  refusalFor,
};
