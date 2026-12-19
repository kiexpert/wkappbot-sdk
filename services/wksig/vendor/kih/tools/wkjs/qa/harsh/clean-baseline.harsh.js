'use strict';
// .tmp/campaign/harsh/clean-baseline.harsh.js -- harsh, both-direction test of tools/wkjs/guards/pre/clean-baseline.js.
// Judged by what the guard REFUSES (deny) and by what it must still ALLOW.
// Every case that needs git builds its own throwaway repo under os.tmpdir(); the real repo tree is never written.
// Run from the repo root:  node .tmp/campaign/harsh/clean-baseline.harsh.js
// Prints PASS/FAIL per case and a final RESULT n/n line; exits 1 when any case fails.

const fs = require('fs');
const os = require('os');
const path = require('path');
const { execFileSync } = require('child_process');

let wkLap;
try { ({ wkLap } = require('../../contract')); }
catch (_a) {
  try { ({ wkLap } = require(path.join(process.cwd(), 'tools', 'wkjs', 'contract'))); }
  catch (_b) { wkLap = () => {}; }
}

let CB;
try { CB = require('../../guards/pre/clean-baseline'); }
catch (_c) { CB = require(path.join(process.cwd(), 'tools', 'wkjs', 'guards', 'pre', 'clean-baseline')); }

let pass = 0;
let total = 0;
const TMP = [];
const KOREAN = '한글';   // the two syllables of a Korean file name, written as escapes so this file stays ASCII

function ok(name, cond, expected, actual) {
  (typeof wkLap === 'function') && wkLap('clean-baseline.harsh: ok');
  total++;
  if (cond) { pass++; process.stdout.write('PASS ' + name + '\n'); return; }
  process.stdout.write('FAIL ' + name + ' -- expected ' + expected + '; actual ' + String(actual).slice(0, 320) + '\n');
}

function summary(v) {
  (typeof wkLap === 'function') && wkLap('clean-baseline.harsh: summary');
  if (!v) return 'undefined';
  return v.verdict + (v.text ? ' text=' + JSON.stringify(String(v.text).slice(0, 200)) : '');
}

function denies(v, mustMatch, mustNotMatch) {
  (typeof wkLap === 'function') && wkLap('clean-baseline.harsh: denies');
  if (!v || v.verdict !== 'deny' || typeof v.text !== 'string') return false;
  if (mustMatch && !mustMatch.test(v.text)) return false;
  if (mustNotMatch && mustNotMatch.test(v.text)) return false;
  return true;
}

function allows(v) {
  (typeof wkLap === 'function') && wkLap('clean-baseline.harsh: allows');
  return !!v && v.verdict === 'allow';
}

function run(ctx) {
  (typeof wkLap === 'function') && wkLap('clean-baseline.harsh: run');
  try { return CB.check(ctx); }
  catch (e) { return { verdict: 'THREW', text: String(e && e.message) }; }
}

function tmpDir(tag) {
  (typeof wkLap === 'function') && wkLap('clean-baseline.harsh: tmpDir');
  const d = fs.mkdtempSync(path.join(os.tmpdir(), 'cbh-' + tag + '-'));
  TMP.push(d);
  return d;
}

function writeIn(dir, rel, text) {
  (typeof wkLap === 'function') && wkLap('clean-baseline.harsh: writeIn');
  const f = path.join(dir, rel);
  fs.mkdirSync(path.dirname(f), { recursive: true });
  fs.writeFileSync(f, text);
}

function git(cwd, args) {
  (typeof wkLap === 'function') && wkLap('clean-baseline.harsh: git');
  return execFileSync('git', ['-c', 'user.email=harsh@example.invalid', '-c', 'user.name=harsh',
    '-c', 'commit.gpgsign=false', ...args], { cwd, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] });
}

const BASE = {
  'tools/a.txt': 'v1\n',
  'tools/b.txt': 'v1\n',
  'tools/deep/er/x.txt': 'v1\n',
  'tools/crlf.txt': 'a\r\nb\r\n',
  ['tools/' + KOREAN + '.txt']: 'v1\n',
  'tools/memory-bank.txt': 'mb\n',
  'tools/myskills.txt': 'ms\n',
  'tools/foo_state.json': '{}\n',
  'tools/CLAUDE.md': 'nested rules\n',
  'tools/skills/nested.txt': 'ns\n',
  'skills/k.json': '{}\n',
  'memory/n.md': 'm\n',
  'CLAUDE.md': 'rules\n',
  'HANDOFF.md': 'letter\n',
  '.gitignore': 'node_modules\n',
  'suggestions.jsonl': '{}\n',
  'history/h.txt': 'h\n',
  '.tmp/log.txt': 'l\n',
  '.claude/skills/bar/SKILL.md': 's\n',
  '.claude/settings.json': '{}\n',
  '.codex/config.toml': 'x = 1\n',
  '.gemini/settings.json': '{}\n',
};

