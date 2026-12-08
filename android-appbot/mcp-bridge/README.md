# wkappbot-mcp-bridge

Dependency-free stdio MCP bridge (Node >= 18) that exposes the AppBot phone gateway as native tools in Claude Code.

- Forwards `initialize`, `tools/list`, `tools/call` to `/mcp` with a bearer; on `401` it refreshes once via `/token` and retries.
- With no stored token (or an expired one) it serves the public `/skills/mcp` tools, so the server always loads.
- Token file: `$APPBOT_TOKEN_FILE` or `~/.wkappbot/appbot-token.json`, mode 0600, never printed or committed.

Register once (idempotent; other settings untouched):

    claude mcp remove appbot --scope user 2>/dev/null; claude mcp add --scope user appbot -- node /path/to/wkappbot-mcp-bridge.mjs

Test: `node selftest.mjs`. Obtaining the token without owner typing is a separate, owner-approved design step (see `appbot-mcp-gateway` skill).
