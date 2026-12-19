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
3. When ChatGPT opens the authorization page it shows "Waiting for approval on your phone". On the phone, AppBot shows **one consent card** (it names ChatGPT, where the request comes from and what it can do); tap **Allow** on that card or on the notification. That single tap is the whole approval: no code to generate, copy or type. (A pairing code is still available behind "Use a pairing code instead" on the page for a client without a phone in reach.) ChatGPT's OAuth client registration is distinct from the SDK's tested managed client, so its first authorization is not inherited.
4. After the token is issued AppBot is connected automatically: ChatGPT's first `tools/list` is the check, the session is registered as its own recipient at `initialize`, and messages queued for it arrive on its next tool result as an `inbox`. There is no manual "test a read-only request" step.

Note: Custom MCP connection creation is supported on the ChatGPT **web** interface, not the Android app. After adding it on web, availability within mobile chats depends on the product/client UI. OAuth access for ChatGPT's own client is handled by ChatGPT, whereas SDK-managed credentials are rotated by the gateway.

## Verified by GitHub Actions

- Real owner approval, PKCE, MCP execution and encrypted GitHub session persistence: [run 46931559550](https://github.com/kiexpert/wkappbot-sdk/actions/runs/46931559550).
- Stored session reuse: [run 46932232714](https://github.com/kiexpert/wkappbot-sdk/actions/runs/46932232714).
- Successful refresh and subsequent MCP call: [run 46932433625](https://github.com/kiexpert/wkappbot-sdk/actions/runs/46932433625).

The temporary PAT-authenticated `/vault-check` test endpoint was removed after verification. Scheduled refresh only touches SDK-managed credentials, and checks expiring sessions every 15 minutes while the phone is online.
