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
