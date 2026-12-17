'use strict';
// tools/wkjs/qa/grievance-replay.js -- replays every collected unjust block (tools/wkjs/qa/grievances.jsonl) through the REAL guard module.
// Each row runs its CASE and its CONTROL. Verdict per row: PASS when both match; a mismatch on a row with status "open" prints XFAIL
// (a known, unfixed grievance); a mismatch on a row with status "fixed" prints FAIL (a regression); a row whose guard module file is
// missing prints FAIL; a row whose guard has no JS entry prints SKIP with the reason.
// RESULT counts: n = rows that ran (PASS + XFAIL + FAIL), skip = SKIP rows. Exit 1 on any FAIL.
// Run: node tools/wkjs/qa/grievance-replay.js   (zero dependencies, node >= 18)
const fs = require('fs');
const os = require('os');
const path = require('path');
const { wkLap } = require('../contract');

const TOOLS = path.resolve(__dirname, '..');
const REPO_ROOT = path.resolve(TOOLS, '..', '..');
const ROWS_FILE = path.join(__dirname, 'grievances.jsonl');
const TS = '2026-11-24T10:00:00Z';
const ALPHA_SENT = 'Zephyr ledger rule: run the failing probe first and keep the crimson bar visible until the patch lands.';
const BETA_SENT = 'Quill vortex note: write the handoff memo before the session ends so the next seat resumes cleanly.';
const INTENT_SENT = 'Owner words are matched to skills before the first real tool call resumes.';
const ALPHA_QUOTE = 'run the failing probe first and keep the crimson bar visible until the patch lands';
const BETA_QUOTE = 'write the handoff memo before the session ends so the next seat resumes cleanly';
const INTENT_QUOTE = 'matched to skills before the first real tool call';
const INTENT2_SENT = 'Search covers the owner words before the lock lets work resume.';
const INTENT2_QUOTE = 'search covers the owner words before the lock lets work resume';
const CLAUDE_SENT = 'Every paragraph that cites a skill copies one quote from the same step of that skill.';
const CLAUDE_QUOTE = 'copies one quote from the same step of that skill';
// skillref-lib.js selfWrittenDirs() treats ANY '.tmp' path segment as the session's own writes, so a fixture
// under a .tmp TMPDIR dropped its claude.md as "written by this session" (G1 read 6/9 in the seat, 7/9 with TMPDIR=/tmp).
// Pick the first temp base without a .tmp segment, so the fixture never depends on the caller's environment.
const NOT_SELF_WRITTEN = /(^|[\\/])\.tmp([\\/]|$)/i;
const TMP_BASE = [os.tmpdir(), '/tmp', os.homedir()].find((d) => d && !NOT_SELF_WRITTEN.test(d)) || os.tmpdir();
const TMP = fs.mkdtempSync(path.join(TMP_BASE, 'wkjs-grievance-'));
let transcriptCount = 0;
let skillFixture = null;

const SKIP_REASONS = {
  G8: 'no JS entry: reflex-engrave-gate is not a tools/wkjs module',
  G10: 'not driven here: sectorGoal in guards/pre/intent-lock/gather.js is not a guard entry',
  G11: 'no JS entry: commit-evidence is a git commit hook, not a tools/wkjs guard',
  G12: 'not driven here: emergency9 E15 needs a live sector context'
};

function loadMod(rel) {
  wkLap('grievance-replay: loadMod');
  const file = path.join(TOOLS, rel);
  if (!fs.existsSync(file)) throw new Error('guard module missing: tools/wkjs/' + rel);
  return require(file);
}

