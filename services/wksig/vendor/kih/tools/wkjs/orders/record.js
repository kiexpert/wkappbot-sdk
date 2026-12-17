'use strict';
// Owner-message recorder: one OPEN ledger row per owner sentence, written to <repoRoot>/.orders/ledger.jsonl.
// Sentences come from the intent lock's own splitter (intent-lock/road.js sentencesOf); rows are written by ledger.js appendRow.
// The recorder never closes a row by itself: closing needs evidence through ledger.js closeRow (see closeOwnerOrder).
// Each row is also queued for the history branch (ledger-history.js), which returns at once and publishes in the background.
// Run: node tools/wkjs/orders/record.js --root DIR --seat SID --text TEXT
const fs = require('fs');
const path = require('path');
const { wkLap } = require('../contract');
const ledger = require('./ledger');
const history = require('./ledger-history');
const road = require('../guards/pre/intent-lock/road');

const MIN_CHARS = 8;
const ACKS = new Set(['ok', 'yes', 'no', 'thanks', 'thank you', 'sure', 'good', 'fine',
  '네', '응', '좋아', '오케이', '고마워', '감사', '알겠어', '그래', 'ㅇㅋ']);
const RX_RELEASE = /release|publish|npm|version/i;
const RX_CI = /run id|green|workflow run|\bci\b/i;
const RX_KO_QUESTION = /(뭘|어떻게|인가|나요|까)\s*[.!?]*\s*$/;
const RX_KNOWLEDGE = /skill|rule|reflex|memory/i;

function ledgerFile(repoRoot) {
  wkLap('orders-record: ledgerFile');
  return path.join(repoRoot, '.orders', 'ledger.jsonl');
}

function normalize(s) {
  wkLap('orders-record: normalize');
  return String(s).replace(/\s+/g, ' ').trim();
}

function isAck(s) {
  wkLap('orders-record: isAck');
  return ACKS.has(s.replace(/[.!?。\s]+$/g, '').toLowerCase());
}

function typeOf(s) {
  wkLap('orders-record: typeOf');
  if (RX_RELEASE.test(s)) return 'release';
  if (RX_CI.test(s)) return 'ci';
  if (/\?\s*$/.test(s) || RX_KO_QUESTION.test(s)) return 'question';
  if (RX_KNOWLEDGE.test(s)) return 'knowledge';
  return 'code';
}

function idsInLedger(file) {
  wkLap('orders-record: idsInLedger');
  const ids = new Set();
  let text = '';
  try {
    text = fs.readFileSync(file, 'utf8');
  } catch (e) {
    return ids;
  }
  for (const line of text.split('\n')) {
    if (!line.trim()) continue;
    try {
      const r = JSON.parse(line);
      if (r && typeof r.id === 'string') ids.add(r.id);
    } catch (e) {
      // a torn line is skipped, never fatal
    }
  }
  return ids;
}

function recordOwnerMessage(repoRoot, text, seat, now) {
  wkLap('orders-record: recordOwnerMessage');
  try {
    if (typeof repoRoot !== 'string' || !repoRoot) {
      return { added: [], skipped: [], error: 'repoRoot required' };
    }
    const added = [];
    const skipped = [];
    const file = ledgerFile(repoRoot);
    const known = idsInLedger(file);
    const date = typeof now === 'number' ? new Date(now).toISOString() : undefined;
    for (const raw of road.sentencesOf(String(text == null ? '' : text))) {
      const s = normalize(raw);
      const id = ledger.rowId(s);
      if (s.length < MIN_CHARS) {
        skipped.push({ id, reason: 'short' });
        continue;
      }
      if (isAck(s)) {
        skipped.push({ id, reason: 'ack' });
        continue;
      }
      if (known.has(id)) {
        skipped.push({ id, reason: 'duplicate' });
        continue;
      }
      const r = ledger.appendRow(file, { sentence: s, type: typeOf(s), seat: seat || '', holder: seat || '', date });
      if (!r.ok) {
        skipped.push({ id, reason: r.reason });
        continue;
      }
      known.add(r.row.id);
      history.appendRow(r.row, { repo: repoRoot });
      added.push(r.row.id);
    }
    return { added, skipped };
  } catch (e) {
    return { added: [], skipped: [], error: String(e && e.message ? e.message : e) };
  }
}

// Gap 3: closes a row with evidence in the local ledger, then queues the CLOSED row for the history branch.
function closeOwnerOrder(repoRoot, id, kind, evidence, deps) {
  wkLap('orders-record: closeOwnerOrder');
  const r = ledger.closeRow(ledgerFile(repoRoot), id, kind, evidence, deps);
  if (r.ok) history.publishClosed(r.row, { repo: repoRoot });
  return r;
}

function parseArgs(argv) {
  wkLap('orders-record: parseArgs');
  const o = {};
  for (let i = 0; i < argv.length; i += 2) {
    const k = argv[i];
    if (!/^--(root|seat|text)$/.test(k) || i + 1 >= argv.length) return null;
    o[k.slice(2)] = argv[i + 1];
  }
  return o.root && o.text !== undefined ? o : null;
}

function hookMain(argv) {
  wkLap('orders-record: hookMain');
  let j = null;
  try { j = JSON.parse(fs.readFileSync(0, 'utf8')); } catch (e) { return 0; }
  const text = String((j && j.prompt) || '');
  if (!text.trim() || /<task-notification|<cross-session-message|<agent-message|SYSTEM NOTIFICATION|worker process was restarted/i.test(text)) return 0;
  const root = argv[argv.indexOf('--hook') + 1] || process.cwd();
  recordOwnerMessage(root, text, String((j && j.session_id) || ''), Date.now());
  return 0;
}

function closeMain(argv) {
  wkLap('orders-record: closeMain');
  const o = {};
  for (let i = 0; i + 1 < argv.length; i += 2) o[argv[i].replace(/^--/, '')] = argv[i + 1];
  if (!o.root || !o.close || !o.kind || !o.evidence) {
    process.stderr.write('usage: node record.js --root DIR --close ID --kind KIND --evidence TEXT\n');
    return 1;
  }
  let ev = null;
  try { ev = JSON.parse(o.evidence); } catch (e) { ev = null; }
  const r = ev === null ? { ok: false, reason: 'evidence must be a JSON object' } : closeOwnerOrder(o.root, o.close, o.kind, ev);
  process.stdout.write((r.ok ? 'CLOSED ' + o.close : 'REFUSED ' + r.reason) + '\n');
  return r.ok ? 0 : 2;
}

function main(argv) {
  wkLap('orders-record: main');
  if (argv.indexOf('--hook') >= 0) return hookMain(argv);
  if (argv.indexOf('--close') >= 0) return closeMain(argv);
  const a = parseArgs(argv);
  if (!a) {
    process.stderr.write('usage: node record.js --root DIR --seat SID --text TEXT\n');
    return 1;
  }
  const r = recordOwnerMessage(a.root, a.text, a.seat || '', Date.now());
  for (const id of r.added) process.stdout.write(id + '\n');
  return 0;
}

if (require.main === module) process.exitCode = main(process.argv.slice(2));

module.exports = { recordOwnerMessage, closeOwnerOrder, typeOf, ledgerFile, main };
