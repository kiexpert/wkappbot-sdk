// scripts/bootstrap-harness.sh runs from npm postinstall, where nobody can answer a prompt:
// every git call in it must be unable to ask for credentials (terminal or Git Credential Manager).
// Runs the script against a fake git in a throwaway HOME. Usage: node bootstrap-noprompt-check.mjs
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

const box = fs.mkdtempSync(path.join(os.tmpdir(), 'bootstrap-noprompt-'));
const fake = path.join(box, 'fake');
const repo = path.join(box, 'repo');
for (const d of [fake, path.join(repo, 'bin'), path.join(box, 'home')]) fs.mkdirSync(d, { recursive: true });
const log = path.join(box, 'git.log');
// Stands in for a private remote: records what the call would be allowed to do, then refuses.
fs.writeFileSync(path.join(fake, 'git'),
  '#!/usr/bin/env bash\necho "$1 prompt=${GIT_TERMINAL_PROMPT-unset} gcm=${GCM_INTERACTIVE-unset}" >> "$FAKE_GIT_LOG"\nexit 128\n',
  { mode: 0o755 });

const env = { ...process.env };
for (const k of ['GIT_TERMINAL_PROMPT', 'GCM_INTERACTIVE', 'npm_lifecycle_event', 'WKAPPBOT_INSTALL_PWSH']) delete env[k];
const pathKey = Object.keys(env).find((k) => k.toUpperCase() === 'PATH') || 'PATH';
env[pathKey] = `${fake}${path.delimiter}${env[pathKey]}`;
Object.assign(env, { HOME: path.join(box, 'home'), FAKE_GIT_LOG: log.replaceAll('\\', '/') });

const r = spawnSync('bash', ['scripts/bootstrap-harness.sh', repo.replaceAll('\\', '/')], { env, encoding: 'utf8', timeout: 120000 });
const calls = fs.existsSync(log) ? fs.readFileSync(log, 'utf8').trim().split('\n') : [];
fs.rmSync(box, { recursive: true, force: true });

let fails = 0;
const check = (name, ok) => { console.log(`CASE ${name} ${ok ? 'PASS' : 'FAIL'}`); if (!ok) fails++; };
check('script-exits-0', r.status === 0);
check('git-was-called', calls.some((c) => c.startsWith('ls-remote ')));
check('no-git-call-can-prompt', calls.length > 0 && calls.every((c) => c.endsWith(' prompt=0 gcm=never')));
for (const c of calls) console.log(`  git ${c}`);
process.exit(fails ? 1 : 0);