function skillRefFixture() {
  wkLap('grievance-replay: skillRefFixture');
  if (skillFixture) return skillFixture;
  const repo = path.join(TMP, 'repo');
  const dir = path.join(repo, 'skills', 'fixture-repo');
  fs.mkdirSync(dir, { recursive: true });
  const steps = { 'core-skill-alpha': ALPHA_SENT, 'core-skill-beta': BETA_SENT, 'intent-lock': INTENT_SENT + ' ' + INTENT2_SENT };
  for (const id of Object.keys(steps)) {
    fs.writeFileSync(path.join(dir, id + '.skill.json'), JSON.stringify({ id: id, steps: [steps[id]] }, null, 1));
  }
  fs.writeFileSync(path.join(repo, 'claude.md'), '# fixture\n' + CLAUDE_SENT + '\n');
  loadMod('guards/stop/skillref-lib.js').configure({ tmpDir: TMP, repoRoot: repo, siblingParents: [] });
  skillFixture = loadMod('guards/stop/skill-ref.js');
  return skillFixture;
}

function userLine() {
  wkLap('grievance-replay: userLine');
  return { type: 'user', timestamp: TS, message: { role: 'user', content: 'go' } };
}

function bashLine(cmd) {
  wkLap('grievance-replay: bashLine');
  return { type: 'assistant', timestamp: TS, message: { content: [{ type: 'tool_use', name: 'Bash', input: { command: cmd } }] } };
}

function likeLine(id) {
  wkLap('grievance-replay: likeLine');
  return bashLine('wkappbot skill edit ' + id + " --like 'verbatim fragment here' --why 'one line why'");
}

function editLine(id) {
  wkLap('grievance-replay: editLine');
  return bashLine("wkappbot skill edit " + id + " --replace 'concrete road: write the handoff memo before the session ends so the next seat resumes cleanly.'");
}

function refusalLine(text) {
  wkLap('grievance-replay: refusalLine');
  return { type: 'user', timestamp: TS, message: { content: [{ type: 'tool_result', is_error: true, content: text }] } };
}

function writeTranscript(lines) {
  wkLap('grievance-replay: writeTranscript');
  transcriptCount += 1;
  const file = path.join(TMP, 'transcript-' + transcriptCount + '.jsonl');
  fs.writeFileSync(file, lines.map((o) => JSON.stringify(o)).join('\n') + '\n');
  return file;
}

function reasonTag(r) {
  wkLap('grievance-replay: reasonTag');
  const m = /^\[([^\]]+)\]/.exec(String(r.reason || ''));
  return m ? m[1] : 'deny';
}

function debtOutcome(lines) {
  wkLap('grievance-replay: debtOutcome');
  const debt = loadMod('guards/stop/debt-at-stop.js');
  const note = debt.namedSkillDebtNote(writeTranscript(lines), undefined, { input: { session_id: 'replay' }, sid: 'replay', hippoRows: () => null });
  return note ? 'deny' : 'allow';
}

function busyDecision(bf, transcript, toolName, command, filePath) {
  wkLap('grievance-replay: busyDecision');
  const ctx = {
    toolName: toolName,
    toolInput: { command: command || '', file_path: filePath || '' },
    command: command || '',
    filePath: filePath || '',
    input: { transcript_path: transcript, session_id: 'replay' },
    repoRoot: REPO_ROOT,
    isSubagent: false
  };
  const res = bf.check(ctx);
  return res && res.verdict === 'deny' ? 'deny' : 'allow';
}

function firstSearchToken(text) {
  wkLap('grievance-replay: firstSearchToken');
  const m = /wkappbot skill search (\S+)/.exec(String(text));
  return m ? m[1] : '';
}

