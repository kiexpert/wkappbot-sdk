#!/usr/bin/env node
// Read-only census of the phone's KakaoTalk folders through the AppBot MCP gateway.
// The seat token is minted in this process and never printed. stdout/stderr carry COUNTS and
// STATUS only (this repo is public); the full listing goes to the file named by CENSUS_OUT,
// which the workflow pushes to a PRIVATE repo. No phone writes, no downloads.
import { writeFileSync } from "node:fs";
import { createHmac, randomBytes } from "node:crypto";
import { saveToken, forward } from "../../../android-appbot/mcp-bridge/wkappbot-mcp-bridge.mjs";

const BASE = (process.env.APPBOT_GATEWAY || "https://wkappbot-mcp.kiexpert.workers.dev").replace(/\/$/, "");
// Mint here (same signing as the bridge) so the log can show the HTTP status and the gateway's error word.
// The reason is one of seat.js's fixed lowercase words; the token and the signature are never printed.
async function mintSeat(file) {
  const seat = process.env.APPBOT_SEAT_ID, key = process.env.APPBOT_SEAT_KEY;
  if (!key) { console.log("CENSUS seat-mint FAIL: APPBOT_SEAT_KEY is not set in this repository's secrets"); return null; }
  if (!seat) { console.log("CENSUS seat-mint FAIL: APPBOT_SEAT_ID is empty"); return null; }
  const stamp = String(Date.now()), nonce = randomBytes(16).toString("hex");
  const sig = createHmac("sha256", key).update(`seat-token:v1:${stamp}:${nonce}:${seat}`).digest("hex");
  let res;
  try {
    res = await fetch(BASE + "/seat/token", { method: "POST", signal: AbortSignal.timeout(30000),
      headers: { "x-appbot-time": stamp, "x-appbot-nonce": nonce, "x-appbot-seat": seat, "x-appbot-signature": sig } });
  } catch (e) { console.log("CENSUS seat-mint FAIL: network " + (e?.name || "error")); return null; }
  const text = await res.text();
  let j = null; try { j = JSON.parse(text); } catch {}
  if (!res.ok || !j?.access_token) {
    const reason = /^[a-z_]{3,40}$/.test(j?.error || "") ? j.error : "unparsed";
    console.log(`CENSUS seat-mint FAIL: HTTP ${res.status} reason=${reason}`);
    return null;
  }
  console.log(`CENSUS seat-mint OK: HTTP ${res.status} ttl=${j.expires_in}s`);
  const tok = { access_token: j.access_token, seat: true, expires_at: Date.now() + j.expires_in * 1000 };
  saveToken(tok, file);
  return tok;
}

const out = process.env.CENSUS_OUT;
const state = {};
// Token source: the owner's never-expiring per-AI token (APPBOT_PHONE_TOKEN) first, the seat mint as the fallback.
// Only the SOURCE NAME is printed, never a value.
let tok = null, source = "none";
const phone = (process.env.APPBOT_PHONE_TOKEN || "").trim();
if (phone) {
  tok = { access_token: phone };
  saveToken(tok, process.env.APPBOT_TOKEN_FILE);
  source = "phone-token";
} else {
  tok = await mintSeat(process.env.APPBOT_TOKEN_FILE);
  if (tok) source = "seat";
}
console.log(`CENSUS token-source ${source}`);
if (!tok) {
  console.log("CENSUS APPBOT_PHONE_TOKEN is not set (and the seat mint is unavailable); nothing was called");
  process.exit(2);
}
let id = 0;
const rpc = async (method, params = {}) => {
  const r = JSON.parse(await forward(JSON.stringify({ jsonrpc: "2.0", id: ++id, method, params }), state));
  if (r.error) throw new Error(String(r.error.message).slice(0, 80));
  return r.result;
};
const call = async (name, args = {}) => {
  const r = await rpc("tools/call", { name, arguments: args });
  const text = r?.content?.find(c => c.type === "text")?.text ?? "";
  try { return JSON.parse(text); } catch { return { raw: text, isError: !!r?.isError }; }
};
await rpc("initialize", { protocolVersion: "2025-03-26", capabilities: {}, clientInfo: { name: "phone-census", version: "1" } });
const tools = (await rpc("tools/list")).tools.map(t => t.name);
if (!tools.includes("saf_list")) {
  // The bridge degrades to the public skills server on a rejected token or an offline phone.
  console.log(`CENSUS FAIL: the phone tools are not reachable with the ${source} token (rejected, expired or the phone is offline); tools=${tools.length}`);
  process.exit(3);
}
console.log(`CENSUS tools=${tools.length} saf_list=${tools.includes("saf_list")} saf_stat=${tools.includes("saf_stat")}`);
const report = { generated: new Date().toISOString(), tools, grants: null, folders: {} };
report.grants = await call("saf_list", {});
const labels = (report.grants.grants || report.grants.labels || []).map(g => g.label || g);
console.log(`CENSUS grants=${labels.length}`);
// Download/KakaoTalk and KakaoTalkDownload live under the "download" grant; Android/media/com.kakao.talk
// is outside every Storage Access Framework tree on Android 11+, so it is listed only to record the refusal.
const targets = [["download", "KakaoTalk"], ["download", "KakaoTalkDownload"], ["download", "Download/KakaoTalk"],
  ["documents", "KakaoTalk"], ["documents", "Android/media/com.kakao.talk"], ["download", "Android/media/com.kakao.talk"]];
let files = 0, dirs = 0, bytes = 0;
for (const [label, path] of targets) {
  const r = await call("saf_list", { label, path });
  report.folders[`${label}:${path}`] = r;
  const entries = Array.isArray(r.entries) ? r.entries : [];
  const f = entries.filter(e => !e.dir);
  files += f.length; dirs += entries.length - f.length; bytes += f.reduce((a, e) => a + (e.size > 0 ? e.size : 0), 0);
  console.log(`CENSUS ${label}:${path.replace(/[^/]*$/, m => m ? "<folder>" : "")} ok=${r.ok === true} entries=${entries.length}${r.ok ? "" : " reason=" + String(r.error || r.reason || r.raw || "?").slice(0, 40).replace(/[^\w :=-]/g, "?")}`);
}
console.log(`CENSUS TOTAL files=${files} dirs=${dirs} bytes=${bytes} date_and_sha256=${tools.includes("saf_stat") ? "available" : "NOT-AVAILABLE (phone has no saf_stat tool yet)"}`);
writeFileSync(out, JSON.stringify(report, null, 1), { mode: 0o600 });
