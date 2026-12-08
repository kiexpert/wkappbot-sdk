# AppBot connection terms

One vocabulary for the app, the gateway, docs and logs. **The OAuth 2.1 (RFC 6749) / MCP standard word wins.** The Android app shows it in Korean with the English term in brackets; only the Korean text is on screen today (no English `strings.xml`).

| Concept | Standard word (and app label) | Code identifier (kept stable) | Label changed in the app |
|---|---|---|---|
| This phone's identity at the gateway | device ID (기기 ID (device ID)) | `device_id`, `X-AppBot-Device-Id`, tag `device_bridge_id` | yes: was 기기 ID |
| Secret that opens the phone's gateway link | device key (기기 연결키) | `DEVICE_KEY`, secret `APPBOT_DEVICE_KEY` | no |
| One-time code the owner generates on the phone to approve a connection | pairing code (페어링 코드 (pairing code)) | `chatGptPairingCode`, tag `chatgpt_pairing_code`, form field `owner_code` (legacy wire name) | yes: was 승인 코드 / 일회용 코드 |
| App registered with the phone's OAuth server | client ID | `client_id` (`appbot_<32 hex>`) | not shown |
| Short-lived credential an AI sends on each request | access token (접근 토큰 (access token)), sent as `Authorization: Bearer` | `access_token`, `home_token_*` | yes: was 베어러 토큰 / 토큰 |
| Long-lived credential to get a new access token | refresh token | `refresh_token` | not shown |
| AI/app connected to the phone | connected clients (연결된 AI (connected clients)) | `settings_sessions_title`, `ClientSessions` | yes: was 연결된 AI |
| Endpoint an AI is pointed at | MCP server URL (`/mcp`) | `home_endpoint_title` | no |
| Public link from outside to the phone | tunnel (원격 연결 (Cloudflare 터널)) | `tunnel_*` | no |
| Owner's own Cloudflare tunnel credential | tunnel token (Cloudflare term, not an OAuth token) | `settings_named_tunnel_token_label` | no |
| Gateway in front of the phone | gateway | Worker `wkappbot-mcp` | no |

## Retired words

| Retired | Use instead |
|---|---|
| machine id | device ID |
| owner_code, one-time token, 승인 코드 | pairing code |
| bearer token (as a label) | access token |

Do not rename wire identifiers (headers, secret names, URL paths) without a migration.