function replayG1() {
  wkLap('grievance-replay: replayG1');
  const sr = skillRefFixture();
  const reads = [userLine(), bashLine('wkappbot skill read core-skill-alpha'), likeLine('core-skill-alpha'), bashLine('wkappbot skill read core-skill-beta'), likeLine('core-skill-beta'), editLine('core-skill-beta'), bashLine('wkappbot file read claude.md')];
  const caseReply = 'Run the failing probe first and keep the crimson bar visible until the patch lands. The Codex rules live in .codex/CODEX.md.\nwkappbot skill read core-skill-alpha --keep \'' + ALPHA_QUOTE + '\'\n\nReflex-reinforce: every paragraph that cites a skill copies one quote from the same step of that skill.\nwkappbot file read claude.md --keep \'' + CLAUDE_QUOTE + '\'\nwkappbot skill read core-skill-beta --keep \'' + BETA_QUOTE + '\'';
  const rc = sr.stopSkillRef(caseReply, writeTranscript(reads), null, '', 'g1-case-' + process.pid);
  const ctlReply = 'Run the failing probe first and keep the crimson bar visible until the patch lands.\nwkappbot file read notes/x.md --keep \'' + ALPHA_QUOTE + '\'';
  const rk = sr.stopSkillRef(ctlReply, writeTranscript(reads.concat([bashLine('wkappbot file read notes/x.md')])), null, '', 'g1-control-' + process.pid);
  return {
    case: { out: rc.pass ? 'allow' : reasonTag(rc), want: 'allow' },
    control: { out: rk.pass ? 'allow' : reasonTag(rk), want: 'cite-refused:md-not-official' }
  };
}

function replayG2() {
  wkLap('grievance-replay: replayG2');
  const brief = loadMod('stop-brief.js');
  const sid = 'f6c5b12f-ac39-5ac6-9bfd-b9e8b0b03420';
  const withSid = brief.briefStopDeny('t', '[t] x', sid);
  const noSid = brief.briefStopDeny('t', '[t] x', '');
  return {
    case: { out: withSid.includes('-SessionId ' + sid) ? 'road-with-sid' : 'road-old', want: 'road-with-sid' },
    control: { out: noSid.includes('-SessionId') ? 'road-with-sid' : 'road-old', want: 'road-old' }
  };
}

function replayG3() {
  wkLap('grievance-replay: replayG3');
  const busy = refusalLine('PreToolUse:Bash hook error: [busy-fleet-guard] Second call -- this one has to be REAL work. -> wkappbot skill read harness-busy-fleet-guard');
  const study = refusalLine('PreToolUse:Bash hook error: [study-lock] Read the named skill first. -> wkappbot skill read foo-bar');
  return {
    case: { out: debtOutcome([userLine(), busy, bashLine('git status --short')]), want: 'allow' },
    control: { out: debtOutcome([userLine(), study, bashLine('git status --short')]), want: 'deny' }
  };
}

function replayG4() {
  wkLap('grievance-replay: replayG4');
  const search = bashLine('wkappbot skill search owner-words-matched=owner-words-matched=owner-words-are-matched-to-skills=intent-lock-skill-search');
  const intent = refusalLine('PreToolUse:Bash hook error: [intent-lock] owner words not yet matched. -> wkappbot skill read intent-lock');
  const study = refusalLine('PreToolUse:Bash hook error: [study-lock] read the named skill first. -> wkappbot skill read intent-lock');
  return {
    case: { out: debtOutcome([userLine(), intent, bashLine('wkappbot skill read intent-lock'), search]), want: 'allow' },
    control: { out: debtOutcome([userLine(), study, bashLine('wkappbot skill read intent-lock'), search]), want: 'deny' }
  };
}

function replayG5() {
  wkLap('grievance-replay: replayG5');
  const refusal = refusalLine('PreToolUse:Bash hook error: [anti-knowledge:reflection-format] reshape the step. -> wkappbot skill read reflex-integrity-guard');
  const reshaped = bashLine("wkappbot skill edit reflex-integrity-guard --add-step 'TAG WHEN HOW WHY reshaped step names the file and the evidence'");
  return {
    case: { out: debtOutcome([userLine(), refusal, bashLine('wkappbot skill read reflex-integrity-guard'), reshaped]), want: 'allow' },
    control: { out: debtOutcome([userLine(), refusal, bashLine('wkappbot skill read reflex-integrity-guard')]), want: 'deny' }
  };
}

