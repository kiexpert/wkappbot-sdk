#!/usr/bin/env node
// Private-GitHub encrypted OAuth session maintenance for SDK-owned clients only.
// ChatGPT/external OAuth sessions remain unmanaged: never rotate their refresh token.
import { loadVault, saveVault, listVaultFiles } from
  "../cloudflare-gateway/src/auth-vault.js";

const gateway = "https://wkappbot-mcp.kiexpert.workers.dev";
const env = {
  AUTH_GITHUB_TOKEN: process.env.AUTH_GITHUB_TOKEN || "",
  AUTH_VAULT_KEY: process.env.AUTH_VAULT_KEY || ""
};
const mode = process.argv[2];
if (!["mark-managed", "refresh"].includes(mode)) {
  console.error("Usage: appbot-auth-maintain.mjs mark-managed <client_id> | refresh");
  process.exit(2);
}
function need(ok, description) {
  if (!ok) throw new Error(description);
}
async function refreshOne(deviceId, clientId, record) {
  const args = new URLSearchParams({
    grant_type: "refresh_token",
    client_id: clientId,
    refresh_token: record.refresh_token,
    resource: gateway + "/mcp"
  });
  const response = await fetch(gateway + "/token", {
    method: "POST",
    redirect: "manual",
    headers: {
      "Content-Type": "application/x-www-form-urlencoded",
      "Accept": "application/json",
      "User-Agent": "curl/8.5.0"
    },
    body: args,
    signal: AbortSignal.timeout(25000)
  });
  need(response.status === 200, "Phone rejected managed refresh for client (HTTP " +
    response.status + ")");
  const issued = await response.json();
  need(/^[a-f0-9]{64}$/.test(issued.refresh_token || "") &&
       /^[a-f0-9]{64}$/.test(issued.access_token || ""), "Invalid phone token response");
  const now = Date.now();
  await saveVault(env, deviceId, clientId, {
    ...record,
    managed: true,
    rotated_at: now,
    access_token: issued.access_token,
    refresh_token: issued.refresh_token,
    access_expires_at: now + Number(issued.expires_in || 3600) * 1000,
    refresh_expires_at: now + 30 * 86400 * 1000
  });
  console.log("PASS: managed session refreshed and encrypted in private repository");
}
async function main() {
  need(env.AUTH_GITHUB_TOKEN && env.AUTH_VAULT_KEY.length >= 16,
    "GitHub vault token and encryption key are required");
  const targets = await listVaultFiles(env);
  if (mode === "mark-managed") {
    const clientId = process.argv[3] || "";
    need(/^appbot_[a-f0-9]{32}$/.test(clientId), "Invalid managed client");
    const matches = targets.filter(entry => entry.client_id === clientId);
    need(matches.length === 1, "Managed client must have exactly one matching device");
    const { device_id } = matches[0];
    const loaded = await loadVault(env, device_id, clientId);
    need(loaded, "Client vault record was not saved by the gateway");
    await saveVault(env, device_id, clientId, { ...loaded.session, managed: true });
    console.log("PASS: single SDK-owned OAuth client marked for rotation");
    return;
  }
  const online = await fetch(gateway + "/health", {
    headers: { "User-Agent": "curl/8.5.0" },
    signal: AbortSignal.timeout(15000)
  }).then(response => response.ok ? response.json() : {});
  if (!online.deviceOnline) {
    console.log("SKIP: phone offline; no OAuth refresh attempt");
    return;
  }
  let managed = 0, rotated = 0;
  for (const { device_id, client_id } of targets) {
    const loaded = await loadVault(env, device_id, client_id);
    if (!loaded?.session?.managed) continue;
    managed++;
    const record = loaded.session;
    if (record.refresh_expires_at <= Date.now()) {
      console.log("WARN: managed session expired and needs owner re-approval");
      continue;
    }
    if (record.access_expires_at > Date.now() + 3 * 3600000) continue;
    await refreshOne(device_id, client_id, record);
    rotated++;
  }
  console.log("PASS: managed OAuth sessions=" + managed + " refreshed=" + rotated);
}
await main().catch(error => {
  // Print only a controlled error message; never dump token bodies or headers.
  console.error("FAIL: managed OAuth maintenance: " + error.message);
  process.exitCode = 1;
});
