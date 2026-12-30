# Opt-in AI app a11y session capture (`wk_a11y_session/v1`)

An allowlisted AI app's screen updates can be captured automatically by the accessibility service
into a bounded, local-only JSONL file. It is **OFF by default** and does nothing until the owner
switches it on and registers the app package. No network, no upload, no audio, no screenshots.

- Core (pure Kotlin/JVM, Android imports 0, also compiled by `jvmhost`):
  `android-appbot/app/src/main/java/kr/kivilab/appbot/AiAppSessionCaptureCore.kt`
- Android binding (prefs, bounded tree walk, debounce timer, MCP tool):
  `android-appbot/app/src/main/java/kr/kivilab/appbot/AiAppSessionCaptureHost.kt`
- Tests (plain JVM): `android-appbot/app/src/test/java/kr/kivilab/appbot/AiAppSessionCaptureTest.kt`

## 3-step setup for a beginner AI app (any chat app the owner names)

1. Open the chat app once, then ask AppBot for `a11y_windows` (or `app_list`) and note its
   `packageName` (for example `com.pickle.client`, `com.openai.chatgpt`, `com.anthropic.claude`).
   Nothing is allowed until you add it — system, settings, store, Play services and AppBot's own
   package are refused.
2. Call the tool `ai_app_session_capture` with `{"action":"allowlist_add","package":"<pkg>"}`,
   then `{"action":"set_enabled","enabled":true}`. Default mode is `metadata_only` (hash and counts
   only); send `{"action":"set_mode","mode":"summary"}` first only if the owner wants bounded text.
3. Check `{"action":"status"}`: `records`, `seq`, `file_bytes`, `rotated_files` and the
   `skipped_*` counters. The file is `files/a11y_sessions/a11y_session.jsonl` inside AppBot's
   private app storage. Turn it off with `{"action":"set_enabled","enabled":false}`; remove an app
   with `allowlist_remove` / `allowlist_clear`.

## How a snapshot is produced

1. `AppBotA11yService.onAccessibilityEvent` calls the host on every event. When OFF, that is one
   pref read and a return. Only `TYPE_WINDOW_STATE_CHANGED` and `TYPE_WINDOW_CONTENT_CHANGED` from
   an allowlisted package arm the trailing debounce (`debounce_ms`, default 400).
2. While events keep arriving (streaming answer chunks), the timer is re-armed and the tree is not
   read. When the window has been quiet for the whole debounce window, the host walks the tree
   once inside its budget (1500 nodes, depth 24; stopping early sets `truncated`).
3. The core re-checks the allowlist, runs the privacy guards, normalizes the text, hashes it and
   appends one line only when the hash differs from the previous snapshot of that package.

## JSONL line (one JSON object per line)

| field | meaning |
| --- | --- |
| `schema` | `wk_a11y_session/v1` |
| `ts_ms` | capture time, epoch milliseconds |
| `pkg` | allowlisted package name |
| `event_type` | `window_state_changed` or `window_content_changed` |
| `seq` | monotonic record number (continues from the last line on disk after a restart) |
| `text_sha256` | SHA-256 of the normalized full text (whitespace collapsed, blanks/punctuation dropped, duplicates removed, capped at 32 KiB) |
| `node_count` | nodes visited by the bounded walk |
| `truncated` | true when the walk budget or the summary cap cut the text |
| `summary_text` | **summary mode only**: bounded text of non-input nodes (default 512 chars) |

## Privacy guards (all run before hashing or writing)

- Opt-in OFF by default, empty allowlist by default; hard-denied list for settings/system/Play
  Store/Play services/AppBot.
- `isSecureWindow` (FLAG_SECURE input), any `isPassword` node, sensitive view ids (password, otp,
  card number, cvv, ssn, ...) or short labels (<= 48 chars) of OTP / payment / auth screens: the
  whole snapshot is skipped, only `skipped_secure*` counters move, 0 bytes are written.
- Editable field values (drafts, input boxes) are never read into the text.
- `metadata_only` is the default mode and writes no screen text at all.
- No raw audio, no screenshot pixels, no network transfer, no GitHub upload.

## Limits

- `max_file_bytes` (default 262144) and `max_rotated_files` (default 3): the current file rotates
  to `a11y_session.jsonl.1..N` before it would exceed the cap; an oversized single line is refused
  (`write_failures`).
- `status` never carries screen text or hashes (`contentIncluded:false`, `localOnly:true`).
- Android's accessibility API does not expose another window's FLAG_SECURE flag
  (issuetracker 240792402), so the phone adapter passes `isSecureWindow=false`; the core gate is
  honoured whenever a host knows the surface is secure, and on the phone the password flag,
  sensitive id/label heuristics, editable-value suppression and the allowlist carry the guard.
- Real-device verification of the `com.pickle.client` tree and a `wkhippo` JSONL reader are
  follow-up work.
