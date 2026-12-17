// stop-intent-verdict-proto.js -- PROTO under .tmp/o8 (never canonical).
// Node twin of Get-WkIntentLockReason for a Stop call. The ps1 entry passes -ToolName Bash -Command stop
// (tools/wkharness-claude-stop/Get-WkStopDebtVerdict.ps1 line 48); this runs the same canonical node module.
// Usage: node stop-intent-verdict-proto.js --transcript PATH --session SID
// Prints the refusal text, capped at 900 chars like the ps1, or nothing when released. Always exits 0.
'use strict';
const path = require('path');

const CANON = path.resolve(__dirname, '..', '..');
const { wkLap } = require('./contract');
const intentLock = require(path.join(CANON, 'tools', 'wkjs', 'guards', 'pre', 'intent-lock.js'));

function argOf(name) {
  wkLap('stop-intent-verdict: argOf');
  const i = process.argv.indexOf(name);
  return i >= 0 && i + 1 < process.argv.length ? process.argv[i + 1] : '';
}

// cwd decides the on-load arm (on-load.js handoffGate reads the repo HANDOFF.md): a Stop in a repo with a studied
// on-load passes it, so pass the repo the session runs in. The ps1 twin behaves the same way.
function stopVerdict(transcript, session, cwd) {
  wkLap('stop-intent-verdict: stopVerdict');
  if (!transcript || !session) return '';
  const dir = cwd || process.cwd();
  const ctx = {
    toolName: 'Bash',
    command: 'stop',
    toolInput: { command: 'stop' },
    input: { transcript_path: transcript },
    sid: session,
    agentId: '',
    parity: false,
    cwd: dir,
    repoRoot: dir,
  };
  try {
    return String(intentLock.reasonFor(ctx) || '').trim();
  } catch (_) {
    return '';
  }
}

function main() {
  wkLap('stop-intent-verdict: main');
  const out = stopVerdict(argOf('--transcript'), argOf('--session'), argOf('--cwd'));
  if (out) process.stdout.write(out.length > 900 ? out.slice(0, 900) : out);
  process.exitCode = 0;
}

if (require.main === module) main();
module.exports = { stopVerdict };