function replayG6() {
  wkLap('grievance-replay: replayG6');
  const bf = loadMod('guards/pre/busy-fleet.js');
  const quiet = writeTranscript([userLine(), bashLine('ls')]);
  const readOnly = [
    'git -C ' + REPO_ROOT + ' status --short',
    'git -C ' + REPO_ROOT + ' grep -c -e X origin/main -- README.md',
    "env | grep -i session | sed 's/=.*/=X/'",
    'ls -la ' + REPO_ROOT + '; git -C ' + REPO_ROOT + ' status --short'
  ];
  let caseOut = 'allow';
  for (const cmd of readOnly) {
    if (busyDecision(bf, quiet, 'Bash', cmd, '') !== 'allow') { caseOut = 'deny'; break; }
  }
  return {
    case: { out: caseOut, want: 'allow' },
    control: { out: busyDecision(bf, quiet, 'Bash', 'echo x > tools/a.js', ''), want: 'deny' }
  };
}

function replayG7() {
  wkLap('grievance-replay: replayG7');
  const sr = skillRefFixture();
  const reads = [userLine(), bashLine('wkappbot skill read core-skill-alpha'), bashLine('wkappbot skill read core-skill-beta'), bashLine('wkappbot skill read intent-lock'), likeLine('core-skill-alpha'), likeLine('core-skill-beta'), likeLine('intent-lock'), editLine('core-skill-beta'), bashLine('wkappbot file read claude.md')];
  const reflexAlpha = 'Reflex-reinforce: every paragraph that cites a skill copies one quote from the same step of that skill.\nwkappbot file read claude.md --keep \'' + CLAUDE_QUOTE + '\'\nwkappbot skill read core-skill-alpha --keep \'' + ALPHA_QUOTE + '\'';
  const caseReply = [
    'The intent-lock refusal was cleared by a search and nothing else in this paragraph.',
    BETA_SENT + '\nwkappbot skill read core-skill-beta --keep \'' + BETA_QUOTE + '\'',
    INTENT_SENT + '\nwkappbot skill read intent-lock --keep \'' + INTENT_QUOTE + '\'',
    reflexAlpha
  ].join('\n\n');
  const rc = sr.stopSkillRef(caseReply, writeTranscript(reads), null, '', 'g7-case-' + process.pid);
  const ctlReply = [
    INTENT_SENT + '\nwkappbot skill read intent-lock --keep \'' + INTENT_QUOTE + '\'',
    INTENT2_SENT + '\nwkappbot skill read intent-lock --keep \'' + INTENT2_QUOTE + '\'',
    reflexAlpha
  ].join('\n\n');
  const rk = sr.stopSkillRef(ctlReply, writeTranscript(reads), null, '', 'g7-control-' + process.pid);
  return {
    case: { out: rc.pass ? 'allow' : reasonTag(rc), want: 'allow' },
    control: { out: rk.pass ? 'allow' : reasonTag(rk), want: 'skill-distinct-paragraph-gate' }
  };
}

function replayG9() {
  wkLap('grievance-replay: replayG9');
  const road = loadMod('guards/pre/intent-lock/road.js');
  const caseTok = firstSearchToken(road.roadLine(['원본-문장-사슬=교정-문장-사슬=의도-강화-사슬=영어-키워드-사슬 이렇게?'], [], 4));
  const ctlTok = firstSearchToken(road.roadLine(['plain english sentence'], [], 4));
  return {
    case: { out: caseTok.split('=').length === 4 ? 'folded' : 'split', want: 'folded' },
    control: { out: ctlTok.split('=')[0].includes('plain-english-sentence') ? 'unchanged' : 'changed', want: 'unchanged' }
  };
}

function replayG13() {
  wkLap('grievance-replay: replayG13');
  const bf = loadMod('guards/pre/busy-fleet.js');
  const quiet = writeTranscript([userLine(), bashLine('ls')]);
  return {
    case: { out: busyDecision(bf, quiet, 'Bash', 'pwsh -NoProfile -File tools/wkharness-claude-stop/wk-stop-lint.ps1 -DraftFile .tmp/s1124/draft.md -TranscriptPath T', ''), want: 'allow' },
    control: { out: busyDecision(bf, quiet, 'Edit', '', 'tools/wkjs/guards/stop/skill-ref.js'), want: 'deny' }
  };
}

