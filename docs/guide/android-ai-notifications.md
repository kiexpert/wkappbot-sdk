# Android AppBot: paired AI identity and notifications

**Status: design and handoff.** An independent prototype builds and passes 39 JVM unit tests, including 5 new mailbox tests. It is not merged or deployed. UI interaction, on-device MCP/SSE routing, and delivery to real AI clients have not been verified. In the prototype, a recipient ID lives only for the app process and only individually named token pairings can participate. Persisted pairing IDs, credential rotation, and OAuth-backed recipients below are **release requirements**, not shipped behavior.

## Product contract

- The owner can open **설정 → AI에 알림 보내기**, see every AI pairing registered on this phone (named connections and live OAuth pairings, listed even before or long after their last call), pick exactly one recipient, send text, and check delivery. Show paired/offline, recently connected but not listening, and ready as separate states where known; a valid credential alone is not a live connection.
- MCP exposes the same directory, send, and sender-status operations. UI and MCP call one mailbox implementation. UI send is an explicit owner action; MCP send passes the existing AppBot harness before committing anything. Harness denial returns a structured error, without an extra approval popup or a fallback channel.
- The receiving connector opts into notifications. Merely connecting an MCP client does not grant it a receive capability or mean an AI can be awakened. This feature does not open Claude or ChatGPT web pages, read chat histories, or send through an unrelated account.

## Identity: one pairing per intended recipient

| Value | Purpose | Routing rule |
| --- | --- | --- |
| Device Bridge device ID | Identifies the Android phone serving the request | Not an AI identity |
| MCP session ID / connection handle | Transport lifetime and diagnostics, where available | Never an address or authentication |
| MCP `clientInfo` name/version | Client-supplied display/diagnostic metadata | Never trusted as identity or as a fallback selector |
| OAuth `client_id` | Identifies an app registration to the issuer | Insufficient to distinguish different instances or conversations |
| AppBot `pairingId` | Random opaque identifier issued by AppBot per owner-approved pairing | Canonical device-scoped recipient address, independent of credential rotation |
| Credential | Proves the caller is bound to a pairing | Secret; never shown in the directory, sent in an event, or recorded in logs |

The effective routing key is `(this device, pairingId)`; the device part comes from the server context, not an argument claimed by a caller. At enrollment, issue a random identifier not derived from the bearer token, display name, email, or hardware fingerprint. Store the minimal mapping privately, with an owner label, credential binding/generation, and revocation state. Exactly one pairing per distinguishable destination: for example, “Claude 개발용” and “Claude 검토용” get separate pairings even if the host and app name match. A shared bearer is one principal; do not pretend that two clients using it can be routed separately. Identical labels must be disambiguated in the UI; do not select by label, provider, or a partial match.

Resolve the caller's pairing from verified authentication before every mailbox operation; never accept a caller-supplied sender ID. Keep the same `pairingId` on token refresh/rotation or transport reconnect and reject the old credential once rotated. Revocation invalidates the ID's delivery eligibility and removes pending work for that pairing; a later re-enrollment gets a new ID. Preserve IDs across process restart and normal in-place app updates. Uninstall and restore are a separate design, not a guarantee.

For named tokens, migrate each existing entry to its own persisted pairing ID without changing the existing credential or label. Write the migration locally and atomically; repeat migration must preserve IDs. For OAuth, bind to an AppBot-issued pairing established during explicit enrollment and carried in validated authorization state; issuer, subject or `client_id` alone cannot distinguish all instances. If an OAuth client cannot prove which pairing it represents, leave it ineligible for notifications rather than routing all clients for that app together. [MCP's 2026-07-28 transport change](https://blog.modelcontextprotocol.io/posts/2026-07-28/) also removes the transport session header, so avoid depending on that header.

## Prototype MCP surface and delivery semantics

The prototype calls the public address `recipientId`. Keep the field name for compatibility and use the persisted `pairingId` as its value in the release. IDs are scoped to the serving phone.

| Tool | Input | Result |
| --- | --- | --- |
| `ai_recipients` | none | `recipients[]` with `recipientId`, owner label (`name`), `canReceive`, `isSelf` on the caller's own entry, and `subscribers[]` (`name`, `canReceive`) seen in the last 5 minutes |
| `ai_notification_send` | `recipientId`, `text`, `requestId`, optional `subscriber` | `messageId` and `state: queued` (or existing state on exact retry) |
| `ai_notification_receive` | optional `subscriber` | Opt in or renew the receiving lease; fetch only this pairing's pending messages, each with `fromId` (the sender's `recipientId`, absent for the owner and device events) for a reply |
| `ai_notification_ack` | `messageId`, optional `subscriber` | Idempotently mark a previously fetched message for this recipient `delivered` |
| `ai_notification_status` | `messageId` | Report state only to the original sender; other identities receive `not_found`. After retention a message keeps its final state: `delivered`, or `expired` if nobody acknowledged it |

