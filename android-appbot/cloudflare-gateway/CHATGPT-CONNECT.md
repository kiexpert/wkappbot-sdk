# Connect WKAppBot MCP to ChatGPT

## Verified server

- MCP server URL: `https://wkappbot-mcp.kiexpert.workers.dev/mcp`
- Authentication: **OAuth** (authorization code + PKCE)
- Public OAuth discovery: `https://wkappbot-mcp.kiexpert.workers.dev/.well-known/oauth-authorization-server`
- Resource discovery: `https://wkappbot-mcp.kiexpert.workers.dev/.well-known/oauth-protected-resource/mcp`
- Remote control requires the owner's Android WKAppBot app to be online.

## Connect to ChatGPT

1. On a **web browser**, open [ChatGPT Plugins](https://chatgpt.com/plugins), use **Add** → **Add custom MCP server** (or **Create MCP App**, depending on the UI).
2. Name it **WKAppBot**; use the MCP server URL above and **OAuth** authentication.
3. Authorize using a **fresh code from Android WKAppBot** when the owner approval page appears. ChatGPT's OAuth client registration is distinct from the SDK's tested managed client, so its first authorization is not inherited.
4. After connection, in a ChatGPT chat select/use WKAppBot; test a read-only `a11y_find` or `tools/list` request before granting write/click access.

Note: Custom MCP connection creation is supported on the ChatGPT **web** interface, not the Android app. After adding it on web, availability within mobile chats depends on the product/client UI. OAuth access for ChatGPT's own client is handled by ChatGPT, whereas SDK-managed credentials are rotated by the gateway.

## Verified by GitHub Actions

- Real owner approval, PKCE, MCP execution and encrypted GitHub session persistence: [run 46931559550](https://github.com/kiexpert/wkappbot-sdk/actions/runs/46931559550).
- Stored session reuse: [run 46932232714](https://github.com/kiexpert/wkappbot-sdk/actions/runs/46932232714).
- Successful refresh and subsequent MCP call: [run 46932433625](https://github.com/kiexpert/wkappbot-sdk/actions/runs/46932433625).

The temporary PAT-authenticated `/vault-check` test endpoint was removed after verification. Scheduled refresh only touches SDK-managed credentials, and checks expiring sessions every 15 minutes while the phone is online.
