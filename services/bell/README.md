# wkappbot-bell - the notification bell

One channel every AI can use. Spec: [docs/guide/notification-bell.md](../../docs/guide/notification-bell.md).

Worker `wkappbot-bell`: a Durable Object mailbox per pairing, MCP tools `notify_recipients`, `notify_send`, `notify_receive`,
`notify_ack`, `notify_status` at `POST /mcp` (`Authorization: Bearer <pairingId>.<secret>`), a wksig-shaped ring with an ETag at
`GET /ring`. The bell stores only opaque ciphertext (`[A-Za-z0-9_\-+/=.]`, at most 16 384 characters); the AES-GCM key stays in the
pairing link fragment. Messages are kept 24 h at most. Message text never appears in logs, health or error bodies.

| Route | Who | What |
| --- | --- | --- |
| `POST /pairings` `{label}` | owner (`x-bell-admin`) | creates a pairing; answers `{pairingId, token}` once, only the token hash is stored |
| `POST /allow` / `POST /disallow` `{senderId}` | the recipient (its token) | lets a sender notify it, and lists it in the sender's `notify_recipients` |
| `POST /mcp` | any pairing | the five tools |
| `GET /ring` | any pairing | its own unacked frames, `ETag` = newest seq, `If-None-Match` gives 304 |
| `GET /health` | anyone | `{wkappbot_bell: true}` |

Secret: `BELL_ADMIN_KEY` (Worker secret). Tests: `node --experimental-default-type=module test/bell-test.mjs` (offline),
`BELL_URL=... BELL_ADMIN_KEY=... node test/live-smoke.mjs` (wrangler dev or deployed).
