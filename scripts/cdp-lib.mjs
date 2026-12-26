// Shared helpers for the CDP smoke scripts (zero npm dependencies).
import { spawn } from 'node:child_process';
import { chmodSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';

// CDP_TEST_TIME_SCALE is a selftest hook; 1 everywhere else.
const timeScale = Number(process.env.CDP_TEST_TIME_SCALE || 1);
export const scaled = (ms) => ms * timeScale;
export const sleep = (seconds) => new Promise((r) => setTimeout(r, scaled(seconds * 1000)));

// Run a program without a shell. A .mjs/.js path is run with node (fakes in selftests).
// On timeout only the process started here is killed, never its descendants.
export function run(bin, args, { timeoutSec } = {}) {
  const viaNode = /\.m?js$/i.test(bin);
  return new Promise((resolve) => {
    const child = spawn(viaNode ? process.execPath : bin, viaNode ? [bin, ...args] : args,
      { stdio: ['ignore', 'pipe', 'pipe'] });
    let out = '';
    let timer;
    let drain;
    let done = false;
    const finish = (code, timedOut = false) => {
      if (done) return;
      done = true;
      clearTimeout(timer);
      clearTimeout(drain);
      child.stdout.destroy();
      child.stderr.destroy();
      child.unref();
      const lines = out.split(/\r?\n/);
      if (lines.at(-1) === '') lines.pop();
      resolve({ code, timedOut, lines, text: lines.join(' '), raw: lines.join('\n') });
    };
    for (const s of [child.stdout, child.stderr]) s.setEncoding('utf8').on('data', (d) => { out += d; });
    child.on('error', (e) => { out += String(e.message); finish(-1); });
    child.on('close', (code) => finish(code ?? -1));
    // A long-lived grandchild may keep the pipes open after the program exits.
    child.on('exit', (code) => { drain = setTimeout(() => finish(code ?? -1), 2000); });
    if (timeoutSec) {
      timer = setTimeout(() => { child.kill(); finish(-1, true); }, scaled(timeoutSec * 1000));
    }
  });
}

export const wkappbot = (args, opts) => run(process.env.WKAPPBOT_BIN || 'wkappbot', args, opts);

export function option(argv, name, fallback) {
  const i = argv.indexOf(name);
  return i >= 0 && i + 1 < argv.length ? argv[i + 1] : fallback;
}

// ---- selftest support -------------------------------------------------------

export function tempDir() {
  const dir = mkdtempSync(path.join(tmpdir(), 'cdp-selftest-'));
  return { dir, remove: () => rmSync(dir, { recursive: true, force: true }) };
}

// Write a fake program; `body` sees `args` (argv) and `say(text)`.
export function fakeProgram(dir, name, body) {
  const file = path.join(dir, `${name}.mjs`);
  writeFileSync(file, `#!/usr/bin/env node
const args = process.argv.slice(2);
const say = (s) => process.stdout.write(s + '\\n');
${body}
`);
  chmodSync(file, 0o755);
  return file;
}

// Run a script as a child and return { code, output }.
export async function runScript(script, args, env) {
  const saved = { ...process.env };
  Object.assign(process.env, env);
  try {
    const r = await run(script, args);
    return { code: r.code, output: r.raw };
  } finally {
    for (const k of Object.keys(env)) {
      if (k in saved) process.env[k] = saved[k]; else delete process.env[k];
    }
  }
}

export function reporter() {
  let failed = 0;
  let total = 0;
  return {
    check(label, ok, detail = '') {
      total++;
      if (!ok) failed++;
      console.log(`${ok ? 'ok  ' : 'NOT OK'} ${label}`);
      if (!ok && detail) console.log(detail);
    },
    finish() {
      console.log(`selftest: ${total - failed}/${total} passed`);
      process.exitCode = failed ? 1 : 0;
    },
  };
}
