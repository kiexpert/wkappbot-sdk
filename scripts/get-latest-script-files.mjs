#!/usr/bin/env node
// Print the newest commit (of the last 100) that changed a runnable script, as one JSON line:
// {"selectedCommit":"<sha>","files":[...]}. Run from the repository root.
// --self-test checks the selection in a throwaway git repository.
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import assert from 'node:assert/strict';
import { fileURLToPath } from 'node:url';

const EXTENSIONS = /\.(ps1|py|sh)$/i;
// Exclude GUI/integration scripts requiring a running display or browser
const EXCLUDE_PATH_PREFIXES = ['experience/'];
// Exclude scripts that require live GitHub auth, network artifacts, or external CI context
const EXCLUDE_FILES = ['scripts/gh-failure-mail.py', 'scripts/npm-core-publish-tolerant.sh'];
const FALLBACK_RECENT_COUNT = 100;

export function selectLatestScriptFiles(cwd = process.cwd()) {
  const git = (...args) => execFileSync('git', args, { cwd, encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 });
  const lines = (text) => text.split(/\r?\n/).filter(Boolean);
  const order = new Intl.Collator('en', { sensitivity: 'accent' });
  const head = git('rev-parse', 'HEAD').trim();
  if (!head) throw new Error('HEAD SHA is required.');
  let commits = lines(git('rev-list', '--max-count', String(FALLBACK_RECENT_COUNT), head));
  if (!commits.length) commits = [head];
  for (const commit of commits) {
    const files = lines(git('show', '--name-only', '--pretty=', commit))
      .filter((f) => EXTENSIONS.test(f))
      .filter((f) => !EXCLUDE_PATH_PREFIXES.some((p) => f.toLowerCase().startsWith(p)))
      .filter((f) => !EXCLUDE_FILES.some((x) => x === f.toLowerCase()))
      // a commit that deletes a script lists it too; there is nothing left to run
      .filter((f) => fs.existsSync(path.resolve(cwd, f)))
      .sort(order.compare)
      .filter((f, i, all) => i === 0 || order.compare(all[i - 1], f) !== 0);
    if (files.length) return { selectedCommit: commit, files };
  }
  return { selectedCommit: null, files: [] };
}

function selfTest() {
  const repo = fs.mkdtempSync(path.join(os.tmpdir(), 'latest-scripts-'));
  const git = (...args) => execFileSync('git', ['-c', 'user.name=Test', '-c', 'user.email=test@example.invalid',
    '-c', 'commit.gpgsign=false', '-c', 'core.hooksPath=.git/hooks', ...args], { cwd: repo, encoding: 'utf8' }).trim();
  const commit = (names, remove = []) => {
    for (const name of names) {
      fs.mkdirSync(path.dirname(path.join(repo, name)), { recursive: true });
      fs.appendFileSync(path.join(repo, name), 'x\n');
    }
    for (const name of remove) fs.rmSync(path.join(repo, name));
    git('add', '-A');
    git('commit', '-qm', 'step');
    return git('rev-parse', 'HEAD');
  };
  const check = (select) => {
    git('init', '-q');
    commit(['README.md']);
    assert.deepEqual(select(repo), { selectedCommit: null, files: [] });
    const wanted = commit(['b.sh', 'A.py', 'c.ps1', 'notes.md', 'experience/gui.py',
      'scripts/gh-failure-mail.py', 'scripts/npm-core-publish-tolerant.sh', 'gone.py']);
    commit(['docs.md'], ['gone.py']);
    commit(['experience/only.sh', 'scripts/gh-failure-mail.py']);
    assert.deepEqual(select(repo), { selectedCommit: wanted, files: ['A.py', 'b.sh', 'c.ps1'] });
  };
  try {
    check(selectLatestScriptFiles);
    // Failing control: the same check must reject a selector that ignores the exclusions.
    fs.rmSync(path.join(repo, '.git'), { recursive: true, force: true });
    assert.throws(() => check((cwd) => {
      const real = selectLatestScriptFiles(cwd);
      return { ...real, files: [...real.files, 'experience/gui.py'] };
    }), assert.AssertionError);
  } finally {
    fs.rmSync(repo, { recursive: true, force: true });
  }
  console.log('Latest script selection self-test PASS');
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  if (process.argv[2] === '--self-test') selfTest();
  else console.log(JSON.stringify(selectLatestScriptFiles()));
}
