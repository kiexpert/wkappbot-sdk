// ONE versioned required-skill list that phone and gateway gate on. The phone fetches it from GET /skills/required on connect and caches it;
// when the gateway itself answers a skill read for a phone-routed MCP session it sends the phone a receipt (session, skill id, hash, list version).
import { skillTree, fetchSkill } from "./skills.js";

export const REQUIRED_SKILL_IDS = ["on-load"];
const TTL_MS = 5 * 60 * 1000;
let cache = { at: 0, list: null };
export function resetRequiredCache() { cache = { at: 0, list: null }; }

async function sha256Hex(text) {
  return [...new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text)))].map(b => b.toString(16).padStart(2, "0")).join("");
}

// The only words the phone may give for refusing a read receipt, and the ones that mean the session itself is dead.
export const RECEIPT_REASONS = ["owner_missing", "session_unknown", "session_other_owner", "session_expired",
  "bad_frame", "skill_not_required", "version_mismatch", "hash_mismatch"];
export const DEAD_SESSION_REASONS = ["session_unknown", "session_other_owner", "session_expired"];

// The existing phone session-owner key; no bearer is included in a receipt.
export async function receiptCallerKey(auth) {
  const token = typeof auth === "string" ? auth.match(/^Bearer (\S+)$/)?.[1] : null;
  return token ? (await sha256Hex("appbot-owner|" + token)).slice(0, 16) : null;
}

// The host's conversation id (ChatGPT sends it in params._meta) as a digest, so the phone can count a read for the next call when the host opens a
// new MCP session per call. It is a caller-supplied hint: the phone only uses it together with the verified owner and a live session.
export async function conversationTag(body) {
  let value;
  try { value = JSON.parse(body)?.params?._meta?.["openai/session"]; } catch {}
  return typeof value === "string" && /^[!-~]{1,256}$/.test(value) ? sha256Hex(value) : null;
}

// {version, skills:[{id, hash}]}; hash = sha256 of the skill JSON as the gateway serves it, version = first 12 hex of sha256 over "id:hash" lines.
export async function requiredList(env, now = Date.now()) {
  if (cache.list && now - cache.at < TTL_MS) return cache.list;
  const entries = await skillTree(env);
  const skills = [];
  for (const id of REQUIRED_SKILL_IDS) {
    const hit = entries.find(e => e.id === id);
    if (!hit) throw new Error("required skill missing: " + id);
    skills.push({ id, hash: await sha256Hex(JSON.stringify(await fetchSkill(hit.path))) });
  }
  const version = (await sha256Hex(skills.map(s => s.id + ":" + s.hash).join("\n"))).slice(0, 12);
  cache = { at: now, list: { version, skills } };
  return cache.list;
}

export async function requiredHttp(request, env) {
  const h = { "Cache-Control": "no-store", "Access-Control-Allow-Origin": "*" };
  if (request.method !== "GET") return new Response("Method not allowed", { status: 405, headers: { ...h, Allow: "GET" } });
  try { return Response.json(await requiredList(env), { headers: h }); }
  catch (e) { return Response.json({ error: "required list unavailable" }, { status: 503, headers: h }); }
}

// The frame the phone's GateReceipts understands, or null when the call is not a receipt-worthy skill call or required list is unavailable.
export async function receiptFrame(env, session, target, servedSkill) {
  if (!/^[0-9a-f]{32}$/.test(session || "") || !target) return null;
  if (target.kind === "search") return { type: "gate_receipt", session, kind: "search", words: target.words };
  try {
    if (servedSkill?.id !== target.id) return null;
    const list = await requiredList(env);
    const hit = list.skills.find(s => s.id === target.id);
    const hash = await sha256Hex(JSON.stringify(servedSkill));
    if (!hit || hit.hash !== hash) return null; // the full response must match the active list
    return { type: "gate_receipt", session, kind: "read", skill: hit.id, hash, list_version: list.version };
  } catch { return null; }
}
