#!/usr/bin/env node
// Start a long-lived program detached from the CI step, print its Windows PID.
// Usage: node ci-spawn.mjs [--show] <program> [args...]
import { spawn } from 'node:child_process';

const argv = process.argv.slice(2);
const show = argv[0] === '--show';
if (show) argv.shift();

const child = spawn(argv[0], argv.slice(1), { detached: true, stdio: 'ignore', windowsHide: !show });
child.on('error', (e) => { console.error(`ci-spawn: ${e.message}`); process.exitCode = 1; });
child.on('spawn', () => { console.log(child.pid); child.unref(); });
