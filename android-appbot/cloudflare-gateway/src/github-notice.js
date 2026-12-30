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
  return [...new Set(rules.filter(r => r?.repo === repo && r.events?.includes(event)).flatMap(r => Array.isArray(r.to) ? r.to : [])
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

// Runs in the Durable Object: has this key been delivered? mark: remember it.
export async function seenStore(storage, { keys, mark }) {
  const seen = (await storage.get("github-seen")) || [];
  if (mark) await storage.put("github-seen", [...seen, ...keys.filter(k => !seen.includes(k))].slice(-MAX_SEEN));
  return Response.json({ seen: keys.some(k => seen.includes(k)) });
}

export async function handleWebhook(request, env) {
  const secret = String(env.GITHUB_WEBHOOK_SECRET || "");
  if (secret.length < 16 || !env.DEVICE) return new Response("Not found", { status: 404 });
  if (request.method !== "POST") return new Response("Method not allowed", { status: 405, headers: { Allow: "POST" } });
  if (Number(request.headers.get("content-length")) > MAX_BODY) return answer(413, "too-large");
  const raw = await request.text();
  if (raw.length > MAX_BODY) return answer(413, "too-large");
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
  if (found.kind === "review_request") keys.push("review:" + found.repo + "#" + found.number + "@" + found.head);
  const store = mark => stub.fetch("https://device.internal/github-seen", { method: "POST", body: JSON.stringify({ keys, mark }) });
  if ((await (await store(false)).json()).seen) return answer(202, "already-told");
  const sent = await stub.fetch("https://device.internal/forward", { method: "POST", headers: { "content-type": "application/json" },
    body: JSON.stringify({ method: "POST", path: "/github/notice", headers: { "content-type": "application/json" },
      body: JSON.stringify({ ...found, to }) }) }).catch(() => null);
  if (sent?.status !== 200) return answer(503, "phone-not-reached"); // not marked: it can be redelivered by hand
  await store(true);
  return answer(200, "sent");
}
