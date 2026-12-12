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
| Claude Code cloud session | a PR comment on the private wksig repo that the session subscribed to (`subscribe_pr_activity`) | `bell seq=N`, no text, no names | private repo; the comment body carries only the sequence number |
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

## Decisions (answered by the owner's spokesman 2026-12-12)

1. **Both wksigs.** The PRIMARY transport is the Cloudflare side: a bell Durable Object, using the same frame as the SDK
   `services/wksig` Worker, `{t:'f', from, seq, d}`, where `d` is base64url text in the charset `[A-Za-z0-9_-+/=.]` and at most
   16 384 characters, with a 64-frame ring replayed on join as `{t:'ring', frames}`. The DURABLE FALLBACK adapter is the
   issue-note ring on `kiexpert/wksig` (GitHub) and `kiexpert-group/wksig` (GitLab): each peer owns one note it edits, whose
   body is a TAG line, a newline, then JSON `{v:1, role, from, ack, next, ring:[{seq, ct}]}`; `ct` is AES-GCM ciphertext; readers
   poll with `If-None-Match` (304) and acked seqs are dropped from the ring. `{from, seq, d}` stays common so the adapter is the
   only difference.
2. **Encryption.** AES-GCM 256, one key per pairing, generated by the RECIPIENT when it creates the pairing. It reaches the sender
   only inside the pairing link fragment (after `#`), so the bell and the git providers only ever see ciphertext. The bearer
   token in the link authenticates the sender; the key never goes to the worker. Consequence: the bell validates the charset and
   size of `d` and never the content, and a text limit (1 000 code units) is enforced by the sender before encrypting.
3. **PR-comment wake.** One wake PR per subscribed session on the PRIVATE `kiexpert/wksig` GitHub repo (PR comments cost no
   Actions minutes). The worker comments with the existing wksig fine-grained PAT (Issues and PR write on wksig only), kept as a
   worker secret; the comment body is only `bell seq=N`, with no sender and no text. The session subscribes with
   `subscribe_pr_activity` after attaching `kiexpert/wksig`.
4. **Phone.** Bridge, do not replace: the on-device mailbox from PR 863 stays as the offline cache and local API and syncs with
   the bell as an ordinary client (SSE wake, then `notify_receive` and `notify_ack`).

## Implementation choice

The bell is a **sibling Worker** `wkappbot-bell` in `services/bell` (modelled on `services/wksig`: pure `core.js` tested in Node,
a thin `index.js` with the Durable Object, a deploy workflow), not a route inside the OAuth gateway. It has its own secrets and
no coupling to the gateway's vault or device bridge. Pairings are created with an admin key (`POST /pairings`); a recipient
allows a sender with `POST /allow`; the five tools are served at `POST /mcp` with `Authorization: Bearer <pairingId>.<secret>`.
Messages carry `d` (ciphertext) in place of `text`; the tools keep the name `text` in their schema and treat it as opaque.
