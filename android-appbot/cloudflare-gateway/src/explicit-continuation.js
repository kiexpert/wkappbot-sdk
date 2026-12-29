// Explicit, short-lived proof that the authenticated caller deliberately resumes
// one server-issued phone session. This is NOT a conversation-id lookup and
// does not transfer or manufacture any gate receipt. Initial scope: read-only
// diagnostics after an actual complete read + intent search on the same session.
import { hexDigest, constantEqual } from './gateway-shared.js';
import { skillReceiptTarget } from './skills.js';
const PREFIX = '--gate-continuation';
const TICKET = /^sc1_[0-9a-f]{64}$/;
const SESSION = /^[0-9a-f]{32}$/;
const OWNER = /^[0-9a-f]{64}$/;
const TTL_MS = 5 * 60_000;
const MAX_TICKETS = 128;
export const ISOLATED_DIAGNOSTIC_META = 'appbot/isolatedDiagnostic';
const DIAGNOSTICS = new Set(['apk-update status', 'dictation status', 'dictation model-status', 'dictation review-status', 'dictation archive-status', 'git status']);

// Block accidental forwarding of a capability outside its reserved route,
// including repeats hidden in JSON-escaped metadata/search arguments.
export function hasContinuationMaterial(body) {
  let msg, value = body;
  try { msg = JSON.parse(body); value = JSON.stringify(msg); } catch {}
  if (typeof value === 'string' && /sc1_[0-9a-f]{64}/.test(value)) return true;
  // A literal prefix in a source file or an ordinary search is not a wrapper.
  // Catch reserved wrapper-shaped argv (also in a JSON-RPC batch) before relay.
  const wrapper = argv => Array.isArray(argv) ? argv[0] === PREFIX
    : typeof argv === 'string' && argv.trimStart().split(/\s+/, 1)[0] === PREFIX;
  return (Array.isArray(msg) ? msg : [msg]).some(m => m?.method === 'tools/call' &&
    (wrapper(m.params?.arguments?.args) || wrapper(m.params?.arguments?.command)));
}

// The caller's wrapper is deliberately explicit. No metadata hint can invoke
// it. Never forward the ticket itself into the phone/harness transcript.
export function parseContinuation(body) {
  let msg;
  try { msg = JSON.parse(body); } catch { return null; }
  const p = msg?.params, a = p?.arguments, argv = a?.args;
  if (msg?.method !== 'tools/call' || p?.name !== 'wkappbot_cli') return null;
  const idValid = (typeof msg.id === 'string' || Number.isFinite(msg.id)) && !hasContinuationMaterial(JSON.stringify(msg.id));
  const invalid = { invalid: true, id: idValid ? msg.id : null };
  // Reject a malformed string wrapper instead of sending its capability to the phone log.
  if (typeof argv === 'string' && argv.trimStart().startsWith(PREFIX)) return invalid;
  if (!Array.isArray(argv) || argv[0] !== PREFIX) return null;
  if (msg.jsonrpc !== '2.0' || (typeof msg.id !== 'string' && !Number.isFinite(msg.id)) ||
      !argv.every(x => typeof x === 'string') || argv.length > 68 ||
      Object.keys(a).some(k => !['args', 'budget'].includes(k))) return invalid;
  if (a.budget !== undefined && (!Number.isInteger(a.budget) || a.budget < 20000 || a.budget > 4000000)) return { ...invalid, budgetInvalid: true };
  const token = argv[1];
  const command = argv.slice(2);
  const plain = JSON.stringify({ ...msg, params: { ...p, arguments: { ...a, args: command } } });
  if (hasContinuationMaterial(plain) || p._meta?.[ISOLATED_DIAGNOSTIC_META] !== undefined) return invalid;
  const target = skillReceiptTarget(plain);
  if (token === 'begin' && command.length === 3 && command[0] === 'skill' && command[1] === 'read' && target?.id === 'on-load') {
    if (!(a.budget >= 40000)) return { ...invalid, budgetInvalid: true };
    return { stage: 'read', body: plain, id: msg.id, budget: a.budget };
  }
  if (!TICKET.test(token || '')) return invalid;
  if (target?.kind === 'search' && command[0] === 'skill' && command[1] === 'search' && !command.slice(2).some(w => w.startsWith('--')))
    return { stage: 'search', ticket: token, body: plain, id: msg.id };
  if (command.length === 2 && DIAGNOSTICS.has(command.join(' ')))
    return { stage: 'status', ticket: token, id: msg.id, body: JSON.stringify({ ...msg, params: { ...p, _meta: { ...p._meta, [ISOLATED_DIAGNOSTIC_META]: true }, arguments: { ...a, args: command } } }) };
  const screen = screenRead(command);
  if (screen) return { stage: 'status', ticket: token, id: msg.id, body: JSON.stringify({ ...msg, params: { ...p, ...screen, _meta: { ...p._meta, [ISOLATED_DIAGNOSTIC_META]: true } } }) };
  return invalid;
}

