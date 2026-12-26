#!/usr/bin/env node
// Steps of daily-market-triad.yml: teaser | issue | body | publish | promote | summary.
// --self-test runs them against a stand-in gh in a temporary directory.
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import assert from 'node:assert/strict';
import { fileURLToPath } from 'node:url';

const DEFAULT_QUESTION = "Analyze today's promising sectors and leading stocks using current public news and price context. Keep ranks 1 and 2 private and reveal only the 3rd-place teaser.";
const NO_TEASER = 'The public teaser is unavailable.';
const TEMPLATE = ['# Daily Market Triad Teaser', ...['TEASER', 'STATUS', 'PROMOTION'].flatMap((tag) =>
  ['', `<!-- ${tag}_START -->`, '_Waiting for the next run._', `<!-- ${tag}_END -->`])].join('\n');

const kst = () => new Date(Date.now() + 9 * 3600 * 1000).toISOString();
const kstDate = () => kst().slice(0, 10);
const kstStamp = () => `${kst().slice(0, 10)} ${kst().slice(11, 16)}`;
const blank = (value) => !value || !value.trim();
const question = (env) => (blank(env.QUESTION) ? DEFAULT_QUESTION : env.QUESTION);
const output = (env, line) => fs.appendFileSync(env.GITHUB_OUTPUT, `${line}\n`);
const readSynthesis = () => fs.readFileSync('synthesis.md', 'utf8').replace(/^\uFEFF/, '');

function realGh(args) {
  const result = spawnSync('gh', args, { encoding: 'utf8', stdio: ['ignore', 'pipe', 'inherit'] });
  if (result.error) throw result.error;
  return { status: result.status ?? 1, stdout: result.stdout };
}

function must(gh, args) {
  const result = gh(args);
  if (result.status !== 0) throw new Error(`gh ${args.slice(0, 2).join(' ')} failed (exit ${result.status})`);
  return result.stdout;
}

export function updateSection(body, tag, content) {
  const start = `<!-- ${tag}_START -->`;
  const s = body.indexOf(start);
  const e = body.indexOf(`<!-- ${tag}_END -->`);
  if (s < 0 || e < 0 || e < s) return body;
  return [body.slice(0, s + start.length), content, body.slice(e)].join('\n');
}

export const steps = {
  teaser(env) {
    const match = /^\*\*Public teaser:\*\*\s*(.+)$/m.exec(readSynthesis());
    const teaser = (match && match[1].trim()) || NO_TEASER;
    output(env, `teaser=${teaser}`);
    console.log(`Public teaser: ${teaser}`);
  },

  issue(env, gh) {
    const title = `Daily market triad teaser ${kstDate()} KST`;
    let number = env.ISSUE_NUMBER;
    if (!blank(number)) {
      if (!/^\d+$/.test(number)) throw new Error('public_issue must be a numeric issue number.');
      console.log(`Using explicit issue #${number}`);
    } else {
      const listed = gh(['issue', 'list', '--repo', env.REPO, '--state', 'open', '--search', '"Daily market triad teaser" in:title',
        '--json', 'number,title,createdAt,updatedAt', '--limit', '20']);
      const match = JSON.parse(listed.stdout || '[]')
        .filter((i) => i.title.toLowerCase().startsWith('daily market triad teaser '))
        .sort((a, b) => b.updatedAt.localeCompare(a.updatedAt))[0];
      if (match) {
        number = String(match.number);
        if (match.title.toLowerCase() !== title.toLowerCase()) must(gh, ['issue', 'edit', number, '--repo', env.REPO, '--title', title]);
        console.log(`Reusing daily issue #${number} : ${title}`);
      } else {
        number = must(gh, ['api', '--method', 'POST', `repos/${env.REPO}/issues`, '-f', `title=${title}`, '-f', `body=${TEMPLATE}`, '--jq', '.number']).trim();
        if (!number) throw new Error('failed to create the daily issue');
        console.log(`Created daily issue #${number} : ${title}`);
      }
    }
    output(env, `issue_number=${number}`);
    output(env, `issue_title=${title}`);
  },

  body(env, gh) {
    const stamp = `${kstStamp()} KST`;
    const viewed = gh(['issue', 'view', env.ISSUE_NUMBER, '--repo', env.REPO, '--json', 'body']);
    let body = viewed.stdout.trim() ? JSON.parse(viewed.stdout).body : '';
    if (blank(body) || !body.toLowerCase().includes('<!-- teaser_start -->')) body = TEMPLATE;
    body = updateSection(body, 'TEASER', [`Public teaser: ${env.TEASER ?? ''}`, '', `KST: ${stamp}`].join('\n'));
    body = updateSection(body, 'STATUS', [`KST: ${stamp}`, `Question: ${question(env)}`, `Run: ${env.GITHUB_RUN_ID}`].join('\n'));
    body = updateSection(body, 'PROMOTION', ['Full synthesis promoted to core repo.', `Question: ${question(env)}`, `KST: ${stamp}`].join('\n'));
    const file = path.join(env.RUNNER_TEMP, 'daily-market-triad-body.txt');
    fs.writeFileSync(file, `${body}\n`);
    must(gh, ['issue', 'edit', env.ISSUE_NUMBER, '--repo', env.REPO, '--body-file', file]);
  },

  publish(env, gh) {
    const body = ['Daily market triad teaser.', '', `KST: ${kstStamp()} KST`, '', 'Question:', question(env), '',
      'Public teaser:', env.TEASER ?? '', '', 'The full ranking is kept private in the core repo.'].join('\n');
    if (blank(env.ISSUE_NUMBER)) throw new Error('failed to resolve daily issue');
    must(gh, ['issue', 'comment', env.ISSUE_NUMBER, '--repo', env.REPO, '--body', body]);
  },

  promote(env, gh) {
    if (!env.CORE_REPO || !env.GH_TOKEN) throw new Error('WKAPPBOT_CORE_REPO / WKAPPBOT_CORE_PAT secrets are required.');
    const content = Buffer.from(readSynthesis(), 'utf8').toString('base64');
    const target = `wkappbot.hq/promotions/public-sdk/market-triad/${env.GITHUB_RUN_ID}.md`;
    must(gh, ['api', '--method', 'PUT', `repos/${env.CORE_REPO}/contents/${target}`,
      '-f', 'message=ci: promote market triad synthesis from public sdk [skip ci]', '-f', `content=${content}`, '-f', 'branch=main']);
  },

  summary(env) {
    fs.appendFileSync(env.GITHUB_STEP_SUMMARY, ['## Daily Market Triad Teaser', '', `**KST:** ${kstStamp()}`, '',
      `**Public teaser:** ${env.TEASER ?? ''}`, ''].join('\n'));
  },
};

