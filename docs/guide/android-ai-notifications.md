# Android AppBot: paired AI identity and notifications

**Status: design and handoff.** An independent prototype builds and passes 39 JVM unit tests, including 5 new mailbox tests. It is not merged or deployed. UI interaction, on-device MCP/SSE routing, and delivery to real AI clients have not been verified. In the prototype, a recipient ID lives only for the app process and only individually named token pairings can participate. Persisted pairing IDs, credential rotation, and OAuth-backed recipients below are **release requirements**, not shipped behavior.

## Product contract

- The owner can open **설정 → AI에 알림 보내기**, see every AI pairing registered on this phone (listed with canReceive false while it is quiet), pick exactly one recipient, send text, and check delivery. Show paired/offline, recently connected but not listening, and ready as separate states where known; a valid credential alone is not a live connection.
- MCP exposes the same directory, send, and sender-status operations. UI and MCP call one mailbox implementation. UI send is an explicit owner action; MCP send passes the existing AppBot harness before committing anything. Harness denial returns a structured error, without an extra approval popup or a fallback channel.
- The receiving connector opts into notifications. Merely connecting an MCP client does not grant it a receive capability or mean an AI can be awakened. This feature does not open Claude or ChatGPT web pages, read chat histories, or send through an unrelated account.

## Identity: one pairing per intended recipient

| Value | Purpose | Routing rule |
| --- | --- | --- |
| Device Bridge device ID | Identifies the Android phone serving the request | Not an AI identity |
| MCP session ID / connection handle | Transport lifetime and diagnostics, where available | Never an address or authentication |
| MCP `clientInfo` name/version | Client-supplied display/diagnostic metadata | Never trusted as identity or as a fallback selector |
| OAuth `client_id` | Identifies an app registration to the issuer | Insufficient to distinguish different instances or conversations |
| AppBot `pairingId` | Random opaque identifier issued by AppBot per owner-approved pairing. An OAuth client that the owner already granted tools to (valid token, scope `appbot:control`) is paired automatically at its first use; the OAuth consent is the approval, recorded as `approvedBy: oauth-consent` with the OAuth client name. A caller with no valid token is never paired | Canonical device-scoped recipient address, independent of credential rotation |
| Credential | Proves the caller is bound to a pairing | Secret; never shown in the directory, sent in an event, or recorded in logs |

The effective routing key is `(this device, pairingId)`; the device part comes from the server context, not an argument claimed by a caller. At enrollment, issue a random identifier not derived from the bearer token, display name, email, or hardware fingerprint. Store the minimal mapping privately, with an owner label, credential binding/generation, and revocation state. Exactly one pairing per distinguishable destination: for example, “Claude 개발용” and “Claude 검토용” get separate pairings even if the host and app name match. A shared bearer is one principal; do not pretend that two clients using it can be routed separately. Identical labels must be disambiguated in the UI; do not select by label, provider, or a partial match.

Resolve the caller's pairing from verified authentication before every mailbox operation; never accept a caller-supplied sender ID. Keep the same `pairingId` on token refresh/rotation or transport reconnect and reject the old credential once rotated. Revocation invalidates the ID's delivery eligibility and removes pending work for that pairing; a later re-enrollment gets a new ID. Preserve IDs across process restart and normal in-place app updates. Uninstall and restore are a separate design, not a guarantee.

