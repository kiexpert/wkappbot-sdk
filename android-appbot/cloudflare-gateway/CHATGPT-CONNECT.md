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

## Hosted session continuity

The owner bearer and an MCP session are different boundaries. The Android server mints an ID at an authenticated `initialize`; the Worker publishes it only on the matching successful initialize response. Keep this header in the hosted transport and send the exact value on all subsequent HTTP requests for that logical session, including `notifications/initialized`, skill search/read, and ordinary tools. Do not create a new initialize for every tool invocation. The [Streamable HTTP session management specification](https://modelcontextprotocol.io/specification/2025-03-26/basic/transports#session-management) defines this lifecycle.

A full `wkappbot_cli ["skill","read","on-load"]` acknowledgement carries a non-secret diagnostic trace. If the next `wkappbot_cli ["apk-update","status"]` is refused by skills-lock with a different trace, the Worker received a different session header. This is not a lost skill body or an authorization grant: the phone acknowledged one session but the request reached another. Confirm session pooling/reinitialization in the hosted client, not by sharing receipts across the OAuth bearer, caller name, sessions, or devices. Do not put raw headers or tokens into chat, logs, or the tool body.

On HTTP 404, discard the old ID, initialize again without it, send `notifications/initialized` with the new ID, and perform a fresh full read in that new session before retrying an ordinary tool. A changed bearer likewise needs a new authenticated initialize. Do not replay writes during recovery. A hosted connector that only exposes tool arguments and does not expose its transport lifecycle needs a fix in its own client/runtime; a server release alone cannot guarantee hosted session continuity.

Offline regression: `node --experimental-default-type=module android-appbot/cloudflare-gateway/test/required-skills-test.mjs` (Node 22 CI). The suite uses the actual Worker and DeviceConnection against a simulated strict phone; it proves same-session receipt→status, different-session refusal, fresh read recovery, equal foreign/expired 404 responses, and no receipt inheritance. It is not a physical-device test. The SDK's separate native stdio client has its own recovery tests in `android-appbot/mcp-bridge/selftest.mjs`.

### Hosted conversation correlation (diagnostic only)

OpenAI documents tool-call `params._meta["openai/session"]` as a conversation correlation hint ([reference](https://developers.openai.com/plugins/reference#meta-fields-the-client-provides)). Compare the additional `host-conversation` labels on a confirmed full read and on a refused `apk-update status`. They are keyed, truncated diagnostics scoped to the bearer and device; the raw host value is never returned or persisted. A matching label with different transport traces demonstrates transport churn within one indicated conversation, not permission or a reusable receipt. `absent` means the hosted metadata did not reach the Worker, `invalid` means it did not match the bounded diagnostic format. `edge-client-cert` is generic Cloudflare edge telemetry; it does not establish OpenAI's certificate chain or SAN and never authorizes anything.

A future logical-session transport adapter would require verified host identity (OpenAI documents [mTLS](https://developers.openai.com/plugins/build/auth#mutual-tls-mtls) separately from end-user OAuth), proof the actual host provides stable conversation metadata, explicit session lifetime/invalidation and strict per-device/per-bearer isolation. Do not accept client-supplied certificate headers, a conversation hint, a bearer alone, or a diagnostic label as a way to inherit another session's read. For now every phone receipt and call remains bound to the original exact MCP session.

### Protocol negotiation boundary

The authenticated Android MCP path uses a legacy `initialize` handshake and phone-minted `Mcp-Session-Id` (2025-11-25 and earlier). The [2026-07-28 MCP changelog](https://modelcontextprotocol.io/specification/2026-07-28/changelog) removes that handshake and transport session ID. Do not advertise 2026-07-28 until a separately reviewed modern protocol and equivalent application authorization lifecycle are implemented; an unsupported version offered in legacy initialize receives 2025-11-25, not a claim to stateless support. Public read-only skills follows the same supported-version boundary. The diagnostic `mcp-protocol` value on a confirmed read/refusal is only the allowlisted client-supplied HTTP header (or absent/other), not proof of negotiated protocol, a credential, receipt, or authorization. This change does not share required-skill receipts across transports or assert that the current hosted connector negotiates the modern revision. Verify actual hosted behavior after official deployment.

### Explicit read-only continuation when a host initializes per call (opt-in)

Existing MCP tools still require their own server-minted session ID and unchanged phone-side authorization, on-load, intent and harness gates. A caller-provided conversation ID or diagnostic trace never establishes authority. If a host repeatedly starts a new transport, this narrowly scoped alternate CLI flow lets the caller explicitly resume the **same existing** phone session using a one-use server-generated proof rather than copying checks into another session. It is a gateway + phone candidate; the phone must advertise isolated diagnostic support, which prevents the resumed session’s private inbox from being collected or attached. This does not require skipping any required skill or changing Android consent.

1. With an authenticated, initialized transport, call `wkappbot_cli` using typed argv `["--gate-continuation", "begin", "skill", "read", "on-load"]` (supply `budget:40000` or larger in the tool arguments to read the whole skill; the proof is appended after the body and not offered if the full response would exceed the explicit budget). The gateway authenticates the current bearer and live session by `tools/list`, requires the phone capability, and can offer a proof only after the exact full skill receipt is confirmed by the phone on that same socket generation.
2. On the next separately verified transport, call `["--gate-continuation", "<previous proof>", "skill", "search", "<owner intent of at least three words>"]`. The gateway verifies this new transport by authenticated `tools/list`, consumes the matching one-use proof, then forwards the search receipt against the original session. If queued, the response offers a second one-use proof; a queued search is not an acknowledgement. The phone still independently enforces its actual current intent gate, including any already valid earlier search on the original session.
3. Use the second proof with **one** of `["--gate-continuation", "<proof>", "apk-update", "status"]` or `dictation status|model-status|review-status|archive-status`. The diagnostic uses the original phone-issued session and the strict isolated-diagnostic mode; its normal gates and device authentication all run, without login notices or unrelated inbox collection. No other commands are allowed and no proof is returned from a status call. Named tools remain unmodified and independently gated.

Proofs are random, single-use, stored by hash in the per-device Durable Object's memory, bound to the full effective bearer fingerprint and the same internal authenticated socket generation from probe through receipt, issue, claim, and forwarding, and expire after at most five minutes across the chain. No proof, wrong bearer, expired proof, changed socket, invalid current session, unrecognized action or source session invalidation fails closed. Hibernation/restart may require restarting the flow. The proof is stripped from the request before forwarding to the phone/harness. It is visible in the hosted client tool exchange, and the hosted client may record that exchange; never paste it into chat or other logs. No raw underlying phone session ID is returned. The source session is never created or extended by a proof.

Test: `node --experimental-default-type=module android-appbot/cloudflare-gateway/test/explicit-continuation-test.mjs`. Uses actual gateway routing and a strict simulated phone; no physical handset or real hosted connector proof until deployed and explicitly tested. This is limited troubleshooting for read-only diagnostics, not a general cross-session authorization mechanism. Existing phone session/receipt checks remain unchanged. Unsupported/older phone builds refuse the continuation before issuing any proof; deploy the matching signed APK and Worker before live tests.
