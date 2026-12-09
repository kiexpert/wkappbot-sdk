# Current connection architecture — 2026-12-02

**New:** fixed HTTPS Worker + outbound authenticated Android WebSocket. No quick-tunnel hostname or custom DNS is needed for the new path.

- Worker: `https://wkappbot-mcp.kiexpert.workers.dev/mcp`
- Device WebSocket: `wss://wkappbot-mcp.kiexpert.workers.dev/device/connect` (outbound from Android only)
- Cloudflare: SQLite-backed `DeviceConnection` Durable Object with hibernating WebSocket, one active owner phone, up to 16 in-flight MCP/OAuth HTTP requests, bounded 25-second timeouts. No credential-based enrollment endpoint.
- Phone: generates 256-bit device key and Device ID, encrypts the key with Android Keystore, shows its ID and a copy-key button in **Settings > Cloudflare 고정 연결**, then connects only after the owner taps the start button. Auto-reconnect with capped backoff; MCP kill switch stops the bridge.
- **One-time trusted key provisioning** (required to prevent an attacker registering their phone first): owner copies the 64-character key on Android and saves it in GitHub SDK repository Actions Secret **`APPBOT_DEVICE_KEY`**. On the branch `feat/android-chatgpt-oauth`, the Cloudflare workflow deploys the key as Worker Secret `DEVICE_KEY` without printing it. The device must then connect from Settings. This does not need `APPBOT_DEVICE_ORIGIN`, any tunnel URL, or DNS registration.
- Worker denies a wrong device key or spoofed device ID, reports `deviceOnline` on public `GET /health`, and fails closed when offline. Device WebSocket never bypasses the original phone's bearer/OAuth/owner-approval checks.
- Real Worker deployment with DO and 11 Node tests: [Actions run 46895086869](https://github.com/kiexpert/wkappbot-sdk/actions/runs/46895086869). At that run the secret **was absent** and the phone remained disconnected. CI tests use a mock device; no real handset remote MCP pass yet.
- Android debug APK including the new UI/WS client needs build and owner installation. Existing debug/release packages are signed differently, so do not silently switch packages.
- `main` unchanged; PR #691 feature branch only.

---

# Live state — 2026-12-02

**Worker code deployment now succeeds** on the owner's existing `wkappbot-mcp`.
Do not follow the old 403 troubleshooting notes below unless access regresses.

- Successful real deployment + seven Node gateway tests: [Actions run 46892259603](https://github.com/kiexpert/wkappbot-sdk/actions/runs/46892259603).
- Public stable address: `https://wkappbot-mcp.kiexpert.workers.dev/mcp`
- Worker `/health` response after deployment: `{"gateway":true,"configured":false}`.
- `src/index.js` now implements a fixed-origin phone proxy (not merely a health placeholder).
  Allowed endpoints: MCP POST/GET, optional event stream, OAuth discovery, dynamic registration,
  authorization, token exchange. It remaps OAuth issuer/resource metadata and inbound resource
  parameters between the stable Worker and the phone's temporary URL, while preserving the
  device-owned approval code, access-token checks and tool authorization. Browser redirects
  are restricted to supported ChatGPT OAuth callbacks; no arbitrary redirect or upstream URL.
- **Device remains disconnected until `DEVICE_ORIGIN` is configured.** No proof yet of an
  authenticated physical-device MCP call. `/health` proves only Worker deployment.
- To attach the owner's currently running Android quick tunnel, add **GitHub Actions secret**
  `APPBOT_DEVICE_ORIGIN=https://<current-id>.trycloudflare.com` to
  [SDK Actions Secrets](https://github.com/kiexpert/wkappbot-sdk/settings/secrets/actions).
  **Root only, omit `/mcp`**. Re-run `AppBot Cloudflare gateway` on
  `feat/android-chatgpt-oauth` or push a harmless branch commit. CI uses
  `wrangler secret put DEVICE_ORIGIN` without logging the value. Existing Worker secret is
  kept intact if GitHub secret is absent. A new quick tunnel requires this one configuration
  to be updated; the stable public Worker URL itself never changes.
- Unit test: `node --experimental-default-type=module android-appbot/cloudflare-gateway/test/gateway-test.mjs`.
  Tests mock a phone HTTP server and prove token forwarding only to the approved tunnel,
  401 challenge rewrite, OAuth issuer/audience translation, 302 issuer rewrite and fail-closed
  behavior. **Not** a live Android end-to-end pass.
- `main` remains untouched; changes are in PR #691's feature branch.

---

# Historical Cloudflare permission investigation (resolved)

Updated 2026-12-02. Branch: feat/android-chatgpt-oauth, PR #691. Main unchanged.

## Current, verified Cloudflare authorization model (official 2026 documentation)

- [Workers roles and permissions](https://developers.cloudflare.com/workers/authorization/workers/): existing Worker deployment needs **Workers Editor** at Worker/product scope; **creating a new Worker needs Workers Admin at the Workers product scope**. Account/dashboard user privileges are not automatically granted to an independent API token.
- [Account-owned tokens](https://developers.cloudflare.com/fundamentals/api/get-started/account-owned-tokens/): create at **Cloudflare dashboard > select account > Manage Account > Account API tokens**. New account token has `cfat_` prefix. Wrangler accepts `CLOUDFLARE_API_TOKEN` and `CLOUDFLARE_ACCOUNT_ID` for granular Workers roles. Product-level Workers Admin is appropriate only to initially create `wkappbot-mcp`; reduce it to Editor after creation if desired.
- [Token formats](https://developers.cloudflare.com/fundamentals/api/get-started/token-formats/): `cfut_` means new user-owned token; `cfat_` means new account-owned token; old unprefixed credentials remain valid. The literal secret must never be logged.
- [Cloudflare token details API](https://developers.cloudflare.com/api/resources/user/subresources/tokens/methods/get/): permission-policy inspection needs separate `API Tokens Read`; HTTP 403 here does not prove Workers privileges are absent.
- Only after checking token type, actual account ID and Worker-specific write scope should the next agent conclude that tokens need replacement. Owner says dashboard shows all permissions; account user rights and token rights must be independently verified.


## Observed evidence

| Check | Result |
|---|---|
| CFLARE_TOKEN | absent in SDK Actions environment |
| CLOUDFLARE_API_TOKEN | present |
| GET /user/tokens/verify | 200, active |
| GET /accounts | 200, empty array |
| GET /accounts/{account_id}/tokens/verify | 401 |
| GET /accounts/{account_id}/workers/scripts | 200, empty array |
| GET /accounts/{account_id}/workers/subdomain | 403, code 10000 |
| GET /accounts/{account_id}/workers/scripts/wkappbot-mcp | 403 |
| GET /accounts/{account_id}/workers/scripts/wkappbot-mcp/deployments | 403 |
| Wrangler 4 deploy | resource access denied |
| Direct multipart PUT Workers script | 403, resource access denied |
| Current token literal format (run 46882712658) | **cfut_ (user-owned, new format)** |
| Selected account ID format and source | valid 32-hex, GitHub Secret |
| GET /accounts/{account_id} | 403; insufficient to establish whether ID matches intended account |
| GET /accounts/{account_id}/workers/services | 200; not proof of Worker write access |
| GET /user/tokens/{verified_token_id} | 403; token-policy read not authorized |

Evidence: [token classification diagnostics](https://github.com/kiexpert/wkappbot-sdk/actions/runs/46882712658), [dual-token diagnostics](https://github.com/kiexpert/wkappbot-sdk/actions/runs/46879505812), [account-token diagnostics](https://github.com/kiexpert/wkappbot-sdk/actions/runs/46881870566). Earlier attempts: 46876999614, 46877513970, 46878204759, 46878393404.

## Lessons and limits

- Token validity is not proof of authorization for a specific resource. Empty account or Worker listings do not independently prove account mismatch or missing permissions.
- User-owned and account-owned tokens use distinct verification endpoints. A 401 on one endpoint does not conclusively classify a token.
- The owner reports all available permissions are enabled and the old Workers Scripts permission label is absent. That is expected in the 2026 granular Workers role UI; Workers Editor and Workers Admin are confirmed in current Cloudflare docs. Account user permissions do not automatically grant API-token permissions.
- Switching secret precedence did not help: CFLARE_TOKEN was absent. Never read, print, commit, or transfer token values through logs.
- jq -e returns failure for boolean false; use jq -r when false is a legitimate diagnostic result.
- Direct API upload did not bypass the denial. Repeating the same credentials and request is not a new experiment.
- The exact root cause (token scope, role, account ID, or other policy) remains unproven. No successful deployment yet.

## Next agent

1. Read current official [Workers authorization](https://developers.cloudflare.com/workers/authorization/), [API token documentation](https://developers.cloudflare.com/fundamentals/api/get-started/create-token/) and [Wrangler documentation](https://developers.cloudflare.com/workers/wrangler/).
2. Current SDK token is definitely `cfut_` user-owned, not `cfat_` account-owned. Determine whether it actually has permission to create a new Worker; selected account ID must be confirmed with Cloudflare dashboard or an authenticated API that has adequate read access. Never infer mismatch from a 403 or an empty list. Log only sanitized status, counts and booleans.
3. To deploy a **new** `wkappbot-mcp`, the documented granular route is an **account-owned API token** with Workers product-level **Admin** and the target account ID. The user must create/approve that Cloudflare credential and update `CLOUDFLARE_API_TOKEN` in SDK Actions Secrets; do not request that they paste the credential in chat or print it in Actions logs. Existing Workers only need Editor. Do not modify existing production Workers.
4. Retry only when a new hypothesis or credential configuration is tested. Verify actual Actions logs, not just commit status.
5. Verify public HTTPS health and authenticated MCP separately. Current gateway is a provisioning skeleton returning 503 for MCP; health alone is not completion. Never forward credentials to an untrusted or changing origin.
6. Do not merge main, weaken authentication, or claim public ChatGPT plugin registration without evidence.

Expected development endpoint (not verified): https://wkappbot-mcp.kiexpert.workers.dev/mcp


2026-12-05: Owner relay v1/v2 returned HTTP 401 for all three available vault-readable PAT aliases. Re-run existing deployment and credential provisioning to synchronize AUTH_GITHUB_TOKEN; preserve the durable encryption key and existing OAuth grants.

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
