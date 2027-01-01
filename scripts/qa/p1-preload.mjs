// p1-preload.mjs -- a one-off measurement, loaded with node --import: times every `sh wkharness-lite.sh pre` that the
// process starts, and for the first call over 2 s runs the same call once more with a shell trace. It prints call
// numbers, milliseconds, exit codes, function names, line numbers and program names only.
import fs from 'node:fs';
import cp from 'node:child_process';
import { syncBuiltinESMExports } from 'node:module';
const real = cp.spawnSync;
let n = 0, traced = false;
const say = (s) => fs.writeSync(2, `P1 ${process.env.P1_ARM || '?'} ${s}\n`);
cp.spawnSync = function (cmd, args, opts) {
  if (cmd !== 'sh' || !/wkharness-lite\.sh$/.test(String(args?.[0]))) return real.apply(this, arguments);
  const t = process.hrtime.bigint();
  const r = real.apply(this, arguments);
  const ms = Math.round(Number(process.hrtime.bigint() - t) / 1e6);
  say(`call ${++n} ${ms}ms rc=${r.status}`);
  if (ms > 2000 && !traced) {
    traced = true;
    const u = real.call(this, cmd, args, { ...opts, maxBuffer: 1 << 26, env: { ...(opts.env || process.env), SHELLOPTS: 'xtrace', PS4: '+@ ${EPOCHREALTIME} ${FUNCNAME[0]:-main} ${LINENO} ' } });
    const lines = String(u.stderr || '').split('\n').map((l) => /^\++@ (\d+\.\d+) (\S+) (\d+) (\S+)(?: (\S+))?/.exec(l)).filter(Boolean)
      .map((m) => ({ t: Number(m[1]), fn: m[2], line: m[3], prog: m[4].split('/').pop().replace(/[^A-Za-z0-9._-].*$/, '') || '(assign)', hub: /node$/.test(m[4]) && (m[5] || '').includes('hub.js') }));
    const sum = new Map();
    for (let i = 0; i + 1 < lines.length; i++) {
      const a = lines[i];
      const key = a.hub ? 'node hub' : `${a.fn}@${a.line} ${/^[A-Za-z_][A-Za-z0-9_]*=/.test(a.prog) ? '(assign)' : a.prog}`;
      sum.set(key, (sum.get(key) || 0) + (lines[i + 1].t - a.t) * 1000);
    }
    say(`trace of call ${n}: ${lines.length} lines`);
    for (const [k, v] of [...sum].sort((x, y) => y[1] - x[1]).slice(0, 8)) say(`stage ${Math.round(v)}ms ${k}`);
  }
  return r;
};
syncBuiltinESMExports();
