'use strict';
// tools/wkjs/guards/pre/intent-lock/transcript-cache.js -- the FILE cache behind stateFromTranscript (pre arm, sub-1s mandate).
// A hook is a new node process per call, so the resumable parser state lives in a file under os.tmpdir(). One entry per
// transcript, named by the sha1 of its resolved path. An entry holds: the size and mtimeMs of the file when it was saved,
// the byte offset of the end of the last COMPLETE line parsed (a line without its newline is never saved), a sha1 of the
// first 4 KB (the append-only check), the window start the state was built with, and the serialised parser state, which
// gather.js owns. This module only stores and reads; it never decides a verdict. Every function fails quiet: a missing,
// corrupt or unwritable entry reads as null, and the caller then runs the full read, so a cache fault can never change a
// verdict.
const fs = require('fs');
const os = require('os');
const path = require('path');
const crypto = require('crypto');
const { wkLap } = require('../../../contract');

const VERSION = 1;
const HEAD_BYTES = 4096;
const CACHE_DIR = path.join(os.tmpdir(), 'wk-intent-lock-cache');

function sha1Of(buf) {
  wkLap('transcript-cache: sha1Of');
  return crypto.createHash('sha1').update(buf).digest('hex');
}

function entryFile(jp) {
  wkLap('transcript-cache: entryFile');
  return path.join(CACHE_DIR, sha1Of(Buffer.from(path.resolve(jp), 'utf8')) + '.json');
}

// The identity of the file as it is now: size and mtime. null when the file cannot be statted.
function identityOf(jp) {
  wkLap('transcript-cache: identityOf');
  try {
    const st = fs.statSync(jp);
    return { size: st.size, mtimeMs: st.mtimeMs };
  } catch (_) {
    return null;
  }
}

// Reads bytes [from, to) of the file and returns them as text. Short reads are retried until the range is full or the file ends.
function readRange(jp, from, to) {
  wkLap('transcript-cache: readRange');
  const n = Math.max(0, to - from);
  const buf = Buffer.alloc(n);
  if (n === 0) return '';
  const fd = fs.openSync(jp, 'r');
  try {
    let got = 0;
    while (got < n) {
      const r = fs.readSync(fd, buf, got, n - got, from + got);
      if (r <= 0) break;
      got += r;
    }
    return buf.slice(0, got).toString('utf8');
  } finally {
    fs.closeSync(fd);
  }
}

// sha1 of the first min(4 KB, size) bytes of the file: the append-only check against the saved prefix.
function headHashOf(jp, size) {
  wkLap('transcript-cache: headHashOf');
  const n = Math.min(HEAD_BYTES, Math.max(0, size));
  const buf = Buffer.alloc(n);
  if (n === 0) return sha1Of(buf);
  const fd = fs.openSync(jp, 'r');
  try {
    const got = fs.readSync(fd, buf, 0, n, 0);
    return sha1Of(buf.slice(0, got));
  } finally {
    fs.closeSync(fd);
  }
}

// The saved entry for this transcript, or null when there is none, it is for another path or version, or it is unreadable.
function readEntry(jp) {
  wkLap('transcript-cache: readEntry');
  try {
    const obj = JSON.parse(fs.readFileSync(entryFile(jp), 'utf8'));
    if (!obj || typeof obj !== 'object' || obj.version !== VERSION || obj.path !== path.resolve(jp)) return null;
    return obj;
  } catch (_) {
    return null;
  }
}

// Saves the entry atomically (a temp file beside it, then a rename). Returns false on any failure; nothing is thrown.
function writeEntry(jp, body) {
  wkLap('transcript-cache: writeEntry');
  try {
    fs.mkdirSync(CACHE_DIR, { recursive: true });
    const file = entryFile(jp);
    const tmp = file + '.' + process.pid + '.tmp';
    fs.writeFileSync(tmp, JSON.stringify(Object.assign({ version: VERSION, path: path.resolve(jp) }, body)));
    fs.renameSync(tmp, file);
    return true;
  } catch (_) {
    return false;
  }
}

module.exports = { VERSION, CACHE_DIR, entryFile, identityOf, readRange, headHashOf, readEntry, writeEntry };
