// Public, read-only skill search for the AppBot gateway. Serves the
// `skill search|read|list` subcommands of the wkappbot_cli MCP tool from this
// repository's public skills/ tree, so they work while the phone is offline.
// Only this repository is ever contacted; no credentials are required.
import bundledIndex from "./skills-index.json" with { type: "json" };
export const SKILL_REPO = "kiexpert/wkappbot-sdk";
const TREE_TTL_MS = 10 * 60 * 1000;
const ID_RE = /^[A-Za-z0-9._-]{1,120}$/;
const SKILL_PATH_RE = /^skills\/([A-Za-z0-9._-]+)\/([A-Za-z0-9._-]+)\.skill\.json$/;
let treeCache = { at: 0, entries: null };

export function resetSkillCache() { treeCache = { at: 0, entries: null }; }

export function parseSkillJson(text) {
  // Some skill files carry a UTF-8 BOM (U+FEFF) that JSON.parse rejects.
  return JSON.parse(String(text).replace(/^﻿/, "").replaceAll("﻿", ""));
}

export async function skillTree(env, now = Date.now()) {
  if (treeCache.entries && now - treeCache.at < TREE_TTL_MS) return treeCache.entries;
  const headers = { "User-Agent": "wkappbot-mcp-gateway", Accept: "application/vnd.github+json" };
  if (env?.GITHUB_TOKEN) headers.Authorization = "Bearer " + env.GITHUB_TOKEN;
  const res = await fetch(`https://api.github.com/repos/${SKILL_REPO}/git/trees/main?recursive=1`, { headers });
  if (!res.ok) {
    if (treeCache.entries) return treeCache.entries; // serve stale on upstream failure
    // GitHub API rate limit (shared egress IP) or outage: use the index bundled at deploy time.
    // Raw file reads are not API-limited, so search/read keep working.
    const entries = bundledIndex.map(([app, id]) => ({ app, id, path: `skills/${app}/${id}.skill.json` }));
    treeCache = { at: now - TREE_TTL_MS + 60_000, entries }; // retry the live API after 1 minute
    return entries;
  }
  const data = await res.json();
  const entries = [];
  for (const t of data.tree || []) {
    const m = SKILL_PATH_RE.exec(t.path || "");
    if (m && t.type === "blob") entries.push({ app: m[1], id: m[2], path: t.path });
  }
  treeCache = { at: now, entries };
  return entries;
}

const words = (s) => String(s || "").toLowerCase().split(/[^a-z0-9가-힣]+/).filter(Boolean);

// Rank by id only: all query words in id +6, id equals joined query +10,
// -ref/-t3 minus 3 and -howto minus 1 applied only when the id matched.
export function idScore(id, queryWords) {
  const lid = id.toLowerCase();
  if (!queryWords.length) return 0;
  let s = 0;
  const hits = queryWords.filter(w => lid.includes(w)).length;
  if (hits === queryWords.length) s += 6;
  else s += hits; // partial word matches still order candidates
  if (lid === queryWords.join("-")) s += 10;
  if (s > 0) {
    if (/-(ref|t3)$/.test(lid)) s -= 3;
    else if (/-howto$/.test(lid)) s -= 1;
  }
  return s;
}

function contentScore(skill, queryWords) {
  const title = String(skill.title || "").toLowerCase();
  const desc = String(skill.desc || "").toLowerCase();
  const tags = (Array.isArray(skill.tags) ? skill.tags : []).join(" ").toLowerCase();
  let s = 0;
  for (const w of queryWords) {
    if (title.includes(w)) s += 3;
    if (tags.includes(w)) s += 2;
    if (desc.includes(w)) s += 1;
  }
  return Math.min(10, s);
}

export async function fetchSkill(path) {
  const res = await fetch(`https://raw.githubusercontent.com/${SKILL_REPO}/main/${path}`,
    { headers: { "User-Agent": "wkappbot-mcp-gateway" } });
  if (!res.ok) throw new Error("skill fetch failed (HTTP " + res.status + ")");
  return parseSkillJson(await res.text());
}

