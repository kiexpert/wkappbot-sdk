# Current connection architecture

**New:** fixed HTTPS Worker + outbound authenticated Android WebSocket. No quick-tunnel hostname or custom DNS is needed for the new path.

- Worker: `https://wkappbot-mcp.kiexpert.workers.dev/mcp`
- Device WebSocket: `wss://wkappbot-mcp.kiexpert.workers.dev/device/connect` (outbound from Android only)
- Cloudflare: SQLite-backed `DeviceConnection` Durable Object with hibernating WebSocket, one active owner phone, up to 16 in-flight MCP/OAuth HTTP requests, bounded 25-second timeouts. No credential-based enrollment endpoint.
- Phone: generates 256-bit device key and Device ID, encrypts the key with Android Keystore, shows its ID and a copy-key button in **Settings > Cloudflare 고정 연결**, then connects only after the owner taps the start button. Auto-reconnect with capped backoff; MCP kill switch stops the bridge.
- **One-time trusted key provisioning** (required to prevent an attacker registering their phone first): owner copies the 64-character key on Android and saves it in GitHub SDK repository Actions Secret **`APPBOT_DEVICE_KEY`**. On the branch `feat/android-chatgpt-oauth`, the Cloudflare workflow deploys the key as Worker Secret `DEVICE_KEY` without printing it. The device must then connect from Settings. This does not need `APPBOT_DEVICE_ORIGIN`, any tunnel URL, or DNS registration.
- Worker denies a wrong device key or spoofed device ID, reports `deviceOnline` on public `GET /health`, and fails closed when offline. Device WebSocket never bypasses the original phone's bearer/OAuth/owner-approval checks.

---

# Tests

- Unit test: `node --experimental-default-type=module android-appbot/cloudflare-gateway/test/gateway-test.mjs`.
  Tests mock a phone HTTP server and prove token forwarding only to the approved device, 401 challenge rewrite,
  OAuth issuer/audience translation, 302 issuer rewrite and fail-closed behavior. The live end-to-end proof is the
  emulator job in `android-appbot-build.yml`.
- Browser redirects are restricted to supported ChatGPT and Claude OAuth callbacks; no arbitrary redirect or
  upstream URL is accepted.

## Claude connector OAuth (Worker-owned)

The claude.ai custom connector cannot use phone-issued OAuth tokens through the proxy (the phone
answered 401). The Worker therefore runs the OAuth flow itself for relay clients (`rly_` client ids,
Claude callback URLs only; `src/relay-oauth.js`). The owner pastes the phone token once on the
Worker's `/authorize` page; the Worker stores it in the device Durable Object and issues its own
tokens: access 365 days, refresh never expires and is never rotated, `/revoke` (RFC 7009) or a phone
401 ends the grant. `/mcp` swaps a relay token for the stored phone token. ChatGPT and SDK-managed
sessions keep the phone-owned flow. Selftest: `test/relay-oauth-test.mjs`.
## Token lifetimes (owner order 2026-12-09)

| Token | Lifetime | Where it is set |
|---|---|---|
| Phone OAuth access token | 365 days (was 1 hour) | `ChatGptOAuth.kt` `ACCESS_MS` |
| Phone OAuth refresh token | never expires; only the owner's "ChatGPT 연결 폐기" ends it (was 30 days) | `ChatGptOAuth.kt` `REFRESH_NEVER` |
| Refresh grant | does not rotate or consume the refresh token, so a lost response or a retry cannot lock a client out; the newest 4 unexpired access tokens stay valid | `ChatGptOAuth.kt` `/token` |
| Gateway managed session | `refresh_expires_at` is unlimited (was now + 30 days); the 15-minute cron still tops up access tokens while the phone is online | `src/index.js` |
| Per-AI named bearer token | no expiry; revoked from the app | `ClientSessions.kt` |
| Seat token (cloud session) | at most 1 hour, on purpose: it is minted by an HMAC-signed request with no owner present, never comes with a refresh token, is rate limited and can be stopped with `SEAT_REVOKED=1` | `src/seat.js` `SEAT_MAX_TTL_S` |

The emulator job proves it: issue, advance the device clock 2 hours (past the old TTL), refresh, retry the refresh, advance 366 days, refresh again, list tools, then revoke from the Settings screen and expect 401 (`android-appbot/scripts/chatgpt-oauth-ci.py`).


## More than one device (device id routing)

The phone stays the owner device: its `DEVICE_KEY` secret, its Durable Object `owner-device-v1`, and `/mcp` are unchanged. Another device (a Linux VM, a desktop)
enrolls once and is then reached at `/d/<deviceId>/mcp`; `/d/<phone id>/mcp` is the phone itself.

1. **Pairing code (the phone only).** `POST /device/pair/code` with the phone's `Authorization: Device <key>` and `X-AppBot-Device-Id`, body `{"label":"Linux VM"}`
   returns `{"code":"ABCD-EFGH","expires_in":300}`. The code is single use; only its hash is stored.
