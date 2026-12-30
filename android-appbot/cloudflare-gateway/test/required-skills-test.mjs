// R1 gateway half: one versioned required-skill list, and receipts for skill calls the gateway answers itself.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import gateway from "../src/index.js";
import { DeviceConnection } from "../src/device-connection.js";
import { requiredList, resetRequiredCache, receiptFrame, receiptCallerKey } from "../src/required-skills.js";
import { skillReceiptTarget, resetSkillCache } from "../src/skills.js";
import { checkAgentHelpDiagnostic } from "./agent-help-diagnostic-fixture.mjs";

const BASE = "https://wkappbot-mcp.kiexpert.workers.dev";
let onLoad = { id: "on-load", title: "on-load", desc: "d", steps: ["one", "two"] };
const path = "skills/wkappbot-workflow/on-load.skill.json";
globalThis.fetch = async (u) => {
  u = String(u);
  if (u.startsWith("https://api.github.com/")) return Response.json({ tree: [{ path, type: "blob" }] });
  if (u.endsWith("/" + path)) return new Response(JSON.stringify(onLoad));
  return new Response("nope", { status: 404 });
};
const sent = []; // frames the DO would push to the phone
let liveReceipt = null;
let phoneRefuses = false;
let phoneStatus = 200;
const stub = { fetch: async (uri, init) => {
  const p = new URL(String(uri.url || uri)).pathname;
  if (p === "/receipt") {
    sent.push(JSON.parse(init.body));
    return liveReceipt ? liveReceipt.fetch(new Request(String(uri), init)) : Response.json({ sent: true });
  }
  if (p === "/forward") {
    if (phoneStatus === 401) return new Response("", { status: 401 });
    if (phoneStatus === 404) return Response.json({ jsonrpc:"2.0", id:5,
      error:{ code:-32001, message:"session not found" } }, { status:404, headers:{"Cache-Control":"no-store"} });
    return Response.json({ jsonrpc: "2.0", id: 1, result: phoneRefuses ?
      { isError: true, content: [{ type: "text", text: "REFUSED[skills-lock]: fixture" }] } : { forwardedToPhone: true } });
  }
  if (p === "/relay-kv") return Response.json({ value: null });
  if (p === "/status") return Response.json({ online: true });
  throw new Error("unexpected DO path " + p);
} };
const env = { DEVICE_KEY: "a".repeat(64), DEVICE: { idFromName: n => n, get: () => stub } };
const SESSION = "1".repeat(32);
const OWNER = await receiptCallerKey("Bearer phone-token");
const cli = (args, meta) => JSON.stringify({ jsonrpc: "2.0", id: 5, method: "tools/call", params: { name: "wkappbot_cli", arguments: { args }, ...(meta !== undefined ? { _meta: meta } : {}) } });
const mcp = (body, session = SESSION) => gateway.fetch(new Request(BASE + "/mcp", { method: "POST", body, headers: {
  authorization: "Bearer phone-token", "content-type": "application/json", ...(session ? { "mcp-session-id": session } : {}) } }), env);

let ok = 0, total = 0;
async function test(name, fn) { total++; await fn(); ok++; console.log("PASS " + name); }

await test("GET /skills/required is public, no-store, and carries one version with id+hash per skill", async () => {
  resetRequiredCache(); resetSkillCache();
  const r = await gateway.fetch(new Request(BASE + "/skills/required"), env);
  assert.equal(r.status, 200); assert.equal(r.headers.get("cache-control"), "no-store");
  const l = await r.json();
  assert.match(l.version, /^[0-9a-f]{12}$/); assert.equal(l.skills.length, 1);
  assert.equal(l.skills[0].id, "on-load"); assert.match(l.skills[0].hash, /^[0-9a-f]{64}$/);
  assert.equal((await gateway.fetch(new Request(BASE + "/skills/required", { method: "POST", body: "{}" }), env)).status, 405);
});
await test("changing the skill's content changes hash and list version", async () => {
  resetRequiredCache(); const a = await requiredList(env);
  onLoad = { ...onLoad, steps: ["one", "two", "three"] }; resetRequiredCache();
  const b = await requiredList(env);
  assert.notEqual(a.version, b.version); assert.notEqual(a.skills[0].hash, b.skills[0].hash);
});
await test("skill read answered by the gateway sends the phone a read receipt for that session", async () => {
  resetRequiredCache(); sent.length = 0;
  const r = await mcp(cli("skill read on-load"));
  assert.equal((await r.json()).result.isError, false);
  assert.equal(sent.length, 1);
  const list = await requiredList(env);
  assert.deepEqual(sent[0], { type: "gate_receipt", session: SESSION, owner: OWNER, kind: "read", skill: "on-load", hash: list.skills[0].hash, list_version: list.version });
});
await test("skill search sends a search receipt with the word count; --flags do not count", async () => {
  sent.length = 0;
  await mcp(cli("skill search on load briefing --json"));
  assert.deepEqual(sent, [{ type: "gate_receipt", session: SESSION, owner: OWNER, kind: "search", words: 3 }]);
});
const parity = readFileSync(new URL("../../app/src/test/resources/intent-search-parity.tsv", import.meta.url), "utf8")
  .trimEnd().split("\n").map(line => line.split("\t"));
