// Public, read-only skill search for the AppBot gateway. Serves the
// `skill search|read|list` subcommands of the wkappbot_cli MCP tool from this
// repository's public skills/ tree, so they work while the phone is offline.
// Only this repository is ever contacted; no credentials are required.
import bundledIndex from "./skills-index.json" with { type: "json" };
export const SKILL_REPO = "kiexpert/wkappbot-sdk";
const TREE_TTL_MS = 10 * 60 * 1000;
const ID_RE = /^[A-Za-z0-9._ -]{1,120}$/;
const validSegment = s => ID_RE.test(s) && s === s.trim() && s !== "." && s !== "..";
const SKILL_PATH_RE = /^skills\/([^/]+)\/([^/]+)\.skill\.json$/;
const RETRY_AFTER_MS = 60_000;
const bundledEntries = bundledIndex.filter(([app, id]) => validSegment(app) && validSegment(id)).map(([app, id, title, desc, tags]) => ({
  app, id, path: `skills/${app}/${id}.skill.json`,
  ...(typeof title === "string" ? { metadata: { title, desc, tags } } : {}),
}));
const bundledMetadata = new Map(bundledEntries.filter(e => e.metadata).map(e => [e.path, e.metadata]));
let treeCache = { retryAt: 0, entries: null };

export function resetSkillCache() { treeCache = { retryAt: 0, entries: null }; }

export function parseSkillJson(text) {
  return JSON.parse(String(text).replace(/^\uFEFF/, ""));
}

export async function skillTree(env, now = Date.now()) {
  if (treeCache.entries && now < treeCache.retryAt) return treeCache.entries;
  const headers = { "User-Agent": "wkappbot-mcp-gateway", Accept: "application/vnd.github+json" };
  if (env?.GITHUB_TOKEN) headers.Authorization = "Bearer " + env.GITHUB_TOKEN;
  try {
    const res = await fetch(`https://api.github.com/repos/${SKILL_REPO}/git/trees/main?recursive=1`, { headers });
    if (!res.ok) throw new Error("GitHub tree unavailable");
    const data = await res.json();
    if (data?.truncated || !Array.isArray(data?.tree)) throw new Error("Incomplete GitHub tree");
    const entries = [];
    for (const t of data.tree) {
      const m = SKILL_PATH_RE.exec(t?.path || "");
      if (m && validSegment(m[1]) && validSegment(m[2]) && t.type === "blob") {
        const metadata = bundledMetadata.get(t.path);
        entries.push({ app: m[1], id: m[2], path: t.path, ...(metadata ? { metadata } : {}) });
      }
    }
    if (!entries.length) throw new Error("Empty GitHub skill catalog");
    treeCache = { retryAt: now + TREE_TTL_MS, entries };
  } catch {
    // Transport failures and truncated responses are not valid empty catalogs.
    treeCache = { retryAt: now + RETRY_AFTER_MS, entries: treeCache.entries ?? bundledEntries };
  }
  return treeCache.entries;
}

const norm = (s) => String(s ?? "").normalize("NFKC").toLowerCase();
const words = (s) => [...new Set(norm(s).split(/[^a-z0-9가-힣]+/).filter(Boolean))];
const same = (a, b) => norm(a) === norm(b);

// Rank by id only: all query words in id +6, id equals joined query +10,
// -ref/-t3 minus 3 and -howto minus 1 applied only when the id matched.
export function idScore(id, queryWords) {
  const lid = norm(id);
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
  const title = norm(skill.title);
  const desc = norm(skill.desc);
  const tags = norm((Array.isArray(skill.tags) ? skill.tags : []).join(" "));
  let s = 0;
  for (const w of queryWords) {
    if (title.includes(w)) s += 3;
    if (tags.includes(w)) s += 2;
    if (desc.includes(w)) s += 1;
  }
  return Math.min(10, s);
}

async function fetchSkill(path) {
  const res = await fetch(`https://raw.githubusercontent.com/${SKILL_REPO}/main/${path.split("/").map(encodeURIComponent).join("/")}`,
    { headers: { "User-Agent": "wkappbot-mcp-gateway" } });
  if (!res.ok) throw new Error("skill fetch failed (HTTP " + res.status + ")");
  let sk;
  try { sk = parseSkillJson(await res.text()); }
  catch { throw new Error("invalid skill format: " + path); }
  if (!sk || typeof sk !== "object" || Array.isArray(sk) ||
      (sk.steps != null && (!Array.isArray(sk.steps) || sk.steps.some(s => typeof s !== "string"))) ||
      (sk.tags != null && (!Array.isArray(sk.tags) || sk.tags.some(t => typeof t !== "string")))) {
    throw new Error("invalid skill format: " + path);
  }
  return sk;
}