function replayG14() {
  wkLap('grievance-replay: replayG14');
  const bf = loadMod('guards/pre/busy-fleet.js');
  const quiet = writeTranscript([userLine(), bashLine('ls')]);
  const saved = { lower: process.env.wkharness_AGENT_MODEL, upper: process.env.WKHARNESS_AGENT_MODEL };
  let withSet; let unset;
  try {
    process.env.wkharness_AGENT_MODEL = 'haiku';
    withSet = busyDecision(bf, quiet, 'Write', '', '.tmp/x.js');
    delete process.env.wkharness_AGENT_MODEL;
    delete process.env.WKHARNESS_AGENT_MODEL;
    unset = busyDecision(bf, quiet, 'Write', '', '.tmp/x.js');
  } finally {
    if (saved.lower === undefined) delete process.env.wkharness_AGENT_MODEL; else process.env.wkharness_AGENT_MODEL = saved.lower;
    if (saved.upper === undefined) delete process.env.WKHARNESS_AGENT_MODEL; else process.env.WKHARNESS_AGENT_MODEL = saved.upper;
  }
  return { case: { out: withSet, want: 'allow' }, control: { out: unset, want: 'deny' } };
}

function replayG15() {
  wkLap('grievance-replay: replayG15');
  const nt = loadMod('guards/stop/notification-turn.js');
  const ID = 'toolu_g15bgagent';
  const dispatch = { type: 'assistant', timestamp: TS, message: { content: [{ type: 'tool_use', id: ID, name: 'Bash', input: { command: 'Agent.cmd --model haiku --file .tmp/brief.md', run_in_background: true } }] } };
  const launched = { type: 'user', timestamp: TS, message: { content: [{ type: 'tool_result', tool_use_id: ID, content: 'Command running in background with ID: bg1' }] } };
  const done = { type: 'queue-operation', operation: 'enqueue', timestamp: TS, content: '<task-notification><tool-use-id>' + ID + '</tool-use-id></task-notification>' };
  const tail = (rows) => rows.map((o) => JSON.stringify(o)).join('\n') + '\n';
  return {
    case: { out: String(nt.inFlightCount(tail([userLine(), dispatch, launched]))), want: '1' },
    control: { out: String(nt.inFlightCount(tail([userLine(), dispatch, launched, done]))), want: '0' }
  };
}

function replayG16() {
  wkLap('grievance-replay: replayG16');
  const bf = loadMod('guards/pre/busy-fleet.js');
  const quiet = writeTranscript([userLine(), bashLine('ls')]);
  const run = (cmd) => bf.verdict({ toolName: 'Bash', command: cmd, filePath: '', repoRoot: REPO_ROOT, transcriptPath: quiet, sessionId: 'replay', userInstall: false, env: {} });
  return {
    case: { out: run('node tools/wkjs/qa/grievance-replay.js') ? 'deny' : 'allow', want: 'allow' },
    control: { out: run('node tools/x.js') ? 'deny' : 'allow', want: 'deny' }
  };
}

function replayG17() {
  wkLap('grievance-replay: replayG17');
  const pred = loadMod('guards/stop/stop-predicates.js');
  const QUOTE = 'the bare wkhippo reflex --remote ran, and one read-only haiku landing-check sector opened the window.';
  const reply = 'Reflex-reinforce: one read-only haiku sector opened the window for the next call.\nwkappbot skill read harness-busy-fleet-guard --keep \'' + QUOTE + '\'';
  const heal = bashLine("wkappbot skill edit harness-busy-fleet-guard --find '" + QUOTE + "' --replace '<same> ROAD seat 1202: one read-only haiku sector opened the window for archive_session and create_session too.'");
  const lib = { repoRoot: TMP };
  const withHeal = [JSON.stringify(userLine()), JSON.stringify(heal)].join('\n');
  const noHeal = [JSON.stringify(userLine()), JSON.stringify(bashLine('ls'))].join('\n');
  const rc = pred.reflexEngraved(reply, withHeal, [], lib);
  const rk = pred.reflexEngraved(reply, noHeal, [], lib);
  return { case: { out: rc.pass ? 'allow' : 'reflex-engrave-gate', want: 'allow' }, control: { out: rk.pass ? 'allow' : 'reflex-engrave-gate', want: 'reflex-engrave-gate' } };
}

