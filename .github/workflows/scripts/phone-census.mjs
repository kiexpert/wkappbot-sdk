#!/usr/bin/env node
// Read-only census of the phone's KakaoTalk folders through the AppBot MCP gateway.
// The seat token is minted in this process and never printed. stdout/stderr carry COUNTS and
// STATUS only (this repo is public); the full listing goes to the file named by CENSUS_OUT,
// which the workflow pushes to a PRIVATE repo. No phone writes, no downloads.
import { writeFileSync } from "node:fs";
import { mintSeatToken, forward } from "../../../android-appbot/mcp-bridge/wkappbot-mcp-bridge.mjs";

const out = process.env.CENSUS_OUT;
const state = {};
const tok = await mintSeatToken(process.env.APPBOT_TOKEN_FILE);
if (!tok) { console.log("CENSUS seat-mint FAIL"); process.exit(2); }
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
