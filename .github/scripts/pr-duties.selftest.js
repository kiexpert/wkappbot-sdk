'use strict';
// pr-duties.selftest.js -- proves pr-duties.js without a network: the API is a fake that records writes.
// Run: node .github/scripts/pr-duties.selftest.js   Prints RESULT pr-duties N/N, exit 1 on any FAIL.
const fs = require('fs');
const path = require('path');
const d = require('./pr-duties.js');
let pass = 0;
let total = 0;
function ok(name, cond, detail) {
  total++;
  if (cond) pass++;
  console.log((cond ? 'PASS ' : 'FAIL ') + name + (cond ? '' : '  -- ' + JSON.stringify(detail)));
}
const FULL = 'Text\n\nSpec: docs/a.md\n- Pickle\nRef: wkappbot skill read some-skill\n';
const n = (b) => d.judge(b).missing.length;

ok('j1-full', n(FULL) === 0, d.judge(FULL));
ok('j2-crlf', n(FULL.replace(/\n/g, '\r\n')) === 0);
ok('j3-empty-body-misses-three', n('') === 3 && n(null) === 3);
ok('j4-no-spec', n(FULL.replace('docs/a.md', '')) === 1);
ok('j5-spec-none', n(FULL.replace('docs/a.md', 'none')) === 1);
ok('j6-spec-skill', n(FULL.replace('docs/a.md', 'skill my-skill')) === 0);
ok('j7-unknown-app', n(FULL.replace('Pickle', 'Your app name')) === 1);
ok('j8-no-ref', n(FULL.replace(/Ref:.*/, '')) === 1);
ok('j9-lines-inside-a-html-comment-do-not-count', n('<!--\n' + FULL + '-->') === 3);
const template = path.join(__dirname, '..', 'pull_request_template.md');
ok('j10-untouched-template-misses-three', n(fs.readFileSync(template, 'utf8')) === 3, d.judge(fs.readFileSync(template, 'utf8')));

function fake(prs, opts) {
  const o = Object.assign({ files: ['docs/a.md'], comments: [], statuses: [] }, opts);
  const writes = [];
  const call = async (p, method, data) => {
    if (method && method !== 'GET') { writes.push({ p, method, data }); return {}; }
    if (/\/contents\//.test(p)) return o.files.includes(decodeURIComponent(/contents\/([^?]*)/.exec(p)[1])) ? {} : null;
    if (/\/comments\?/.test(p)) return o.comments;
    if (/\/statuses\?/.test(p)) return o.statuses;
    if (/pulls\?state=open/.test(p)) return prs;
    return prs[0];
  };
  return { call, writes };
}
const pr = (body, extra) => Object.assign({ body, draft: false, user: { type: 'User' }, head: { sha: 'a'.repeat(40) } }, extra);
const BOT = { type: 'Bot' };

(async () => {
  let f = fake([pr('nothing')]);
  let rc = await d.one('o/r', 7, f.call);
  ok('o1-incomplete-fails-and-comments-once', rc === 1 && f.writes.length === 1 && f.writes[0].method === 'POST', f.writes);
  ok('o2-comment-names-the-appbot-road', f.writes[0].data.body.includes(d.ROAD) && /AppBot app/.test(f.writes[0].data.body));
  const said = f.writes[0].data.body;
  f = fake([pr('nothing')], { comments: [{ id: 1, body: said, user: BOT }] });
  rc = await d.one('o/r', 7, f.call);
  ok('o3-same-fault-does-not-comment-again', rc === 1 && f.writes.length === 0, f.writes);
  f = fake([pr(FULL)], { comments: [{ id: 1, body: said, user: BOT }] });
  rc = await d.one('o/r', 7, f.call);
  ok('o4-repaired-turns-green-and-edits-the-comment', rc === 0 && f.writes.length === 1 && f.writes[0].method === 'PATCH', f.writes);
  f = fake([pr(FULL)]);
  rc = await d.one('o/r', 7, f.call);
  ok('o5-complete-is-silent', rc === 0 && f.writes.length === 0, f.writes);
  f = fake([pr(FULL)], { files: [] });
  rc = await d.one('o/r', 7, f.call);
  ok('o6-spec-file-that-does-not-exist-fails', rc === 1 && /no such file/.test(f.writes[0].data.body), f.writes);
  f = fake([pr('nothing', { draft: true })]);
  ok('o7-draft-not-judged', (await d.one('o/r', 7, f.call)) === 0 && f.writes.length === 0);
  f = fake([pr('nothing', { user: BOT })]);
  ok('o8-bot-not-judged', (await d.one('o/r', 7, f.call)) === 0 && f.writes.length === 0);
  f = fake([pr('nothing')], { comments: [{ id: 1, body: said, user: { type: 'User' } }] });
  await d.one('o/r', 7, f.call);
  ok('o9-a-person-quoting-the-mark-is-not-our-comment', f.writes.length === 1 && f.writes[0].method === 'POST', f.writes);

  f = fake([pr('nothing'), pr(FULL), pr('x', { draft: true })]);
  await d.sweep('o/r', f.call);
  ok('s1-sweep-sets-one-status-per-ready-request', f.writes.map((w) => w.data.state).join() === 'failure,success', f.writes);
  ok('s2-description-fits-the-140-limit', f.writes.every((w) => w.data.description.length <= 140));
  const same = [{ context: 'pr-duties', state: 'failure', description: f.writes[0].data.description }];
  f = fake([pr('nothing')], { statuses: same });
  await d.sweep('o/r', f.call);
  ok('s3-unchanged-status-is-not-written-again', f.writes.length === 0, f.writes);
  // This repository's own requests: judged by the scheduled sweep, the status text names what is missing.
  f = fake([pr('')]);
  await d.sweep('kiexpert/wkappbot-sdk', f.call);
  ok('s4-sdk-request-with-no-lines-is-marked-on-its-head', f.writes.length === 1 && f.writes[0].p === 'repos/kiexpert/wkappbot-sdk/statuses/' + 'a'.repeat(40)
    && f.writes[0].data.state === 'failure' && f.writes[0].data.description === 'HOLD: the description lacks Spec:, - App Name, Ref:', f.writes);
  f = fake([pr(FULL.replace(/Ref:.*/, ''))]);
  await d.sweep('kiexpert/wkappbot-sdk', f.call);
  ok('s5-status-names-only-the-missing-line', f.writes[0].data.description === 'HOLD: the description lacks Ref:', f.writes);
  f = fake([pr(FULL)], { files: [] });
  await d.sweep('kiexpert/wkappbot-sdk', f.call);
  ok('s6-status-names-a-spec-file-that-does-not-exist', f.writes[0].data.description === 'HOLD: the description lacks an existing Spec file', f.writes);
  const flow = fs.readFileSync(path.join(__dirname, '..', 'workflows', 'pr-duties.yml'), 'utf8').replace(/\r\n/g, '\n').replace(/^\s*#.*$/gm, '');
  ok('w1-the-schedule-sweeps-this-repository-with-status-rights', /statuses: write/.test(flow) && /pr-duties\.js sweep "\$GITHUB_REPOSITORY"/.test(flow), flow);
  ok('w2-no-trigger-that-cannot-start-and-no-checkout-of-a-request', !/pull_request_target|ref:/.test(flow), flow);
  console.log('RESULT pr-duties ' + pass + '/' + total);
  process.exitCode = pass === total ? 0 : 1;
})();
