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

## `agy` section (Antigravity CLI)

Implementation: `AgyUsage.kt`, `AgyLocal.kt`, `AgyDispatch.kt`, `AgyCommand.kt`, `McpServer.kt`.
Tests: `android-appbot/app/src/test/java/kr/kivilab/appbot/AgyUsageTest.kt`.

`agent usage` (default `codex`) keeps every codex field exactly as it was and adds an **`agy`** object beside them (an additive
key: a consumer that ignores unknown keys is unaffected, and the agy read runs in parallel with the codex read). `--model agy`
(or any `agy*` alias) returns that object as the top-level answer (with `model` echoing the requested name). A codex answer never
loses or changes a field because the agy section was added.

### Quota: the CLI's own `usage` subcommand (`source: "agy-cli-usage"`)

Measured on the phone with agy 1.6.4: `antigravity help` lists `usage  Show account quota usage`. The app runs
`/system/bin/linker64 <agy binary> --log-file <files>/agy/work/agy-usage-cli.log usage --json` with the same HOME, work folder and
environment as an agy sector, a 15 s ceiling (the command measured under 1 s on the phone), and deletes the temporary CLI log in a `finally` right after. The log file name carries a per-call random suffix so two reads (or a killed run's leftover) cannot collide or delete each other's file. The global `--log-file` flag
sits before the subcommand so this read does not add a file to the agy log folder.

The JSON answer's `command.data.groups[].buckets[]` is the only source of percentages:

- each group has a `name` (e.g. `Gemini Models`, `Claude and GPT models`) and buckets with `window` (`weekly` / `5h`),
  `remaining_fraction` (0..1) and `reset_time` (ISO-8601 UTC, optional); **`remaining_fraction` is the REMAINING fraction, not
  the used one** (0.8245 means 82.45% left);
- `remainingPct = round2(remaining_fraction * 100)`, `usedPct = round2(100 - remainingPct)` (both field names carry their unit:
  percent remaining / percent used). A fraction that is not a finite number in `0..1` (NaN, Infinity, 1.4, -0.1) is
  **dropped** (never clamped, never derived). A `reset_time` outside 1..2100-01-01 or unparseable drops **that reset time only**
  (`resetsAt`/`resetAt` absent) while the bucket's percentage stays;
- `weekly` → `windowMinutes: 10080`, `5h` → `windowMinutes: 300` (`kind: "weekly" | "fiveHour"`); any other window name is
  `kind: "window"` with no guessed length. Withholding a length is not a percentage;
- `groups[]` keeps one entry per model family: `{name, weekly, fiveHour, windows[]}`. `windows[]` is every bucket flattened,
  each carrying `group` and `kind`. The top-level `weekly` / `fiveHour` are the first bucket of that kind in the first group
  (the Gemini group for the default `agy` models); each window also names its `group` and, when safe, its `bucketId`;
- `message` is a one-line summary per group. The CLI's free-text `response`, raw stdout, log lines and any text outside a
  group/bucket's `name` / `id` are never copied into the answer, so a sign-in URL, one-time code or e-mail can never leak.

`status: "verified"`, `available: true` only when at least one bucket carried a readable fraction. Anything else is
`status: "unverified"`, `available: false`, `weekly`/`fiveHour` = `null`, empty `groups[]`/`windows[]`, a `reason` and a message:

- `not_available_in_this_build` (Google Play build), `agy_not_installed` (no antigravity program);
- `usage_command_timeout`, `usage_command_exit_<code>`, `not_signed_in` (exit != 0 with a not-signed-in message),
  `usage_command_failed`, `invalid_usage_response`, `usage_command_status_<STATUS>` (the JSON's `status` is not `SUCCESS`),
  `no_usage_in_response` (no valid bucket), `usage_read_failed`.

### Local measurements (`measured`) and honest gaps (`unmeasured`)

`AgyDispatch` writes an append-only local event file `<files>/agy/usage-events.jsonl` (best-effort; a write failure never
changes or stops a sector). Writes are serialized by one process-wide lock; a line that is not a valid event is skipped on
read; the file is trimmed to its newest 500 lines when it passes 512,000 bytes, and reads give up past 1,000,000 bytes: `refused{code}` for every refusal (including `agy_busy` from the two-sector cap and the
one-process slot, `needs_login`, `hooks_not_ready`, `install_failed`, `status_failed`, `hooks_not_logged`),
`start{sector}` when a sector starts, and `end{sector, outcome}` (`ok | failed | timeout | stopped | needs_login`) when it
finishes. When the agy output carries a spent-quota / rate-limit phrase (`Individual quota reached`, `RESOURCE_EXHAUSTED`,
`quota ... exceeded`, `usage limit`, `rate limit`, `too many requests`) or an HTTP 429 next to an HTTP/rate-limit word, the
`end` event adds `rateLimited: true` and, only when the text states `Resets in NhMm` (the harness's existing family-quota
wording), `resetAt` (Unix seconds).

`measured` in every agy answer (verified or not) counts only those recorded facts and live state:

- `today` / `total`: `starts`, `ok`, `failed`, `timeout`, `stopped`, `needsLogin`, `busyRefusals`, `rateLimitHits`
  (`today` = the device's local time zone date, `ZoneId.systemDefault()`, at the moment of the call; `total` counts the events
  still in the ledger, so once the 512 KB trim has dropped the oldest lines it is not the all-time count);
- a rate-limit phrase only counts when the sector did **not** finish `ok` — an `ok` answer that merely quotes "rate limit" or
  "usage limit" (a review, for example) is never recorded as a hit and never turns `backoff.active` on;
- `last`: `startAt`, `endAt`, `busyRefusalAt`, `rateLimitAt`, `outcome`; `since`: first recorded event;
- `backoff`: `active` and `until` when the last rate-limit hit reported a reset time (`available: true`), else
  `available: false, status: "unmeasured"` with `reset_time_not_reported_by_agy` / `reset_time_out_of_range`;
- `now`: `runningSectors` (live agy sector count) and `processRunning` (single-process slot held) — both are live in-memory
  counters of AgyDispatch, never derived from ledger `start` lines, so a crash that left a `start` without an `end` cannot pin
  them;
- `agyCliLogs`: the agy CLI's own `cli-*.log` files under `<home>/.gemini/antigravity-cli/log` — `total`, `today`,
  `latestAt`; `available: false, status: "unmeasured", reason: "agy_log_dir_missing"` when there is no such folder.

`unmeasured` always says what is not available and why, never with a guessed number:

- `quota` (`available: false, status: "unmeasured"`) when the quota read was not verified, with the same reason code;
- `backoffUntil` when the backoff reset time is unknown;
- `agyCliLogs` when the log folder is missing or unreadable;
- `historyBeforeLedger` — sector starts/outcomes, `agy_busy` refusals and rate-limit hits were not recorded before the build
  that writes the ledger; those earlier events are not reconstructed;
- `perModelQuota` (`agy_cli_reports_quota_per_model_group_only`) — the CLI reports quota per model group
  (`Gemini Models`, `Claude and GPT models`), never per individual model;
- `tokenUsage` (`agy_usage_command_reports_no_token_count`) — the `usage` command's token counters are not a usage figure
  and are not shown as one.

`agy_busy` and 429 history are measured from the ledger onward; the agy CLI itself exposes no usage percentage outside
`usage --json` and logs no quota values (`quota_manager.go: doRefreshQuota: starting reload` only), so no percentage is read
or inferred from its logs or its OAuth token file.
