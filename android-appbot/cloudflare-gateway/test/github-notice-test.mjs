import assert from "node:assert/strict";
import { createHmac } from "node:crypto";
import gateway from "../src/index.js";
import { facts, seenStore } from "../src/github-notice.js";

const secret = "made-up-webhook-secret";
const rules = JSON.stringify([{ repo: "o/r", events: ["pull_request", "issue_comment"], to: ["alice"] }]);
const data = new Map();
const storage = { get: async k => data.get(k), put: async (k, v) => void data.set(k, v) };
let phone = 200, forwarded = [];
const env = { GITHUB_WEBHOOK_SECRET: secret, GITHUB_NOTICE_RULES: rules, DEVICE: { idFromName: () => 1, get: () => ({
  fetch: async (url, init) => {
    if (url.endsWith("/github-seen")) return seenStore(storage, JSON.parse(init.body));
    forwarded.push(JSON.parse(init.body)); return new Response("", { status: phone });
  } }) } };
const pr = (change = {}, action = "opened") => ({ action, repository: { full_name: "o/r", private: true },
  pull_request: { number: 7, draft: false, title: "Fix \"it\"\nnow\u202e", body: "SECRET BODY", head: { sha: "a".repeat(40) }, ...change } });
let delivery = 0;
const id = () => "00000000-0000-0000-0000-" + String(++delivery).padStart(12, "0");
async function hook(body, { event = "pull_request", e = env, key = secret, guid = id() } = {}) {
  const raw = JSON.stringify(body);
  const r = await gateway.fetch(new Request("https://wkappbot-mcp.kiexpert.workers.dev/github/webhook", { method: "POST", body: raw,
    headers: { "x-hub-signature-256": "sha256=" + createHmac("sha256", key).update(raw).digest("hex"),
      "x-github-event": event, "x-github-delivery": guid } }), e);
  return [r.status, r.status === 404 ? "" : (await r.json()).reason];
}
let count = 0;
async function test(name, fn) { data.clear(); forwarded = []; phone = 200; await fn(); count++; console.log("PASS " + name); }

await test("not set up: 404; wrong signature: refused; nothing reaches the phone", async () => {
  assert.equal((await hook(pr(), { e: { ...env, GITHUB_WEBHOOK_SECRET: "" } }))[0], 404);
  assert.deepEqual(await hook(pr(), { key: "another-secret-entirely" }), [401, "signature"]);
  assert.deepEqual(await hook(pr(), { e: { ...env, GITHUB_NOTICE_RULES: "" } }), [202, "not-watched"]);
  assert.deepEqual(await hook({ ...pr(), repository: { full_name: "o/other" } }), [202, "not-watched"]);
  assert.equal(forwarded.length, 0);
});
await test("a ready pull request becomes a review request: facts and a one-line title, no body", async () => {
  assert.deepEqual(await hook(pr()), [200, "sent"]);
  assert.equal(forwarded[0].path, "/github/notice");
  const sent = JSON.parse(forwarded[0].body);
  assert.deepEqual(sent, { kind: "review_request", event: "pull_request", action: "opened", repo: "o/r", number: 7,
    head: "a".repeat(40), title: "Fix it now", url: "https://github.com/o/r/pull/7", to: ["alice"] });
  assert.ok(!forwarded[0].body.includes("SECRET"));
});
await test("drafts ask nobody; one request per pull request and head; a delivery is told once", async () => {
  assert.deepEqual(await hook(pr({ draft: true })), [202, "not-watched"]);
  const guid = id();
  assert.deepEqual(await hook(pr(), { guid }), [200, "sent"]);
  assert.deepEqual(await hook(pr(), { guid }), [202, "already-told"]);
  assert.deepEqual(await hook(pr({}, "ready_for_review")), [202, "already-told"]);
  assert.deepEqual(await hook(pr({ head: { sha: "b".repeat(40) } }, "reopened")), [200, "sent"]);
  assert.equal(forwarded.length, 2);
});
await test("a comment is a plain notice; an unreached phone is not marked as told", async () => {
  const comment = { action: "created", repository: { full_name: "o/r" }, issue: { number: 9 }, comment: { body: "SECRET" } };
  phone = 503; const guid = id();
  assert.deepEqual(await hook(comment, { event: "issue_comment", guid }), [503, "phone-not-reached"]);
  phone = 200;
  assert.deepEqual(await hook(comment, { event: "issue_comment", guid }), [200, "sent"]);
  assert.equal(facts("issue_comment", comment).url, "https://github.com/o/r/issues/9");
  assert.equal(facts("push", pr()), null);
});
await test("the same delivery arriving twice at once is told once", async () => {
  const guid = id(), slow = { ...env, DEVICE: { idFromName: () => 1, get: () => ({ fetch: async (url, init) => {
    if (url.endsWith("/forward")) await new Promise(done => setTimeout(done, 25));
    return env.DEVICE.get().fetch(url, init);
  } }) } };
  const both = await Promise.all([hook(pr(), { guid, e: slow }), hook(pr(), { guid, e: slow })]);
  assert.deepEqual(both.map(x => x[1]).sort(), ["already-told", "sent"]);
  assert.equal(forwarded.length, 1);
});
await test("events must be a list, and repository names ignore letter case", async () => {
  const withRules = list => ({ ...env, GITHUB_NOTICE_RULES: JSON.stringify(list) });
  assert.deepEqual(await hook(pr(), { e: withRules([{ repo: "o/r", events: "pull_request_review_comment", to: ["alice"] }]) }),
    [202, "not-watched"]);
  assert.deepEqual(await hook(pr(), { e: withRules([{ repo: "O/R", events: ["pull_request"], to: ["alice"] }]) }), [200, "sent"]);
});
await test("a large body with no Content-Length is cut off before it is read whole", async () => {
  let pulled = 0;
  const body = new ReadableStream({ pull(c) { pulled++; if (pulled > 500) c.close(); else c.enqueue(new Uint8Array(100_000)); } });
  const request = new Request("https://wkappbot-mcp.kiexpert.workers.dev/github/webhook", { method: "POST", body, duplex: "half" });
  assert.equal(request.headers.get("content-length"), null);
  assert.equal((await gateway.fetch(request, env)).status, 413);
  assert.ok(pulled < 20, "read " + pulled);
  assert.equal(forwarded.length, 0);
});
console.log(`GATEWAY GITHUB-NOTICE RESULT ${count}/${count}`);
