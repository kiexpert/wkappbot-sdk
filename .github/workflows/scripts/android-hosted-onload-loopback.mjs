// Disposable CI loopback only. Actual Worker and DeviceConnection are used;
// a trusted local test peer carries the existing framed HTTP protocol over ADB
// to the real Android proof APK. This is not a Cloudflare deployment or live WS enrollment.
import { createServer } from "node:http";
import gateway, { DeviceConnection } from "../../../android-appbot/cloudflare-gateway/src/index.js";

const BASE = "https://wkappbot-mcp.kiexpert.workers.dev";
const PHONE = "http://127.0.0.1:8876/mcp";
const PATHS = new Set(["/mcp", "/skills/mcp", "/health"]);
const names = ["fixture-one", "fixture-two"];
const directFetch = globalThis.fetch.bind(globalThis);
globalThis.fetch = async (target, init) => {
  const uri = new URL(typeof target === "string" ? target : target.url);
  const headers = new Headers(init?.headers);
  if (headers.has("authorization") || headers.has("mcp-session-id"))
    throw Error("fixture catalog never accepts client credentials");
  if (uri.href === "https://api.github.com/repos/kiexpert/wkappbot-sdk/git/trees/main?recursive=1")
    return Response.json({ tree: names.map(id => ({ type: "blob", path: "skills/fixture/" + id + ".skill.json" })) });
  if (uri.origin === "https://raw.githubusercontent.com" && names.some(id =>
    uri.pathname === "/kiexpert/wkappbot-sdk/main/skills/fixture/" + id + ".skill.json"))
    return Response.json({ title: "Public fixture only", steps: ["Public fixture only; not a phone response."] });
  throw Error("unexpected network destination in disposable Worker");
};

let device;
const peer = {
  readyState: 1,
  send(message) {
    const request = JSON.parse(message);
    if (request.type !== "http_request" || request.method !== "POST" || request.path !== "/mcp")
      throw Error("unexpected fixture phone route");
    // Fixed loopback target: never derive destination from the caller or forward redirects.
    void (async () => {
      let reply;
      try {
        const response = await directFetch(PHONE, { method: "POST", headers: request.headers,
          body: request.body, redirect: "manual", signal: AbortSignal.timeout(12_000) });
        reply = { status: response.status, headers: Object.fromEntries(response.headers),
          body: await response.text() };
      } catch {
        reply = { status: 502, headers: { "content-type": "application/json" },
          body: '{"error":"loopback_phone_unavailable"}' };
      }
      device.webSocketMessage(peer, JSON.stringify({ type: "http_response", id: request.id, ...reply }));
    })();
  },
};
device = new DeviceConnection({ getWebSockets: () => [peer] }, {});
const env = {
  APPBOT_PHONE_ONLOAD_PROOF: JSON.stringify({ version: "fixture-v1", skills: names }),
  DEVICE_KEY: "a".repeat(64), // local presence marker, never used to enroll or accept a real device.
  DEVICE: {
    idFromName(name) { if (name !== "owner-device-v1") throw Error("unexpected fixture"); return "loopback"; },
    get(id) { if (id !== "loopback") throw Error("unexpected fixture"); return {
      fetch(input, init) { return device.fetch(new Request(input, init)); },
    }; },
  },
};
createServer(async (request, response) => {
  try {
    if (!PATHS.has(request.url) || !["GET", "POST"].includes(request.method)) {
      response.writeHead(404).end(); return;
    }
    const buffer = [];
    let total = 0;
    for await (const chunk of request) {
      total += chunk.length;
      if (total > 32_768) { response.writeHead(413).end(); return; }
      buffer.push(chunk);
    }
    const headers = new Headers();
    for (const k of ["authorization", "mcp-session-id", "content-type", "accept"]) {
      if (typeof request.headers[k] === "string") headers.set(k, request.headers[k]);
    }
    const result = await gateway.fetch(new Request(BASE + request.url, { method: request.method, headers,
      ...(request.method === "POST" ? { body: Buffer.concat(buffer) } : {}) }), env);
    response.writeHead(result.status, Object.fromEntries(result.headers));
    response.end(Buffer.from(await result.arrayBuffer()));
  } catch {
    if (!response.headersSent) response.writeHead(502);
    response.end();
  }
}).listen(8877, "127.0.0.1");
