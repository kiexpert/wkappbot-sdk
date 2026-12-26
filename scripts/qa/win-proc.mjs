// Process helpers shared by the Windows launcher QA scripts (Node, no npm packages).
import { spawn, spawnSync } from 'node:child_process';

export const sleep = ms => new Promise(r => setTimeout(r, ms));

// .NET ProcessStartInfo.ArgumentList quoting. The launcher reads its raw command line, so the arguments must reach it
// quoted exactly this way (libuv's own quoting leaves an argument with a newline and no space unquoted).
export function netQuote(a) {
  if (a.length && !/[\s\u0085"]/.test(a)) return a;
  let s = '"', i = 0;
  while (i < a.length) {
    const c = a[i++];
    if (c === '\\') {
      let n = 1;
      while (i < a.length && a[i] === '\\') { i++; n++; }
      if (i === a.length) s += '\\'.repeat(n * 2);
      else if (a[i] === '"') { s += '\\'.repeat(n * 2 + 1) + '"'; i++; }
      else s += '\\'.repeat(n);
    } else if (c === '"') s += '\\"';
    else s += c;
  }
  return s + '"';
}

export function spawnNet(exe, args, opts = {}) {
  if (process.platform !== 'win32') return spawn(exe, args, opts);
  return spawn(exe, args.map(netQuote), { ...opts, argv0: netQuote(exe), windowsVerbatimArguments: true });
}

// Copy of the environment with the given names removed (any case) and others set.
export function envWith(set = {}, remove = []) {
  const env = { ...process.env };
  const drop = [...remove, ...Object.keys(set)].map(k => k.toUpperCase());
  for (const k of Object.keys(env)) if (drop.includes(k.toUpperCase())) delete env[k];
  return Object.assign(env, set);
}

export function killTree(pid) {
  if (process.platform === 'win32') spawnSync('taskkill', ['/F', '/T', '/PID', String(pid)], { stdio: 'ignore' });
  else try { process.kill(pid, 'SIGKILL'); } catch { /* already gone */ }
}

export function killImage(...names) {
  for (const n of names) spawnSync('taskkill', ['/F', '/IM', `${n}.exe`], { stdio: 'ignore' });
}

export function parseTasklist(csv) {
  return csv.split('\n').map(l => /^"([^"]*)","(\d+)"/.exec(l)).filter(Boolean).map(m => Number(m[2]));
}

export function pidsOf(name) {
  const r = spawnSync('tasklist', ['/FI', `IMAGENAME eq ${name}.exe`, '/FO', 'CSV', '/NH'], { encoding: 'utf8' });
  if (r.error || r.status !== 0) throw new Error(`tasklist failed: ${r.error?.message ?? r.stderr}`);
  return parseTasklist(r.stdout);
}

// Run to completion with stdin closed. out / err are '' when a background grandchild still holds that pipe after
// drainMs, unless keepPartial is set. all = stdout and stderr in arrival order. rc is signed, or 'timeout'.
export function run(exe, args, { env, cwd, timeoutMs = 90000, drainMs = 10000, keepPartial = false } = {}) {
  return new Promise((resolve, reject) => {
    const t0 = performance.now();
    const p = spawnNet(exe, args, { env, cwd, stdio: ['pipe', 'pipe', 'pipe'], windowsHide: true });
    const bufs = { out: [], err: [] }, all = [], ended = {};
    let rc, ms, timedOut = false, drain, done = false;
    const finish = () => {
      if (done) return;
      done = true;
      clearTimeout(timer); clearTimeout(drain);
      const text = k => (ended[k] || keepPartial) ? Buffer.concat(bufs[k]).toString('utf8') : '';
      const r = { rc: timedOut ? 'timeout' : rc, out: text('out'), err: text('err'), all: Buffer.concat(all).toString('utf8'), ms: timedOut ? timeoutMs : ms, pid: p.pid };
      p.stdout.destroy(); p.stderr.destroy();
      resolve(r);
    };
    const timer = setTimeout(() => { timedOut = true; killTree(p.pid); drain ??= setTimeout(finish, drainMs); }, timeoutMs);
    for (const [k, s] of [['out', p.stdout], ['err', p.stderr]]) {
      s.on('data', d => { bufs[k].push(d); all.push(d); });
      s.on('end', () => { ended[k] = true; });
    }
    p.on('error', e => { done = true; clearTimeout(timer); reject(e); });
    p.stdin.on('error', () => {});
    p.stdin.end();
    p.on('exit', code => { ms = performance.now() - t0; rc = code === null ? -1 : code | 0; drain ??= setTimeout(finish, drainMs); });
    p.on('close', finish);
  });
}