// The only two screen reads of the last stage. The gateway cannot know which package a window id belongs to:
// the phone checks that itself and refuses every window that is not AppBot's own.
function screenRead(command) {
  if (command.length === 1 && command[0] === 'a11y_windows') return { name: 'a11y_windows', arguments: {} };
  if (command.length === 2 && command[0] === 'a11y_screenshot' && /^(0|[1-9][0-9]{0,9})$/.test(command[1]) && Number(command[1]) <= 2147483647)
    return { name: 'a11y_screenshot', arguments: { windowId: Number(command[1]) } };
  return null;
}
export async function continuationOwner(auth) {
  const token = typeof auth === 'string' ? auth.match(/^Bearer (\S+)$/)?.[1] : null;
  return token ? hexDigest('appbot-explicit-continuation-owner-v1|' + token) : null;
}

// In-memory per authenticated device socket. Any restart/replacement loses
// capabilities (fail closed). Only hashes of random tickets are held.
export class ContinuationVault {
  constructor(now = () => Date.now()) { this.now = now; this.entries = new Map(); }
  async issue({ owner, source, stage, deadline }, socket) {
    const now = this.now();
    if (!socket || !OWNER.test(owner || '') || !SESSION.test(source || '') || !['search','status'].includes(stage)) return null;
    const until = deadline === undefined ? now + TTL_MS : deadline;
    if (!Number.isSafeInteger(until) || until <= now || until > now + TTL_MS) return null;
    const random = new Uint8Array(32); crypto.getRandomValues(random);
    const ticket = 'sc1_' + [...random].map(x => x.toString(16).padStart(2,'0')).join('');
    const hashed = await hexDigest(ticket);
    for (const [k,v] of this.entries) if (v.until <= now || v.socket !== socket) this.entries.delete(k);
    if (this.entries.size >= MAX_TICKETS || this.entries.has(hashed)) return null;
    this.entries.set(hashed, { owner, source, stage, until, socket });
    return ticket;
  }
  async claim({ owner, ticket, stage }, socket) {
    if (!socket || !OWNER.test(owner || '') || !TICKET.test(ticket || '') || !['search','status'].includes(stage)) return null;
    const hashed = await hexDigest(ticket);
    const row = this.entries.get(hashed);
    if (!row || row.until <= this.now() || row.socket !== socket || row.stage !== stage || !constantEqual(row.owner, owner)) return null;
    this.entries.delete(hashed); // synchronous after hash: exactly one claim can succeed
    return { source: row.source, deadline: row.until };
  }
}

// The refused request's own id, so the client can match the answer; null when absent or itself carrying continuation material.
export function refusalId(body) {
  let id;
  try { id = JSON.parse(body)?.id; } catch {}
  return (typeof id === 'string' || Number.isFinite(id)) && !/--gate-continuation|sc1_[0-9a-f]{64}/.test(String(id)) ? id : null;
}

export function continuationRefusal(id = null, budgetInvalid = false) {
  const text = budgetInvalid
    ? 'Explicit session continuation unavailable: invalid budget. No action ran. Supply integer budget:40000 for each continuation call (begin requires 40000..4000000; search/status accept omitted budget or 20000..4000000). This syntax check does not validate the proof.'
    : 'Explicit session continuation unavailable. No action ran; restart with a current verified full on-load read.';
  return Response.json({ jsonrpc:'2.0', id, result:{ isError:true, content:[{type:'text',text}] } }, { headers:{'Cache-Control':'no-store'} });
}
