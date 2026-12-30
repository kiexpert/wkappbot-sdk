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

## Runners calling the chat door

`POST /v1/chat/completions` also takes a runner key. It opens that path only; every other path answers 401 to it.

Two repository secrets, both set by the owner:

- `QWEN_RUNNER_KEY`: a long random string (32 characters or more). The deploy gives the Worker only its SHA-256 (`QWEN_RUNNER_KEY_SHA256`); unset refuses every runner key. Changing it takes a new deploy.
- `QWEN_RUNNER_URL`: the full address of the chat path.

`.github/workflows/qwen-door-check.yml` (started by hand) shows how a job calls it: secrets masked, only the status and token count printed, since the logs here are public. Runs for pull requests from forks get no secret; do not use `pull_request_target`.

A second way needs no stored key: a GitHub Actions OIDC token (audience `wkappbot-qwen`) of a repository listed in the repository variable `APPBOT_QWEN_RUNNER_REPOS`, on `refs/heads/main`, event `push`, `schedule` or `workflow_dispatch` (not `workflow_run`, which can carry fork content). Unset refuses all of them.

Share: 1,000 neurons a day for all runners together, request body up to 16,000 bytes.

## Shared settings and the sealed store

Owner sign-in only; the runner key is refused.

- `GET /settings`, `GET|PUT|DELETE /settings/NAME` with `{"value":"..."}`: named values that are not secret. A name or value that looks like a key, token or password is refused.
- `GET /secrets` (names and dates), `PUT|DELETE /secrets/NAME`: sealed with the Worker secret `SECRET_STORE_KEY` (repository secret `APPBOT_SECRET_STORE_KEY`, 32 characters or more; unset keeps nothing). There is no reader yet. Changing the key leaves old boxes unreadable.
- `GET /settings-log`: the last 500 reads and changes: time, a short mark of the sign-in, action, name.
