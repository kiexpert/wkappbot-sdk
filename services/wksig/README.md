# wksig - encrypted signal relay on Cloudflare

Worker `wksig` relays opaque ciphertext frames between peers of a channel. One Durable Object per channel id (128-bit random hex), WebSocket hibernation so frames are pushed, last 64 frames per peer kept for late joiners, per-IP and per-channel rate limits, idle channels wiped after 24 h. The key stays in the link fragment (`#...`) of the client URL and is never sent to the server; the relay accepts only base64url-style text, so plaintext JSON is refused.

Connect: `wss://wksig.kiexpert.workers.dev/c/<32 hex channel>?peer=<8-32 [a-z0-9] peer id>`

Server -> client: `{"t":"ring","frames":[{from,seq,d}]}` once on join, `{"t":"f",from,seq,d}` per frame, `{"t":"err","reason":...}`. Client -> server: one text frame of ciphertext (max 16384 chars).

Limits: 8 peers/channel, 30 frames/10 s per peer, 200 frames/10 s per channel, 30 connects/min per IP.

Tests: `node --experimental-default-type=module test/wksig-test.mjs` (offline), `node test/live-smoke.mjs` (deployed).

## Notification bell (`/v1`, `/mcp`)

The same Worker also hosts the notification bell: one `OwnerBell` Durable Object per `ownerId`. Spec: section 8 of `CLAUDE.md` in the
private `kiexpert/wksig` repository (canonical); summary in [docs/guide/notification-bell.md](../../docs/guide/notification-bell.md).

REST `/v1` is the contract; the MCP `notify_*` tools at `POST /mcp` map one to one: `notify_recipients` = `GET /v1/recipients`,
`notify_send` = `POST /v1/events`, `notify_receive` = `GET /v1/inbox?cursor=`, `notify_ack` = `POST /v1/events/{eventId}/ack`,
`notify_status` = `GET /v1/events/{eventId}`. Auth: `Authorization: Bearer <ownerId>.<pairingId>.<secret>`; ownerId and the sender
always come from the token. Bodies are opaque AES-GCM ciphertext (`message.d`, base64url charset, at most 16 384 characters).
The first `GET /v1/inbox` registers the session as a live recipient; every call renews a 45 s presence lease (`ready`, else
`paired_offline`). 202 is returned only after the event, its route state and the alarm are stored; ACK deadline 2 min + 15 s then one
human fallback; 24 h retention; 30/min per sender and 60/min per recipient (429 with `retryAfter`). SSE hints: `GET /v1/stream` (same Bearer, never a token in the URL; `text/event-stream`, `no-store`): `event: bell` / `data: {"v":1,"type":"inbox_hint","eventId":"..."}` plus `: keepalive` every 25 s; hints only, the receiver reads `/v1/inbox` from its own cursor on connect, reconnect and every hint; at most 4 streams per pairing and 20 connects per minute (429 with `Retry-After`). Admin (`x-bell-admin`):
`POST /v1/admin/pairings`, `POST /v1/admin/revoke`. Secrets: `BELL_ADMIN_KEY` is an independent random key (SDK secret, created by the deploy workflow when missing, then pushed to the Worker with `wrangler secret put`); it is not derived from the Cloudflare credential, so a deploy-key rotation never breaks registrations. Optional `BELL_WAKE_PAT` (PR-comment wake only). Wake targets are registered by the owner (`POST /v1/admin/targets`); a caller can only select a registered id.

Tests: `node --experimental-default-type=module test/bell-test.mjs` (offline, 15, including the envelope test vector and SSE), `BELL_URL=... BELL_ADMIN_KEY=... node test/bell-live-smoke.mjs`
(wrangler dev or deployed, 28 steps).

## MCP session files (`/v1/sessions`)

Every call that reaches the bell's MCP endpoint (`/mcp`, `/bell/mcp`) is recorded as a Claude-Code-transcript JSONL session, in the same format the
Android AppBot writes locally (schema: `src/session-log.js`, pinned by `docs/guide/session-jsonl-fixture.json`).

