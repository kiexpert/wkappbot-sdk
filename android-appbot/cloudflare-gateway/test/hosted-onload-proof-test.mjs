import assert from "node:assert/strict";
import gateway from "../src/index.js";
import { resetSkillCache } from "../src/skills.js";
import { usePhoneOnLoadBootstrap } from "../src/onload-bootstrap-route.js";

const base = "https://wkappbot-mcp.kiexpert.workers.dev";
const originalFetch = globalThis.fetch;
const skills = ["probe-fixture-one", "probe-fixture-two"];
const config = JSON.stringify({ version: "synthetic-v1", skills });
const complete = id => "Complete phone fixture: " + id;
const sessions = new Map();
const forwarded = [];
let n = 0, seq = 100, disk = "unchanged", interruptFull = false;
const rpc = (id, result) => ({ jsonrpc: "2.0", id, result });
const toolResult = (text, error = false) => ({ isError: error, content: [{ type: "text", text }] });
const ownerToken = "Bearer synthetic-owner-fixture";
const registeredBridge = {
  idFromName: name => { assert.equal(name, "owner-device-v1"); return "bound-disposable-phone"; },
  get: key => {
    assert.equal(key, "bound-disposable-phone");
    return { fetch: async (url, init) => {
      assert.equal(url, "https://device.internal/forward");
      const envelope = JSON.parse(init.body);
      forwarded.push(envelope);
      assert.equal(envelope.method, "POST");
      assert.equal(envelope.path, "/mcp");
      const { headers } = envelope;
      if (headers.authorization !== ownerToken) return Response.json({ error: "unauthorized" }, { status: 401 });
      const { id, method, params } = JSON.parse(envelope.body);
      if (method === "initialize") {
        const minted = (++n).toString(16).padStart(32, "0");
        sessions.set(minted, new Set());
        return Response.json(rpc(id, { capabilities: { tools: {} } }), { headers: { "Mcp-Session-Id": minted } });
      }
      const seen = sessions.get(headers["mcp-session-id"]);
      if (!seen) return Response.json({ error: "no verified session" }, { status: 404 });
      const argv = params.arguments?.args ?? [];
      if (params.name === "wkappbot_cli" && argv[0] === "skill" && argv[1] === "search")
        return Response.json(rpc(id, toolResult("Phone fixture search result")));
      if (params.name === "wkappbot_cli" && argv[0] === "skill" && argv[1] === "read" && skills.includes(argv[2])) {
        if (interruptFull) {
          interruptFull = false;
          return Response.json({ error: "disposable response failed before completion" }, { status: 503 });
        }
        // Models the phone's successful full-response callback, not a Worker-side receipt.
        const response = Response.json(rpc(id, toolResult(complete(argv[2]))));
        seen.add(argv[2]);
        return response;
      }
      const missing = skills.filter(x => !seen.has(x));
      if (missing.length) return Response.json(rpc(id, {
        ...toolResult("Ordinary tool did not run", true),
        structuredContent: { ok: false, error: "on_load_blocked", phase: "pre_execution", missing }
      }));
      if (params.name === "saf_write") disk = params.arguments.text;
      return Response.json(rpc(id, toolResult(disk)));
    }};
  }
};
const env = { DEVICE: registeredBridge, DEVICE_KEY: "a".repeat(64) };
const pilot = { ...env, APPBOT_PHONE_ONLOAD_PROOF: config };
const request = (path, method, params, { session, auth = ownerToken, state = pilot } = {}) => {
  const headers = { "Content-Type": "application/json" };
  if (auth) headers.Authorization = auth;
  if (session) headers["Mcp-Session-Id"] = session;
  return gateway.fetch(new Request(base + path, {
    method: "POST", headers,
    body: JSON.stringify({ jsonrpc: "2.0", id: ++seq, method, params })
  }), state);
};
const tool = (name, arguments_, options = {}, path = "/mcp") =>
  request(path, "tools/call", { name, arguments: arguments_ }, options);
const skill = (id, options = {}, additions = {}, path = "/mcp") =>
  tool("wkappbot_cli", { args: ["skill", "read", id], ...additions }, options, path);