export async function searchSkills(env, query, limit = 8) {
  const qw = words(query);
  if (!qw.length) throw new Error("usage: skill search <topic words>");
  const entries = await skillTree(env);
  const scored = entries.map(e => ({ ...e, score: idScore(e.id, qw) }));
  scored.sort((a, b) => b.score - a.score || a.id.length - b.id.length || a.id.localeCompare(b.id));
  const top = scored.slice(0, Math.max(limit * 2, 12));
  const detailed = await Promise.all(top.map(async e => {
    try {
      const sk = await fetchSkill(e.path);
      return { ...e, title: sk.title || "", desc: sk.desc || "", score: e.score + contentScore(sk, qw) };
    } catch { return { ...e, title: "", desc: "" }; }
  }));
  detailed.sort((a, b) => b.score - a.score || a.id.localeCompare(b.id));
  return detailed.filter(d => d.score > 0).slice(0, limit);
}

// `--keep FRAGMENT` (repeatable; a comma splits keywords inside one value, as on the desktop) keeps only the steps
// that contain one of the terms, numbered as in the skill; with no matching step every step is shown.
export async function readSkill(env, id, keep = []) {
  if (!ID_RE.test(id)) throw new Error("invalid skill id");
  const entries = await skillTree(env);
  const hit = entries.find(e => e.id === id) || entries.find(e => e.id.toLowerCase() === id.toLowerCase());
  if (!hit) throw new Error("skill not found: " + id + " (try: skill search " + id + ")");
  const sk = await fetchSkill(hit.path);
  const all = (sk.steps || []).map((s, i) => [i + 1, String(s)]);
  const terms = keep.flatMap(k => k.includes(",") ? k.split(",") : [k]).map(k => k.trim().toLowerCase()).filter(Boolean);
  const kept = terms.length ? all.filter(([, s]) => terms.some(t => s.toLowerCase().includes(t))) : all;
  const shown = kept.length ? kept : all;
  const note = terms.length ? (kept.length ? `(--keep: ${kept.length} of ${all.length} steps)\n` : "(--keep matched no step; all steps shown)\n") : "";
  const steps = shown.map(([n, s]) => `${n}. ${s}`).join("\n");
  return `# ${sk.id} (${hit.app})\n${sk.title || ""}\n\n${sk.desc || ""}\n\n## Steps\n${note}${steps}\n` +
    (sk.primary_cmd ? `\nprimary_cmd: ${sk.primary_cmd}\n` : "") +
    (sk.tags?.length ? `tags: ${sk.tags.join(", ")}\n` : "");
}