- **Caller**: taken only from the verified Bearer (ownerId, pairingId, label) plus the MCP `initialize` `clientInfo`. One session per pairing per MCP
  session id (`Mcp-Session-Id` header; `initialize` mints one and returns it in that header). `cwd` is `wksig://<ownerId>/<label>`.
- **Rows**: `initialize` -> a `system`/`init` row; each tool call -> a `tool_use` row, a `text` row when it carries a body, and a `tool_result` row,
  chained by `parentUuid`. Ciphertext `message.d` stays ciphertext. Bearer values, secret-named keys and 40+ hex runs become `sha256:<12 hex>`.
- **Retention cap**: 7 days and 20 MB per owner, oldest page dropped first.
- **Read**: `GET /v1/sessions` (list) and `GET /v1/sessions/<pairingId>~<sessionId>.jsonl` (stream), Bearer auth. A pairing reads its own sessions;
  a pairing created with scope `sessions.read` reads every session of its own owner; never another owner's. Admin (`x-bell-admin`):
  `GET /v1/admin/sessions?ownerId=...` and `/v1/admin/sessions/<id>.jsonl?ownerId=...`.
- Recording is best effort: a recording failure never changes a tool's answer.
- **Matching with the Claude VM transcript**: a Claude client may send its own session id in `initialize` (`params._meta.claudeSessionId` or `clientInfo._meta.claudeSessionId`) and per call (`params._meta.claudeSessionId`, `params._meta.claudeToolUseId`). The server writes `caller.claudeSessionId` on every row and `claudeToolUseId` on the `tool_use` block. Every `tool_use` carries `argsSha256`, the SHA-256 of the canonical JSON (sorted keys, no whitespace) of the arguments computed before redaction. Without ids, a matcher falls back to session + tool name + `argsSha256` + time. Fixture pair for the matcher: `docs/guide/claude-vm-match/` (`claude-vm.jsonl`, `wksig-log.jsonl`, `expected-matches.json`).

### Harness gate

`tools/call` runs `harness-core` (`src/harness-core.js`, a pure `decide({tool, args, caller, recentRows}) -> {verdict: allow|warn|block, text, skill}`) before the tool runs, with the pairing's recent session rows. `block` returns `isError` with the guard text and the tool does not run; `warn` and `block` are recorded as a `system`/`harness_verdict` row between the `tool_use` and `tool_result` rows. A recording or guard failure never blocks a call. The module in this repo is a stub (allows everything, plus one test-only block rule) until the extracted kih module replaces it.

### App gate (the owner's app judges calls that land on the Worker)

A pairing created with scope `gate.answer` is the owner's **app**. While it holds a `GET /v1/stream` open, every `tools/call` of another pairing of the same owner first sends it a `gate_request` frame (`event: gate`: `requestId`, `toolUseId`, `tool`, redacted `args`, `argsSha256`, `caller`, the last rows of that session). The app runs harness-core with its full local history (its own MCP calls plus the pulled Worker sessions) and answers `POST /v1/gate/response {requestId, verdict: allow|warn|block, text, skill}` with its own Bearer.

- **Budget:** the Worker waits at most `GATE_BUDGET_MS` = 1500 ms (the test prints the measured wait). On timeout, or when no app stream is open, the Worker's own `decide()` stands. No app online means no wait at all.
- **Rule: the app wins only when it answered in time.** An app `allow` overrides a Worker `block`, and an app `block` overrides a Worker `allow`; a late answer is refused and the Worker's verdict stands.
- **Row:** the `harness_verdict` row carries `verdictSource` (`app`, `worker-fallback` = an app was asked and did not answer in time, `worker` = no app online) and, when an app was asked, `workerVerdict` and `appVerdict` (`none` when silent).
- **Isolation:** an answer is accepted only from a pairing of the same owner that holds `gate.answer` and was addressed by that request; another owner's pairing, a pairing without the scope and a stale `requestId` all get 404. The caller itself is never asked about its own calls.