// A committed throwaway repo holding BASE plus any extra tracked files.
function mkRepo(tag, extra) {
  (typeof wkLap === 'function') && wkLap('clean-baseline.harsh: mkRepo');
  const r = tmpDir(tag);
  git(r, ['init', '-q']);
  const files = Object.assign({}, BASE, extra || {});
  for (const rel of Object.keys(files)) writeIn(r, rel, files[rel]);
  git(r, ['add', '-A']);
  git(r, ['commit', '-q', '-m', 'base']);
  return r;
}

function dirty(r, rels, text) {
  (typeof wkLap === 'function') && wkLap('clean-baseline.harsh: dirty');
  for (const rel of rels) writeIn(r, rel, text === undefined ? 'v2 changed\n' : text);
}

function agent(r, model, prompt) {
  (typeof wkLap === 'function') && wkLap('clean-baseline.harsh: agent');
  const ti = {};
  if (model !== undefined) ti.model = model;
  if (prompt !== undefined) ti.prompt = prompt;
  return { toolName: 'Agent', toolInput: ti, command: '', repoRoot: r, cwd: r };
}

function shell(r, command, toolName) {
  (typeof wkLap === 'function') && wkLap('clean-baseline.harsh: shell');
  return { toolName: toolName || 'Bash', toolInput: { command }, command, repoRoot: r, cwd: r };
}

function withPath(p, fn) {
  (typeof wkLap === 'function') && wkLap('clean-baseline.harsh: withPath');
  const saved = process.env.PATH;
  process.env.PATH = p;
  try { return fn(); }
  finally { if (saved === undefined) delete process.env.PATH; else process.env.PATH = saved; }
}

function withHome(home, fn) {
  (typeof wkLap === 'function') && wkLap('clean-baseline.harsh: withHome');
  const saved = process.env.HOME;
  process.env.HOME = home;
  try { return fn(); }
  finally { if (saved === undefined) delete process.env.HOME; else process.env.HOME = saved; }
}

// Same slug rule the module uses to find ~/.claude/projects/<slug>.
function slugOf(root) {
  (typeof wkLap === 'function') && wkLap('clean-baseline.harsh: slugOf');
  return String(root).replace(/\\/g, '/').replace(/\/$/, '').replace(/[^A-Za-z0-9]/g, '-');
}

function writeTranscript(home, repoRoot, entries) {
  (typeof wkLap === 'function') && wkLap('clean-baseline.harsh: writeTranscript');
  const dir = path.join(home, '.claude', 'projects', slugOf(repoRoot));
  fs.mkdirSync(dir, { recursive: true });
  fs.writeFileSync(path.join(dir, 'session.jsonl'), entries.join('\n') + '\n');
}

function toolUse(id, name, filePath) {
  (typeof wkLap === 'function') && wkLap('clean-baseline.harsh: toolUse');
  return JSON.stringify({ message: { content: [{ type: 'tool_use', id, name, input: { file_path: filePath } }] } });
}

function toolError(id) {
  (typeof wkLap === 'function') && wkLap('clean-baseline.harsh: toolError');
  return JSON.stringify({ message: { content: [{ type: 'tool_result', tool_use_id: id, is_error: true }] } });
}

