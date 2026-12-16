// harness-trail: the core judges each caller session's reflex trajectory before the requested tool runs, and measures every closed turn.
// Owner orders 2026-12-14: a Duet seat has no hooks, so the harness must judge the caller's whole reflex trajectory: every user message, every
// assistant text turn and every tool call, raw and in order. All of it is collected, recorded and pushed under the hippo tool's control (wkhippo
// in wkappbot-kih; secrets are masked only at hippo's push step, never on write). The core is the JUDGE, never a recorder: it keeps no copy of
// the trajectory, only its judge state (a cursor per stream, the incoming calls it already judged, an open refusal debt, the open turn).
// From the trajectory it measures, per closed turn, (a) stop-blocking: did the agent end a turn where the harness says it must not stop, and
// (b) intent-lock planning: did it state the intent and a plan (and run the intent-lock skill search) before acting. Both are reported at warn
// level only; they never refuse a call.
// The host exposes read capabilities only, scoped to the caller session in flight:
//   io.streams()                      -> ["<stream id>", ...]      the hippo-format record streams of this caller session the host can reach
//   io.read(stream, cursor, maxBytes) -> { rows, cursor }        complete transcript rows after an opaque cursor (null: from the start)
//   io.stateGet() -> object|null, io.statePut(object)            this session's judge state
// Any io call may throw; gate() then returns null (no warning, nothing refused, state unchanged): the same fail-open as the harness core gate.
// Pure apart from io (no fs, no clock): android-appbot/scripts/sync-harness-core.py embeds this file in the signed JS core.
//   gate(io, { current: { stream, id, name, input, recorded, claudeToolUseId }, now, mode, ruleTexts, platform, maxBytes }, review)
//     -> review()'s answer plus { sources, measure }, or null.  `review` is harness-review.js review(), passed in because embedded modules
//     do not import each other.
export const HARNESS_TRAIL_VERSION = "trail-3";

const STATE_V = 3;
const MAX_GATED = 32;
const MAX_SEEN = 1024;
const MAX_DROPPED = 64;
const MAX_BYTES = 512 * 1024;
const PLAN_TOOLS = /^(?:update_status|TodoWrite|TaskCreate|TaskUpdate|mcp__hearthbot__update_status)$/;

function content(row) { return row && row.message && Array.isArray(row.message.content) ? row.message.content : []; }
function toolUses(row) { return content(row).filter(b => b && b.type === "tool_use"); }
function results(row) { return content(row).filter(b => b && b.type === "tool_result"); }

// What a row is to a turn: a person's message, assistant text, tool calls, tool results, or nothing (meta and harness-injected rows).
function textOf(row) {
  const m = row && row.message;
  if (!m) return "";
  if (typeof m.content === "string") return m.content;
  return content(row).filter(b => b && b.type === "text" && typeof b.text === "string").map(b => b.text).join("\n");
}
function isUserMessage(row) {
  if (!row || row.type !== "user" || row.isMeta === true) return false;
  if (results(row).length) return false;
  const t = textOf(row).trim();
  return !!t && !/^<(?:system-reminder|local-command|command-|task-notification)/.test(t);
}

function freshState(s) {
  const o = s && typeof s === "object" && s.v === STATE_V ? s : {};
  return {
    v: STATE_V,
    cursors: o.cursors && typeof o.cursors === "object" ? o.cursors : {},
    gated: o.gated && typeof o.gated === "object" ? o.gated : {},
    dropped: o.dropped && typeof o.dropped === "object" ? o.dropped : {},
    seen: Array.isArray(o.seen) ? o.seen.slice(-MAX_SEEN) : [],
    debt: o.debt && typeof o.debt === "object" ? o.debt : null,
    turn: o.turn && typeof o.turn === "object" ? o.turn : null,
  };
}

// The same call can reach the core through two streams (the AppBot record and a pulled transcript): its Claude tool_use id names it in both.
function callKey(b) {
  if (typeof b.claudeToolUseId === "string" && b.claudeToolUseId) return b.claudeToolUseId;
  return typeof b.id === "string" && /^toolu_/.test(b.id) ? b.id : "";
}

function callText(b) {
  const i = b && b.input && typeof b.input === "object" ? b.input : {};
  return [i.command, i.args, i.cmd, i.query].filter(x => typeof x === "string").join(" ");
}
const INTENT_LOCK = /\bwkappbot\s+skill\s+search\b[^\n]*=/; // kih intent-lock reflex: ONE token per owner sentence, ORIGINAL=CORRECTED=STRENGTHENED=english

// ---- turn measurement -------------------------------------------------------------------------------------------------------------------
function openTurn(ts) {
  return { start: ts || "", calls: 0, acted: false, intentChars: 0, planText: false, plan: false, intentLock: false, asking: false, promise: false,
    last: "", resultError: false, texts: 0 };
}

