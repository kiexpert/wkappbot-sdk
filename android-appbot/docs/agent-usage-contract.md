# Agent usage contract (`wkappbot_cli agent usage` / `Agent.cmd --usage`)

Read-only Codex usage for the phone AppBot. Implementation: `android-appbot/app/src/main/java/kr/kivilab/appbot/AgentUsage.kt`,
`ChatGptUsage.kt`, `ChatGptLocal.kt`, `AgentDispatch.kt`, `McpDispatcher.kt`, `McpBackend.kt`, `McpServer.kt`.
Tests: `android-appbot/app/src/test/java/kr/kivilab/appbot/AgentUsageTest.kt`.

## Request

```
wkappbot_cli  args: ["agent", "usage"]                        -> model codex (default)
wkappbot_cli  args: ["agent", "usage", "--model", "codex"]
wkappbot_cli  args: ["exec", "Agent.cmd", "--usage", "--model", "agy"]
```

`usage` is the verb (first word) or `--usage` a flag; `--model` is optional and defaults to `codex`. The call is not a sector:
it needs no brief, starts no sector, and runs neither the three-skill brief guard nor the reflection lock. The existing
`Agent.cmd` brief guard is unchanged.

## `verified`

An answer is `status: "verified"` only when at least one window carries a server-reported percentage:

- `remainingPct = 100 - used_percent` where `used_percent` is a finite number in `0..100` (outside that range the window is
  dropped, never clamped or derived).
- `source` is one of `chatgpt-wham-usage`, `codex-session-log`, `codex-cli-status`, `codex-balance` (the last two mean a
  `codex_balance.json` snapshot declared `codex-session-log` / `codex-cli-status` or another source respectively).
- Each window keeps `windowMinutes` when the source reported it, and `resetsAt` (Unix seconds) / `resetAt` (ISO-8601 UTC)
  when the source reported a reset time.
- `weekly` is the window of 10080 minutes or more; `fiveHour` is a window near five hours (240..360 minutes). Any other
  length — or a window whose length the source omitted — is **not** called `fiveHour`: it appears in `windows[]` with its own
  `windowMinutes` and `kind: "window"`. `windows[]` lists every reported window in source order with `kind` =
  `weekly | fiveHour | window`.
- `message` is a one-line summary; no token, account id, refresh token or snapshot content ever appears in an answer.

## Sources and order

1. **Live ChatGPT-plan usage** (`chatgpt-wham-usage`): `GET https://chatgpt.com/backend-api/wham/usage` — the request Codex's
   own `/status` makes — with `Authorization: Bearer <access>` and, when the id token carries
   `https://api.openai.com/auth.chatgpt_account_id` as a safe `[A-Za-z0-9_-]` value, `ChatGPT-Account-Id`. Body
   `rate_limit.primary_window / secondary_window` (`used_percent`, `limit_window_seconds`, `reset_at`, `reset_after_seconds`)
   is read first; when the body has no window, the `x-codex-<slot>-used-percent / -window-minutes / -reset-at` headers are
   used instead.
2. **Local snapshot** (`codex_balance.json` in the app's files folder), only when the live answer is not `verified`. It is
   trusted only with a real `remainingPct` in `0..100`, a recorded time (`capturedAt` or `asOf`), and no window that has
   already ended: a window ends at its `resetAt`, or — when the snapshot records none — one window length after `asOf`
   (weekly 7 days, five-hour window 5 hours). Its answer carries `asOf` (recorded time, ISO-8601 UTC) and `liveReason`
   (why the live lookup was not verified).

## `unverified` (fail-honest)

Anything else answers `status: "unverified"` with `weekly`/`fiveHour` = `null`, an empty `windows[]`, a `reason` code and a
message; **no percentage is calculated or shown**. Reasons include:

- `not_signed_in`, `token_refresh_failed`, `network_error`, `usage_endpoint_status_<code>`, `invalid_usage_response`,
  `no_usage_in_response` — live lookup did not yield data (HTTP/JSON errors, 401/403 refused, empty body);
- `limit_unverified` — snapshot `source=sqlite-auto`: it carries USED tokens (`tokM`) only and no limit, so USED tokens are
  never divided by a hard-coded limit (the old "344%" artefact);
- `no_remaining_pct`, `remaining_pct_out_of_range` (`<0` or `>100`), `snapshot_time_unknown` (no recorded time),
  `snapshot_expired` (a window's `resetAt` has passed, or `asOf` + the window length has passed when there is no `resetAt`),
  `invalid_balance_snapshot` (unreadable, keeps the live answer);
- `no_local_usage_source` — a model with no usage source on the phone (`agy`, paired AI names);
- `not_available_in_this_build` — the Google Play build (no ChatGPT-plan sign-in).

## Token renewal: one owner

`ChatGptPlanAuth.renew(network, tokens, stale, force, nowMillis)` is the only place a ChatGPT-plan token is refreshed. It
holds one app-wide lock, re-reads the store, and then decides:

- if `stale` is given and the store already holds a different access token, another caller renewed it — return that token
  and refresh nothing;
- otherwise refresh when the stored token expires within `REFRESH_MARGIN_MILLIS` (60 s) of `nowMillis`, or when `force` is
  true (the 401 retry, which passes the token it used as `stale`: the store is refreshed only while it still holds that
  same token);
- save the renewed token before returning it.

The sector's `renew()`, the sector's 401 retry and `ChatGptUsage.fetch` all call this one function, so a usage read running
beside a sector can never spend the single-use refresh token twice or overwrite a newer sign-in with an older one. A
completed browser sign-in exchanges its code outside the lock and saves through `ChatGptPlanAuth.saveSignIn` under the same
lock, so a renewal that was already in flight cannot overwrite the newer sign-in.