2. **Enroll (the new device).** The device generates its own random 256-bit key (64 hex), then `POST /device/enroll` `{"code":"ABCD-EFGH","key":"<64 hex>"}`
   returns `{"device_id":"<first 24 hex of sha256(key)>","label":"Linux VM"}`. The id is derived from the key exactly as the phone's is; the gateway stores
   only the SHA-256 of the key. Five failed attempts lock enrollment for ten minutes (even the right code); at most eight devices; the phone's own id is refused.
3. **Connect.** `GET /device/connect` (WebSocket) with `X-AppBot-Device-Id: <id>` and `Authorization: Device <key>`. The id must match the key and the record. A device
   connects to its own Durable Object `device-<id>`; its key can never claim the phone.
4. **Reach it.** MCP clients call `POST|GET /d/<deviceId>/mcp` with their bearer; the gateway routes by id and forwards the request to that device only. The device
   validates the bearer itself (its own named tokens), so a bearer for one device is never sent to another. `GET /devices` (any bearer the phone accepts) lists
   the phone and the enrolled devices with their online state.

Not in this step: Worker-side OAuth for a non-phone device (clients use a token issued by the device itself), removing an enrolled device (the registry function exists,
the endpoint comes with the phone's Settings screen), and the device-side connector (the JVM host and the Node handler dial `/device/connect`).

## GitHub notices to the AI mailbox

A repository webhook becomes a short notice (repository, number, kind, link; never a title or a body) for the recipients the owner lists. Nothing changes for anyone not listed. Off until both repository secrets exist and the gateway is deployed:

- Secret `APPBOT_GITHUB_WEBHOOK_SECRET`: a random string of 32 or more characters.
- Secret `APPBOT_GITHUB_NOTICE_RULES` (a secret because the logs here are public): per repository, for example `[{"repo":"owner/name","events":["pull_request","pull_request_review","pull_request_review_comment","issues","issue_comment"],"to":["name as ai_list shows it"]}]`.

Then in that repository, Settings, Webhooks, Add webhook:

| Field | Value |
|---|---|
| Payload URL | `https://wkappbot-mcp.kiexpert.workers.dev/github/webhook` |
| Content type | `application/json` |
| Secret | the same string as `APPBOT_GITHUB_WEBHOOK_SECRET` |
| SSL verification | enabled |
| Events | "Let me select individual events": Pull requests, Pull request reviews, Pull request review comments, Issues, Issue comments |

GitHub's ping should show 200. A delivery while the phone is offline shows 503 and is not retried by GitHub: redeliver it from the webhook page.

## Shared settings and the sealed store

Owner sign-in only.

- `GET /settings`, `GET|PUT|DELETE /settings/NAME` with `{"value":"..."}`: named values that are not secret, shared by every owner sign-in, a connector grant included. A value is refused only when its name sounds like a key or it has a known token or key shape: a random 40-character value under an ordinary name is kept and shown by `GET /settings`. Put secrets in the sealed store. A value, of either kind, is at most 4096 bytes of UTF-8; each kind holds 200 names.
- `GET /secrets` (names and dates), `PUT|DELETE /secrets/NAME` (a sign-in the phone itself accepts, so the phone must be online; a relay grant gets 401): sealed with the Worker secret `SECRET_STORE_KEY` (repository secret `APPBOT_SECRET_STORE_KEY`, 32 characters or more; unset keeps nothing). There is no reader yet. Changing the key leaves old boxes unreadable.
- `GET /settings-log`: the last 500 reads and changes: time, a short mark of the sign-in, action, name.


### Owner-approved GitHub watch registrations (opt-in)

Set repository variable `APPBOT_GITHUB_WATCH_REGISTRY_ENABLED=1` only after the signed webhook is configured and the reviewed phone/gateway builds are installed. The Worker defaults to disabled. Existing GitHub repository webhooks still require owner-admin setup; this feature does not create an arbitrary webhook or callback URL.

Tool: `github_watch {repo, events, pull?}` (or typed app CLI argv `ai watch owner/repo pull_request,issue_comment 12`); `github_watch_list` / `ai watch-list`; `github_unwatch {id}` / `ai unwatch ID`. The requesting registered pairing alone is proposed. The phone checks the existing owner-enrolled GitHub repository, shows exact requested filters in the Connected AIs watch card, and requires the device screen lock for approval. `github_watch_list` is scoped to the current pairing. Owner local review/revoke also requires the device lock. Event types: pull_request, issue_comment on PRs, pull_request_review, pull_request_review_comment. Optional positive PR number; author/title/label, arbitrary callback URLs and unknown flags are refused, not ignored.

After approval the phone persists the watch and sends a monotonic revision snapshot over the existing authenticated owner bridge. Each authenticated current socket obtains a gateway-issued synchronization epoch via hello/ready. Revisions are monotonic within that epoch; a new authenticated socket may replace the old snapshot, including an empty revision-zero snapshot after reinstall. Old sockets, mismatched epochs, and regressing revisions are refused. No pairing identity, credential, content, or callback is sent in that snapshot. The gateway checks the current device socket, returns the exact revision/nonce ACK, and forwards only signed matching GitHub facts. The phone rechecks its local watch and current owner GitHub installation access and active paired recipient, so an offline unwatch still blocks new local delivery even if cloud routing lags. Pending ACK and webhook observed are separate statuses. A direct external ChatGPT/Dot wake is NOT implemented by the local mailbox route; the supported existing platform subscription is separate.

Watch notices use the existing private mailbox file and require a successful serialized file commit before HTTP 200. Corrupt mailbox files are preserved in a private quarantine sibling before a fresh file can be written; a failed quarantine remains retryable. Host restart and disk-error fixtures cover this path; OS power loss has not been tested. This registration does not guarantee lossless push delivery across offline phones or expired grants. The independent durable gateway replay queue is a separate reviewed change; a failed mailbox/lookup or unavailable registered pairing returns 503 for manual redelivery. Explicit pairing revocation is journaled with the credential-store update and reconciled durably with the watch registry; temporary offline/rotated grants are not treated as revocations. An owner may revoke a stale watch through the Korean phone UI. Unapproved add drafts have a ten-minute monotonic TTL, at most two per pairing and sixteen globally; owner revoke drafts use a separate bounded queue. Approved registrations do not expire by these draft limits. Pending already-accepted notices are not recalled by unwatch. Never claim actual signed webhook receipt, live phone activation, or fresh Dot turn from host CI alone.

## Offline tool-call alert (opt-in, off unless set)

When a real MCP `tools/call` reaches the gateway while the phone's WebSocket is down (`device_offline`, HTTP 503), the
gateway can send one short alert — but only for a caller the gateway can trust: a gateway-verified relay grant, or a bearer
whose SHA-256 hash the `DeviceConnection` Durable Object already remembers because the phone answered it with a 2xx MCP
response before. A forged or unknown bearer just gets the same 503 and no alert. With the value unset (the default)
nothing changes: same responses, no alert, no bearer hash is stored, and the Durable Object is not asked.

- Worker secret `OFFLINE_ALERT_WEBHOOK_URL`: where the alert goes; only an `https:` URL is accepted (`http:` is ignored).
  A `ntfy.*` host (for example `https://ntfy.sh/<topic>`) gets a plain-text POST (`AppBot offline: tool call received
  (2026-…Z)`, `Title: AppBot offline`); any other https URL gets a small JSON POST
  `{"event":"appbot_offline","text":"AppBot offline: tool call received","at":"…"}`. The POST uses
  `redirect: "manual"`: a 3xx, like any non-2xx, is a failed delivery and is never followed to another host.
- Optional Worker variable `OFFLINE_ALERT_COOLDOWN_MS` (default `300000`, 5 minutes, capped at one day): one alert per
  window. The window is kept in the `DeviceConnection` Durable Object and opened only for a trusted caller. If delivery
  fails (network error, non-2xx including 3xx), only the status code is logged (never the URL) and the window is reopened
  so the next offline tool call can try again.
- Reconnect: `/device/connect` does not clear the window at once. The new socket schedules a durable alarm for 2 minutes
  later (`OFFLINE_ALERT_STABLE_MS`); only if that same socket is still the online socket then is the cooldown cleared. A
  phone that flaps in and out never clears it. This reset runs only when the webhook is configured, and a storage or
  alarm failure is caught so it can never fail the phone's `/connect` response.
- It triggers only for `POST /mcp` with an authorization header whose JSON-RPC body is a `tools/call` (a batch holding one
  counts). `GET /health`, `tools/list`, `initialize`, OAuth routes, SSE `GET /mcp`, unauthenticated calls and the other
  503s (`device_disconnected`, timeout) never alert. `ask_qwen` is answered by the gateway and never reaches the forward.
- The alert carries no bearer, session id, tool name or argument — only the fixed sentence and the time. Only the hash of
  an accepted bearer (SHA-256 hex, newest 16) is stored, never the token itself. Delivery runs in `ctx.waitUntil`, so the
  503 response is not delayed. The URL can hold an ntfy topic secret: it is never logged.
- FCM extension point: `notifyOfflineToolCall` in `src/offline-alert.js` marks with one line where a Firebase Cloud
  Messaging push (`sendFcmPush(env, alert)`, `alert` is only `{ text, at }`) goes beside the webhook.
- Setting it: the deploy workflow does not touch this value. Set it in the Cloudflare dashboard (Worker `wkappbot-mcp`,
  Settings, Variables and Secrets) or with `npx wrangler@4 secret put OFFLINE_ALERT_WEBHOOK_URL --name wkappbot-mcp`
  from `android-appbot/cloudflare-gateway`; `OFFLINE_ALERT_COOLDOWN_MS` can be a plain text variable.
