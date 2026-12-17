'use strict';
// tools/wkjs/guards/stop/classifier-denial.js -- the Stop-event guard for the classifier-denial learner. The JavaScript
// twin of tools/wk-allows-learn-prompt.sh (the stop arm of .claude/hooks/wkharness-run.sh). On a Stop payload it counts
// the classifier denials in this turn's transcript; only when that count grew since the last run it learns the denied
// calls and their owner approvals, merges the rules into the learned file and into permissions.allow of the settings
// file. A newly allowed rule denies the stop so the work is redone under the new rule; otherwise it allows. Fail-open:
// any error allows. Logic lives in ./classifier-denial/learn.js.
const fs = require('fs');
const os = require('os');
const path = require('path');
const C = require('../../contract');
const { wkLap } = C;
const L = require('./classifier-denial/learn');

const ALLOW = { verdict: 'allow', text: '', allowed: [], learned: [] };

function countPath(repoRoot, sid) {
  wkLap('classifier-denial: countPath');
  return path.join(repoRoot, '.tmp', 'allows-learn', sid + '.count');
}

// The last count seen for this session: '' is 0, a non-number makes the sh return early (null here).
function lastCount(file) {
  wkLap('classifier-denial: lastCount');
  const raw = L.readOptional(file);
  if (raw === null) return 0;
  const t = raw.trim();
  if (t === '') return 0;
  return /^\d+$/.test(t) ? Number(t) : null;
}

function settingsFile(ctx) {
  wkLap('classifier-denial: settingsFile');
  const cs = ctx.caseState || {};
  return cs.settingsPath || process.env.WK_ALLOWS_SETTINGS || path.join(os.homedir(), '.claude', 'settings.json');
}

function learnedFile(ctx) {
  wkLap('classifier-denial: learnedFile');
  const cs = ctx.caseState || {};
  return cs.learnedPath || process.env.WK_ALLOWS_LEARNED || path.join(ctx.toolsRoot, 'wkharness-claude-allows-learned.txt');
}

function decide(ctx) {
  wkLap('classifier-denial: decide');
  const tp = String((ctx.input && ctx.input.transcript_path) || '');
  if (!tp || !fs.existsSync(tp) || !fs.statSync(tp).isFile()) return ALLOW;
  const text = fs.readFileSync(tp, 'utf8');
  const n = L.countDenialLines(text);
  if (n <= 0) return ALLOW;
  const sid = path.basename(tp, '.jsonl');
  const st = countPath(ctx.repoRoot, sid);
  const old = lastCount(st);
  if (old === null || !(n > old)) return ALLOW;
  fs.mkdirSync(path.dirname(st), { recursive: true });
  fs.writeFileSync(st, n + '\n');
  const learned = L.mergeLearned(L.harvestRules(text, L.loadRequests(L.permissionRequestLog())), learnedFile(ctx), { dryRun: ctx.counted === false }); const allowed = L.applyLearned(settingsFile(ctx), learnedFile(ctx), { dryRun: ctx.counted === false });
  if (!allowed.length) return { verdict: 'allow', text: '', allowed, learned };
  return { verdict: 'deny', text: '[classifier-denial] AUTO-ALLOWED: ' + allowed.join('; '), allowed, learned };
}

// A user install is marked by .wk-user-install at the harness root (the folder that holds tools/). There the settings
// file is the user's own config, which the installer preserves, so the learner never widens it (ROOT F 2026-11-06, the
// js flip): the guard allows and writes nothing, as skill-ref and debt-at-stop stand down on the same marker.
function isUserInstall(ctx) {
  wkLap('classifier-denial: isUserInstall');
  try {
    const root = (ctx && ctx.harnessRoot) || path.resolve(__dirname, '..', '..', '..', '..');
    return fs.existsSync(path.join(root, '.wk-user-install'));
  } catch (_) {
    return false;
  }
}

function check(ctx) {
  wkLap('classifier-denial: check');
  try {
    if (isUserInstall(ctx)) return ALLOW;
    return decide(ctx);
  } catch (e) {
    return { verdict: 'allow', text: '', allowed: [], learned: [], error: String((e && e.message) || e) };
  }
}

module.exports = { name: 'classifier-denial', event: 'stop', tag: 'classifier-denial', order: 90, check };
