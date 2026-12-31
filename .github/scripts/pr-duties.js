#!/usr/bin/env node
'use strict';
// pr-duties.js -- does a pull request say where its spec is, which app wrote it and which skill governs it?
// Used by .github/workflows/pr-duties.yml (the sweep, on a schedule). Reads the body as DATA through the API; never checks out or runs code of the request.
//   node pr-duties.js one   REPO NUMBER   exit 1 when a ready request misses a line, and keep one comment on it up to date
//   node pr-duties.js sweep REPO          set the commit status pr-duties on every ready request (for a repository whose own
//                                         Actions do not run); prints counts only, since the repository may be private
// Env: GH_TOKEN. No dependency. Rule text: judge(). Self-test: pr-duties.selftest.js.
const APPS = ['Claude Code', 'Codex', 'ChatGPT', 'Dot', 'Pickle', 'Antigravity', 'Gemini', 'OpenCode', 'WKAppBot', 'Copilot', 'Cursor', 'Genspark'];
const SPEC_PATH = /^(?!\/|[A-Za-z]:|https?:)[\w.@/-]*[\w-]\.[A-Za-z0-9]{1,8}(?:#[^\s]+)?$/;
const SPEC_SKILL = /^(?:wkappbot )?skill (?:read )?([A-Za-z0-9_.-]+)$/i;
const MARK = '<!-- pr-duties -->';
const ROAD = 'https://github.com/kiexpert/wkappbot-sdk/blob/main/android-appbot/README.md#connect-a-model';

// { missing: [text], spec: {kind, value} | null }
function judge(body) {
  const text = String(body || '').replace(/\r\n/g, '\n').replace(/<!--[\s\S]*?-->/g, '');
  let spec = null;
  for (const m of text.matchAll(/^[ \t]*Spec:[ \t]*`?([^`\n]*?)`?[ \t]*$/gim)) {
    const s = SPEC_SKILL.exec(m[1]);
    if (s) { spec = { kind: 'skill', value: s[1] }; break; }
    if (SPEC_PATH.test(m[1])) { spec = { kind: 'path', value: m[1] }; break; }
  }
  const app = [...text.matchAll(/^[ \t]*[-\u2013\u2014][ \t]*([A-Za-z][A-Za-z ]*?)[ \t]*$/gm)]
    .some((m) => APPS.some((a) => a.toLowerCase() === m[1].toLowerCase()));
  const ref = /^[ \t]*Ref:[ \t]*`?wkappbot skill read (?!ID\b)[A-Za-z0-9_.-]+/im.test(text);
  const missing = [];
  if (!spec) missing.push('`Spec: PATH` or `Spec: skill ID` -- the document that says what this change must and must not do');
  if (!app) missing.push('`- App Name` -- the app that wrote it (' + APPS.join(', ') + ')');
  if (!ref) missing.push('`Ref: wkappbot skill read ID` -- the skill that governs this change');
  return { missing, spec };
}

function commentFor(missing) {
  if (!missing.length) return MARK + '\nPR duties: all three lines are there. Thank you.';
  return [MARK, '**This pull request is on hold: its description misses ' + missing.length + ' of 3 lines.**', '',
    ...missing.map((m) => '- ' + m), '',
    'Edit the description, each line alone on its own line; this check runs again by itself.', '',
    'Do you work without the AppBot harness? Connect your AI to the AppBot app and use its tools: it opens the right skill, '
    + 'checks the request before it is sent, and spares you this round trip. How to connect: ' + ROAD].join('\n');
}

async function api(path, method, data) {
  const r = await fetch('https://api.github.com/' + path, {
    method: method || 'GET',
    headers: { authorization: 'Bearer ' + process.env.GH_TOKEN, accept: 'application/vnd.github+json', 'user-agent': 'pr-duties' },
    body: data ? JSON.stringify(data) : undefined,
  });
  if (r.status === 404) return null;
  if (!r.ok) throw new Error((method || 'GET') + ' answered ' + r.status);
  return r.status === 204 ? {} : r.json();
}

const isBot = (pr) => !!pr.user && pr.user.type === 'Bot';

// judge() plus: a spec path must exist at the head of the request.
async function judgePr(repo, pr, call) {
  const v = judge(pr.body);
  if (v.spec && v.spec.kind === 'path') {
    const file = v.spec.value.split('#')[0].split('/').map(encodeURIComponent).join('/');
    const at = await call('repos/' + repo + '/contents/' + file + '?ref=' + pr.head.sha);
    if (!at) v.missing.unshift('`Spec:` names `' + v.spec.value + '`, and this branch holds no such file');
  }
  return v;
}

async function one(repo, number, call) {
  const pr = await call('repos/' + repo + '/pulls/' + number);
  if (!pr) throw new Error('pull request not found');
  if (pr.draft || isBot(pr)) { console.log('pr-duties: ' + (pr.draft ? 'draft' : 'bot') + ', not judged'); return 0; }
  const v = await judgePr(repo, pr, call);
  let old = null;
  for (let page = 1; !old; page++) {
    const list = (await call('repos/' + repo + '/issues/' + number + '/comments?per_page=100&page=' + page)) || [];
    old = list.find((c) => String(c.body).startsWith(MARK) && c.user && c.user.type === 'Bot') || null;
    if (list.length < 100) break;
  }
  const text = commentFor(v.missing);
  if (old) { if (old.body !== text) await call('repos/' + repo + '/issues/comments/' + old.id, 'PATCH', { body: text }); }
  else if (v.missing.length) await call('repos/' + repo + '/issues/' + number + '/comments', 'POST', { body: text });
  for (const m of v.missing) console.log('::error title=PR description::' + m);
  console.log('pr-duties: ' + (v.missing.length ? 'HOLD, ' + v.missing.length + ' missing' : 'complete'));
  return v.missing.length ? 1 : 0;
}

// The name of a missing line in a commit status (140 characters at most).
const shortName = (text) => (text.startsWith('`Spec:` names') ? 'an existing Spec file'
  : text.startsWith('`Spec:') ? 'Spec:' : text.startsWith('`- App') ? '- App Name' : 'Ref:');

async function sweep(repo, call) {
  const n = { ready: 0, hold: 0, set: 0 };
  for (let page = 1; ; page++) {
    const list = (await call('repos/' + repo + '/pulls?state=open&per_page=100&page=' + page)) || [];
    for (const pr of list) {
      if (pr.draft || isBot(pr)) continue;
      n.ready++;
      const v = await judgePr(repo, pr, call);
      if (v.missing.length) n.hold++;
      const state = v.missing.length ? 'failure' : 'success';
      const description = v.missing.length
        ? 'HOLD: the description lacks ' + v.missing.map(shortName).join(', ') : 'spec, app and skill named';
      const all = (await call('repos/' + repo + '/commits/' + pr.head.sha + '/statuses?per_page=100')) || [];
      const last = all.find((s) => s.context === 'pr-duties');
      if (last && last.state === state && last.description === description) continue;
      await call('repos/' + repo + '/statuses/' + pr.head.sha, 'POST', { state, context: 'pr-duties', description, target_url: ROAD });
      n.set++;
    }
    if (list.length < 100) break;
  }
  console.log('pr-duties sweep: ready ' + n.ready + ', on hold ' + n.hold + ', statuses set ' + n.set);
  return 0;
}

module.exports = { judge, commentFor, judgePr, one, sweep, MARK, APPS, ROAD };

if (require.main === module) {
  const [mode, repo, number] = process.argv.slice(2);
  const good = /^[\w.-]+\/[\w.-]+$/.test(repo || '') && (mode === 'sweep' || (mode === 'one' && /^\d+$/.test(number || '')));
  if (!good || !process.env.GH_TOKEN) { console.log('usage: GH_TOKEN=... pr-duties.js one REPO NUMBER | sweep REPO'); process.exit(2); }
  (mode === 'one' ? one(repo, number, api) : sweep(repo, api))
    .then((rc) => { process.exitCode = rc; }, (e) => { console.log('pr-duties: ' + e.message); process.exitCode = 1; });
}
