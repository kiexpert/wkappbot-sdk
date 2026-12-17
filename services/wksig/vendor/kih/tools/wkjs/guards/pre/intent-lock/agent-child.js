'use strict';
// tools/wkjs/guards/pre/intent-lock/agent-child.js -- is this session an Agent.cmd child? (owner 2026-12-03, order 4)
// A haiku sector started by `Agent.cmd --file BRIEF` is a separate claude process whose FIRST user row is the dispatched brief. The brief is
// the dispatcher's text, never the owner's words: before this, its Goal sentence was judged as owner intent and the lock refused every gh call
// the brief itself listed (measured twice 2026-12-03: .tmp/merge225-result.md and .tmp/pr695-result.md). Inside such a session the lock derives
// NO owner words from the brief; the brief's own skill reads (First calls: ...) are what the brief-guard already made it do.
// Signals: the lineage variable Agent.ps1 sets (WKHARNESS_AGENT_MODEL, harness-set, never caller-settable by policy) or a first row that opens with
// the agent-on-load First calls line. A native subagent (agent_id) keeps its Goal-only rule in gather.js deriveState; a ROOT never matches.
// FAIL OPEN toward the old behaviour: any throw returns false.
const { wkLap } = require('../../../contract');

const FIRST_CALLS_RX = /^\s*(?:First calls: wkappbot skill read agent-on-load\b|wkappbot skill (?:search|read)\s+\S)/; // a brief may also open with a bare skill search or read token line (spokesman repro 2026-12-03, .tmp/brief-patwho.md)

function isAgentCmdChild(state) {
  wkLap('intent-lock: isAgentCmdChild');
  try {
    const s = state || {};
    if (String(process.env.wkharness_AGENT_MODEL || process.env.WKHARNESS_AGENT_MODEL || '') !== '') return true;
    const first = (s.owners || [])[0];
    return !!first && FIRST_CALLS_RX.test(String(first.text !== undefined ? first.text : first.Text || ''));
  } catch (_) {
    return false;
  }
}

module.exports = { isAgentCmdChild, FIRST_CALLS_RX };