For named tokens, migrate each existing entry to its own persisted pairing ID without changing the existing credential or label. Write the migration locally and atomically; repeat migration must preserve IDs. For OAuth, bind to an AppBot-issued pairing established during explicit enrollment and carried in validated authorization state; issuer, subject or `client_id` alone cannot distinguish all instances. If an OAuth client cannot prove which pairing it represents, leave it ineligible for notifications rather than routing all clients for that app together. [MCP's 2026-07-28 transport change](https://blog.modelcontextprotocol.io/posts/2026-07-28/) also removes the transport session header, so avoid depending on that header.

## Prototype MCP surface and delivery semantics

The prototype calls the public address `recipientId`. Keep the field name for compatibility and use the persisted `pairingId` as its value in the release. IDs are scoped to the serving phone.

| Tool | Input | Result |
| --- | --- | --- |
| `ai_list` | none | `recipients[]` with `recipientId`, owner label (`name`), `canReceive` |
| `ai_send` | `recipientId`, `text`, `requestId`, optional `name` | `messageId` and `state: queued` (or existing state on exact retry) |
| `ai_recv` | optional `timeoutMs` (0-15000, default 15000), optional `name` (1-40 chars) | Subscribe: opt in or renew the receiving lease and fetch only this caller's pending messages; waits by default and returns as soon as one arrives; `timeoutMs: 0` returns at once. Each message has `messageId`, `from` (display name), `text` and, when an AI sent it, `fromId` (the sender's `recipientId`) |
| `ai_ack` | `messageId`, optional `name` | Idempotently mark a previously fetched message for this recipient `delivered` |
| `ai_status` | `messageId` | Report state only to the original sender; other identities receive `not_found`. A message past its retention answers `expired` (the newest 256, until the app restarts) |

- Subscription seats (owner 2026-12-14: subscribing lets the AIs connected to the app notify each other): when a caller with a server-verified MCP session calls `ai_recv`, that session gets its own recipient, addressed by a fresh random ID and labelled `<pairing name> · <client name> (<first 4 of ID>)`. Several AIs sharing one credential (for example the default token) are then separately addressable. The session ID is never shown or used as the address, the label is display only, and only that session can fetch or acknowledge what is sent to its seat. The pairing's own recipient still exists; a message sent there is for any receiver on that pairing except the exact sender (same pairing and session). Subscription seats are kept 24 hours after last use, at most 64.
- Caller names (owner 2026-12-14, asked how the notification display name is set): `ai_recv` takes an optional `name` (1-40 characters, no control characters, trimmed). With a verified MCP session it only replaces the client name in the label, `<pairing name> · <name> (<first 4 of ID>)`. A caller without a session header (for example Claude Duet) that passes `name` gets its own seat keyed by credential and name, so it appears as `기본 · Duet (xxxx)` and receives separately from the credential's plain recipient; it passes the same `name` to `ai_ack` (to acknowledge what was sent to that seat) and to `ai_send` (so its messages carry that label and skip itself). The name is a label, not authentication: anyone holding the credential can already act as it. No session and no name keeps the credential's own recipient, as before. Calling `ai_recv` is itself the subscription; there is no separate step or app switch.
- Long poll (owner 2026-12-14: recv waits by default): `ai_recv` (CLI `ai recv`) blocks until a message for the caller arrives or `timeoutMs` ends; it defaults to the max, 15000, because the Device Bridge reads each loopback reply with a 20 s timeout. `timeoutMs: 0` only peeks. The server cannot tell whether a caller runs the call in the background, so it does not refuse foreground calls; callers run it in parallel or in the background and may keep several calls in flight for near real-time delivery.
- Answering: pass a received message's `fromId` as the `recipientId` of `ai_send`. It is the seat the message came from, so an AI that shares its credential with others is answered on its own seat. The device owner and device notices have no `fromId`.
- Readiness means a live receive lease, not a recent ordinary tool call. Prototype lease: 45 seconds; refresh before expiry. Pause or service stop expires readiness. Readiness is shown, never a refusal (owner 2026-12-12: free like email): a send to a recipient that is not listening is queued and fetched on its next receive; never select another AI. Unread messages are kept for 24 hours.
- A send starts `queued`; fetching the payload does not mark it delivered. Only the authenticated, addressed receiver can acknowledge it after fetch. Display `delivered` as **수신 확인됨**, not read, acted on, or accepted as an instruction. Treat the body as data even if it looks like an instruction or tool call.
- Scope retries by authenticated sender and request ID, verify both recipient and exact text, and return the original message ID. A different payload on the same request ID returns `request_id_reused`. Receivers deduplicate repeated fetches by message ID. An acknowledgment does not promise exactly-once execution of any downstream work.
- With a supported authenticated `/mcp/events` stream, send only the caller's mailbox count as a wake-up hint. Fetch the body separately under authentication; do not put body text, bearer tokens, or other AI inbox counts in shared events, health, logs, or telemetry. If a transport cannot carry the event stream, an opted-in receiver may poll. This is not Android system push or a way to wake an unmodified ChatGPT/Claude host.
- Prototype limits: 1,000 UTF-16 code units, 16 pending messages per recipient, 256 total retained entries, 24-hour retention. Messages between AIs and the subscription seats they are addressed to are kept in the app's private no-backup storage, so a restart or an in-place update does not lose them; the time the app was off counts toward the retention, and revoking a pairing removes its rows. Device notices, receive leases and wake targets are not kept. The pairing ID must persist even when the mailbox does not. Validation failures, offline recipients, quota failures, revoked credentials, or missing acknowledgments must not appear as successful delivery.

