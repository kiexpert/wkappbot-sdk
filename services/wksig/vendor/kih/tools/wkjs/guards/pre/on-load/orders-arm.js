'use strict';
// tools/wkjs/guards/pre/on-load/orders-arm.js -- the orders arm of the on-load guard. Lists the OPEN owner-order rows
// of the last 3 days: the local ledger at <repoRoot>/.orders/ledger.jsonl merged with the history branch, newest row per id.
// The history branch is fetched by a detached child (60 s spawn rate limit) and never awaited here; rows come from the delta index.
// Read-only apart from that fetch, and fail-open: any error, a missing ledger or a bad root returns an empty string.
const path = require('path');
const C = require('../../../contract');
const H = require('../../../orders/ledger-history');

const DAYS = 3;
const CUT = 160;

function ledgerPath(repoRoot) {
  C.wkLap('orders-arm: ledgerPath');
  return path.join(String(repoRoot), '.orders', 'ledger.jsonl');
}

function lineFor(row) {
  C.wkLap('orders-arm: lineFor');
  const date = String(row.date || '').slice(0, 10);
  const holder = String(row.holder || '');
  const words = String(row.corrected || '').slice(0, CUT);
  return 'ORDER ' + row.id + ' ' + date + ' ' + holder + ': ' + words;
}

function armLines(repoRoot, now) {
  C.wkLap('orders-arm: armLines');
  try {
    if (typeof repoRoot !== 'string' || !repoRoot || repoRoot.includes('\0')) return '';
    H.fetchHistoryDetached({ repo: repoRoot });
    return H.openMerged(ledgerPath(repoRoot), { repo: repoRoot }, DAYS, now).map(lineFor).join('\n');
  } catch (e) {
    return '';
  }
}

module.exports = { armLines, ledgerPath, lineFor };
