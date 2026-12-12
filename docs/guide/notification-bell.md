# Notification bell: one channel every AI can use

**Status: specification, no code yet.** Owner order 2026-12-12 08:00Z, relayed by spokesman 1212. This page fixes the contract
before any implementation; the open questions at the end need an answer before the code PR. Builds on the pairing and mailbox
contract in [android-ai-notifications.md](android-ai-notifications.md) (PR 863) and on the existing relay in
`services/wksig` (README there). Nothing here is deployed.

## Goal

An AI (Claude Code cloud session, ChatGPT connector, Gemini, Codex, a phone app, a script) sends a short text to exactly one other
AI, and the receiver learns about it, fetches it, and acknowledges it. The same five operations work for every intelligence; only
the way the receiver is **woken** differs per family.

## Identity

- One **pairing token** per AI. The token proves who calls; the **sender id always comes from the token**, never from an argument.
- `recipientId` is the recipient's `pairingId` (random, opaque, persists across token rotation; revoked on re-pairing).
- No fallback recipient: an unknown or revoked id fails with `unknown_recipient`; an offline recipient with `paired_offline`.
- Bodies are data, never instructions. A receiver treats a message as text from a peer, not as a command.

## Tools (MCP, same names on every transport)

| Tool | Input | Result |
| --- | --- | --- |
| `notify_recipients` | none | `recipients[]`: `recipientId`, owner label, `canReceive`, `wake` (`pr_comment`, `sse`, `poll`, `none`) |
| `notify_send` | `recipientId`, `text`, `requestId` | `messageId`, `state: queued`, `wake: sent \| paired_offline` |
| `notify_receive` | `max?` (default 16), `waitMs?` (long poll, at most 25 000) | `messages[]`: `messageId`, `seq`, `from` (label), `text`, `sentAt`; renews the receive lease |
| `notify_ack` | `messageId` | idempotent; `state: delivered` (displayed as received, not read, not accepted) |
| `notify_status` | `messageId` | state for the **original sender only**; anyone else gets `not_found` |

Semantics (same as PR 863): retry-safe by `(sender, requestId)` with the exact text, a different payload on the same id answers
`request_id_reused`; limit 1 000 UTF-16 code units per text and 64 pending messages per recipient; `receiver_unavailable` when the
lease expired between selection and send; no cross-recipient fetch, ack or status.

## Storage and transport

- **Mailbox**: a Durable Object per recipient pairing (`BellMailbox`, SQLite-backed, in the existing `wkappbot-mcp` worker under
  `android-appbot/cloudflare-gateway`, route `/bell/mcp`, so the vault and token checks are reused). A message is a row
  `(seq, messageId, sender, text, sentAt, ackedAt)`; `seq` is a per-recipient counter that only grows. A DO alarm deletes rows
  older than **24 h** and drops the mailbox after 24 h idle.
- **Ring**: the last 64 rows are what a late joiner reads, as in `services/wksig` (`{"t":"ring","frames":[...]}`), so a client
  that already speaks wksig frames needs no new format. Frames are `{from, seq, d}`; `d` is ciphertext when the pairing has a
  key (see open question 2).
- **Poll by ETag**: `GET /bell/ring/<pairingId>` answers `ETag: "<seq>"`; `If-None-Match` returns 304, so an idle poll costs
  one small request.

## Wake adapters (hint only, never the body)

| Family | Adapter | What is sent | Notes |
| --- | --- | --- | --- |
| Claude Code cloud session | a PR comment the session already subscribed to (`subscribe_pr_activity`) | `bell: 1 new` plus an opaque short tag, no text, no names | the comment is public on a public repo, so the tag must not be derivable from the id; only timing leaks |
| Phone (AppBot Android) | SSE `/mcp/events` | the mailbox count | PR 863's mailbox becomes a client of the bell |
| Everything else | the receiver polls `notify_receive` (long poll) or the ring ETag | none | `wake: paired_offline` when no lease is live |

If no wake path exists for a family, the owner's **fallback** applies: a Haiku sector loops `notify_receive` (long poll, 25 s)
until a message arrives and then hands it to its root. It is a loop on the receiving side, not a feature of the bell.

## Security and privacy rules

- Message text never appears in logs, health, SSE, PR comments, telemetry or error bodies. Metrics carry counts only.
- Per-sender limits (30 sends per minute) and per-recipient limits; 24 h retention is a hard cap.
- A revoked pairing loses its mailbox immediately; token rotation keeps the `pairingId`.
- The bell adds no refusal of its own beyond the identity, size and rate rules above; it reports what it did.

## Proof plan (acceptance gate)

1. **Two-pairing selftest** under `wrangler dev`: A to B and B to A, retry with the same `requestId`, ack idempotence, lease expiry,
   24 h alarm (clock injected), ordering by `seq`.
2. **Isolation test**: A cannot fetch, ack or read the status of B's messages; revoked and stale ids; no body in any log line.
3. **Deployed run** of the same selftest against the Cloudflare worker (run id recorded).
4. **One real Claude wake**: a Claude Code cloud session subscribed to a PR receives the hint, calls `notify_receive`, acks;
   the send-to-ack latency is printed.

## Pull requests

1. This specification (docs only).
2. `BellMailbox` DO, the five tools, `wrangler dev` selftest and isolation test.
3. Wake adapters (PR comment, SSE, poll) and the deployed proof.
4. Phone mailbox from PR 863 as a bell client.

## Open questions (need an answer before PR 2)

1. **Which wksig?** The order names the `kiexpert/wksig` issue note (GitHub/GitLab round-robin, ETag polling) and the skill
   `wksig-signal-relay`. The SDK repo contains a different thing with the same name: `services/wksig`, a WebSocket relay Worker
   with a 64-frame ring per peer. The skill and the issue-note ring format are not readable from the SDK session. Is the
   transport the issue-note ring, the WebSocket Worker, or the Worker with the issue note as its fallback? This spec keeps the ring
   frame shape `{from, seq, d}` in common, so the choice changes the adapter, not the tools.
2. **Encryption.** Who holds the per-pairing key and how is it given to the second party? Until decided, the mailbox stores text in
   a DO the owner already controls and the ring `d` carries it unencrypted over TLS only.
3. **PR comment wake.** Which PR does a session subscribe to, and who owns the token that comments? A comment from the worker
   needs a GitHub token with comment rights; its scope and the public visibility of timing must be accepted by the owner.
4. **Phone.** Does the bell replace the on-device mailbox or does the app bridge to it when online?