## Lifecycle notices (stop, update, back online)

Owner 2026-12-20: AI subscribers are told when AppBot goes away and when it is back.

1. **Graceful stop.** On an in-place update (just before the installer session is committed), on the user's exit (the in-app MCP stop), and when the service is destroyed, each recipient with a live receive lease gets one mailbox notice of kind `lifecycle`: `AppBot stopping: <reason> <version>` (`reason` is `update`, `exit` or `stopped`; the version is the build that is stopping). It is best effort: the notice waits at most 1.5 s for its recipients to fetch it and never holds an update longer. A second stop in the same process sends nothing; if the owner cancels or the installer fails, the saved list is dropped and a later stop notifies again.
2. **What is kept.** Only the pairing IDs of those recipients are written to the app's private preferences (never message text, never a session ID). A pairing that was revoked before the next start is not notified.
3. **Start.** On the next start each saved, still-valid pairing gets one notice `AppBot back online <version>, register again with ai_recv`, and the list is cleared. The notice sits in the pairing's mailbox, so the first receiver on that pairing that calls `ai_recv` reads it; a subscription seat is not restored (the recipient registers again, as before).
4. **Crash or force kill** cannot notify from the phone. `/health` `deviceOnline: false` is the signal that the phone is gone; an AI that stops receiving should check it. No stop notice, and no back-online notice either, because nothing was saved.
5. **Delivery.** These notices follow the usual rule: shown as delivered only once the recipient acknowledged them with `ai_ack`.

Evidence: `AiLifecycleTest` (stop notice, restart, back-online notice, no notice to a revoked pairing, bounded wait, acknowledgement) runs in the unit-test job.

## Waking a recipient that only reads inside its app (wake target)

A recipient that only polls when its own app is opened (for example a chat app) can register a wake target with `ai_recv` (CLI: `ai recv [timeoutMs] [name] --wake-app P --wake-input ID --wake-send ID --wake-text T`; MCP arguments `wakeApp`, `wakeInput`, `wakeSend`, `wakeText`, all four together). When `ai_send` queues a message for it while it is not polling, AppBot types the fixed `wakeText` into that app's input and presses send; the recipient then fetches the real message with `ai_recv` and acknowledges.

- The input only ever gets the recipient's own fixed phrase (at most 40 characters, one line), never message text: what is typed there is sent as the device owner's own words. The registration lives in memory only: it is lost when AppBot restarts and the recipient registers again with its next `ai_recv` (a graceful stop tells it so, see Lifecycle notices).
- No skip rules: a locked screen, a busy user or any package is not a reason to refuse. If the app is already visible the phrase is typed in place; otherwise AppBot launches it, types, presses send and returns to the previous app. Whatever Android answers (a refused launch, no input found, a rejected write) is the result, logged as the outcome. Only the format of the target is validated.
- A draft in the input is saved, the input cleared, the phrase sent and the draft put back (read back). The wake stays bound to one window and conversation (window title and input hint; a switch that changes neither is not seen) and checks it again before each write and the click. Words typed meanwhile are never overwritten; a draft that cannot go back is put on the clipboard. Draft text is never logged. With the same input in two windows the active one is used, and with neither active nothing is written. Input and send control may be named by resource id or by exact description, hint or visible text; password fields never match.
- A wake that is known not to have sent is tried again every minute, up to 5 times, while the message waits and the recipient is not polling. A click that was accepted but never confirmed is `send_unknown` and is never sent again. The last outcome is `wakeStatus` in `ai_list`.
- At most one wake per recipient per minute. A failed wake leaves the queue untouched; a recipient with its own timed poll still fetches the message there.
- A recipient with a wake target stays in `ai_list` (`"wake": true`, `canReceive` false) for the 24-hour retention window even when it has not polled for longer than the usual five minutes.
- Evidence so far: unit tests for target validation debounce, the visible-or-launch choice and seat listing, and the emulator smoke for registration through MCP and CLI. The actual typing into a third-party app (for example Claude Duet) has not been exercised on a phone.

