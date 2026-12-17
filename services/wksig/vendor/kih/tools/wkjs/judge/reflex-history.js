'use strict';
// tools/wkjs/judge/reflex-history.js -- the per-device, per-day REFLEX HISTORY file every hookless intelligence of a device appends to (owner addenda 6 and 7).
// ONE file per device per UTC day: <root>/reflex/<device-id>/<YYYY-MM-DD>.jsonl. Every line is tagged with the family and the caller id:
//   {t:'row',    family, caller, seq, ts, row}     a transcript row of that caller (seq counts per caller, from 1)
//   {t:'offset', family, caller, reviewed, ts}     the caller's batch-review offset (rows reviewed so far)
//   {t:'cursor', family, caller, cursor, ts}       the caller's prefetch cursor (what the reader handed back last)
// The file lives in the device's LOCAL git repo (<root>): append() writes, `git add`s and commits it, and read() takes it back through the git path
// (`git show HEAD:<file>`), the same git verb the device AppBot already has, so there is no new transport and no second file reader. A missing file
// for today means the caller's first call of the day: the on-load lock procedure (the caller of read() decides). The device id is the one the hippo
// archive files this machine under (bin/wkhippo-lib/wkhippo_reflex_seat_archive.py this_machine_id, WKHIPPO_MACHINE_ID first), never a new helper.
const fs = require('fs');
const path = require('path');
const { spawnSync } = require('child_process');
const { wkLap } = require('../contract');

const GIT_ID = ['-c', 'user.name=wk-reflex', '-c', 'user.email=wk-reflex@localhost', '-c', 'commit.gpgsign=false'];

function git(root, args, input) {
  wkLap('reflex-history: git');
  return spawnSync('git', ['-C', root].concat(args), { encoding: 'utf8', input, windowsHide: true });
}

function deviceId(opts) {
  wkLap('reflex-history: deviceId');
  const o = opts || {};
  const env = String((o.env || process.env).WKHIPPO_MACHINE_ID || '').trim().toLowerCase();
  if (env) return env;
  const dirs = [o.hippoDir, path.join(o.repoRoot || '', 'bin', 'wkhippo-lib'), path.join(__dirname, '..', '..', '..', 'bin', 'wkhippo-lib')].filter(Boolean);
  for (const d of dirs) {
    if (!fs.existsSync(path.join(d, 'wkhippo_reflex_seat_archive.py'))) continue;
    const r = spawnSync('python3', ['-c', 'import sys; sys.path.insert(0, sys.argv[1]); import wkhippo_reflex_seat_archive as S; print(S.this_machine_id() or "")', d], { encoding: 'utf8', windowsHide: true });
    const id = String(r.stdout || '').trim();
    if (r.status === 0 && id) return id;
  }
  return 'nodevice';
}

function utcDay(now) {
  wkLap('reflex-history: utcDay');
  return (now instanceof Date ? now : new Date(now || Date.now())).toISOString().slice(0, 10);
}
function dayRel(device, day) {
  wkLap('reflex-history: dayRel');
  return 'reflex/' + device + '/' + day + '.jsonl';
}

function ensureRepo(root) {
  wkLap('reflex-history: ensureRepo');
  fs.mkdirSync(root, { recursive: true });
  if (!fs.existsSync(path.join(root, '.git'))) git(root, ['init', '-q']);
}

// the committed text of the day file through the git path, or null when it was never committed (missing file = first call of the day)
function read(root, rel) {
  wkLap('reflex-history: read');
  if (!fs.existsSync(path.join(root, '.git'))) return null;
  const r = git(root, ['show', 'HEAD:' + rel]);
  return r.status === 0 ? r.stdout : null;
}

function parse(text) {
  wkLap('reflex-history: parse');
  const out = [];
  for (const l of String(text || '').split('\n')) { if (!l.trim()) continue; try { out.push(JSON.parse(l)); } catch (_) { /* a torn line is skipped */ } }
  return out;
}

// writes the entries behind the committed text, then commits the file in one commit
function append(root, rel, entries, label) {
  wkLap('reflex-history: append');
  ensureRepo(root);
  const prior = read(root, rel) || '';
  const text = prior + entries.map((e) => JSON.stringify(e)).join('\n') + (entries.length ? '\n' : '');
  const file = path.join(root, rel);
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, text);
  git(root, ['add', '--', rel]);
  const c = git(root, GIT_ID.concat(['commit', '-q', '-m', label || 'reflex rows', '--', rel]));
  return c.status === 0;
}

// the caller's view of a parsed day file: its rows in seq order, its reviewed offset and its prefetch cursor
function callerView(entries, family, caller) {
  wkLap('reflex-history: callerView');
  const mine = entries.filter((e) => e && e.caller === caller && e.family === family);
  const rows = mine.filter((e) => e.t === 'row').sort((a, b) => a.seq - b.seq);
  const offs = mine.filter((e) => e.t === 'offset');
  const curs = mine.filter((e) => e.t === 'cursor');
  return { rows, reviewed: offs.length ? offs[offs.length - 1].reviewed : 0, cursor: curs.length ? curs[curs.length - 1].cursor : undefined, lastSeq: rows.length ? rows[rows.length - 1].seq : 0 };
}

module.exports = { deviceId, utcDay, dayRel, ensureRepo, read, parse, append, callerView };