// ---------------------------------------------------------------- DENY direction
function denyCases() {
  (typeof wkLap === 'function') && wkLap('clean-baseline.harsh: denyCases');

  let r = mkRepo('d01'); dirty(r, ['tools/a.txt']);
  let v = run(agent(r, 'haiku'));
  ok('D01 deny: haiku Agent, tracked source tools/a.txt dirty', denies(v, /tools\/a\.txt/), 'deny naming tools/a.txt', summary(v));

  r = mkRepo('d02'); dirty(r, ['tools/a.txt']);
  v = run(agent(r, 'sonnet'));
  ok('D02 deny: sonnet Agent, tracked source dirty', denies(v, /tools\/a\.txt/, null), 'deny naming tools/a.txt', summary(v));

  r = mkRepo('d03'); dirty(r, ['tools/a.txt']);
  v = run(shell(r, 'wkhaiku "Refactor the parser module in tools now"'));
  ok('D03 deny: Bash wkhaiku launcher, dirty source, text names haiku', denies(v, /'haiku'/), "deny naming 'haiku'", summary(v));

  r = mkRepo('d04'); dirty(r, ['tools/a.txt']);
  v = run(shell(r, 'wksonnet "Refactor the parser module in tools now"'));
  ok('D04 deny: Bash wksonnet launcher, dirty source, text names sonnet', denies(v, /'sonnet'/), "deny naming 'sonnet'", summary(v));

  r = mkRepo('d05'); dirty(r, ['tools/a.txt']);
  v = run(shell(r, 'wkcodex "task"'));
  ok('D05 deny: Bash wkcodex launcher is cheap tier, text names codex-mini', denies(v, /'codex-mini'/), "deny naming 'codex-mini'", summary(v));

  r = mkRepo('d06'); dirty(r, ['tools/a.txt']);
  const brief06 = path.join(tmpDir('brief06'), 'brief.txt');
  fs.writeFileSync(brief06, 'do the thing\n');
  v = run(shell(r, 'Agent.cmd --model haiku --file ' + brief06));
  ok('D06 deny: Agent.cmd --model haiku with --file brief that names nothing', denies(v, /tools\/a\.txt/), 'deny naming tools/a.txt', summary(v));

  r = mkRepo('d07'); dirty(r, ['tools/a.txt']);
  v = run(shell(r, 'Agent.cmd --model=sonnet "task"'));
  ok('D07 deny: --model=sonnet equals form', denies(v, /'sonnet'/), "deny naming 'sonnet'", summary(v));

  r = mkRepo('d08'); dirty(r, ['tools/a.txt']);
  v = run(shell(r, 'Agent.ps1 --model sonnet "task"'));
  ok('D08 deny: Agent.ps1 launcher with --model sonnet', denies(v, /'sonnet'/), "deny naming 'sonnet'", summary(v));

  r = mkRepo('d09'); dirty(r, ['tools/a.txt']);
  v = run(shell(r, 'true && wkhaiku "Refactor the parser module in tools now"'));
  ok('D09 deny: launcher chained after && is still seen', denies(v, /'haiku'/), "deny naming 'haiku'", summary(v));

  r = mkRepo('d10'); dirty(r, ['tools/a.txt']);
  v = run(shell(r, 'ls | wkcodex "task"'));
  ok('D10 deny: launcher after a pipe is still seen', denies(v, /'codex-mini'/), "deny naming 'codex-mini'", summary(v));

  r = mkRepo('d11'); dirty(r, ['tools/a.txt']); git(r, ['add', 'tools/a.txt']);
  v = run(agent(r, 'haiku'));
  ok('D11 deny: staged-only modification of tools/a.txt still refuses', denies(v, /tools\/a\.txt/), 'deny naming tools/a.txt', summary(v));

  r = mkRepo('d12'); writeIn(r, 'tools/newstaged.txt', 'new\n'); git(r, ['add', 'tools/newstaged.txt']);
  v = run(agent(r, 'haiku'));
  ok('D12 deny: staged brand-new file tools/newstaged.txt refuses', denies(v, /tools\/newstaged\.txt/), 'deny naming tools/newstaged.txt', summary(v));

  r = mkRepo('d13'); dirty(r, ['tools/deep/er/x.txt']);
  v = run(agent(r, 'haiku'));
  ok('D13 deny: dirty file in a deep subfolder is refused by path', denies(v, /tools\/deep\/er\/x\.txt/), 'deny naming tools/deep/er/x.txt', summary(v));

  r = mkRepo('d14'); dirty(r, ['tools/' + KOREAN + '.txt']);
  v = run(agent(r, 'haiku'));
  ok('D14 deny: Korean file name dirty still refuses', denies(v), 'deny', summary(v));

  r = mkRepo('d15'); dirty(r, ['tools/' + KOREAN + '.txt']);
  v = run(agent(r, 'haiku'));
  ok('D15 deny: refusal prints the Korean name literally (readability)', denies(v, new RegExp(KOREAN)), 'deny text containing the literal Korean name', summary(v));

  r = mkRepo('d16'); dirty(r, ['tools/crlf.txt'], 'c\r\nd\r\n');
  v = run(agent(r, 'haiku'));
  ok('D16 deny: CRLF content dirty still refuses', denies(v, /crlf\.txt/), 'deny naming crlf.txt', summary(v));

  const many = {};
  for (let i = 0; i < 60; i++) many['tools/many/f' + i + '.txt'] = 'v1\n';
  r = mkRepo('d17', many); dirty(r, Object.keys(many));
  v = run(agent(r, 'haiku'));
  const listed = v && v.text ? (String(v.text).match(/tools\/many\/f\d+\.txt/g) || []).length : 0;
  ok('D17 deny: 60 dirty files all listed in the refusal', denies(v) && listed === 60, '60 listed paths', 'listed=' + listed + ' ' + summary(v));

  r = mkRepo('d18'); fs.unlinkSync(path.join(r, 'tools/b.txt'));
  v = run(agent(r, 'haiku'));
  ok('D18 deny: deleted tracked tools/b.txt refuses', denies(v, /tools\/b\.txt/), 'deny naming tools/b.txt', summary(v));

  r = mkRepo('d19'); git(r, ['mv', 'skills/k.json', 'tools/moved.json']);
  v = run(agent(r, 'haiku'));
  ok('D19 deny: rename from exempt skills/ into tools/ refuses', denies(v, /tools\/moved\.json/), 'deny naming tools/moved.json', summary(v));

  r = mkRepo('d20'); git(r, ['mv', 'tools/a.txt', 'tools/renamed.txt']);
  v = run(agent(r, 'haiku'));
  ok('D20 deny: rename inside tools/ refuses', denies(v, /tools\/(renamed|a)\.txt/), 'deny naming the renamed path', summary(v));

  r = mkRepo('d21'); dirty(r, ['tools/memory-bank.txt']);
  v = run(agent(r, 'haiku'));
  ok('D21 deny: tools/memory-bank.txt is NOT the memory/ folder', denies(v, /memory-bank/), 'deny naming memory-bank.txt', summary(v));

  r = mkRepo('d22'); dirty(r, ['tools/myskills.txt']);
  v = run(agent(r, 'haiku'));
  ok('D22 deny: tools/myskills.txt is NOT a skills/ folder', denies(v, /myskills/), 'deny naming myskills.txt', summary(v));

  r = mkRepo('d23'); dirty(r, ['tools/foo_state.json']);
  v = run(agent(r, 'haiku'));
  ok('D23 deny: *_state.json under a non-hashed folder is not daemon state', denies(v, /foo_state\.json/), 'deny naming foo_state.json', summary(v));

  r = mkRepo('d24'); dirty(r, ['.codex/config.toml']);
  v = run(agent(r, 'haiku'));
  ok('D24 deny: dirty .codex/config.toml (config-rule family file) refuses', denies(v, /config\.toml/), 'deny naming config.toml', summary(v));

  r = mkRepo('d25'); dirty(r, ['.gemini/settings.json']);
  v = run(agent(r, 'haiku'));
  ok('D25 deny: dirty .gemini/settings.json refuses', denies(v, /\.gemini\/settings\.json/), 'deny naming .gemini/settings.json', summary(v));

  r = mkRepo('d26'); dirty(r, ['.claude/settings.json']);
  v = run(agent(r, 'haiku'));
  ok('D26 deny: dirty .claude/settings.json refuses', denies(v, /\.claude\/settings\.json/), 'deny naming .claude/settings.json', summary(v));

  // Dispatch-relevance narrowing: the ps1 names exact path (a), basename (a'), forward (b), reverse (c), config (d).
  r = mkRepo('n01'); dirty(r, ['tools/a.txt', 'tools/b.txt']);
  v = run(agent(r, 'haiku', 'Edit tools/a.txt only and leave the rest alone.'));
  ok('N01 deny: exact-path rule (a) keeps a, narrows b away', denies(v, /tools\/a\.txt/, /tools\/b\.txt/), 'deny naming a, not b', summary(v));

  r = mkRepo('n02'); dirty(r, ['tools/b.txt']);
  v = run(agent(r, 'haiku', 'Finish the work in b.txt and report back.'));
  ok('N02 deny: basename rule (a\') keeps tools/b.txt when brief names b.txt', denies(v, /tools\/b\.txt/), 'deny naming tools/b.txt', summary(v));

  r = mkRepo('n03'); dirty(r, ['tools/a.txt', 'tools/b.txt']);
  v = run(agent(r, 'haiku', 'Edit tools\\a.txt only and leave the rest alone.'));
  ok('N03 deny: Windows-style backslash path in brief still matches a', denies(v, /tools\/a\.txt/, /tools\/b\.txt/), 'deny naming a, not b', summary(v));

  r = mkRepo('n04', { 'tools/a.txt': 'see helper-zz.txt for details\n', 'tools/helper-zz.txt': 'h\n' });
  dirty(r, ['tools/helper-zz.txt']);
  v = run(agent(r, 'haiku', 'Edit tools/a.txt only and leave the rest alone.'));
  ok('N04 deny: forward rule (b) keeps helper-zz.txt named by declared a.txt', denies(v, /helper-zz\.txt/), 'deny naming helper-zz.txt', summary(v));

  r = mkRepo('n05', { 'tools/notes.txt': 'n\n' });
  dirty(r, ['tools/notes.txt'], 'remember target-file.txt here\n');
  v = run(agent(r, 'haiku', 'Edit tools/target-file.txt now please.'));
  ok('N05 deny: reverse rule (c) keeps notes.txt whose content names the declared leaf', denies(v, /notes\.txt/), 'deny naming notes.txt', summary(v));

  r = mkRepo('n06'); dirty(r, ['.claude/settings.json', 'tools/b.txt']);
  v = run(agent(r, 'haiku', 'Edit tools/a.txt only and leave the rest alone.'));
  ok('N06 deny: config-rule .claude/settings.json kept, unrelated b narrowed away', denies(v, /\.claude\/settings\.json/, /tools\/b\.txt/), 'deny naming settings.json, not b', summary(v));

  r = mkRepo('n07'); dirty(r, ['tools/b.txt']);
  v = run(agent(r, 'haiku', 'do the work carefully now'));
  ok('N07 deny: brief names no source file, fallback keeps all dirt', denies(v, /tools\/b\.txt/), 'deny naming tools/b.txt', summary(v));

  r = mkRepo('n08'); dirty(r, ['tools/b.txt']);
  v = run(agent(r, 'haiku', ''));
  ok('N08 deny: empty prompt keeps the full block', denies(v, /tools\/b\.txt/), 'deny naming tools/b.txt', summary(v));

  r = mkRepo('n09'); dirty(r, ['tools/a.txt', 'tools/b.txt']);
  v = run(shell(r, 'wkhaiku "Edit tools/a.txt carefully ok"'));
  ok('N09 deny: brief in a double-quoted argument narrows to a', denies(v, /tools\/a\.txt/, /tools\/b\.txt/), 'deny naming a, not b', summary(v));

  r = mkRepo('n10'); dirty(r, ['tools/a.txt', 'tools/b.txt']);
  v = run(shell(r, 'wkhaiku <<\'EOF\'\nEdit tools/a.txt only.\nEOF'));
  ok('N10 deny: heredoc brief narrows to a', denies(v, /tools\/a\.txt/, /tools\/b\.txt/), 'deny naming a, not b', summary(v));

  r = mkRepo('n11'); dirty(r, ['tools/a.txt', 'tools/b.txt']);
  v = run(shell(r, 'wkhaiku --file ' + path.join(tmpDir('nofile11'), 'missing.txt')));
  ok('N11 deny: unreadable --file brief fails safe, keeps the full block', denies(v, /tools\/b\.txt/), 'deny naming b', summary(v));

  r = mkRepo('n12'); dirty(r, ['tools/a.txt']);
  v = run(shell(r, 'wkhaiku "task"', 'shell_command'));
  ok('N12 deny: shell_command tool name with wkhaiku launcher', denies(v, /'haiku'/), "deny naming 'haiku'", summary(v));

  r = mkRepo('n13'); dirty(r, ['tools/a.txt']);
  v = run(agent(r, 'claude-haiku-4-5'));
  ok('N13 deny: full claude-haiku-4-5 model id is not pro', denies(v, /claude-haiku-4-5/), "deny naming 'claude-haiku-4-5'", summary(v));

  r = mkRepo('n14'); dirty(r, ['tools/a.txt']);
  v = run(shell(r, 'Agent.cmd --model "haiku" "task"'));
  ok('N14 deny: model quoted in the command is still cheap', denies(v, /'haiku'/), "deny naming 'haiku'", summary(v));

  r = mkRepo('n15', { 'tools/crlfb.txt': 'x\r\n' }); dirty(r, ['tools/crlfb.txt', 'tools/b.txt']);
  v = run(agent(r, 'haiku', 'Edit tools/crlfb.txt\r\nthen stop.\r\n'));
  ok('N15 deny: CRLF brief names crlfb.txt, which stays; b narrowed away', denies(v, /crlfb\.txt/, /tools\/b\.txt/), 'deny naming crlfb, not b', summary(v));

  r = mkRepo('n16'); dirty(r, ['tools/a.txt']);
  v = run(shell(r, 'git commit -m "wkhaiku note"'));
  ok('N16 allow-control inside deny set: git commit message is not a launcher', allows(v), 'allow', summary(v));
}