// Reflex lookup: a reflex is one skill step. Finds the steps that carry the query words across the best-matching
// skills and answers each with the read that recalls it (`skill read <id> --keep '<fragment>'`, the Liked-reflexes form).
export async function findReflexes(env, query, limit = 10) {
  const qw = words(query);
  if (!qw.length) throw new Error("usage: reflex <words>");
  const skills = await searchSkills(env, query, 12);
  const found = [];
  for (const h of skills) {
    let sk;
    try { sk = await fetchSkill(h.path); } catch { continue; }
    (sk.steps || []).forEach((step, i) => {
      const s = String(step);
      const ls = s.toLowerCase();
      const hits = qw.filter(w => ls.includes(w)).length;
      if (hits) found.push({ id: h.id, n: i + 1, step: s, hits, rank: h.score });
    });
  }
  const best = Math.max(0, ...found.map(f => f.hits));
  const top = found.filter(f => f.hits === best).sort((a, b) => b.rank - a.rank || a.n - b.n).slice(0, limit);
  return top.map(f => {
    const one = f.step.replace(/\s+/g, " ").trim();
    // first 60 characters, ending on a whole word; quotes dropped so the read stays one shell word
    const cut = one.length > 60 && /\S/.test(one[60]) ? one.slice(0, 60).replace(/\s+\S*$/, "") : one.slice(0, 60);
    const frag = cut.trim().replace(/'/g, "");
    return `${f.id} #${f.n}: ${one.length > 200 ? one.slice(0, 200) + "..." : one}\n  -> wkappbot skill read ${f.id} --keep '${frag}'`;
  });
}

export async function listSkills(env, app) {
  const entries = await skillTree(env);
  const sel = app ? entries.filter(e => e.app === app) : entries;
  if (app) return sel.map(e => e.id).sort().join("\n") || "no skills for app " + app;
  const counts = {};
  for (const e of entries) counts[e.app] = (counts[e.app] || 0) + 1;
  return `${entries.length} public skills\n` +
    Object.entries(counts).sort().map(([a, n]) => `${a}: ${n}`).join("\n") +
    "\n(use: skill list <app> | skill search <topic> | skill read <id>)";
}

// Tokenise a command line like a shell: whitespace splits, "..." and '...' group.
export function tokenize(line) {
  const out = []; let cur = ""; let q = null; let has = false;
  for (const ch of String(line)) {
    if (q) { if (ch === q) q = null; else cur += ch; }
    else if (ch === '"' || ch === "'") { q = ch; has = true; }
    else if (/\s/.test(ch)) { if (cur || has) out.push(cur); cur = ""; has = false; }
    else cur += ch;
  }
  if (cur || has) out.push(cur);
  return out;
}

export function toArgv(args) {
  if (Array.isArray(args)) return args.map(String);
  if (typeof args === "string") return tokenize(args);
  return [];
}

// Takes `--keep VALUE` pairs out of argv: [rest, keepValues].
function takeKeep(argv) {
  const rest = [], keep = [];
  for (let i = 0; i < argv.length; i++) {
    if (argv[i].toLowerCase() === "--keep" && i + 1 < argv.length) keep.push(argv[++i]);
    else rest.push(argv[i]);
  }
  return [rest, keep];
}

// Gateway verbs of wkappbot_cli: `skill search|read|list` and `reflex <words>`.
export const isGatewayVerb = (argv) => argv.length > 0 && ["skill", "reflex"].includes(argv[0].toLowerCase());

// Returns {text,isError} when argv is a `skill ...` or `reflex ...` command, else null.
export async function runSkillCommand(env, argvIn) {
  if (!isGatewayVerb(argvIn)) return null;
  const [argv, keep] = takeKeep(argvIn);
  if (argv[0].toLowerCase() === "reflex") {
    try {
      const lines = await findReflexes(env, argv.slice(1).join(" "));
      return { text: lines.length ? lines.join("\n") : "no reflex step matches: " + argv.slice(1).join(" "), isError: false };
    } catch (e) { return { text: String(e.message || e), isError: true }; }
  }
  const sub = (argv[1] || "").toLowerCase();
  try {
    if (sub === "search" || sub === "find") {
      const hits = await searchSkills(env, argv.slice(2).join(" "));
      if (!hits.length) return { text: "no matching skills", isError: false };
      return { text: hits.map(h => `${h.id}  [${h.app}]  score=${h.score}\n  ${h.title}\n  ${String(h.desc).slice(0, 200)}`).join("\n"), isError: false };
    }
    if (sub === "read" || sub === "show") return { text: await readSkill(env, argv[2] || "", keep), isError: false };
    if (sub === "list" || sub === "ls") return { text: await listSkills(env, argv[2]), isError: false };
  } catch (e) { return { text: String(e.message || e), isError: true }; }
  return { text: "usage: skill search <topic> | skill read <id> [--keep FRAGMENT] | skill list [app] | reflex <words>" +
    (sub === "edit" ? " (skill edit is not available on the phone yet: the public skills are read-only here)" : ""), isError: true };
}

const CLI_TOOL = { name: "wkappbot_cli",
  description: "Run a wkappbot command line (everything after `wkappbot`), e.g. `a11y tree`, `a11y click \"Settings\"`, `skill search android a11y mcp`, `skill read wkedit`, `reflex push branch`. Accepts a string or an argv array.",
  inputSchema: { type: "object", properties: { args: { oneOf: [{ type: "string" }, { type: "array", items: { type: "string" } }] } }, required: ["args"] },
  annotations: { readOnlyHint: false, openWorldHint: true } };
export const SKILLS_TOOLS = [CLI_TOOL];

// Handles one JSON-RPC message for the public /skills/mcp endpoint.
export async function handleSkillsRpc(env, msg) {
  const id = msg?.id ?? null;
  const ok = (result) => ({ jsonrpc: "2.0", id, result });
  const bad = (code, message) => ({ jsonrpc: "2.0", id, error: { code, message } });
  switch (msg?.method) {
    case "initialize":
      return ok({ protocolVersion: msg.params?.protocolVersion || "2025-06-18",
        serverInfo: { name: "wkappbot-skills", version: "1.0.0" }, capabilities: { tools: {} } });
    case "ping": return ok({});
    case "tools/list": return ok({ tools: SKILLS_TOOLS });
    case "tools/call": {
      const p = msg.params || {};
      if (p.name !== "wkappbot_cli") return bad(-32602, "unknown tool: " + p.name);
      const argv = toArgv(p.arguments?.args ?? p.arguments?.command);
      const r = await runSkillCommand(env, argv);
      if (!r) return ok({ content: [{ type: "text", text: "Phone offline endpoint: only `skill search|read|list` and `reflex <words>` are available here. Connect via /mcp for a11y commands." }], isError: true });
      return ok({ content: [{ type: "text", text: r.text }], isError: r.isError });
    }
    default: return msg?.id === undefined ? null : bad(-32601, "method not found: " + msg?.method);
  }
}

export async function skillsHttp(request, env) {
  const cors = { "Access-Control-Allow-Origin": "*", "Cache-Control": "no-store" };
  if (request.method === "OPTIONS") return new Response(null, { status: 204, headers: { ...cors,
    "Access-Control-Allow-Methods": "POST, GET, OPTIONS", "Access-Control-Allow-Headers": "content-type, accept, mcp-protocol-version, mcp-session-id" } });
  if (request.method === "GET") return Response.json({ name: "wkappbot-skills", tools: ["wkappbot_cli"], transport: "streamable-http (POST)" }, { headers: cors });
  if (request.method !== "POST") return new Response("Method not allowed", { status: 405, headers: { ...cors, Allow: "GET, POST, OPTIONS" } });
  const text = await request.text();
  if (text.length > 65536) return new Response("Request too large", { status: 413, headers: cors });
  let msg; try { msg = JSON.parse(text); } catch { return Response.json({ jsonrpc: "2.0", id: null, error: { code: -32700, message: "parse error" } }, { status: 400, headers: cors }); }
  const batch = Array.isArray(msg);
  const outs = [];
  for (const m of batch ? msg.slice(0, 20) : [msg]) { const r = await handleSkillsRpc(env, m); if (r) outs.push(r); }
  if (!outs.length) return new Response(null, { status: 202, headers: cors });
  return Response.json(batch ? outs : outs[0], { headers: cors });
}

// For authenticated /mcp POSTs: if the body is a wkappbot_cli `skill ...` call,
// answer it here (phone may be offline). Returns a Response or null.
export async function interceptMcpSkill(body, env) {
  let msg; try { msg = JSON.parse(body); } catch { return null; }
  if (msg?.method !== "tools/call" || msg.params?.name !== "wkappbot_cli" || msg.id === undefined) return null;
  const argv = toArgv(msg.params.arguments?.args ?? msg.params.arguments?.command);
  if (!isGatewayVerb(argv)) return null;
  return Response.json(await handleSkillsRpc(env, msg), { headers: { "Cache-Control": "no-store" } });
}

// The mobile gate mirrors this parser in McpActionGate. A canonical intent has four
// hyphen-separated chains in one argv item: original, restated, reinforced, English keywords.
// Count distinct source terms only; rephrasing, translations, and punctuation cannot add evidence.
const INTENT_FILLER = new Set(("a an the and or of to for in on it is are i me my you your uh um well okay ok " +
  "그냥 근데 그러니까 음 어 아 그 저 이 네 예 좀 나 너 나의 니가 내가 주인님").split(" "));
const INTENT_PART = /^[\p{L}\p{M}\p{N}\p{P}\p{S}]+$/u;
const INTENT_TERM = /[\p{L}\p{M}\p{N}]+/gu;
const LETTER = /\p{L}/u;
const ONLY_JAMO = /^[\u1100-\u11ff\u3130-\u318f\ua960-\ua97f\ud7b0-\ud7ff]+$/u;
const ENGLISH_KEYWORD = /^(?=[A-Za-z0-9]*[A-Za-z])[A-Za-z0-9]+$/;

function intentSearchWords(query) {
  const terms = query.join(" ").split(/\s+/).filter(word => word && !word.startsWith("--"));
  // Don't confuse ordinary key=value keywords with one malformed four-chain query.
  const assigned = terms.filter(term => term.includes("="));
  const canonical = assigned.some(term => (term.match(/=/g)?.length ?? 0) >= 2) ||
    (assigned.length >= 2 && assigned.some(term => !/^[A-Za-z_][A-Za-z0-9_.-]*=[^=]+$/.test(term)));
  if (!canonical) return terms.length;
  if (terms.length !== 1 || terms[0].length > 4096) return 0;
  const chains = terms[0].split("=");
  if (chains.length !== 4) return 0;
  const parts = chains.map(chain => chain.split("-"));
  if (parts.some((chain, i) => chain.some(word => !(i === 3 ? ENGLISH_KEYWORD : INTENT_PART).test(word)))) return 0;
  // A missing or punctuation-only meaning chain is not a canonical statement.
  const meaning = chains.slice(0, 3);
  if (meaning.some(chain => !LETTER.test(chain))) return 0;
  if (new Set(meaning.map(chain => (chain.normalize("NFKC").toLowerCase().match(INTENT_TERM) ?? []).join("-"))).size !== 3) return 0;
  const source = new Set();
  for (const part of parts[0]) {
    const words = part.normalize("NFKC").toLowerCase().match(INTENT_TERM) ?? [];
    for (const word of words) {
      if ([...word].length >= 2 && LETTER.test(word) && !ONLY_JAMO.test(word) && !INTENT_FILLER.has(word)) source.add(word);
    }
  }
  return Math.min(source.size, 64); // The existing receipt envelope accepts at most 64.
}

// What a gateway-answered skill call tells the phone's gate: {kind:"read", id} or {kind:"search", words}.
// Pure; null for anything that is not a successful-looking skill read/search tools/call.
export function skillReceiptTarget(body) {
  let msg; try { msg = JSON.parse(body); } catch { return null; }
  if (msg?.method !== "tools/call" || msg.params?.name !== "wkappbot_cli" || msg.id === undefined) return null;
  const [argv] = takeKeep(toArgv(msg.params.arguments?.args ?? msg.params.arguments?.command));
  if (!isGatewayVerb(argv) || argv[0].toLowerCase() !== "skill") return null;
  const sub = (argv[1] || "").toLowerCase();
  if (sub === "read" || sub === "show") return ID_RE.test(argv[2] || "") ? { kind: "read", id: argv[2] } : null;
  if (sub === "search" || sub === "find")
    return { kind: "search", words: intentSearchWords(argv.slice(2)) };
  return null;
}
