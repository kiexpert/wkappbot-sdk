import { enc, hexDigest } from "./gateway-shared.js";

// A diagnostic label, not a session id/credential; an authenticated caller can
// compare its read ACK and refusal without ever exposing the actual header.
export async function onLoadTrace(session) {
  return /^[0-9a-f]{32}$/.test(session || "")
    ? (await hexDigest("appbot-onload-trace-v1|" + session)).slice(0, 16) : null;
}
// ChatGPT may create a new transport session per call. Its documented
// params._meta["openai/session"] is a conversation correlation hint, NOT
// authority. Only report a per-bearer keyed diagnostic after the phone has
// already authenticated a read receipt/refusal. Never use it in dispatch,
// receipt attribution, authorization, or session recovery.
export async function hostedTrace(body, auth, env, request) {
  let value;
  try {
    const msg = JSON.parse(body);
    value = msg?.method === "tools/call" ? msg?.params?._meta?.["openai/session"] : undefined;
  } catch {}
  let conversation = value === undefined ? "absent" : "invalid";
  if (typeof value === "string" && /^[!-~]{1,256}$/.test(value)) {
    try {
      const key = await crypto.subtle.importKey("raw", enc.encode(env.DEVICE_KEY),
        { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
      const mac = await crypto.subtle.sign("HMAC", key,
        enc.encode(JSON.stringify(["appbot-hosted-conversation-diagnostic-v1", auth, value])));
      conversation = [...new Uint8Array(mac)].slice(0, 16).map(x => x.toString(16).padStart(2, "0")).join("");
    } catch { conversation = "unavailable"; }
  }
  // This is edge telemetry only, and does not verify OpenAI's certificate
  // chain or SAN. Ignore ordinary client-supplied certificate headers.
  const tls = request.cf?.tlsClientAuth;
  const cert = tls?.certPresented === "1"
    ? (tls.certVerified === "SUCCESS" && tls.certRevoked !== "1" ? "edge-verified" : "present")
    : "absent";
  // The caller's protocol header is a diagnostic hint, not a negotiated
  // version or authority. Never reflect an arbitrary supplied header value.
  const header = request.headers.get("mcp-protocol-version");
  const known = ["2024-11-05", "2025-03-26", "2025-06-18", "2025-11-25", "2026-07-28"];
  const version = header === null ? "absent" : known.includes(header) ? header : "other";
  return "host-conversation=" + conversation + " edge-client-cert=" + cert + " mcp-protocol=" + version;
}
export function isOnLoadStatusProbe(body) {
  try {
    const msg = JSON.parse(body);
    const args = msg?.params?.arguments?.args;
    return msg?.method === "tools/call" && msg?.params?.name === "wkappbot_cli" &&
      (args === "apk-update status" ||
       (Array.isArray(args) && args.length === 2 && args[0] === "apk-update" && args[1] === "status"));
  } catch { return false; }
}

// Diagnostic classification only: recognize read-only probes. No session or dispatch changes.
export function namedWindowsProbe(body) {
  try {
    const m = JSON.parse(body), p = m?.params, a = p?.arguments ?? {};
    return m?.jsonrpc === "2.0" && (typeof m.id === "string" || Number.isFinite(m.id)) &&
      m.method === "tools/call" && p?.name === "a11y_windows" && a &&
      typeof a === "object" && !Array.isArray(a) && Object.keys(a).every(k => k === "budget" || k === "keep") ? m : null;
  } catch { return null; }
}


// The hosted named APK status call has no arguments. Match that exact
// read-only shape before decorating a genuine, authenticated refusal.
export function namedApkStatusProbe(body) {
  try {
    const m = JSON.parse(body), p = m?.params, a = p?.arguments;
    return m?.jsonrpc === "2.0" && (typeof m.id === "string" || Number.isFinite(m.id)) &&
      m.method === "tools/call" && p?.name === "apk_update_status" &&
      (a === undefined || (a !== null && typeof a === "object" && !Array.isArray(a) &&
        Object.keys(a).length === 0)) ? m : null;
  } catch { return null; }
}

// Diagnose the owner's exact, typed Agent.cmd help probe only. This never
// changes action dispatch, receipt attribution, or the command's outcome.
export function agentHelpProbe(body) {
  try {
    const m = JSON.parse(body), p = m?.params, a = p?.arguments, argv = a?.args;
    return m?.jsonrpc === "2.0" && (typeof m.id === "string" || Number.isFinite(m.id)) &&
      m.method === "tools/call" && p?.name === "wkappbot_cli" &&
      a && typeof a === "object" && !Array.isArray(a) && Object.keys(a).every(k => k === "args" || k === "budget") &&
      (a.budget === undefined || (Number.isInteger(a.budget) && a.budget >= 200 && a.budget <= 4000000)) &&
      Array.isArray(argv) && argv.length === 3 && argv[0] === "exec" && argv[1] === "Agent.cmd" && argv[2] === "--help" ? m : null;
  } catch { return null; }
}