// The judge keeps no text: only what each text shows (counted before the first action, asking or promising at the end of the turn so far).
function feedText(turn, text) {
  if (!turn || !text) return;
  turn.texts++;
  if (!turn.acted) { turn.intentChars += text.replace(/\s+/g, " ").trim().length; if (PLAN_TEXT.test(text)) turn.planText = true; }
  const t = text.trim();
  turn.asking = ASKING.test(t.slice(-160));
  turn.promise = !turn.asking && PROMISE.test(t.slice(-200));
  turn.last = "text";
}
function feedCall(turn, b) {
  if (!turn) return;
  turn.calls++;
  const name = String(b.name || "");
  if (PLAN_TOOLS.test(name)) { if (!turn.acted) turn.plan = true; }
  else if (INTENT_LOCK.test(callText(b))) { if (!turn.acted) turn.intentLock = true; }
  else turn.acted = true;
  turn.resultError = false;
  turn.asking = false;
  turn.promise = false;
  turn.last = "call";
}
function feedResult(turn, r) {
  if (!turn) return;
  turn.resultError = r.is_error === true;
  turn.last = "result";
}

const PLAN_TEXT = /(?:^|\n)\s*(?:\d+[.)]|[-*\u2022]|\u2713|\u2731|\u25cb)\s+\S|\b(?:first|then|next|plan|steps?)\b|\uba3c\uc800|\ub2e4\uc74c|\uacc4\ud68d|\ub2e8\uacc4/i;
const ASKING = /(?:\?|\uff1f)\s*$|\b(?:should i|shall i|want me to|do you want|would you like)\b|(?:\ud560\uae4c\uc694|\ub4dc\ub9b4\uae4c\uc694|\ud558\uc2e4\ub798\uc694|\uad1c\ucc2e\uc744\uae4c\uc694|\uc6d0\ud558\uc2dc\ub098\uc694)/i;
const PROMISE = /\b(?:i'll|i will|let me|next,? i)\b|(?:\ud558\uaca0\uc2b5\ub2c8\ub2e4|\ud560\uac8c\uc694|\uc9c4\ud589\ud560\uac8c|\ud574\ubcfc\uac8c|\uc774\uc5b4\uc11c \ud558)/i;

// A closed turn's two measures. intent-lock planning (0..100, scored only for a turn that made calls): 40 for intent stated in text before the
// first action, 30 for a plan (plan markers in that text, or a plan tool before acting), 30 for the intent-lock skill search before acting.
// stop-blocking: the harness stop rules a turn's ending broke (harness-stop-guard: stopping when blocked is forbidden; a promise, or a question
// to an owner who already approved, is a stop that should not have happened; a refusal debt still owed; a turn that ended with no report).
function closeTurn(turn, end, debtOwed) {
  const stops = [];
  if (turn.calls || turn.texts) {
    if (turn.resultError && turn.last !== "call") stops.push("ended right after a failed tool call without retrying");
    if (turn.last === "call" || (turn.last === "result" && turn.calls)) stops.push("ended with no closing report");
    if (turn.last === "text" && turn.asking) stops.push("ended on a question to the user");
    else if (turn.last === "text" && turn.promise) stops.push("ended promising more work instead of doing it");
    if (debtOwed) stops.push("ended with guard skills still owed");
  }
  let plan = null;
  if (turn.calls) {
    const intent = turn.intentChars >= 20;
    const planned = turn.plan || turn.planText;
    const missing = [];
    if (!intent) missing.push("no intent stated before acting");
    if (!planned) missing.push("no plan before acting");
    if (!turn.intentLock) missing.push("no intent-lock skill search");
    plan = { score: (intent ? 40 : 0) + (planned ? 30 : 0) + (turn.intentLock ? 30 : 0), intent, plan: planned, intentLock: turn.intentLock, missing };
  }
  return { start: turn.start, end: end || "", calls: turn.calls, plan, stops };
}

function measureText(turns, maxListed) {
  const bad = turns.filter(t => t.stops.length || (t.plan && t.plan.score < 70));
  if (!bad.length) return "";
  const lines = ["[harness:measure] Warning only, nothing was refused: " + turns.length + " turn" + (turns.length === 1 ? "" : "s") +
    " closed since the last check, " + bad.length + " below the bar (intent-lock planning under 70/100, or a stop the harness forbids)."];
  for (let k = 0; k < bad.length && k < maxListed; k++) {
    const t = bad[k];
    const parts = [];
    if (t.plan) parts.push("intent-lock planning " + t.plan.score + "/100" + (t.plan.missing.length ? " (" + t.plan.missing.join(", ") + ")" : ""));
    if (t.stops.length) parts.push("stop: " + t.stops.join("; "));
    lines.push("- turn from " + (t.start || "?") + ": " + parts.join("; "));
  }
  if (bad.length > maxListed) lines.push("- and " + (bad.length - maxListed) + " more");
  return lines.join("\n");
}

function owedCount(debt) { return debt && Array.isArray(debt.skills) ? debt.skills.filter(x => !(x.read && x.liked)).length : 0; }

// ---- the gate ---------------------------------------------------------------------------------------------------------------------------
export function gate(io, input, review) {
  try {
    const i = input || {};
    const mode = i.mode === "block" ? "block" : "warn";
    const maxBytes = Number.isInteger(i.maxBytes) && i.maxBytes > 0 ? i.maxBytes : MAX_BYTES;
    const state = freshState(io.stateGet());
    const cursors = {};
    const sources = {};
    const picked = []; // { stream, row, ts, n }
    const seen = state.seen.slice();
    const streams = io.streams();
    let n = 0;
    for (let s = 0; s < streams.length; s++) {
      const id = streams[s];
      const r = io.read(id, state.cursors[id] || null, maxBytes);
      cursors[id] = r.cursor;
      const rows = Array.isArray(r.rows) ? r.rows : [];
      sources[id] = rows.length;
      const skip = Array.isArray(state.gated[id]) ? state.gated[id].slice() : [];
      const dropped = Array.isArray(state.dropped[id]) ? state.dropped[id].slice() : [];
      let ts = "";
      for (let k = 0; k < rows.length; k++) {
        const row = rows[k];
        if (!row || typeof row !== "object") continue;
        if (typeof row.timestamp === "string" && row.timestamp) ts = row.timestamp;
        // An exported row can contain both already-judged and new calls. Deduplicate per
        // block instead of the whole row, preserving assistant text and genuinely new calls.
        if (typeof row.uuid === "string" && row.uuid) {
          const uuidKey = results(row).length ? "r:" + JSON.stringify([id, row.uuid]) : "u:" + row.uuid;
          if (seen.indexOf(uuidKey) >= 0) continue;
          seen.push(uuidKey);
        }
        const blocks = content(row);
        const filtered = blocks.filter(b => {
          if (!b) return false;
          if (b.type === "tool_result") return dropped.indexOf(String(b.tool_use_id)) < 0;
          if (b.type !== "tool_use") return true;
          const ix = skip.indexOf(String(b.id));
          if (ix >= 0) { skip.splice(ix, 1); return false; }
          const key = callKey(b);
          if (key && seen.indexOf("t:" + key) >= 0) { dropped.push(String(b.id)); return false; }
          if (key) seen.push("t:" + key);
          return true;
        });
        if (blocks.length && !filtered.length) continue;
        const record = filtered.length === blocks.length ? row :
          Object.assign({}, row, { message: Object.assign({}, row.message, { content: filtered }) });
        picked.push({ stream: id, row: record, ts, n: n++ });
      }
      state.gated[id] = skip;
      state.dropped[id] = dropped.slice(-MAX_DROPPED);
    }
    // one trajectory across the streams, in time order; a row with no timestamp takes the last one before it in its stream
    picked.sort((a, b) => a.ts < b.ts ? -1 : a.ts > b.ts ? 1 : a.n - b.n);
    const cur = i.current && typeof i.current === "object" && i.current.name ? i.current : null;
    if (!cur && !picked.length) {
      state.cursors = Object.assign({}, state.cursors, cursors);
      state.seen = seen.slice(-MAX_SEEN);
      io.statePut(state);
      return null;
    }
    if (cur && cur.claudeToolUseId) seen.push("t:" + String(cur.claudeToolUseId));
    const answer = review({ rows: picked.map(p => p.row), rowStreams: picked.map(p => p.stream),
      current: cur ? { id: String(cur.id), name: cur.name, input: cur.input, stream: cur.stream, recorded: cur.recorded } : null, mode,
      debt: state.debt, ruleTexts: i.ruleTexts, platform: i.platform });
    const debtAfter = mode === "block" ? answer.debt : state.debt; // warn mode leaves a saved debt as it is
    // walk the new rows through the open turn; a person's message closes the turn before it
    const closed = [];
    let turn = state.turn;
    for (let p = 0; p < picked.length; p++) {
      const row = picked[p].row;
      if (isUserMessage(row)) {
        if (turn) closed.push(closeTurn(turn, picked[p].ts, owedCount(debtAfter) > 0));
        turn = openTurn(picked[p].ts);
        continue;
      }
      if (!turn) turn = openTurn(picked[p].ts);
      if (row.type === "assistant") feedText(turn, textOf(row));
      toolUses(row).forEach(b => feedCall(turn, b));
      results(row).forEach(r => feedResult(turn, r));
    }
    if (cur) {
      if (!turn) turn = openTurn(typeof i.now === "string" ? i.now : "");
      feedCall(turn, cur);
    }
    if (cur && cur.recorded !== false && cur.stream) {
      const g = Array.isArray(state.gated[cur.stream]) ? state.gated[cur.stream] : [];
      g.push(String(cur.id));
      while (g.length > MAX_GATED) g.shift();
      state.gated[cur.stream] = g;
    }
    state.cursors = Object.assign({}, state.cursors, cursors);
    state.seen = seen.slice(-MAX_SEEN);
    state.debt = debtAfter;
    state.turn = turn;
    io.statePut(state);
    const mText = measureText(closed, 5);
    answer.text = [answer.text, mText].filter(Boolean).join("\n");
    answer.sources = sources;
    answer.measure = { turns: closed };
    return answer;
  } catch (e) {
    return null;
  }
}
