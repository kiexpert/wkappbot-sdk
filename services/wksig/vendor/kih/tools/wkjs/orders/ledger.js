'use strict';
// Order ledger: one JSON object per line. appendRow opens a row (state OPEN); closeRow appends a CLOSED
// line with the same id; openRows reads last-wins by id. Evidence is checked against the row's declared
// type. git is reached only through deps.isAncestorOfMain, so the selftest never touches git or the network.
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { spawnSync } = require('child_process');
const { wkLap } = require('../contract');

const TYPES = ['code', 'release', 'ci', 'question', 'knowledge'];
const SHA40 = /^[0-9a-f]{40}$/;
const SEMVER = /^\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?(?:\+[0-9A-Za-z.-]+)?$/;
const DIGITS = /^\d+$/;
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const DAY_MS = 86400000;

function rowId(correctedSentence) {
  wkLap('orders: rowId');
  const norm = String(correctedSentence).toLowerCase().replace(/\s+/g, ' ').trim();
  return crypto.createHash('sha1').update(norm, 'utf8').digest('hex').slice(0, 12);
}

function isAncestorOfMain(sha) {
  wkLap('orders: isAncestorOfMain');
  try {
    const r = spawnSync('git', ['merge-base', '--is-ancestor', sha, 'origin/main'],
      { timeout: 5000, encoding: 'utf8', stdio: ['ignore', 'ignore', 'ignore'] });
    return r.status === 0;
  } catch (e) {
    return false;
  }
}

function defaultDeps() {
  wkLap('orders: defaultDeps');
  return { isAncestorOfMain, now: () => Date.now() };
}

function readLines(file) {
  wkLap('orders: readLines');
  let text = '';
  try {
    text = fs.readFileSync(file, 'utf8');
  } catch (e) {
    return [];
  }
  const rows = [];
  for (const line of text.split('\n')) {
    if (!line.trim()) continue;
    try {
      rows.push(JSON.parse(line));
    } catch (e) {
      // a torn line is skipped, never fatal
    }
  }
  return rows;
}

function latestById(file) {
  wkLap('orders: latestById');
  const byId = new Map();
  for (const r of readLines(file)) {
    if (r && typeof r.id === 'string') byId.set(r.id, r);
  }
  return byId;
}

function validEvidence(kind, evidence, deps) {
  wkLap('orders: validEvidence');
  const e = evidence || {};
  const runIdOk = (v) => (typeof v === 'string' || typeof v === 'number') && DIGITS.test(String(v));
  if (kind === 'code') {
    if (typeof e.sha !== 'string' || !SHA40.test(e.sha)) return 'code evidence needs a 40-hex sha';
    if (deps.isAncestorOfMain(e.sha) !== true) return 'sha is not an ancestor of origin/main';
    return '';
  }
  if (kind === 'release') {
    if (typeof e.version !== 'string' || !SEMVER.test(e.version)) return 'release evidence needs a semver version';
    if (!runIdOk(e.runId)) return 'release evidence needs a digits runId';
    return '';
  }
  if (kind === 'ci') {
    return runIdOk(e.runId) ? '' : 'ci evidence needs a digits runId';
  }
  if (kind === 'question') {
    return typeof e.uuid === 'string' && UUID.test(e.uuid) ? '' : 'question evidence needs a uuid';
  }
  if (kind === 'knowledge') {
    const versionOk = (typeof e.version === 'number' || typeof e.version === 'string') && String(e.version).length > 0;
    return typeof e.skill === 'string' && e.skill.length > 0 && versionOk ? '' : 'knowledge evidence needs skill and version';
  }
  return 'unknown evidence kind';
}

function appendRow(file, row) {
  wkLap('orders: appendRow');
  try {
    const r = row || {};
    const sentence = typeof r.sentence === 'string' ? r.sentence : r.corrected;
    if (typeof sentence !== 'string' || !sentence.trim()) return { ok: false, reason: 'row needs a sentence' };
    if (!TYPES.includes(r.type)) return { ok: false, reason: 'type must be one of ' + TYPES.join('|') };
    const out = {
      id: rowId(sentence),
      date: r.date || new Date().toISOString(),
      seat: r.seat || '',
      corrected: sentence,
      type: r.type,
      state: 'OPEN',
      holder: r.holder || '',
    };
    fs.mkdirSync(path.dirname(file), { recursive: true });
    fs.appendFileSync(file, JSON.stringify(out) + '\n', 'utf8');
    return { ok: true, row: out };
  } catch (e) {
    return { ok: false, reason: 'append failed: ' + e.message };
  }
}

function openRows(file, days, now) {
  wkLap('orders: openRows');
  const t = typeof now === 'number' ? now : Date.now();
  const span = Number(days) * DAY_MS;
  return [...latestById(file).values()].filter((r) => {
    if (r.state !== 'OPEN') return false;
    const at = Date.parse(r.date);
    return Number.isFinite(at) && t - at <= span;
  });
}

function closeRow(file, id, kind, evidence, deps) {
  wkLap('orders: closeRow');
  try {
    const d = Object.assign(defaultDeps(), deps || {});
    const row = latestById(file).get(id);
    if (!row) return { ok: false, reason: 'no row ' + id };
    if (row.state === 'CLOSED') return { ok: false, reason: 'row already CLOSED' };
    if (kind === 'knowledge' && (row.type === 'code' || row.type === 'release')) {
      return { ok: false, reason: 'knowledge evidence never closes a ' + row.type + ' row' };
    }
    if (kind !== row.type) return { ok: false, reason: 'row type ' + row.type + ' needs ' + row.type + ' evidence, got ' + kind };
    const why = validEvidence(kind, evidence, d);
    if (why) return { ok: false, reason: why };
    const closed = Object.assign({}, row, { state: 'CLOSED', kind, evidence, closedAt: new Date(d.now()).toISOString() });
    fs.appendFileSync(file, JSON.stringify(closed) + '\n', 'utf8');
    return { ok: true, row: closed };
  } catch (e) {
    return { ok: false, reason: 'close failed: ' + e.message };
  }
}

module.exports = { appendRow, closeRow, openRows, rowId, isAncestorOfMain, defaultDeps };