await test("canonical four-chain counting matches shared Android fixtures", () => {
  for (const [expected, query] of parity) {
    const want = Number(expected) >= 3 ? { kind: "search", words: Number(expected) } : null;
    assert.deepEqual(skillReceiptTarget(cli(["skill", "search", query])), want, query);
  }
});
await test("one unmodified four-chain query sends a valid count only to its authenticated session", async () => {
  sent.length = 0;
  const [expected, token] = parity[0];
  const result = await mcp(cli(["skill", "search", token]));
  assert.equal((await result.json()).result.isError, false);
  assert.deepEqual(sent, [{ type: "gate_receipt", session: SESSION, owner: OWNER, kind: "search", words: Number(expected) }]);
  sent.length = 0;
  const rendered = await mcp(cli(["skill", "search", token, "--keep", "layout"]));
  assert.equal((await rendered.json()).result.isError, false);
  assert.deepEqual(sent, [{ type: "gate_receipt", session: SESSION, owner: OWNER, kind: "search", words: Number(expected) }]);
  sent.length = 0;
  assert.equal(skillReceiptTarget(cli(["skill", "search", "open", "settings", "--keep", "layout"])), null); // the --keep value is not a third word
  await mcp(cli(["skill", "search", token]), "not-a-session");
  assert.deepEqual(sent, []);
});
await test("no receipt for: a failed read, a non-required skill, a call without a session, skill list, or a phone-routed call", async () => {
  sent.length = 0;
  await mcp(cli("skill read does-not-exist"));
  await mcp(cli("skill read wkedit"));
  await mcp(cli("skill read on-load"), "");
  await mcp(cli("skill list"));
  await mcp(cli("a11y tree"));
  assert.deepEqual(sent, []);
});
await test("the complete four-chain owner intent counts as one valid search", async () => {
  sent.length = 0;
  const token = "상태를-확인해줘.=상태를-확인해-줘.=앱봇의-업데이트-상태를-확인해-줘.=appbot-android-update-status";
  await mcp(cli(["skill", "search", token]));
  assert.deepEqual(sent, [{ type: "gate_receipt", session: SESSION, owner: OWNER, kind: "search", words: 4 }]);
  sent.length = 0;
  await mcp(cli(["skill", "search", "원문=교정=강화=appbot--status"]));
  await mcp(cli(["skill", "search", "first = second = final wrong english sentence"]));
  assert.deepEqual(sent, []);
});
await test("documented --if-newer full read is fetched and receipt-eligible only for the same valid session and exact body", async () => {
  sent.length = 0;
  resetRequiredCache();
  const result = (await (await mcp(cli(["skill", "read", "on-load", "--if-newer"]))).json()).result;
  assert.equal(result.isError, false);
  assert.equal(sent.length, 1);
  const list = await requiredList(env);
  assert.deepEqual(sent[0], { type: "gate_receipt", session: SESSION, owner: OWNER, kind: "read", skill: "on-load", hash: list.skills[0].hash, list_version: list.version });
  sent.length = 0;
  await mcp(cli(["skill", "read", "on-load", "--if-newer"]), "");
  await mcp(cli(["skill", "read", "on-load", "--if-newer", "--keep", "one"]));
  await mcp(cli(["skill", "read", "on-load", "--unknown"]));
  assert.deepEqual(sent, []);
});
await test("a projected skill body never earns a required read receipt", async () => {
  sent.length = 0;
  const result = await mcp(cli(["skill", "read", "on-load", "--keep", "one"]));
  assert.equal((await result.json()).result.isError, false);
  assert.deepEqual(sent, []);
});
await test("the versioned read receipt is bound to the exact full body returned", async () => {
  sent.length = 0;
  const original = onLoad;
  resetRequiredCache(); await requiredList(env);
  onLoad = { ...original, steps: ["new body"] };
  const result = await mcp(cli(["skill", "read", "on-load"]));
  assert.match((await result.json()).result.content[0].text, /new body/);
  assert.deepEqual(sent, []);
  resetRequiredCache();
  await mcp(cli(["skill", "read", "on-load"]));
  assert.equal(sent.length, 1);
  onLoad = original; resetRequiredCache();
});
await test("a malformed session id never becomes a receipt", async () => {
  assert.equal(await receiptFrame(env, "not-a-session", { kind: "read", id: "on-load" }), null);
  assert.equal(skillReceiptTarget("not json"), null);
  assert.deepEqual(skillReceiptTarget(cli(["skill", "read", "on-load"])), { kind: "read", id: "on-load" });
});
await test("mandatory full body returns a visible missing-session diagnosis without recording a read", async () => {
  sent.length = 0;
  const r = (await (await mcp(cli(["skill", "read", "on-load"]), "")).json()).result;
  assert.match(r.content[0].text, /one/);
  assert.match(r.content[0].text.slice(0, 200), /session header did not reach/);
  assert.equal(r.content.length, 1);
  assert.equal(r._meta["appbot/onLoadReceipt"].status, "session_header_missing");
  assert.deepEqual(sent, []);
});
await test("a public mandatory read gives the exact body after a visible no-receipt warning, never a phone receipt", async () => {
  sent.length = 0;
  const request = new Request(BASE + "/skills/mcp", { method: "POST", body: cli(["skill", "read", "on-load"]) });
  const r = (await (await gateway.fetch(request, env)).json()).result;
  assert.equal(r.isError, false);
  assert.equal(r.content.length, 1);
  assert.match(r.content[0].text.slice(0, 200), /Public catalogue only; no authenticated phone session receipt/);
  assert.equal(r._meta["appbot/onLoadReceipt"].status, "public_catalogue_only");
  const auth = (await (await mcp(cli(["skill", "read", "on-load"]), "")).json()).result;
  const contentBody = t => t.slice(t.indexOf("\n\n") + 2);
  assert.equal(contentBody(r.content[0].text), contentBody(auth.content[0].text));
  assert.deepEqual(sent, []);
});
await test("gateway confirms only the matching acknowledgement on the device socket", async () => {
  const socket = { readyState: 1 };
  const sibling = { readyState: 1 };
  let status = "recorded";
  let heard = 0;
  liveReceipt = new DeviceConnection({ getWebSockets: () => [socket, sibling] }, env);
  socket.send = (text) => {
    heard++;
    const f = JSON.parse(text);
    assert.equal(f.session, SESSION);
    assert.equal(f.owner, OWNER);
    assert.match(f.ack, /^[a-f0-9-]{36}$/);
    const ack = (a, result) => JSON.stringify({ type: "gate_receipt_ack", ack: a, status: result });
    liveReceipt.webSocketMessage(sibling, ack(f.ack, "phone_rejected"));
    liveReceipt.webSocketMessage(socket, ack(crypto.randomUUID(), "phone_rejected"));
    queueMicrotask(() => liveReceipt.webSocketMessage(socket, ack(f.ack, status)));
  };
  try {
    for (status of ["recorded", "pending_catalog", "phone_rejected"]) {
      const r = (await (await mcp(cli(["skill", "read", "on-load"]))).json()).result;
      assert.equal(r._meta["appbot/onLoadReceipt"].status, status);
      assert.match(r.content[0].text, /one/);
      assert.equal(r.content.length, 1);
      if (status === "recorded") {
        const marker = r._meta["appbot/onLoadReceipt"].trace;
        assert.match(marker, /^[0-9a-f]{16}$/);
        assert.notEqual(marker, SESSION);
        assert.ok(r.content[0].text.startsWith("[on-load read confirmed] trace=" + marker));
        assert.ok(r.content[0].text.includes("\n\n# on-load"));
        phoneRefuses = true;
        try {
          const same = (await (await mcp(cli(["apk-update", "status"]))).json()).result;
          assert.equal(same.isError, true);
          assert.match(same.content[0].text, new RegExp("trace=" + marker + "$"));
          const other = (await (await mcp(cli("apk-update status"), "2".repeat(32))).json()).result;
          assert.equal(other.isError, true);
          assert.ok(!other.content[0].text.includes(marker));
          assert.match(other.content[0].text, /trace=[0-9a-f]{16}$/);
          const unrelated = (await (await mcp(cli("a11y tree"))).json()).result;
          assert.equal(unrelated.content[0].text, "REFUSED[skills-lock]: fixture");
        } finally { phoneRefuses = false; }
      }
      else {
        assert.ok(r.content[0].text.startsWith("[on-load read not confirmed]"));
        assert.ok(!("trace" in r._meta["appbot/onLoadReceipt"]));
        assert.ok(!r.content[0].text.includes("trace="));
      }
    }
    assert.equal(heard, 3);
    assert.equal(liveReceipt.pendingReceipts.size, 0);
  } finally { liveReceipt = null; }
});
await test("a refused receipt names the phone's category; dead sessions all answer the same 404; unknown words are not repeated", async () => {
  let reason;
  const socket = { readyState: 1, send(text) {
    const { ack } = JSON.parse(text);
    queueMicrotask(() => liveReceipt.webSocketMessage(socket, JSON.stringify({ type: "gate_receipt_ack", ack, status: "phone_rejected", reason })));
  } };
  liveReceipt = new DeviceConnection({ getWebSockets: () => [socket] }, env);
  try {
    for (reason of ["owner_missing", "bad_frame", "skill_not_required", "version_mismatch", "hash_mismatch"]) {
      const r = (await (await mcp(cli(["skill", "read", "on-load"]))).json()).result;
      assert.ok(r.content[0].text.split("\n")[0].endsWith("(reason: " + reason + ")"));
      assert.deepEqual(r._meta["appbot/onLoadReceipt"], { status: "phone_rejected", reason });
    }
    // No ownership oracle: unknown, foreign and expired sessions look exactly the same from outside.
    const seen = [], logged = [], log = console.log;
    console.log = (...args) => logged.push(args.join(" "));
    try {
      for (reason of ["session_unknown", "session_other_owner", "session_expired"]) {
        const res = await mcp(cli(["skill", "read", "on-load"]));
        seen.push({ status: res.status, headers: [...res.headers].sort(), body: await res.text() });
      }
    } finally { console.log = log; }
    assert.equal(seen[0].status, 404);
    assert.deepEqual(JSON.parse(seen[0].body), { jsonrpc: "2.0", id: 5, error: { code: -32001, message: "session not found" } });
    assert.deepEqual(seen[1], seen[0]); assert.deepEqual(seen[2], seen[0]);
    assert.ok(!seen[0].headers.some(([name]) => name.startsWith("x-appbot")));
    for (const word of ["session_unknown", "session_other_owner", "session_expired"])
      assert.ok(logged.includes("on-load receipt refused: " + word));
    reason = "secret <detail>";
    const r = (await (await mcp(cli(["skill", "read", "on-load"]))).json()).result;
    assert.ok(!JSON.stringify(r).includes("secret"));
  } finally { liveReceipt = null; }
});
await test("status diagnostics never decorate 401/404 or successful status, and never leak a raw session id", async () => {
  phoneRefuses = true;
  try {
    for (phoneStatus of [401,404]) {
      const response = await mcp(cli("apk-update status", { "openai/session": "not-a-public-identifier" }));
      assert.equal(response.status, phoneStatus);
      assert.ok(!(await response.text()).includes("trace="));
      assert.ok(![...response.headers].some(([name]) => name.startsWith("x-appbot")));
    }
    phoneStatus=200;
    for (const session of ["", "bad-session"]) {
      const response = await mcp(cli("apk-update status"), session);
      assert.ok(!(await response.text()).includes("trace="));
    }
    const response = await mcp(cli("apk-update status"));
    const body = await response.text();
    assert.ok(body.includes("trace="));
    assert.ok(!body.includes(SESSION) && !body.includes(OWNER) && !body.includes("phone-token"));
    phoneRefuses=false;
    const success = await mcp(cli("apk-update status"));
    assert.ok(!(await success.text()).includes("trace="));
  } finally { phoneRefuses=false; phoneStatus=200; }
});
await test("an offline phone or an older phone with no acknowledgement never reports recorded", async () => {
  const read = async () => (await (await mcp(cli(["skill", "read", "on-load"]))).json()).result;
  try {
    liveReceipt = new DeviceConnection({ getWebSockets: () => [] }, env);
    assert.equal((await read())._meta["appbot/onLoadReceipt"].status, "phone_offline");
    liveReceipt = new DeviceConnection({ getWebSockets: () => [socket] }, env);
    const socket = { readyState: 1, send() {} };
    const r = await read();
    assert.equal(r._meta["appbot/onLoadReceipt"].status, "ack_timeout");
    assert.match(r.content[0].text.slice(0, 200), /did not confirm/);
    assert.equal(liveReceipt.pendingReceipts.size, 0);
  } finally { liveReceipt = null; }
});
await test("a reconnect during body intake uses the replacement socket", async () => {
  let oldSends = 0;
  const oldSocket = { readyState: 1, send() { oldSends++; } };
  const newSocket = { readyState: 1, send(text) {
    const { ack } = JSON.parse(text);
    const msg = JSON.stringify({ type: "gate_receipt_ack", ack, status: "recorded" });
    connection.webSocketClose(oldSocket);
    connection.webSocketMessage(newSocket, msg);
  } };
  let online = oldSocket;
  const connection = new DeviceConnection({ getWebSockets: () => [online] }, env);
  let requestBody;
  const pending = connection.fetch({
    url: "https://device.internal/receipt",
    method: "POST",
    text: () => new Promise(resolve => { requestBody = resolve; }),
  });
  online = newSocket;
  requestBody(JSON.stringify({ type: "gate_receipt", kind: "read" }));
  assert.deepEqual(await (await pending).json(), { sent: true, status: "recorded" });
  assert.equal(oldSends, 0);
  assert.equal(connection.pendingReceipts.size, 0);
});
await test("forward remains bound to the selected live socket across reconnect", async () => {
  await import("./connection-replace-test.mjs");
});
await test("hosted MCP client must retain the exact initialize session across skill receipt and status", async () => {
  // Exercise the actual Worker and Durable Object transport. Only the phone is
  // simulated: its fixture grants the gate exclusively to the exact live
  // session and owner that acknowledged the current required catalogue.
  const tokenA = "Bearer fixture-owner-a", tokenB = "Bearer fixture-owner-b";
  const owners = new Map([[tokenA, await receiptCallerKey(tokenA)], [tokenB, await receiptCallerKey(tokenB)]]);
  const catalogue = await requiredList(env);
  const sessionState = new Map();
  const reached = [];
  let mint = 0;
  const socket = { readyState: 1, send(raw) {
    const frame = JSON.parse(raw);
    if (frame.type === "gate_receipt") {
      const state = sessionState.get(frame.session);
      if (frame.kind !== "read") return;
      const valid = state && state.owner === frame.owner;
      const matches = frame.skill === catalogue.skills[0].id &&
        frame.hash === catalogue.skills[0].hash && frame.list_version === catalogue.version;
      if (valid && matches) state.read = true;
      queueMicrotask(() => doBridge.webSocketMessage(socket, JSON.stringify({
        type: "gate_receipt_ack", ack: frame.ack, status: valid && matches ? "recorded" : "phone_rejected",
        ...(valid && matches ? {} : { reason: !state ? "session_unknown" : !valid ? "session_other_owner" : "hash_mismatch" }),
      })));
      return;
    }
    const rpc = JSON.parse(frame.body);
    const owner = owners.get(frame.headers.authorization);
    const session = frame.headers["mcp-session-id"];
    const state = sessionState.get(session);
    const reply = (status, result, headers = {}) => queueMicrotask(() => doBridge.webSocketMessage(socket,
      JSON.stringify({ type: "http_response", id: frame.id, status, headers,
        body: result === null ? "" : JSON.stringify(result) })));
    if (!owner) return reply(401, null);
    if (rpc.method === "initialize") {
      const fresh = String(++mint).padStart(32, "0");
      sessionState.set(fresh, { owner, read: false });
      return reply(200, { jsonrpc: "2.0", id: rpc.id, result: {
        protocolVersion: "2025-03-26", capabilities: {}, serverInfo: { name: "fixture", version: "1" },
      } }, { "content-type": "application/json", "mcp-session-id": fresh });
    }
    if (!state || state.owner !== owner) return reply(404, {
      jsonrpc: "2.0", id: null, error: { code: -32001, message: "session not found" },
    });
    if (rpc.method === "notifications/initialized") return reply(202, null);
    if (rpc.method !== "tools/call") throw Error("unexpected fixture method");
    const result = state.read ? { content: [{ type: "text", text: "fixture status reached" }] } : {
      isError: true, content: [{ type: "text", text: "REFUSED[skills-lock]: session has no read" }],
    };
    if (state.read) reached.push(session);
    reply(200, { jsonrpc: "2.0", id: rpc.id === "named-mismatched" ? "wrong-id" : rpc.id, result }, { "content-type": "application/json" });
  }};
  const doBridge = new DeviceConnection({ getWebSockets: () => [socket] }, env);
  const fixtureEnv = { ...env, DEVICE: { idFromName: n => n, get: () => ({
    fetch: (uri, init) => doBridge.fetch(new Request(String(uri), init)),
  }) } };
  const post = (body, token, session) => gateway.fetch(new Request(BASE + "/mcp", { method: "POST", body,
    headers: { authorization: token, "content-type": "application/json", accept: "application/json, text/event-stream",
      ...(session ? { "mcp-session-id": session } : {}) } }), fixtureEnv);
  const init = async token => {
    const response = await post(JSON.stringify({ jsonrpc: "2.0", id: 10, method: "initialize",
      params: { protocolVersion: "2025-03-26", capabilities: {}, clientInfo: { name: "fixture", version: "1" } },
    }), token);
    assert.equal(response.status, 200);
    const session = response.headers.get("mcp-session-id");
    assert.match(session, /^[a-f0-9]{32}$/);
    assert.equal((await post(JSON.stringify({ jsonrpc: "2.0", method: "notifications/initialized" }), token, session)).status, 202);
    return session;
  };
  const read = async (token, session, meta) => {
    const response = await post(cli(["skill", "read", "on-load"], meta), token, session);
    assert.equal(response.headers.get("mcp-session-id"), null, "ordinary read cannot replace session");
    return response;
  };
  const probe = (token, session, meta) => post(cli(["apk-update", "status"], meta), token, session);
  const hostMeta = { "openai/session": "opaque-conversation-fixture-A" };
  const hostMatch = t => t.match(/host-conversation=([a-f0-9]{32})/)?.[1];
  const first = await init(tokenA);
  await post(cli(["skill", "search", "on-load"]), tokenA, first);
  const confirmed = (await (await read(tokenA, first, hostMeta)).json()).result;
  assert.equal(confirmed._meta["appbot/onLoadReceipt"].status, "recorded");
  const readTrace = confirmed._meta["appbot/onLoadReceipt"].trace;
  const hostTrace = hostMatch(confirmed.content[0].text);
  assert.ok(hostTrace);
  assert.ok(!confirmed.content[0].text.includes(hostMeta["openai/session"]));
  const same = await probe(tokenA, first);
  assert.equal(same.headers.get("mcp-session-id"), null, "ordinary status cannot replace session");
  assert.equal((await same.json()).result.content[0].text, "fixture status reached");
  // The observed hosted symptom: another valid initialize session using the
  // same owner sees a new trace and cannot borrow the old read.
  const second = await init(tokenA);
  const different = (await (await probe(tokenA, second, hostMeta)).json()).result;
  assert.equal(different.isError, true);
  const refusalTrace = different.content[0].text.match(/trace=([a-f0-9]{16})$/)?.[1];
  assert.ok(refusalTrace && refusalTrace !== readTrace);
  // A stable logical-conversation hint diagnoses the changed transport, but
  // does NOT unlock a new session. A forged same value has no effect either.
  assert.equal(hostMatch(different.content[0].text), hostTrace);
  await checkAgentHelpDiagnostic({ post, tokenA, tokenB, first, second, hostMeta, hostTrace, refusalTrace, hostMatch });
  const named = (token, session, meta=hostMeta, name="a11y_windows", args={}, id=7) => post(JSON.stringify({jsonrpc:"2.0", id, method:"tools/call", params:{name,arguments:args,_meta:meta}}), token, session);
  const namedSame = (await (await named(tokenA, first)).json()).result;
  assert.equal(namedSame.content[0].text, "fixture status reached");
  const namedRefused = (await (await named(tokenA, second)).json()).result;
  assert.equal(namedRefused.isError, true);
  assert.equal(hostMatch(namedRefused.content[0].text), hostTrace);
  assert.ok(namedRefused.content[0].text.endsWith("trace=" + refusalTrace));
  for (const raw of [first, second, tokenA, hostMeta["openai/session"]]) assert.ok(!namedRefused.content[0].text.includes(raw));
  for (const response of [await named(tokenA, second, hostMeta, "a11y_tree"), await named(tokenA, second, hostMeta, "a11y_windows", {packageName:"private"}), await named(tokenA, second, hostMeta, "a11y_windows", {}, "named-mismatched")]) {
    const result = (await response.json()).result;
    assert.equal(result.isError, true);
    assert.ok(!result.content[0].text.includes("[on-load refusal diagnostic]"));
  }
  const namedApkSame = (await (await named(tokenA, first, hostMeta, "apk_update_status")).json()).result;
  assert.equal(namedApkSame.content[0].text, "fixture status reached");
  const namedApkRefused = (await (await named(tokenA, second, hostMeta, "apk_update_status")).json()).result;
  assert.equal(namedApkRefused.isError, true);
  assert.equal(hostMatch(namedApkRefused.content[0].text), hostTrace);
  assert.ok(namedApkRefused.content[0].text.endsWith("trace=" + refusalTrace));
  for (const raw of [first, second, tokenA, hostMeta["openai/session"]]) assert.ok(!namedApkRefused.content[0].text.includes(raw));
  for (const [args, id] of [[{extra: "secret-term"},7], [null,7], [[],7], ["",7], [false,7], [{},"named-mismatched"]]) {
    const refusal = (await (await named(tokenA, second, hostMeta, "apk_update_status", args, id)).json()).result;
    assert.equal(refusal.isError, true);
    assert.ok(!refusal.content[0].text.includes("[on-load refusal diagnostic]"));
    assert.ok(!refusal.content[0].text.includes("secret-term"));
  }
  assert.equal((await named(tokenB, first, hostMeta, "apk_update_status")).status, 404);
  const namedArgs = (await (await named(tokenA, second, hostMeta, "a11y_windows", {budget:40000, keep:["secret-term"]})).json()).result;
  assert.equal(hostMatch(namedArgs.content[0].text), hostTrace);
  assert.ok(!namedArgs.content[0].text.includes("secret-term"));
  assert.equal((await named(tokenB, first)).status, 404);

  assert.match(different.content[0].text, /edge-client-cert=absent/);
  assert.ok(!different.content[0].text.includes(hostMeta["openai/session"]));
  const changed = (await (await probe(tokenA, second, { "openai/session": "other-conversation" })).json()).result;
  assert.equal(changed.isError, true);
  assert.notEqual(hostMatch(changed.content[0].text), hostTrace);
  assert.ok(hostMatch(changed.content[0].text));
  const absent = (await (await probe(tokenA, second)).json()).result;
  assert.equal(absent.isError, true);
  assert.match(absent.content[0].text, /host-conversation=absent/);
  const spoof = new Request(BASE + "/mcp", { method: "POST", body: cli(["apk-update", "status"], hostMeta),
    headers: { authorization: tokenA, "content-type": "application/json", "mcp-session-id": second,
      "client-cert": "spoofed-certificate", "x-client-cert-verified": "SUCCESS" } });
  const spoofed = (await (await gateway.fetch(spoof, fixtureEnv)).json()).result;
  assert.equal(spoofed.isError, true);
  assert.match(spoofed.content[0].text, /edge-client-cert=absent/);
  assert.equal(hostMatch(spoofed.content[0].text), hostTrace);
  // The known protocol hint is diagnostic only. Unknown values must not be
  // echoed or change the refusal for this unstudied session.
  for (const [header, expected] of [
    ["2025-11-25", "2025-11-25"], ["2026-07-28", "2026-07-28"],
    ["arbitrary-private-value", "other"],
  ]) {
    const versioned = new Request(BASE + "/mcp", { method: "POST", body: cli(["apk-update", "status"], hostMeta),
      headers: { authorization: tokenA, "content-type": "application/json", "mcp-session-id": second,
        "mcp-protocol-version": header } });
    const versionedResult = (await (await gateway.fetch(versioned, fixtureEnv)).json()).result;
    assert.equal(versionedResult.isError, true);
    assert.ok(versionedResult.content[0].text.includes("mcp-protocol=" + expected));
    assert.ok(!versionedResult.content[0].text.includes("arbitrary-private-value"));
  }
  for (const [tlsClientAuth, expected] of [
    [{ certPresented: "1", certVerified: "SUCCESS", certRevoked: "0" }, "edge-verified"],
    [{ certPresented: "1", certVerified: "FAILED", certRevoked: "0" }, "present"],
    [{ certPresented: "1", certVerified: "SUCCESS", certRevoked: "1" }, "present"],
  ]) {
    const edge = new Request(BASE + "/mcp", { method: "POST", body: cli(["apk-update", "status"], hostMeta),
      headers: { authorization: tokenA, "content-type": "application/json", "mcp-session-id": second } });
    Object.defineProperty(edge, "cf", { value: { tlsClientAuth } });
    const r = (await (await gateway.fetch(edge, fixtureEnv)).json()).result;
    assert.equal(r.isError, true);
    assert.ok(r.content[0].text.includes("edge-client-cert=" + expected + " "));
  }
  for (const invalid of [null, {}, ["spoof"], "x".repeat(257), "line\nbreak"]) {
    const r = (await (await probe(tokenA, second, { "openai/session": invalid })).json()).result;
    assert.equal(r.isError, true);
    assert.match(r.content[0].text, /host-conversation=invalid/);
  }
  const otherOwner = await init(tokenB);
  const namedOther = (await (await named(tokenB, otherOwner)).json()).result;
  assert.equal(namedOther.isError, true);
  assert.ok(hostMatch(namedOther.content[0].text));
  assert.notEqual(hostMatch(namedOther.content[0].text), hostTrace);

  const otherOwnerResult = (await (await probe(tokenB, otherOwner, hostMeta)).json()).result;
  assert.equal(otherOwnerResult.isError, true);
  assert.ok(hostMatch(otherOwnerResult.content[0].text));
  assert.notEqual(hostMatch(otherOwnerResult.content[0].text), hostTrace);
  assert.equal((await probe(tokenB, first, hostMeta)).status, 404);
  // Foreign and expired reads cannot record or leak ownership/ids.
  const foreign = await read(tokenB, first, hostMeta);
  assert.equal(foreign.status, 404);
  const foreignBody = await foreign.text();
  assert.equal((await probe(tokenB, first)).status, 404);
  const recovered = (await (await read(tokenA, second)).json()).result;
  assert.equal(recovered._meta["appbot/onLoadReceipt"].trace, refusalTrace);
  assert.equal((await (await probe(tokenA, second)).json()).result.content[0].text, "fixture status reached");
  sessionState.delete(first);
  const dead = await read(tokenA, first);
  assert.equal(dead.status, 404);
  assert.equal(await dead.text(), foreignBody);
  assert.equal((await probe(tokenA, first)).status, 404);
  const third = await init(tokenA);
  const after404 = (await (await probe(tokenA, third)).json()).result;
  assert.equal(after404.isError, true, "reinitialize does not inherit receipts");
  assert.deepEqual(reached, [first, first, first, first, second]);
  assert.equal(doBridge.pending.size, 0);
  assert.equal(doBridge.pendingReceipts.size, 0);
});
console.log("GATEWAY REQUIRED RESULT " + ok + "/" + total);
assert.equal(ok, total);

// Explicit read-only continuation is part of the existing mandatory gateway CI.
await import("./explicit-continuation-test.mjs");
