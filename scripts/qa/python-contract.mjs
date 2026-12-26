// Python contract on Windows: wkappbot-code >= 0.3.20 install prints an "OK python" line in both cases; with only
// the Store stub it installs a python that a FRESH PATH (machine + user, as a new terminal sees it) runs; with a
// real python it installs nothing. Older versions: python=na. Writes na / ok / fail: ... to $RUNNER_TEMP/python.txt.
// Usage: node python-contract.mjs <full|nopy>
import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { freshPath } from '../win-python-store-stub.mjs';

const mode = process.argv[2];
const temp = process.env.RUNNER_TEMP;
const cmd = args => spawnSync(process.env.ComSpec, ['/d', '/c', ...args], { encoding: 'utf8' });
const done = text => fs.writeFileSync(path.join(temp, 'python.txt'), `${text}\n`);

const v = /\d+\.\d+\.\d+/.exec(cmd(['wkappbot-code', '--version']).stdout || '')?.[0];
const older = v && v.localeCompare('0.3.20', 'en', { numeric: true }) < 0;
if (!v || older) {
  done('na');
  console.log(`python=na (wkappbot-code ${v ?? ''} predates the python contract)`);
  process.exit(0);
}
let log = '';
try { log = fs.readFileSync(path.join(temp, 'install.log'), 'utf8'); } catch { /* no log: the OK line is missing */ }
const why = [];
if (!/OK +python/i.test(log)) why.push('no "OK python" line in the install log');
if (mode === 'nopy') {
  process.env.PATH = freshPath();
  const r = cmd(['python3', '-c', 'print(3)']);
  const o = `${r.stdout ?? ''}${r.stderr ?? ''}`.trim();
  const found = spawnSync(path.join(process.env.SystemRoot, 'System32', 'where.exe'), ['python3'], { encoding: 'utf8' });
  const where = (found.stdout || '').split(/\r?\n/)[0];
  console.log(`fresh PATH: python3 -> ${where}, rc=${r.status} '${o}'`);
  if (o !== '3') why.push(`python3 -c print(3) on a fresh PATH gave rc=${r.status} '${o}' (${where})`);
} else if (/winget[^\r\n]*python|embeddable|installing python/i.test(log)) {
  why.push('python was present but the install installed one anyway');
}
if (why.length) {
  done(`fail: ${why.join('; ')}`);
  console.log(`python=FAIL: ${why.join('; ')}`);
  process.exit(1);
}
done('ok');
console.log('python=ok');
