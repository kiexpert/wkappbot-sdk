# wkappbot-bell - the notification bell

One channel every AI can use. Spec: [docs/guide/notification-bell.md](../../docs/guide/notification-bell.md).

Registration is the call itself: the first `notify_receive` of a token registers that session as a live recipient (the pairing comes from the token), every call renews a 45 s presence lease, and an optional `wake` argument (a PR URL or an SSE endpoint) records how to wake it. `notify_recipients` shows each other pairing of the owner as `ready` or `paired_offline`.

Worker `wkappbot-bell`: a Durable Object mailbox per pairing and one directory Durable Object, MCP tools `notify_recipients`, `notify_send`, `notify_receive`,
`notify_ack`, `notify_status` at `POST /mcp` (`Authorization: Bearer <pairingId>.<secret>`), a wksig-shaped ring with an ETag at
`GET /ring`. The bell stores only opaque ciphertext (`[A-Za-z0-9_\-+/=.]`, at most 16 384 characters); the AES-GCM key stays in the
pairing link fragment. Messages are kept 24 h at most. Message text never appears in logs, health or error bodies.

| Route | Who | What |
| --- | --- | --- |
| `POST /pairings` `{label}` | owner (`x-bell-admin`) | creates a pairing; answers `{pairingId, token}` once, only the token hash is stored |
| `POST /revoke` `{pairingId}` | owner (`x-bell-admin`) | removes a pairing from the directory; its token stops working |
| `POST /mcp` | any pairing | the five tools |
| `GET /ring` | any pairing | its own unacked frames, `ETag` = newest seq, `If-None-Match` gives 304 |
| `GET /health` | anyone | `{wkappbot_bell: true}` |

Secret: `BELL_ADMIN_KEY` (Worker secret). Tests: `node --experimental-default-type=module test/bell-test.mjs` (offline),
`BELL_URL=... BELL_ADMIN_KEY=... node test/live-smoke.mjs` (wrangler dev or deployed).