function selfTest() {
  const before = process.cwd();
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'triad-steps-'));
  try {
    process.chdir(dir);
    const env = { REPO: 'o/r', ISSUE_NUMBER: '', TEASER: 't', QUESTION: ' ', GITHUB_RUN_ID: '7', RUNNER_TEMP: dir,
      GITHUB_OUTPUT: path.join(dir, 'out'), GITHUB_STEP_SUMMARY: path.join(dir, 'sum') };
    fs.writeFileSync('synthesis.md', '\uFEFFx\r\n**Public teaser:**  third place  \r\ny\r\n');
    steps.teaser(env);
    assert.equal(fs.readFileSync('out', 'utf8'), 'teaser=third place\n');
    const calls = [];
    const gh = (args) => {
      calls.push(args);
      if (args[1] === 'list') return { status: 0, stdout: JSON.stringify([{ number: 1, title: 'Daily market triad teaser old', updatedAt: '2026-01-01' },
        { number: 2, title: 'Daily market triad teaser newer', updatedAt: '2026-02-01' }]) };
      if (args[1] === 'view') return { status: 0, stdout: JSON.stringify({ body: `keep\n${TEMPLATE}` }) };
      return { status: 0, stdout: '' };
    };
    steps.issue(env, gh);
    assert.deepEqual(calls.map((c) => c[1]), ['list', 'edit']);
    assert.match(fs.readFileSync('out', 'utf8'), /\nissue_number=2\nissue_title=Daily market triad teaser \d{4}-\d\d-\d\d KST\n$/);
    steps.body({ ...env, ISSUE_NUMBER: '2' }, gh);
    const body = fs.readFileSync('daily-market-triad-body.txt', 'utf8');
    assert.ok(body.startsWith('keep\n# Daily') && body.includes('Public teaser: t\n') && body.includes('Run: 7\n') && !body.includes('_Waiting'));
    steps.publish({ ...env, ISSUE_NUMBER: '2' }, gh);
    assert.ok(calls.at(-1).at(-1).includes(DEFAULT_QUESTION));
    steps.summary(env);
    assert.match(fs.readFileSync('sum', 'utf8'), /\*\*Public teaser:\*\* t\n$/);
    // Failing controls
    assert.throws(() => steps.issue({ ...env, ISSUE_NUMBER: '2; x' }, gh), /numeric/);
    assert.throws(() => steps.publish(env, gh), /resolve daily issue/);
    assert.throws(() => steps.promote(env, gh), /secrets are required/);
    assert.throws(() => steps.publish({ ...env, ISSUE_NUMBER: '2' }, () => ({ status: 1, stdout: '' })), /failed/);
  } finally {
    process.chdir(before);
    fs.rmSync(dir, { recursive: true, force: true });
  }
  console.log('Daily market triad steps self-test PASS');
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const step = process.argv[2];
  if (step === '--self-test') selfTest();
  else if (Object.hasOwn(steps, step)) steps[step](process.env, realGh);
  else {
    console.error(`unknown step: ${step}`);
    process.exitCode = 2;
  }
}