export async function searchSkills(env, query, limit = 8) {
  const qw = words(query);
  if (!qw.length) throw new Error("usage: skill search <topic words>");
  const entries = await skillTree(env);
  const counts = new Map();
  for (const e of entries) counts.set(norm(e.id), (counts.get(norm(e.id)) ?? 0) + 1);
  const bestFirst = (a, b) => b.score - a.score || a.id.length - b.id.length ||
    a.id.localeCompare(b.id) || a.app.localeCompare(b.app);
  const score = (e, sk) => ({
    ...e, selector: counts.get(norm(e.id)) > 1 ? `${e.app}/${e.id}` : e.id,
    score: idScore(e.id, qw) + (sk ? contentScore(sk, qw) : 0),
    title: sk?.title || "", desc: sk?.desc || "",
  });
  // Score the whole bundled metadata catalog. Bounded network fetches are only
  // needed for new IDs not yet present when the Worker was built.
  const ranked = entries.filter(e => e.metadata).map(e => score(e, e.metadata));
  const missing = entries.filter(e => !e.metadata).map(e => score(e, null)).sort(bestFirst);
  const detailed = await Promise.all(missing.slice(0, Math.max(limit * 2, 12)).map(async e => {
    try { return score(e, await fetchSkill(e.path)); }
    catch { return e; }
  }));
  return [...ranked, ...detailed].filter(e => e.score > 0).sort(bestFirst).slice(0, limit);
}

export async function readSkill(env, selector) {
  const parts = selector.split("/");
  if (parts.length > 2 || parts.some(p => !validSegment(p))) throw new Error("invalid skill id");
  const [app, id] = parts.length === 2 ? parts : [null, parts[0]];
  const entries = await skillTree(env);
  const hits = entries.filter(e => same(e.id, id) && (!app || same(e.app, app)));
  if (!hits.length) throw new Error("skill not found: " + selector + " (try: skill search " + id + ")");
  if (hits.length > 1) {
    throw new Error("ambiguous skill id; specify one of: " + hits.map(e => `${e.app}/${e.id}`).sort().join(", "));
  }
  const [hit] = hits;
  const sk = await fetchSkill(hit.path);
  const steps = (sk.steps || []).map((s, i) => `${i + 1}. ${s}`).join("\n");
  return `# ${hit.id} (${hit.app})\n${sk.title || ""}\n\n${sk.desc || ""}\n\n## Steps\n${steps}\n` +
    (sk.primary_cmd ? `\nprimary_cmd: ${sk.primary_cmd}\n` : "") +
    (sk.tags?.length ? `tags: ${sk.tags.join(", ")}\n` : "");
}

export async function listSkills(env, app) {
  const entries = await skillTree(env);
  if (app) return entries.filter(e => same(e.app, app)).map(e => e.id).sort().join("\n") || "no skills for app " + app;
  const counts = new Map();
  for (const e of entries) counts.set(e.app, (counts.get(e.app) || 0) + 1);
  return `${entries.length} public skills\n` +
    [...counts].sort().map(([a, n]) => `${a}: ${n}`).join("\n") +
    "\n(use: skill list <app> | skill search <topic> | skill read <id or app/id>)";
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

// Returns {text,isError} when argv is a `skill ...` command, else null.
export async function runSkillCommand(env, argv) {
  if (!argv.length || argv[0].toLowerCase() !== "skill") return null;
  const sub = (argv[1] || "").toLowerCase();
  try {
    if (sub === "search" || sub === "find") {
      const hits = await searchSkills(env, argv.slice(2).join(" "));
      if (!hits.length) return { text: "no matching skills", isError: false };
      return { text: hits.map(h => `${h.selector.includes(" ") ? JSON.stringify(h.selector) : h.selector}  [${h.app}]  score=${h.score}\n  ${h.title}\n  ${String(h.desc).slice(0, 200)}`).join("\n"), isError: false };
    }
    if (sub === "read" || sub === "show") {
      if (argv.length !== 3) throw new Error("usage: skill read <id or app/id>");
      return { text: await readSkill(env, argv[2]), isError: false };
    }
    if (sub === "list" || sub === "ls") {
      if (argv.length > 3 || (argv.length === 3 && !validSegment(argv[2]))) throw new Error("usage: skill list [app]");
      return { text: await listSkills(env, argv[2]), isError: false };
    }
  } catch (e) { return { text: String(e.message || e), isError: true }; }
  return { text: "usage: skill search <topic> | skill read <id or app/id> | skill list [app]", isError: true };
}

const CLI_TOOL = { name: "wkappbot_cli",
  description: "Run a wkappbot command line (everything after `wkappbot`), e.g. `a11y tree`, `a11y click \"Settings\"`, `skill search android a11y mcp`, `skill read wkedit`. Accepts a string or an argv array.",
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
      if (!r) return ok({ content: [{ type: "text", text: "Phone offline endpoint: only `skill search|read|list` is available here. Connect via /mcp for a11y commands." }], isError: true });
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
  if (!argv.length || argv[0].toLowerCase() !== "skill") return null;
  return Response.json(await handleSkillsRpc(env, msg), { headers: { "Cache-Control": "no-store" } });
}
