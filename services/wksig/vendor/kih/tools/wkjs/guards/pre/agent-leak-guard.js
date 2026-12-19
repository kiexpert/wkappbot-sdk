'use strict';
// PROTO port (port6) of the agent-leak-guard block in tools/wkharness-guards-agent.ps1 lines 51-92.
// Refuses an Agent dispatch, or a Bash/PowerShell/shell_command launch of wkclaude or Agent.cmd, while zombie agent
// processes exist. The PowerShell side spawns `wkjobs.ps1 -Leaks -All -ZombieMin 30` and caches its output 60 s.
// This port never spawns a process: the live scan arrives through ctx.leakScan (injected by the runner, returns the
// scan output string or null). With no scan available it ALLOWS (fail-open, same as the ps1 when wkjobs is absent).

let wkLap;
try { ({ wkLap } = require('../../contract')); } catch (e1) {
  try { ({ wkLap } = require(require('path').join(__dirname, '..', '..', 'contract'))); } catch (e2) {
    try { ({ wkLap } = require(require('path').join(__dirname, '..', '..', 'tools', 'wkjs', 'contract'))); } catch (e3) {
      wkLap = function noopLap() {};
    }
  }
}

const LEAK_TTL_MS = 60000;                                  // ps1 line 67: $_leakTtlSec = 60
const LEAK_CACHE = 'agent-leak-cache.json';                 // ps1 line 68 caches under TEMP; here the per-session ledger
const RE_LEAKS = /^LEAKS \([1-9]/;                          // ps1 line 88: -match "^LEAKS \([1-9]"
const CODEX_TOOLS = ['PowerShell', 'shell_command', 'Bash'];// ps1 line 62
const RE_CODEX_LAUNCH = /(?:^|[;&|]{1,2}|\|\|)\s*(?:[\w./\\-]+[\\/])?(?:wkclaude|Agent\.cmd)\b/im; // ps1 line 62
const DENY_HEAD = '[agent-leak-guard] Zombie agent procs exist; clean them first. Run: wkappbot taskkill /IM wkappbot-core.exe --dry-run. -> wkappbot skill read wkappbot-taskkill-usage'; // ps1 line 88

function isCodexLaunch(ctx) {
  wkLap('agent-leak-guard: isCodexLaunch');
  if (!CODEX_TOOLS.includes(ctx.toolName)) return false;
  const stripped = String(ctx.command || '').replace(/'[^']*'/g, '').replace(/"[^"]*"/g, '');
  return RE_CODEX_LAUNCH.test(stripped);
}

function dispatches(ctx) {
  wkLap('agent-leak-guard: dispatches');
  return ctx.toolName === 'Agent' || isCodexLaunch(ctx);
}

function readCache(ctx) {
  wkLap('agent-leak-guard: readCache');
  const c = ctx.ledger().readJson(LEAK_CACHE, null);
  if (!c || typeof c.at !== 'number' || typeof c.out !== 'string') return null;
  if (Date.now() - c.at >= LEAK_TTL_MS) return null;          // stale: rescan (ps1 line 75)
  return c.out;
}

function writeCache(ctx, out) {
  wkLap('agent-leak-guard: writeCache');
  ctx.ledger().write(LEAK_CACHE, { at: Date.now(), out: String(out) });
}

function liveScan(ctx) {
  wkLap('agent-leak-guard: liveScan');
  if (typeof ctx.leakScan !== 'function') return null;
  try {
    const out = ctx.leakScan();
    return typeof out === 'string' ? out : null;
  } catch (e) {
    return null;                                              // fail-open: a scan error never refuses
  }
}

function isLeaking(out) {
  wkLap('agent-leak-guard: isLeaking');
  return RE_LEAKS.test(String(out || ''));
}

function check(ctx) {
  wkLap('agent-leak-guard: check');
  if (!dispatches(ctx)) return { verdict: 'allow' };
  if (String(process.env.WKHARNESS_SELFTEST || '') !== '') return { verdict: 'allow' };   // ps1 line 65
  let out = readCache(ctx);
  if (out === null) {
    out = liveScan(ctx);
    if (out === null) return { verdict: 'allow' };
    writeCache(ctx, out);
  }
  if (isLeaking(out)) return { verdict: 'deny', text: DENY_HEAD + '\n' + out };
  return { verdict: 'allow' };
}

module.exports = {
  name: 'agent-leak-guard',
  event: 'pre',
  tag: 'agent-leak-guard',
  order: 4,
  check,
};
