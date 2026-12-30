# wkappbot-mcp-bridge

Dependency-free stdio MCP bridge (Node >= 18) that exposes the AppBot phone gateway as native tools in Claude Code.

- Forwards `initialize`, `tools/list`, `tools/call` to `/mcp` with a bearer. Only the authenticated matching initialize response can establish a session ID; ordinary replies cannot replace it.
- On a session-bound HTTP 401/404 or bearer rotation, clears the old ID and does not replay the interrupted tool. The next explicit request reinitializes HTTP (and sends `notifications/initialized`) before forwarding that request. The new session must read `on-load` again; no old receipts are inherited. Before a session exists, the existing initial-auth 401 refresh/retry remains supported.
- With no stored token (or an expired one) it serves the public `/skills/mcp` tools, so the server always loads.
- Token file: `$APPBOT_TOKEN_FILE` or `~/.wkappbot/appbot-token.json`, mode 0600, never printed or committed.

Register once (idempotent; other settings untouched):

    claude mcp remove appbot --scope user 2>/dev/null; claude mcp add --scope user appbot -- node /path/to/wkappbot-mcp-bridge.mjs

Test: `node selftest.mjs`. Obtaining the token without owner typing is a separate, owner-approved design step (see `appbot-mcp-gateway` skill).

This bridge is a native stdio client, not the hosted ChatGPT connector. The hosted implementation must retain its own Streamable HTTP session ID; changing this bridge cannot repair a separate hosted client. See [session continuity diagnostics](../cloudflare-gateway/CHATGPT-CONNECT.md#hosted-session-continuity).

## Opt-in durable native profile identity (stdio, POSIX only)

A native client that deliberately uses one bridge process at a time for one logical caller may set
`APPBOT_SESSION_PROFILE_DIR` to a dedicated, app-private directory beneath the user's trusted home.
Use a **different directory per logical caller/seat**. Do not share it across conversations that must be isolated.
Without the environment variable, existing fresh-initialize behavior is unchanged. Windows ACL semantics and seat authentication
are not implemented by this optional mode and fail closed.

A profile identity has no time-based expiration. It is a random local identifier, not a bearer, handshake, receipt or permission.
The separately stored upstream lease is bound to that profile, exact gateway endpoint, credential fingerprint and initialize parameters.
Only after the upstream initialize and initialized notification succeed is it cached. On the next process's first initialize the bridge
probes tools/list with the original server-issued session and current credential. Only an exact successful matched reply with the
actual phone diagnostic capability permits reuse of that same existing lease and original initialize result.
It does not issue a receipt, extend a lease or transfer receipt state. Credential rotation, different endpoint/params, 401, 404, or failed
probe discards the lease (not the stable identity). A new session must read on-load normally. No interrupted command is replayed.

Profile directory 0700 and files 0600, with no plaintext bearer stored in the profile; the POSIX path must not contain untrusted
symlink or writable ancestors. The local exclusive lock refuses concurrent use of the same profile; there is no timeout takeover.
Normal process exit releases the lock. After abnormal termination, an administrator may remove a stale active.lock **only after**
verifying no bridge process for that profile is running, and may then restart the same profile; do not copy or sync profile files,
export session IDs, or use an untrusted parent. An invalid identity file refuses rather than regenerates an identity.
Deleting an identity deliberately requires removing the old lease as well; this creates a new profile, not authorization recovery.

Tests: `node selftest.mjs`, `node session-profile-test.mjs`, and `node session-profile-entrypoint-test.mjs`
(two actual stdio child process starts against a strict local HTTP fixture).
The hosted ChatGPT adapter is a separate client and does not use this local profile unless its own authenticated transport adopts the mechanism.
Do not map hosted sessions by conversation hints, pairing hashes or a bearer alone.