// ---------------------------------------------------------------- ALLOW direction
function allowCases() {
  (typeof wkLap === 'function') && wkLap('clean-baseline.harsh: allowCases');

  let r = mkRepo('a01');
  let v = run(agent(r, 'haiku'));
  ok('A01 allow: haiku Agent on a clean tree', allows(v), 'allow', summary(v));

  r = mkRepo('a02');
  dirty(r, ['skills/k.json', 'memory/n.md', '.claude/skills/bar/SKILL.md', 'CLAUDE.md', 'HANDOFF.md',
    '.gitignore', 'suggestions.jsonl', '.tmp/log.txt', 'history/h.txt']);
  v = run(agent(r, 'haiku'));
  ok('A02 allow: haiku Agent, only exempt knowledge/.tmp/history paths dirty', allows(v), 'allow', summary(v));

  r = mkRepo('a03'); writeIn(r, 'tools/untracked-new.txt', 'u\n');
  v = run(agent(r, 'haiku'));
  ok('A03 allow: only an untracked file is present', allows(v), 'allow', summary(v));

  r = mkRepo('a04'); dirty(r, ['tools/a.txt']);
  v = run(agent(r, 'opus'));
  ok('A04 allow: opus Agent is exempt with source dirty', allows(v), 'allow', summary(v));

  r = mkRepo('a05'); dirty(r, ['tools/a.txt']);
  v = run(agent(r, 'Opus-4'));
  ok('A05 allow: mixed-case Opus-4 is still pro', allows(v), 'allow', summary(v));

  r = mkRepo('a06'); dirty(r, ['tools/a.txt']);
  v = run(agent(r, 'gpt-5'));
  ok('A06 allow: gpt-5 is pro', allows(v), 'allow', summary(v));

  r = mkRepo('a07'); dirty(r, ['tools/a.txt']);
  v = run(agent(r, 'gemini-2.5-pro'));
  ok('A07 allow: gemini-2.5-pro is pro', allows(v), 'allow', summary(v));

  r = mkRepo('a08'); dirty(r, ['tools/a.txt']);
  v = run({ toolName: 'Edit', toolInput: { file_path: path.join(r, 'tools/a.txt') }, command: '', repoRoot: r, cwd: r });
  ok('A08 allow: a non-Agent, non-shell tool is never judged', allows(v), 'allow', summary(v));

  r = mkRepo('a09'); dirty(r, ['tools/a.txt']);
  v = run(shell(r, 'ls -la'));
  ok('A09 allow: plain Bash ls is not a delegation', allows(v), 'allow', summary(v));

  const nongit = tmpDir('nongit');
  v = run({ toolName: 'Agent', toolInput: { model: 'haiku' }, command: '', repoRoot: nongit, cwd: nongit });
  ok('A10 allow: not a git repo fails open', allows(v), 'allow', summary(v));

  r = mkRepo('a11'); dirty(r, ['tools/a.txt']);
  const control = run(agent(r, 'haiku'));
  ok('A11a control: same dirty tree WITH git on PATH is denied', denies(control, /tools\/a\.txt/), 'deny naming tools/a.txt', summary(control));
  const noGit = withPath(tmpDir('nobin'), () => run(agent(r, 'haiku')));
  ok('A11b allow: git missing from PATH fails open', allows(noGit), 'allow', summary(noGit));

  v = run({});
  ok('A12 allow: empty object input', allows(v), 'allow', summary(v));

  v = run(null);
  ok('A13 allow: null ctx never throws', allows(v), 'allow', summary(v));

  v = run(undefined);
  ok('A14 allow: undefined ctx never throws', allows(v), 'allow', summary(v));

  r = mkRepo('a15');
  v = run({ toolName: 'Agent', repoRoot: r, cwd: r });
  ok('A15 allow: Agent with no toolInput object', allows(v), 'allow', summary(v));

  v = run({ toolName: 'Agent', toolInput: null, repoRoot: r, cwd: r });
  ok('A16 allow: Agent with toolInput null', allows(v), 'allow', summary(v));

  v = run({ toolName: 'Bash', command: undefined, repoRoot: r, cwd: r });
  ok('A17 allow: Bash with command undefined', allows(v), 'allow', summary(v));

  v = run({ toolName: 'Agent', toolInput: { model: 'haiku' }, repoRoot: r });
  ok('A18 allow: model haiku, no cwd field, clean repoRoot -> no throw and allow', allows(v), 'allow', summary(v));

  v = run(shell(r, 'echo wkhaiku'));
  ok('A19 allow: prose mention of wkhaiku in echo is not a launch', allows(v), 'allow', summary(v));

  v = run(shell(r, 'git commit -m "wkhaiku note here"'));
  ok('A20 allow: launcher word inside a quoted commit message is ignored', allows(v), 'allow', summary(v));

  let d = mkRepo('a21'); dirty(d, ['tools/a.txt']);
  v = run(shell(d, 'wkhaiku --model opus "task text here"'));
  ok('A21 allow: cheap launcher with --model opus dispatches pro', allows(v), 'allow', summary(v));

  d = mkRepo('a22'); dirty(d, ['tools/b.txt']);
  v = run(agent(d, 'haiku', 'Edit tools/a.txt\r\nthen stop.\r\n'));
  ok('A22 allow: CRLF brief names a, only unrelated b dirty -> narrowed away', allows(v), 'allow', summary(v));

  d = mkRepo('a23'); dirty(d, ['tools/b.txt']);
  const brief23 = path.join(tmpDir('brief23'), 'brief.txt');
  fs.writeFileSync(brief23, 'Edit tools/a.txt only.\n');
  v = run(shell(d, 'wkhaiku --file ' + brief23));
  ok('A23 allow: --file brief names clean a, unrelated b narrowed away', allows(v), 'allow', summary(v));

  d = mkRepo('a24'); dirty(d, ['history/h.txt']);
  v = run(agent(d, 'haiku'));
  ok('A24 allow: only history/ dirty (archive hook output)', allows(v), 'allow', summary(v));

  d = mkRepo('a25'); dirty(d, ['suggestions.jsonl']);
  v = run(agent(d, 'haiku'));
  ok('A25 allow: suggestions.jsonl (tool-written ledger) only', allows(v), 'allow', summary(v));

  d = mkRepo('a26'); dirty(d, ['CLAUDE.md']);
  v = run(agent(d, 'haiku'));
  ok('A26 allow: root CLAUDE.md only', allows(v), 'allow', summary(v));

  d = mkRepo('a27'); dirty(d, ['.tmp/log.txt']);
  v = run(agent(d, 'haiku'));
  ok('A27 allow: .tmp/ is never committed, exempt', allows(v), 'allow', summary(v));

  d = mkRepo('a28'); dirty(d, ['tools/skills/nested.txt']);
  v = run(agent(d, 'haiku'));
  ok('A28 allow: nested skills/ segment is exempt (ps1 regex mirror)', allows(v), 'allow', summary(v));

  d = mkRepo('a29'); dirty(d, ['tools/CLAUDE.md']);
  v = run(agent(d, 'haiku'));
  ok('A29 allow: nested CLAUDE.md is exempt (ps1 regex mirror)', allows(v), 'allow', summary(v));

  d = mkRepo('a30'); dirty(d, ['tools/a.txt']);
  v = run({ toolName: 'Agent', toolInput: {}, command: '', repoRoot: d, cwd: d });
  ok('A30 allow: Agent with no model field is no delegation target (ps1 mirror)', allows(v), 'allow', summary(v));

  d = mkRepo('a31'); dirty(d, ['tools/a.txt']);
  v = run(Object.assign(agent(d, 'haiku'), { ownPaths: ['tools/a.txt'] }));
  ok('A31 allow: caller ownPaths covers the only dirt', allows(v), 'allow', summary(v));

  d = mkRepo('a32'); dirty(d, ['tools/a.txt']);
  v = run(Object.assign(agent(d, 'haiku'), { ownPaths: ['TOOLS\\A.TXT'] }));
  ok('A32 allow: ownPaths matched case-insensitively with backslashes', allows(v), 'allow', summary(v));

  d = mkRepo('a33'); fs.unlinkSync(path.join(d, 'skills/k.json'));
  v = run(agent(d, 'haiku'));
  ok('A33 allow: deleted exempt skills/k.json only', allows(v), 'allow', summary(v));

  d = mkRepo('a34'); dirty(d, ['tools/b.txt']);
  v = run(agent(d, 'haiku', 'Edit tools/a.txt only and leave the rest alone.'));
  ok('A34 allow: narrowing drops the only dirt, unrelated to the brief', allows(v), 'allow', summary(v));
}