function replayG18() {
  wkLap('grievance-replay: replayG18');
  const lib = loadMod('guards/stop/skillref-lib.js');
  const WHY = 'one read-only haiku sector opened the window for archive_session and create_session too';
  const likeRow = bashLine("wkappbot skill edit harness-busy-fleet-guard --like 'verbatim fragment here' --why '" + WHY + "'");
  const stepRow = bashLine("wkappbot skill edit harness-busy-fleet-guard --add-step 'ROAD seat 1202: " + WHY + "'");
  const fromLike = lib.selfWrittenSkillTexts(writeTranscript([userLine(), likeRow]));
  const fromStep = lib.selfWrittenSkillTexts(writeTranscript([userLine(), stepRow]));
  return { case: { out: fromLike.some((t) => t.indexOf(WHY) !== -1) ? 'why-collected' : 'why-skipped', want: 'why-skipped' }, control: { out: fromStep.some((t) => t.indexOf(WHY) !== -1) ? 'step-collected' : 'step-missed', want: 'step-collected' } };
}

const HANDLERS = {
  G1: replayG1, G2: replayG2, G3: replayG3, G4: replayG4, G5: replayG5, G6: replayG6,
  G7: replayG7, G9: replayG9, G13: replayG13, G14: replayG14, G15: replayG15, G16: replayG16,
  G17: replayG17, G18: replayG18
};

function runRow(row) {
  wkLap('grievance-replay: runRow');
  const handler = HANDLERS[row.id];
  if (!handler) return { kind: 'SKIP', text: SKIP_REASONS[row.id] || 'no JS entry' };
  let res;
  try {
    res = handler();
  } catch (e) {
    const msg = String((e && e.message) || e);
    if (/guard module missing/.test(msg)) return { kind: 'FAIL', text: msg };
    res = { case: { out: 'error: ' + msg.slice(0, 120), want: 'allow' }, control: { out: 'error', want: 'deny' } };
  }
  const cOk = res.case.out === res.case.want;
  const kOk = res.control.out === res.control.want;
  const text = 'case ' + res.case.out + ' (want ' + res.case.want + '), control ' + res.control.out + ' (want ' + res.control.want + ')';
  if (cOk && kOk) return { kind: 'PASS', text: text };
  return { kind: row.status === 'open' ? 'XFAIL' : 'FAIL', text: text };
}

function loadRows() {
  wkLap('grievance-replay: loadRows');
  return fs.readFileSync(ROWS_FILE, 'utf8').split('\n').filter((l) => l.trim()).map((l) => JSON.parse(l));
}

function main() {
  wkLap('grievance-replay: main');
  const rows = loadRows();
  let pass = 0, xfail = 0, skip = 0, fail = 0;
  for (const row of rows) {
    const r = runRow(row);
    console.log(r.kind + ' ' + row.id + ' ' + row.guard + ' -- ' + r.text);
    if (r.kind === 'SKIP') skip += 1;
    else if (r.kind === 'PASS') pass += 1;
    else if (r.kind === 'XFAIL') xfail += 1;
    else fail += 1;
  }
  const n = pass + xfail + fail;
  console.log('RESULT grievance-replay ' + pass + '/' + n + ' (xfail ' + xfail + ', skip ' + skip + ')');
  try { fs.rmSync(TMP, { recursive: true, force: true }); } catch (e) { /* temp cleanup is best effort */ }
  process.exitCode = fail > 0 ? 1 : 0;
}

main();
