import assert from "node:assert/strict";
import { sealVault, openVault, loadVault, saveVault, listVaultFiles, vaultConfigured }
  from "../src/auth-vault.js";

const device = "a".repeat(24);
const client = "appbot_" + "b".repeat(32);
const passphrase = "test-only-non-production-vault-key-0001";
const env = { AUTH_GITHUB_TOKEN: "test-only-github-token", AUTH_VAULT_KEY: passphrase };
const session = {
  device_id: device, client_id: client, managed: true,
  access_token: "c".repeat(64), refresh_token: "d".repeat(64),
  access_expires_at: Date.now() + 3600000,
  refresh_expires_at: Date.now() + 2592000000,
  resource: "https://wkappbot-mcp.kiexpert.workers.dev/mcp"
};
const envelope = await sealVault(passphrase, device, client, session);
assert.equal(envelope.version, 1);
assert.equal(JSON.stringify(envelope).includes(session.refresh_token), false);
assert.equal(JSON.stringify(envelope).includes(session.access_token), false);
assert.deepEqual(await openVault(passphrase, device, client, envelope), session);
await assert.rejects(openVault("incorrect-passphrase-123", device, client, envelope));
await assert.rejects(openVault(passphrase, "f".repeat(24), client, envelope));
assert.equal(vaultConfigured(env), true);
assert.equal(vaultConfigured({}), false);

const files = new Map();
let sequence = 1;
globalThis.fetch = async (url, options = {}) => {
  const path = decodeURIComponent(new URL(url).pathname.split("/contents/")[1] || "");
  const auth = options.headers?.Authorization;
  assert.equal(auth, "Bearer test-only-github-token");
  const found = files.get(path);
  if (options.method === "PUT") {
    const data = JSON.parse(options.body);
    if (found?.sha !== data.sha) return Response.json({}, { status: 409 });
    const content = atob(data.content);
    assert.equal(content.includes(session.refresh_token), false);
    const sha = "sha" + sequence++;
    files.set(path, { sha, content });
    return Response.json({ content: { sha } }, { status: found ? 200 : 201 });
  }
  if (path === "appbot/auth/v1") {
    return Response.json([{ name: device, type: "dir" }]);
  }
  if (path === "appbot/auth/v1/" + device) {
    return Response.json([{ name: client + ".json", type: "file" }]);
  }
  if (!found) return Response.json({ message: "Not Found" }, { status: 404 });
  return Response.json({ type: "file", sha: found.sha, content: btoa(found.content) });
};
assert.equal(await saveVault(env, device, client, session), true);
assert.deepEqual((await loadVault(env, device, client)).session, session);
assert.deepEqual(await listVaultFiles(env), [{ device_id: device, client_id: client }]);
const rotated = { ...session, refresh_token: "e".repeat(64) };
assert.equal(await saveVault(env, device, client, rotated), true);
assert.equal((await loadVault(env, device, client)).session.refresh_token, rotated.refresh_token);
console.log("PASS: encrypted vault, identity binding, private GitHub CAS rotation and listing");
