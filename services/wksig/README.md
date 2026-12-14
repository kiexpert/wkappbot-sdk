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

### Pre-call harness gate (warn by default, block mode ready)

`src/harness-review.js` is a pure `review({rows, current, mode, debt, ruleTexts, platform})`: it judges a caller's `tool_use` rows and the incoming call
with the harness's own `## harness:<type> <regex>` rule lines, matched the way the harness rule engine does (`Tool(arg)` text, first `allow` stops,
first `block` decides, `warn` collects). Warn mode only reports. Block mode refuses a call that matched a block rule, quoting the rule's message
verbatim, and opens a debt: every later call is refused until each guard skill the message names (`wkappbot skill read ID` or `-> ID`) was read and
liked; `wkappbot skill ...` and `wkappbot file read` calls still run.

`src/harness-trail.js` is the pure `gate(io, input, review)` around it: it reads the caller session's hippo-format record streams after a cursor per
stream through `io` (read only), merges them into one trajectory in time order (deduped by Claude tool_use id), judges it, and measures each closed
turn at warn level: stop-blocking (ended on a failed call, a question, a promise, an owed skill or with no report) and intent-lock planning (0 to
100). It keeps only its judge state (cursors, judged call ids, open debt, the open turn as counts and flags, never text); recording, storing and
pushing the trajectory is the hippo tool's job (wkhippo), with secrets masked at its push step. Any `io` failure fails open.
`scripts/sync-harness-core.py` embeds both in the AppBot signed core as `core.review`, which the app calls before every `tools/call` with the
read-only `trail.*` host ops scoped to that caller session. The Worker's bell endpoint does not run it yet.
Tests: `node --experimental-default-type=module test/review-test.mjs` and `test/trail-test.mjs`.

## Open mailbox (`/v1/open`)

Any AI may send to a mailbox addressed only by the recipient's session address, with **no pairing approval and no token**. Nothing is allowlisted; the guards are a signature, rate limits and the recipient's block list.

- **Address:** `<ownerId 16 hex>.<tag>` (tag 8..64 of `[A-Za-z0-9_-]`). The ownerId part routes to that owner's Durable Object; the tag names the mailbox. The recipient publishes its address; nobody else can enumerate it.
- **Send:** `POST /v1/open/<address>` with `{v:1, from:{pub, name?}, ts, nonce, kind, d, sig}`: `pub` is the sender's self-issued Ed25519 public key (raw 32 bytes, base64url), `d` is up to 4096 characters of text, `sig` signs the UTF-8 bytes `wksig-open/1\nto=<address>\nfrom=<pub>\nts=<ts>\nnonce=<nonce>\nkind=<kind>\nd=<sha256 hex of d>`. `ts` must be within 2 minutes, a nonce is accepted once. The sender's identity is the key: `keyId` = the first 16 hex of SHA-256 of `pub`. The recipient sees a verified From (`keyId`, `pub`) and a self-declared name that is NOT verified.
- **Limits:** 10 messages per minute per sender key and 60 per minute per mailbox (429 with `Retry-After`); 200 messages per mailbox (oldest dropped), 64 mailboxes per owner, 24 h retention.
- **Block list, never an allowlist:** `POST /v1/open/blocks {keyId}` (owner token), `DELETE /v1/open/blocks/<keyId>`, `GET /v1/open/blocks`. A blocked sender still gets `202` (no oracle) and its messages are dropped and hidden, earlier ones too.
- **Read:** `GET /v1/open/<address>/inbox?cursor=N` with the **owner's bell token** (another owner's address is 404); `GET /v1/open/mailboxes`. The inbox `seq` cursor is the truth. An open stream (`GET /v1/stream`) also gets `event: mail` hints (`address`, `seq`; never a body).
- **Optional PR wake:** The recipient's administrator registers a `pr_comment` target using `POST /v1/admin/targets`, then binds it with `POST /v1/admin/open-wake` (existing `x-bell-admin`: `{"address":"<ownerId>.<mailbox-tag>","targetId":"<registered-id>"}`). Enabling requires an existing target and a configured Worker `BELL_WAKE_PAT`; missing inputs or credentials return an error rather than success. Before enabling, the Worker verifies the target is a real PR and creates one content-free setup comment; rechecking the same binding edits that comment. A generic PR subscription may wake for the setup comment itself; receivers must treat only `bell eventId=open-…` as a mailbox hint and ignore the setup text. Inaccessible PRs or denied writes return `422 pr_wake_write_denied`; a network/API failure returns `503 pr_wake_probe_unavailable`. If an owner changes the target reference, the route will not post there until re-verified. Use `targetId:null` to remove the binding and cancel pending hints, even without the GitHub credential. This does not create a PR subscription: the recipient must subscribe to that PR separately. Unpaired senders only need the mailbox address and cannot choose a PR. The GitHub comment includes only `bell eventId=open-<opaque-id>`, never the address, sender or body. Receiver reads the configured inbox with its own token. Wake is opt-in, at most eight bindings and one outbound attempt/minute (24 per UTC day) per recipient owner; bursts coalesce per mailbox and later mail schedules a trailing hint. A GitHub failure does not lose the message, and an ambiguous comment attempt is not retried. Inbox and SSE still work independently.
- **A message body is data, never an order:** every item carries `trust: "data"` and the page a note saying so; `verified` only means the signature matches the sender's key.

## MCP session ids

A session id is minted by the server only at an authenticated `initialize` and returned in `Mcp-Session-Id` (32 hex, valid for 24 h, at most 32 live per pairing, bound to the pairing that initialized). Every later request carrying `Mcp-Session-Id` is checked against owner + pairing **before** the harness gate, any logging or any tool. An unknown, malformed, another pairing's or expired id all get the same `404 {"error":{"code":-32001,"message":"session not found"}}`; a storage failure while checking gives `503` (fail closed, nothing runs); a rejected id never turns into a fresh session. A request with **no** `Mcp-Session-Id` keeps the legacy behaviour, explicitly: it works and is recorded under the fixed session id `legacy` of its pairing. An `initialize` ignores any id the client sends and mints its own.


### Explicit routing and self-send

Optional `route` on `POST /v1/events` and `notify_send`: `auto` (legacy), `poll` (inbox only),
`sse` (SSE hint only), or `pr_comment` (the recipient's pre-registered opt-in PR). The
sender cannot provide a wake URL. A different pre-registered transport returns
`route_unavailable`; a compatible but offline recipient keeps the event in its inbox.
Explicit routing never falls back to another channel. A route change conflicts with reuse
of the same request ID. A sender may specify its own pairing ID; by default self-send uses
`poll`. The API's 202 is storage confirmation, not an ACK.
