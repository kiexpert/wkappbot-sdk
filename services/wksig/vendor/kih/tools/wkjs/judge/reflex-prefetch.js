'use strict';
// tools/wkjs/judge/reflex-prefetch.js -- the transcript PREFETCH of the precheck, owned by the wkhippo reflex logic (owner addendum 5), one branch per intelligence family:
//   claude | codex | agy   the hippo per-family session reader (bin/wkhippo-lib/wkhippo-trace.py SID --family F, the reader behind `wkhippo trace`), never a private jsonl read
//   appbot                 the AppBot app's a11y read of its chat, supplied by the host as readers.appbot({caller, cursor})
//   rest                   the REST / session_pull of a hookless client, supplied as readers.rest({caller, cursor})
//   anything else          the unknown-family fallback: readers.fallback if the host gave one, else no rows and branch "unknown" (the caller is still gated by the on-load lock)
//   reflexPrefetch({ family, caller, cursor, repoRoot, hippoDir, hippo, readers, last }) -> { rows, cursor, family, branch }
// rows are judge rows ({role:'assistant', tool, input} | {role:'assistant', text}); cursor is how many rows the reader has handed back so far, so only NEW rows return.
const fs = require('fs');
const path = require('path');
const { spawnSync } = require('child_process');
const { wkLap } = require('../contract');

const HIPPO_FAMILIES = ['claude', 'codex', 'agy'];
const SHELL_NAMES = ['Bash', 'PowerShell', 'shell', 'shell_command', 'exec_command', 'run_command', 'run_shell_command', 'bash'];

// one hippo trace line -> a judge row, or null. Grammar: "HH:MM:SS TOOL Name: {json input}" and "HH:MM:SS TEXT assistant text".
function mapTraceLine(line) {
  wkLap('reflex-prefetch: mapTraceLine');
  const m = /^\d\d:\d\d:\d\d (TOOL|TEXT) ?(.*)$/.exec(String(line || '').replace(/\r$/, ''));
  if (!m) return null;
  if (m[1] === 'TEXT') return m[2] ? { role: 'assistant', text: m[2] } : null;
  const t = /^([A-Za-z0-9_.:-]+): (\{.*\})\s*$/.exec(m[2]);
  if (!t) return null;
  let input;
  try { input = JSON.parse(t[2]); } catch (_) { return null; }
  if (SHELL_NAMES.indexOf(t[1]) >= 0) {
    const cmd = typeof input.command === 'string' ? input.command : (typeof input.cmd === 'string' ? input.cmd : (Array.isArray(input.command) ? input.command.join(' ') : ''));
    return { role: 'assistant', tool: 'Bash', input: { command: cmd } };
  }
  return { role: 'assistant', tool: t[1], input };
}

function hippoDirFor(o) {
  wkLap('reflex-prefetch: hippoDirFor');
  const c = [o.hippoDir, process.env.WKHIPPO_LIB, path.join(o.repoRoot || '', 'bin', 'wkhippo-lib'), path.join(__dirname, '..', '..', '..', 'bin', 'wkhippo-lib')].filter(Boolean);
  return c.find((d) => fs.existsSync(path.join(d, 'wkhippo-trace.py'))) || '';
}

async function runHippo(o, sid, family) {
  wkLap('reflex-prefetch: runHippo');
  if (typeof o.hippo === 'function') return String(await o.hippo({ sid, family, last: o.last || 2000 }) || '');
  const d = hippoDirFor(o);
  if (!d) return '';
  const r = spawnSync('python3', [path.join(d, 'wkhippo-trace.py'), String(sid), '--last', String(o.last || 2000), '--family', family], { encoding: 'utf8', windowsHide: true, timeout: 20000, maxBuffer: 64 * 1024 * 1024 });
  return r.status === 0 ? String(r.stdout || '') : '';
}

async function reflexPrefetch(a) {
  wkLap('reflex-prefetch: reflexPrefetch');
  const o = a || {};
  const family = String(o.family || '').toLowerCase();
  const caller = o.caller;
  const taken = Number(o.cursor) || 0;
  try {
    if (HIPPO_FAMILIES.indexOf(family) >= 0) {
      const text = await runHippo(o, (caller && (caller.sid || caller.id)) || caller, family);
      const all = text.split('\n').map(mapTraceLine).filter(Boolean);
      return { rows: all.slice(taken), cursor: all.length, family, branch: 'hippo-' + family };
    }
    const reader = (o.readers || {})[family];
    if ((family === 'appbot' || family === 'rest') && typeof reader === 'function') {
      const r = await reader({ caller, cursor: o.cursor });
      const rows = Array.isArray(r) ? r : (r && Array.isArray(r.rows) ? r.rows : []);
      return { rows, cursor: r && !Array.isArray(r) && r.cursor !== undefined ? r.cursor : taken + rows.length, family, branch: family };
    }
    const fb = (o.readers || {}).fallback;
    if (typeof fb === 'function') {
      const r = await fb({ caller, cursor: o.cursor, family });
      const rows = Array.isArray(r) ? r : (r && Array.isArray(r.rows) ? r.rows : []);
      return { rows, cursor: taken + rows.length, family, branch: 'unknown-fallback' };
    }
  } catch (_) { /* a reader failure is no rows: the gate itself still runs */ }
  return { rows: [], cursor: o.cursor, family, branch: 'unknown' };
}

module.exports = { reflexPrefetch, mapTraceLine, HIPPO_FAMILIES };
