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
export async function receiptFrame(env, session, target) {
  if (!/^[0-9a-f]{32}$/.test(session || "") || !target) return null;
  if (target.kind === "search") return { type: "gate_receipt", session, kind: "search", words: target.words };
  try {
    const list = await requiredList(env);
    const hit = list.skills.find(s => s.id === target.id);
    if (!hit) return null; // not a required skill: nothing to receipt
    return { type: "gate_receipt", session, kind: "read", skill: hit.id, hash: hit.hash, list_version: list.version };
  } catch { return null; }
}