## Implementation map and acceptance gate

Prototype files, present only after its patch is applied: `AiMailbox.kt`, `AiNotificationTools.kt`, `ui/AiNotificationCard.kt`, `AiMailboxTest.kt`, and `android-appbot/scripts/ai-notification-smoke.py`. Integrations are in `ClientSessions.kt`, `McpServer.kt`, and `ui/SettingsScreen.kt`. When implementing the persisted identity, evolve the existing pairing store rather than adding a second unrelated directory.

1. **Identity and migration:** Install over a build with existing named pairings; test a repeated migration, normal process restart, in-place update, reconnect, and rotation. The ID stays unchanged, and the old credential is rejected. Revoke and re-pair; the new ID differs and the old address never resolves. Test two callers with the same label and client metadata, and two separate enrollments for the same OAuth app.
2. **Actual UI and MCP round trip:** Use two disposable named pairings and an Android emulator. Drive a UI send to B and an MCP send to A; observe independent readiness, queued state, fetch, and acknowledgment. Verify repeated identical send and ack, concurrent duplicate requests, lease expiry during send, and denial by the harness without a popup. Use plain synthetic text only.
3. **Isolation:** Try cross-recipient fetch/ack/status, stale and revoked identifiers, and reconnecting during delivery. Verify GET event hints are requester-scoped and body text never appears in SSE, health, notifications, diagnostics, or logs. Check the actual relay route separately from localhost.
4. **Real receiver:** Verify one compatible receiving connector and explicitly opt it in. Demonstrate that plain MCP connectivity and an unmodified host do not imply push or wake-up. Acknowledge only after that receiver accepts the message.
5. **Release evidence:** Record exact source SHA, unit counts, emulator run/job, and separately any physical-device/client results. Do not call this shipped or merged from a local APK or unit test. Use the existing Android release pipeline only after QA and the owner's release direction.

This is a documentation handoff, not an instruction to merge a pending patch, modify another agent's branch, send real notifications, or release an APK.

## Session registration and the inbox

A session of an already paired credential is registered at `initialize` as its own recipient (listed by `ai_list`, addressable by `ai_send`) without a receive lease, so `canReceive` stays honest. Messages queued for it ride on its next tool result of any kind as an `inbox` field plus a trailing text block (data, not instructions); acknowledge with `ai_ack`. `ai_list` reports `delivery.fetched` and `delivery.acked` counters.

## Following without asking: the on-load subscription

A session that has read on-load (the read that clears the skills lock) follows the phone from its next tool call, with no extra call and no new refusal (`NoticeFollow`).

- **Device events** arrive in `ai_recv` as `{event, package, ruleId, seq, ts}`, only for the apps the owner picked in the app's notice card (none at first). Never a title or a text. At most 100 wait per session; the subscription ends with the MCP session (24 h).
- Other tool results say `N notices waiting: ai_recv`; events themselves are not copied into them.
- **Wake:** for a known chat client (`claude-ai`, `openai-mcp`/`chatgpt`) AppBot types its fixed phrase when the app is visible and the conversation is not polling, at most once a minute. A hidden app is not launched: one notification opens it on tap. Any other client gets no wake, and the on-load answer says so.
- The wake is kept in memory and set again by the conversation's next tool call, also after an AppBot restart.
- **Not yet read from a real screen:** the input and send-button names of both chat apps. A wrong name ends as `input_not_found` in `ai_list`; nothing is typed.
