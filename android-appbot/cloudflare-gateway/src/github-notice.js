// POST /github/webhook: a GitHub repository webhook turned into a short notice for the phone's AI mailbox.
// Only facts leave here (event, repository, number, head, the title cut to one short line): never a body, a comment
// or a name. The title is written by whoever opened the item: data, never an instruction.
// Off until the owner sets both Worker values: GITHUB_WEBHOOK_SECRET and GITHUB_NOTICE_RULES.
import { getDeviceStub, noStore } from "./gateway-shared.js";

const MAX_BODY = 1_000_000;
const MAX_SEEN = 500;
const EVENTS = {
  issues: ["opened", "reopened", "closed"],
  issue_comment: ["created"],
  pull_request: ["opened", "reopened", "ready_for_review", "closed"],
  pull_request_review: ["submitted"],
  pull_request_review_comment: ["created"],
};
const REPO = /^[A-Za-z0-9_.-]{1,100}\/[A-Za-z0-9_.-]{1,100}$/;
const enc = new TextEncoder();
const answer = (status, reason) => Response.json({ ok: status < 300, reason }, { status, headers: noStore });

export async function signed(secret, raw, header) {
  const given = /^sha256=([0-9a-f]{64})$/.exec(header || "")?.[1];
  if (!given) return false;
  const key = await crypto.subtle.importKey("raw", enc.encode(secret), { name: "HMAC", hash: "SHA-256" }, false, ["verify"]);
  const bytes = Uint8Array.from(given.match(/../g), h => parseInt(h, 16));
  return crypto.subtle.verify("HMAC", key, bytes, enc.encode(raw)); // constant time inside WebCrypto
}

// [{ "repo": "owner/name", "events": ["pull_request"], "to": ["recipient name"] }]; anything else: nothing is sent.
function rulesFor(env, repo, event) {
  let rules; try { rules = JSON.parse(env.GITHUB_NOTICE_RULES || "[]"); } catch { return []; }
  if (!Array.isArray(rules)) return [];
  // Repository names ignore letter case; "events" must be a list, so one name never matches inside another.
  return [...new Set(rules.filter(r => String(r?.repo || "").toLowerCase() === repo.toLowerCase() &&
    Array.isArray(r.events) && r.events.includes(event)).flatMap(r => Array.isArray(r.to) ? r.to : [])
    .filter(n => typeof n === "string" && n.length > 0 && n.length <= 64))];
}

// One short line of a title: no control or direction characters, no quotes to break out of.
const line = text => Array.from(String(text || "").replace(/[\p{C}\s"]+/gu, " ").trim()).slice(0, 100).join("");

// The facts of one delivery, or null when it is not one to tell about.
export function facts(event, body) {
  const action = body?.action, repo = body?.repository?.full_name;
  if (!EVENTS[event]?.includes(action) || !REPO.test(repo || "")) return null;
  const item = body.pull_request || body.issue;
  const number = item?.number;
  if (!Number.isSafeInteger(number) || number < 1) return null;
  const pull = !!(body.pull_request || body.issue?.pull_request);
  const review = event === "pull_request" && action !== "closed";
  if (review && item.draft !== false) return null; // a draft asks nobody
  const head = /^[0-9a-f]{40}$/.test(body.pull_request?.head?.sha || "") ? body.pull_request.head.sha : "";
  return { kind: review ? "review_request" : "github", event, action, repo, number, head, title: line(item.title),
    url: "https://github.com/" + repo + (pull ? "/pull/" : "/issues/") + number };
}

// Runs in the Durable Object, one call at a time: claim the keys before telling (two arrivals at once cannot both win),
// or release them when the phone was not reached.
export async function seenStore(storage, { keys, release }) {
  const seen = (await storage.get("github-seen")) || [];
  if (release) {
    await storage.put("github-seen", seen.filter(k => !keys.includes(k)));
    return Response.json({ seen: false });
  }
  if (keys.some(k => seen.includes(k))) return Response.json({ seen: true });
  await storage.put("github-seen", [...seen, ...keys].slice(-MAX_SEEN));
  return Response.json({ seen: false });
}

// The body, or null past MAX_BODY bytes: reading stops there, whatever Content-Length said or did not say.
async function boundedText(request) {
  if (Number(request.headers.get("content-length")) > MAX_BODY) return null;
  const reader = request.body?.getReader();
  if (!reader) return "";
  const parts = [];
  let size = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    size += value.byteLength;
    if (size > MAX_BODY) { await reader.cancel().catch(() => {}); return null; }
    parts.push(value);
  }
  return new Blob(parts).text();
}

export async function handleWebhook(request, env) {
  const secret = String(env.GITHUB_WEBHOOK_SECRET || "");
  if (secret.length < 16 || !env.DEVICE) return new Response("Not found", { status: 404 });
  if (request.method !== "POST") return new Response("Method not allowed", { status: 405, headers: { Allow: "POST" } });
  const raw = await boundedText(request);
  if (raw === null) return answer(413, "too-large");
  if (!await signed(secret, raw, request.headers.get("x-hub-signature-256"))) return answer(401, "signature");
  const event = request.headers.get("x-github-event") || "";
  const delivery = request.headers.get("x-github-delivery") || "";
  if (event === "ping") return answer(200, "pong");
  if (!/^[0-9a-f-]{36}$/i.test(delivery)) return answer(400, "delivery");
  let body; try { body = JSON.parse(raw); } catch { return answer(400, "not-json"); } // content type must be JSON
  const found = facts(event, body);
  const to = found ? rulesFor(env, found.repo, event) : [];
  if (!to.length) return answer(202, "not-watched");
  const stub = getDeviceStub(env);
  const keys = [delivery];
  if (found.kind === "review_request") keys.push("review:" + found.repo.toLowerCase() + "#" + found.number + "@" + found.head);
  const store = release => stub.fetch("https://device.internal/github-seen", { method: "POST", body: JSON.stringify({ keys, release }) });
  if ((await (await store(false)).json()).seen) return answer(202, "already-told");
  const sent = await stub.fetch("https://device.internal/forward", { method: "POST", headers: { "content-type": "application/json" },
    body: JSON.stringify({ method: "POST", path: "/github/notice", headers: { "content-type": "application/json" },
      body: JSON.stringify({ ...found, to }) }) }).catch(() => null);
  if (sent?.status !== 200) { // released: it can be redelivered by hand
    await store(true);
    return answer(503, "phone-not-reached");
  }
  return answer(200, "sent");
}