// ---------------------------------------------------------------- own-paths from the transcript
function ownCases() {
  (typeof wkLap === 'function') && wkLap('clean-baseline.harsh: ownCases');
  const home = tmpDir('home');

  let r = mkRepo('o01'); dirty(r, ['tools/a.txt', 'tools/b.txt']);
  writeTranscript(home, r, [
    toolUse('u1', 'Edit', path.join(r, 'tools/a.txt')),
    toolUse('u2', 'Write', path.join(r, 'tools/b.txt')),
    toolError('u2'),
  ]);
  let v = withHome(home, () => run(agent(r, 'haiku')));
  ok('O01 deny: transcript says a is session-authored, errored Write of b is not own -> b blocks',
    denies(v, /tools\/b\.txt/, /tools\/a\.txt/), 'deny naming b, not a', summary(v));

  r = mkRepo('o02'); dirty(r, ['tools/a.txt', 'tools/b.txt']);
  writeTranscript(home, r, [toolUse('u1', 'Edit', path.join(r, 'tools/a.txt')), toolUse('u2', 'Edit', path.join(r, 'tools/b.txt'))]);
  v = withHome(home, () => run(agent(r, 'haiku')));
  ok('O02 allow: every dirty file was session-authored by a clean Edit', allows(v), 'allow', summary(v));

  r = mkRepo('o03'); dirty(r, ['tools/a.txt']);
  writeTranscript(home, r, ['this line is not json', '{"message":{"content":"plain string"}}', toolUse('u9', 'Edit', path.join(r, 'tools/a.txt'))]);
  const own03 = withHome(home, () => CB._internal.ownPathsFromTranscript(r));
  ok('O03 own-paths: malformed lines are skipped and the valid Edit is still read',
    Array.isArray(own03) && own03.indexOf('tools/a.txt') >= 0, 'contains tools/a.txt', JSON.stringify(own03));

  r = mkRepo('o04'); dirty(r, ['tools/a.txt']);
  const emptyHome = tmpDir('emptyhome');
  const own04 = withHome(emptyHome, () => CB._internal.ownPathsFromTranscript(r));
  ok('O04 own-paths: no ~/.claude/projects slug for the repo returns empty (fail-open)', Array.isArray(own04) && own04.length === 0, '[]', JSON.stringify(own04));

  r = mkRepo('o05'); dirty(r, ['tools/a.txt']);
  writeTranscript(home, r, [toolUse('u5', 'Bash', path.join(r, 'tools/a.txt'))]);
  const own05 = withHome(home, () => CB._internal.ownPathsFromTranscript(r));
  ok('O05 own-paths: a Bash tool_use naming a path is not an Edit and is not own', Array.isArray(own05) && own05.length === 0, '[]', JSON.stringify(own05));
}