const saf = (session, write = false) =>
  tool(write ? "saf_write" : "saf_read", { label: "documents", path: "fixture.txt", ...(write ? { text: "updated" } : {}) }, { session });
const blocked = async (response, missing) => {
  const result = (await response.json()).result;
  assert.equal(result.isError, true);
  assert.deepEqual(result.structuredContent, { ok: false, error: "on_load_blocked", phase: "pre_execution", missing });
};
const content = async response => (await response.json()).result.content[0].text;

try {
  resetSkillCache();
  globalThis.fetch = async (url, init) => {
    // Only fixed public catalog fetches may leave the Worker. No phone bearer/session may be forwarded to them.
    const parsed = new URL(url);
    const headers = new Headers(init?.headers);
    assert.equal(headers.get("authorization"), null);
    assert.equal(headers.get("mcp-session-id"), null);
    if (parsed.hostname === "api.github.com")
      return Response.json({ tree: skills.map(id => ({ type: "blob", path: "skills/fixture/" + id + ".skill.json" })) });
    assert.equal(parsed.hostname, "raw.githubusercontent.com");
    return Response.json({ title: "Public catalog fixture", steps: ["Catalog response has no phone receipt"] });
  };
  const a = (await request("/mcp", "initialize", {})).headers.get("Mcp-Session-Id");
  const b = (await request("/mcp", "initialize", {})).headers.get("Mcp-Session-Id");
  assert.match(a, /^[0-9a-f]{32}$/);
  assert.match(b, /^[0-9a-f]{32}$/);
  assert.notEqual(a, b);
  const starts = forwarded.length;
  assert.match(await content(await skill(skills[0], { session: a, state: env })), /Catalog response/);
  assert.match(await content(await skill(skills[0], { session: a, state: { ...env, APPBOT_PHONE_ONLOAD_PROOF: "{}" } })), /Catalog response/);
  assert.match(await content(await skill(skills[0], { session: a, auth: null }, {}, "/skills/mcp")), /Catalog response/);
  assert.match(await content(await skill(skills[0], { session: a }, { budget: 250 })), /Catalog response/);
  assert.equal(forwarded.length, starts, "catalog results must not be phone receipts");
  await blocked(await saf(a, true), skills);
  assert.equal(disk, "unchanged");
  assert.equal(await content(await tool("wkappbot_cli", { args: ["skill", "search", "fixture", "change", "file"] }, { session: a })), "Phone fixture search result");
  await blocked(await saf(a), skills);
  assert.equal((await skill(skills[0], { session: a, auth: "Bearer other-fixture" })).status, 401);
  assert.equal((await skill(skills[0], {})).status, 404);
  assert.equal((await skill(skills[0], { session: a, auth: null })).status, 401);
  interruptFull = true;
  assert.equal((await skill(skills[0], { session: a })).status, 503);
  await blocked(await saf(a, true), skills);
  assert.equal(disk, "unchanged");
  assert.equal(await content(await skill(skills[0], { session: a })), complete(skills[0]));
  await blocked(await saf(a), [skills[1]]);
  await blocked(await saf(a, true), [skills[1]]);
  assert.equal(disk, "unchanged");
  assert.equal(await content(await skill(skills[1], { session: a })), complete(skills[1]));
  assert.equal(await content(await saf(a, true)), "updated");
  assert.equal(await content(await saf(a)), "updated");
  await blocked(await saf(b), skills);
  await blocked(await saf(b, true), skills);
  assert.equal(disk, "updated");
  assert.equal(forwarded.find(x => x.headers["mcp-session-id"] === a)?.headers.authorization, ownerToken);
  const validRead = JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/call",
    params: { name: "wkappbot_cli", arguments: { args: ["skill", "read", skills[0]] } } });
  assert.equal(usePhoneOnLoadBootstrap(validRead, config), true);
  assert.equal(usePhoneOnLoadBootstrap(validRead, JSON.stringify({ version: "synthetic-v1", skills: [skills[0], skills[0]] })), false);
  console.log("PASS hosted same-session proof: public and partial keep gate locked; exact full phone reads unlock only A; B stays locked with unchanged data");
} finally {
  globalThis.fetch = originalFetch;
  resetSkillCache();
}