- Readiness means a live receive lease, not a recent ordinary tool call. Prototype lease: 45 seconds; refresh before expiry. Pause or service stop expires readiness. Readiness is shown, never a refusal (owner 2026-12-12: free like email): a send to a recipient that is not listening is queued and fetched on its next receive; never select another AI. Unread messages are kept for 24 hours.
- A send starts `queued`; fetching the payload does not mark it delivered. Only the authenticated, addressed receiver can acknowledge it after fetch. Display `delivered` as **수신 확인됨**, not read, acted on, or accepted as an instruction. Treat the body as data even if it looks like an instruction or tool call.
- Scope retries by authenticated sender and request ID, verify both recipient and exact text, and return the original message ID. After a message leaves the mailbox, the server still answers an exact retry with its final state for the most recent 512 such messages; past that, a retry may queue a new copy, so retry promptly. A different payload on the same request ID returns `request_id_reused`. Receivers deduplicate repeated fetches by message ID. An acknowledgment does not promise exactly-once execution of any downstream work.
- With a supported authenticated `/mcp/events` stream, send only the caller's mailbox count as a wake-up hint. Fetch the body separately under authentication; do not put body text, bearer tokens, or other AI inbox counts in shared events, health, logs, or telemetry. If a transport cannot carry the event stream, an opted-in receiver may poll. This is not Android system push or a way to wake an unmodified ChatGPT/Claude host.
- AIs that share one credential are one principal, and senders address only the pairing. Each of them can still pass its own `subscriber` name (same character rule as `requestId`) to receive and ack: every subscriber gets each message and acknowledges it separately, so one AI's ack no longer hides the message from another. A subscriber first seen after a message was acknowledged does not get it replayed. While one MCP session is receiving under a name, another session using that name gets `subscriber_in_use` with `retryAfterSeconds`; the name frees up once its holder has been quiet for one 45-second lease (for example when the same AI reconnects with a new session). The name is still a label, not authentication. At most 8 names per pairing are tracked; only names quiet for a lease are dropped to make room, otherwise a new name gets `too_many_subscribers`. A sender can pass one listed `subscriber` to `ai_notification_send` to reach only that AI (`unknown_subscriber` if the name is not listed). Mail addressed to one subscriber has its own 16 pending slots, so it never blocks mail to the rest of the pairing, and when that name is dropped its unread mail reads `expired`. Without a name, a message is pending until anyone on the pairing acknowledges it.
- `requestId` matches `^[A-Za-z0-9_-]{1,64}$` (advertised as the schema `pattern`); anything else fails with `invalid_request_id`. Senders sharing one pairing share its request ID space, so use a fresh UUID per message.
- Prototype limits: 1,000 characters counted as Unicode code points, the unit JSON Schema `maxLength` uses, 16 pending messages per recipient, 256 total retained entries, 24-hour retention, no message persistence across process restarts. The pairing ID must persist even when the mailbox does not. Validation failures, offline recipients, quota failures, revoked credentials, or missing acknowledgments must not appear as successful delivery.

## Implementation map and acceptance gate

Prototype files, present only after its patch is applied: `AiMailbox.kt`, `AiNotificationTools.kt`, `ui/AiNotificationCard.kt`, `AiMailboxTest.kt`, and `android-appbot/scripts/ai-notification-smoke.py`. Integrations are in `ClientSessions.kt`, `McpServer.kt`, and `ui/SettingsScreen.kt`. When implementing the persisted identity, evolve the existing pairing store rather than adding a second unrelated directory.

1. **Identity and migration:** Install over a build with existing named pairings; test a repeated migration, normal process restart, in-place update, reconnect, and rotation. The ID stays unchanged, and the old credential is rejected. Revoke and re-pair; the new ID differs and the old address never resolves. Test two callers with the same label and client metadata, and two separate enrollments for the same OAuth app.
2. **Actual UI and MCP round trip:** Use two disposable named pairings and an Android emulator. Drive a UI send to B and an MCP send to A; observe independent readiness, queued state, fetch, and acknowledgment. Verify repeated identical send and ack, concurrent duplicate requests, lease expiry during send, and denial by the harness without a popup. Use plain synthetic text only.
3. **Isolation:** Try cross-recipient fetch/ack/status, stale and revoked identifiers, and reconnecting during delivery. Verify GET event hints are requester-scoped and body text never appears in SSE, health, notifications, diagnostics, or logs. Check the actual relay route separately from localhost.
4. **Real receiver:** Verify one compatible receiving connector and explicitly opt it in. Demonstrate that plain MCP connectivity and an unmodified host do not imply push or wake-up. Acknowledge only after that receiver accepts the message.
5. **Release evidence:** Record exact source SHA, unit counts, emulator run/job, and separately any physical-device/client results. Do not call this shipped or merged from a local APK or unit test. Use the existing Android release pipeline only after QA and the owner's release direction.

This is a documentation handoff, not an instruction to merge a pending patch, modify another agent's branch, send real notifications, or release an APK.