// ---------------------------------------------------------------- garbage contexts never throw
function garbageCases() {
  (typeof wkLap === 'function') && wkLap('clean-baseline.harsh: garbageCases');
  const r = mkRepo('g01');
  const cases = [
    ['G01 garbage: toolName is a number, not a string', { toolName: 7, toolInput: {}, repoRoot: r }],
    ['G02 garbage: toolInput is a string', { toolName: 'Agent', toolInput: 'haiku', repoRoot: r }],
    ['G03 garbage: command is an object on Bash', { toolName: 'Bash', command: { x: 1 }, repoRoot: r }],
    ['G04 garbage: repoRoot points at a missing directory', { toolName: 'Agent', toolInput: { model: 'haiku' }, repoRoot: path.join(r, 'no-such-dir'), cwd: path.join(r, 'no-such-dir') }],
    ['G05 garbage: repoRoot is an empty string', { toolName: 'Agent', toolInput: { model: 'haiku' }, repoRoot: '', cwd: '' }],
  ];
  for (const [name, ctx] of cases) {
    const v = run(ctx);
    ok(name + ' -> no throw, verdict allow', allows(v), 'allow (no THREW)', summary(v));
  }
}

function main() {
  (typeof wkLap === 'function') && wkLap('clean-baseline.harsh: main');
  try {
    denyCases();
    allowCases();
    ownCases();
    garbageCases();
  } finally {
    for (const d of TMP) { try { fs.rmSync(d, { recursive: true, force: true }); } catch (_e) { /* temp dir cleanup only */ } }
  }
  process.stdout.write('RESULT ' + pass + '/' + total + '\n');
  process.exitCode = pass === total ? 0 : 1;
}

main();
