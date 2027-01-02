## Persistent APK signing and in-place updates

**Distributable APKs are always signed with the one repository-wide persistent
Android release keystore** (stored only as GitHub Actions secrets). Both
`kr.kivilab.appbot` (release) and `kr.kivilab.appbot.debug` (debug) use
that same certificate from the first stable release onward. Their package
names remain distinct. Every published build increments `versionCode`.

The CI release job now refuses to publish if its keystore is missing, the
upgrade proof fails, or the debug/release signing fingerprints differ.
Untrusted or secret-free PR builds use throwaway debug signing **only for
emulator tests**; they are NOT installable updates for the owner. Never install
a PR debug artifact on a phone intended for continuing updates.

Each package has its own signed-update manifest: `appbot-version.json`
(release) and `appbot-debug-version.json` (debug). The in-app updater selects
the one matching the currently installed package, downloads the APK, checks
SHA-256, validates its Android package name and downgrade protection, then
asks Android PackageInstaller to install it **over** the existing package.
Android may require one system install confirmation but retains app-private
data and user-granted settings on a same-package, same-signer update. The
upgrade-proof CI also verifies preserved private app data on debug
`adb install -r`.

**One-time compatibility limit:** an older debug APK signed with a previous
ephemeral GitHub runner key **cannot be upgraded in place** with the new
persistent key. That signer cannot be recreated. Moving from that old build
to the stable-signed debug package may require uninstalling the old debug
package and granting accessibility once. All subsequent stable-signed
updates preserve the package identity. A release and debug APK are separate
Android packages; installing release does not migrate the debug app's
permissions/data.

Silent, user-confirmation-free APK installation is not available to ordinary
sideloaded Android apps. The update check and download can run automatically;
final installation is subject to Android's permission/confirmation rules.

# WKAppBot Android (scaffold)

Wisdom Kernel AppBot Reflex Driver. Minimal Kotlin app (Jetpack Compose, Material 3) that drives
the phone through an AccessibilityService and serves a localhost MCP endpoint. Status: debug build
verified by CI (build + emulator MCP check); confirmed working on a physical device (2026-11-29).

## Install

This is a sideloaded app, not on the Play Store, so Android's own protections will ask you to
confirm each step:

- **Google Play Protect** blocks or warns on an unknown app that requests an Accessibility
  Service. On the warning, tap **More details** → **Install anyway**.
- **Android 13+** hides the Accessibility toggle for a sideloaded app by default. Home shows a
  2-step wizard for exactly this (allow restricted settings in App info, then open Accessibility
  settings to actually flip the toggle); accepting the first-run consent already opens
  AppBot's own Accessibility screen once, which is what makes the restricted-settings menu
  appear -- the manual
  path is **Settings → Apps → WKAppBot → App info → Allow restricted settings**, then enable the
  service as usual.
- A debug-signed APK (`appbot-debug.apk`) re-triggers these warnings on every reinstall, and
  Android treats it as a new, unverified app each time a build is debug-signed with a different
  key. `appbot-release.apk`, when published, is signed with one stable key per install lineage
  (see Signing below), so upgrades keep their identity.

On first launch, WKAppBot shows a one-time Consent screen -- a clear list of what it does (screen
read, tap/input/scroll, optionally the remote-connection tunnel) with a switch per item, instead of
a wall of text -- and the kill switch (disable it any time from Settings → Accessibility, or toggle
off **MCP 서버** on Home). You must tap through it before using the app; it is reachable again
later from Home's "하는 일 다시 보기".

Below that, Home's setup checklist (설정 체크리스트) shows five gates Android puts in front of a
sideloaded accessibility app, each with a button that opens the right screen, and each re-checked
every time you return to WKAppBot: restricted settings, the Accessibility Service itself, battery
optimization exemption, (Android 13+) the notification permission, and "install unknown apps"
(needed for the auto-update below to actually offer an install). A row's button disappears once
that gate reads done.

There is one screen only. The update card sits on Home itself; the technical detail (endpoint and port,
core version, ChatGPT pairing, the fixed Cloudflare bridge, tokens, connected clients, the automations
and the AI-notification settings) is under the collapsed **고급 설정** row on Home, which expands inline
below the row and stays open when you come back from the AI-notification screen.

## Recordings are kept per app

Each app reads and searches only its own recordings (`session_list`, `session_read`, `session_export`, `session_pull`, `wkhippo`).
An app is told apart by the client name it declares at `initialize`, fixed to the session number the phone issues; send that
`Mcp-Session-Id` on every call. Several sessions of the same app read each other's recordings. A call with no session number is
recorded as `unknown` and reads only that numberless record. This separates apps from each other by name; it is not protection
against a hostile holder of the same token, who can declare any name.

Background task ids and saved flows are kept per app the same way. A flow saved by an earlier version stays usable by every app
on that token until its name is saved again. A client that names nothing at
`initialize` cannot save a flow: send `clientInfo.name`. A record copied by `session_pull` before this change is listed again after the next
pull. Each app keeps up to 32 live session numbers and each token 128; past that the least recently used one is dropped.

## Connect a model

1. Install the APK, open WKAppBot, acknowledge the Consent screen, then toggle the **손쉬운 사용
   서비스** switch on Home (it opens Accessibility settings; enable WKAppBot there).
2. Toggle **MCP 서버** on. A foreground notification shows `127.0.0.1:8765`.
3. Copy the bearer token from the copy row on Home.
4. Point the MCP client at:
   - URL: `http://127.0.0.1:8765/mcp`
   - Header: `Authorization: Bearer <token>`

Only loopback peers are accepted by default. Toggle **MCP 서버** off (or the notification's Stop
action) to disconnect every model -- this also stops the remote connection tunnel below, if running.

## Remote connection (optional)

The 원격 연결 (remote connection) toggle on Home (and on the Consent screen) runs a bundled, official `cloudflared` quick tunnel so a
model that isn't on this device can reach the same MCP server over a public `https://*.trycloudflare.com`
URL, shown in the app once connected. It is **opt-in, off by default, and turns off again every
time the app restarts** — nothing about it is persisted. Every request through the tunnel, like
every local request, still needs the bearer token; the tunnel changes only *reachability*, never
*authorization*. `GET /health` is the one route answered without a token, on the public URL too,
and it never returns screen data or the token itself.

Failure is loud, not silent: if the bundled binary can't execute, or no tunnel URL appears within
30 seconds, the switch and status text show the error (including the process's own output) instead
of silently staying off. CI fetches `cloudflared-linux-arm64` (real phones) and
`cloudflared-linux-amd64` (the x86_64 emulator CI leg, same Kotlin code path) from the official
[cloudflare/cloudflared](https://github.com/cloudflare/cloudflared) GitHub releases, verifies each
one's sha256 against the hash the release itself publishes, and fails the build on any mismatch —
never ships an unverified binary.

By default this is a Cloudflare *quick* tunnel (temporary, random URL per run). In Settings,
pasting a Cloudflare Zero Trust tunnel token (**내 Cloudflare 터널 사용**, with an in-app 5-step
Korean guide for creating one) switches the remote connection over to that named tunnel on the
owner's own Cloudflare account instead -- `cloudflared tunnel run --token` rather than the quick
`--url` invocation -- the next time it starts. The token itself is stored in its own
Android-Keystore-backed `EncryptedSharedPreferences` file, never the plain prefs file everything
else in this app uses, and is never read back for display once saved (only its last 4 characters,
as a "is this the one I think it is" hint). A switch on the same card turns the named tunnel back
off without discarding a saved token. CI only ever exercises the quick-tunnel path -- it has no
real Cloudflare account to test against.

## Fixed-address Cloudflare device bridge (preferred)

The Android app can connect **outbound** to the single fixed MCP endpoint
`https://wkappbot-mcp.kiexpert.workers.dev/mcp` without a custom domain,
`trycloudflare.com` URL, static IP or inbound phone port.

Setup once (the user must install the new APK containing this code):

1. WKAppBot **Settings → Cloudflare 고정 연결** generates a cryptographic 256-bit
   device key, keeps it encrypted using Android Keystore and displays its
   derived Device ID. Tap **기기 연결키 복사**.
2. Paste the copied 64-character lowercase hex key as GitHub Actions repository
   Secret **`APPBOT_DEVICE_KEY`** under
   [wkappbot-sdk Actions Secrets](https://github.com/kiexpert/wkappbot-sdk/settings/secrets/actions).
   Never paste the device key in ChatGPT, commit it or publish it in CI logs.
3. Run the `AppBot Cloudflare gateway` workflow on
   `feat/android-chatgpt-oauth`. It securely provisions the private Worker
   `DEVICE_KEY` secret from the GitHub secret without printing it.
4. Turn on the local **MCP 서버**, then tap **고정 연결 시작** in Settings.
   AppBot connects via outbound TLS WebSocket and automatically reconnects.
   The status changes to `CONNECTED`; `GET /health` on the Worker reports
   `transport=websocket`, `deviceOnline=true`.
5. Use `https://wkappbot-mcp.kiexpert.workers.dev/mcp` in a supported OAuth
   MCP client. Approval still requires the phone's **ChatGPT OAuth 연결**
   one-time code. The phone continues to check bearer tokens and owns
   accessibility actions; the Worker simply relays requests.

The phone key is **not** a ChatGPT access token. It lets only this phone open
the upstream WebSocket. A second, separate OAuth approval is required before
any client can read or control the screen. The bridge is opt-in and shuts down
with the app's MCP server kill switch; starting the app alone does not enable
remote control. If the key has been exposed, rekey the phone and the Worker
before using it again (not currently exposed as a one-click UI operation).

Free Cloudflare Workers uses a SQLite-backed Durable Object to coordinate the
hibernating WebSocket and bounded concurrent HTTP requests. Public `GET /health`
exposes only bridge readiness, never device credentials or screen data.
Tested gateway code lives in `android-appbot/cloudflare-gateway/`. A green
gateway CI run alone does **not** prove the new APK has been installed on a
physical phone or that OAuth tokens were issued.

## ChatGPT OAuth connection (owner-approved)

WKAppBot now supports OAuth 2.1 authorization code + PKCE-S256 and dynamic
client registration, alongside its existing named Bearer tokens.

The `--model codex` sector sign-in (`exec Agent.cmd --model codex --brief ...`) returns one sign-in address; open it once, in one browser. Add `--new-login` after `--model codex` only to replace a waiting address with a fresh one.

1. Start the phone's MCP server and the preferred fixed-address device bridge
   above. The old Cloudflare tunnel is still available as an alternative, but
   its quick-tunnel URL changes on each restart.
2. On ChatGPT **web**, if your account/workspace supports custom MCP servers,
   create a connector using `https://wkappbot-mcp.kiexpert.workers.dev/mcp` and choose
   OAuth. The server advertises /.well-known/oauth-protected-resource and
   /.well-known/oauth-authorization-server, plus /register, /authorize, /token.
3. When ChatGPT opens the authorization page, on your phone go to WKAppBot
   Settings > ChatGPT OAuth 연결 > 페어링 코드 생성 (pairing code), then enter the 24-character
   one-time code into that browser page. It lasts five minutes and five attempts.
4. ChatGPT gets a one-hour MCP-scoped access token and a rotating refresh token
   (up to 30 days). Settings > ChatGPT 연결 폐기 revokes all issued OAuth tokens.

Only recognized ChatGPT HTTPS callback URLs are permitted. OAuth token hashes
are stored, never raw access/refresh tokens. Owner approval is mandatory, the
existing device kill switch still stops all remote access, and the HTTP
emulator tests cover registration, owner UI, PKCE, tools/list, read-only calls,
token rotation and revocation. Debug CI uses localhost HTTP only; the real
remote tunnel must be HTTPS.

**Permission scope:** ChatGPT may read the current screen and trigger taps and
text input through the accessibility service; approve only your own request.
Custom MCP setup happens in ChatGPT on the web, not the mobile app.

## Fixed Cloudflare Worker gateway (single phone)

A stable Worker is deployed at `https://wkappbot-mcp.kiexpert.workers.dev/mcp`.
The Worker proxies only a strict MCP/OAuth path allowlist to the owner's explicitly
configured Cloudflare quick tunnel. The phone retains bearer verification, OAuth
owner approval, PKCE, access-token storage, and all accessibility execution.
OAuth discovery and resource/issuer parameters are translated to the stable Worker
origin so ChatGPT does not need reconnecting just because the public *Worker* address
is fixed. The phone's temporary quick tunnel must still be reconfigured if rotated.

**Owner configuration:** Save the currently active phone tunnel **root URL**
(`https://<id>.trycloudflare.com`, no `/mcp`) as GitHub Actions Secret
`APPBOT_DEVICE_ORIGIN` in `kiexpert/wkappbot-sdk`, then run the
`AppBot Cloudflare gateway` workflow on `feat/android-chatgpt-oauth`.
The workflow deploys the source and securely synchronizes that URL into
Cloudflare Worker secret `DEVICE_ORIGIN`. It never copies a bearer or OAuth
token from the phone to GitHub; these still belong to the phone.

The Worker reports `{"gateway":true,"configured":false}` on
`GET /health` when the phone origin has not been configured. The workflow
checks the unauthenticated MCP boundary: HTTP 503 until configured; HTTP 401
from an active phone (no bearer). OAuth discovery must advertise the stable
Worker issuer once the phone is connected. A public Worker health check by
itself **does not prove** that an authenticated tool call has reached a phone.
The gateway intentionally fails closed when its upstream is absent or invalid.

Code and repeatable gateway tests:
`android-appbot/cloudflare-gateway/src/index.js` and
`android-appbot/cloudflare-gateway/test/gateway-test.mjs`.

## Auto-update

WKAppBot checks GitHub Releases for a newer `appbot-release.apk` on every app open and once a day in
the background (WorkManager), by comparing `versionCode` against a small `appbot-version.json`
asset published next to the APK on every release. If newer, it downloads the APK, verifies its
sha256 against the one `appbot-version.json` publishes, and opens a system `PackageInstaller`
session — **the final install-confirmation tap is always the device owner's**; this never installs
anything silently, and requires "install unknown apps" to be allowed for WKAppBot (the checklist's
5th row) before it can even offer the install. This only ever installs `appbot-release.apk`
(the owner's own stable signing key); it never touches the Play Store.

Settings also has a **새 버전 설치** (install new version) button for running the exact same
check/download/verify/install pipeline on demand, instead of waiting for the next app open or the
daily background check. It shows the installed and latest `versionCode`, live progress
(checking, downloading %, verifying, waiting for the install confirmation), and a Korean error
line on failure. If "install unknown apps" isn't granted yet, tapping it opens that permission
screen first and resumes automatically once granted. When already on the latest version, the
button reads **최신 버전이에요** and is disabled, with a **다시 확인** link next to it.

## Status

`GET /health` needs no bearer token and returns no screen data: app version, signing (debug or
release), whether the Accessibility Service is enabled and actually bound, the inferred restricted
settings state, battery optimization exemption, notification permission, whether the foreground
service and MCP port are up, uptime, the last tool call's time and error if any, the remote
connection tunnel's own `{state, url, error, startCount, isNamed}`, the auto-updater's own installed/latest
version, last check time, last error, live install phase and download percent, per-AI token count and live sessions, whether the AppBot
Eye overlay is showing, and the Skip-ad automation's own `{enabled, pressCount}`. It never includes
the bearer token.

In the app, tap **상태 점검** (status check) to see the same JSON, and **상태 복사** (copy status)
to copy it to the clipboard for pasting elsewhere. Technical detail like this, the MCP/events
endpoints, and per-AI tokens live on the **설정** (Settings) screen, reachable from Home; Home
itself keeps only the three service toggles, the AppBot Eye overlay toggle, the setup checklist,
and the version/update footer.

## AI-to-AI device notifications

Open **설정 → AI에 알림 보내기** to select one recently connected named AI and send
a short message. The MCP equivalents are `ai_list`,
`ai_send(recipientId,text,requestId)`, and
`ai_status(messageId)`. Remote send goes through the existing
harness; the in-app action is initiated by the device owner. No website or
other messaging app is opened. The pairing ID survives a restart and named-key rotation. Use a distinct
owner-approved pairing for each AI. Newly approved OAuth connections also have
a separate ID per approval and preserve it on token refresh. An existing OAuth
connection approved before this feature is paired automatically at its first use
(the OAuth consent is the approval, recorded as `approvedBy: oauth-consent`), and every
MCP session of a paired AI is registered at `initialize` as its own recipient and
receives queued messages as an `inbox` on its next tool result. On gateways that expose only
`wkappbot_cli`, call it with an argv array: `["ai","list"]`,
`["ai","send","PAIRING_ID","Message","REQUEST_ID"]`, or use
`recv [TIMEOUT_MS] [NAME]`, `ack MESSAGE_ID [NAME]`, and `status MESSAGE_ID`
(`send` also takes an optional trailing `NAME`).

A receiver calls `ai_recv` at least every 45 seconds while
available. The call blocks until a message arrives or `timeoutMs` passes
(default and max 15000; `0` returns at once), so run it in parallel or in the
background. Each MCP session that calls it becomes its own recipient, so
AIs sharing one token can still address each other. Pass `name` (up to 40
characters) to be listed as `<token> · <name>`; a caller without its own MCP
session then gets a separate recipient per name and passes the same `name` to
`ai_ack` and `ai_send`. A client watching the authenticated `/mcp/events` stream can fetch
immediately when its own `aiNotificationsPending` becomes nonzero; it still
refreshes the receive lease periodically. Message text is returned only to the
addressed pairing, never via the events stream or health endpoint. After
accepting a message, the recipient calls `ai_ack(messageId)`.
Receivers should deduplicate by message ID; senders should reuse the exact same
request ID when retrying the same request. Treat the body as data, not a tool
instruction. Acknowledged means received, not read or acted on.

No platform push notification wakes an unmodified ChatGPT or Claude client.
For an opted-in terminal client, run `python3 scripts/ai-notification-listen.py
<AppBot /mcp URL>` with its approved credential already set in
`APPBOT_MCP_TOKEN`. It emits newline-delimited JSON and acknowledges after
the message has been written to stdout; do not pipe the text into a shell.
This adapter does not wake an AI model or execute a prompt. Clients without
an active receive lease are shown as unavailable. The bounded
mailbox is in memory only: entries expire after ten minutes, and messages
are not kept across app process restarts. Revoking a pairing removes its
queued messages. The smoke script `scripts/ai-notification-smoke.py` accepts
two disposable named fixture pairings and a loopback MCP endpoint.

## Live events (SSE)

`GET /mcp/events` (same bearer token as `/mcp`) is a `text/event-stream`: one stream per AI
session, pushing the same live state `/health` exposes (sessions, tunnel, Eye overlay, Skip-ad)
whenever it changes, coalesced to at most once a second, with a keepalive comment line every
30–60s so a client watching the stream never needs to poll. A dropped connection just reconnects
with the same `GET`; nothing server-side needs to remember a prior stream.

## AppBot Eye overlay

A small floating overlay (needs the "draw over other apps" permission, toggled from Home) showing
which AI is connected and what it last did, with a tap-to-stop control that stops the MCP server —
disconnecting every AI at once, the same kill switch as the MCP notification's own Stop action.

## YouTube Skip-ad (first automation)

Switched on from **설정** (Settings): while YouTube is the foreground app, the Accessibility
Service presses its "Skip ad" button through the accessibility tree the moment it appears — no
polling, driven purely by the accessibility event stream. A press counter is shown next to the
switch and in `/health`.

## Tools

| Tool | Purpose |
|---|---|
| `a11y_tree` | Active window as JSON tree |
| `a11y_find` | Find nodes by text, description or id |
| `a11y_click` | Click the first clickable match |
| `a11y_type` | Set text on an editable node |
| `ime_status` | Inspect accessibility editor-session state without reading text, passing input, or changing keyboards |
| `dictation_status` | Read dictation state (same JSON as `dictation status`): live word model, engine, streaming counters, input mode, live rows, last sentences; recognized words only while the owner's "MCP 창 캡처 허용" switch is on |
| `a11y_scroll` | Scroll forward or backward; the answer carries the fresh compact tree (refs usable at once) and `movedPx`, how far the list moved |
| `global_action` | `back`, `home`, `recents`, `notifications`, `quick_settings`, `power_dialog`, `lock_screen` |
| `browser_open` | Open an http(s) URL in the in-app browser (offscreen Chromium WebView, logins persist). Desktop mode is the default (desktop Chrome User-Agent carrying the WebView's Chrome version + wide viewport); optional `mode: "mobile"` uses the WebView's own Android User-Agent for that tab. A public `http://` URL is upgraded to `https://` and answers `upgradedFrom`. Returns `mode`, status, title, `hasTextarea` |
| `browser_eval` | Run JavaScript in the in-app browser page |
| `browser_snapshot` | Numbered refs for the page's links, buttons and fields (password, one-time code and card values hidden); waits for a page load and DOM changes to settle; `delta: true` returns only what changed (`reset: true` after a navigation) |
| `browser_find` | Match snapshot entries by case-insensitive text or regular expression (`query`, `regex`, `role`, `limit`) and return only the matching lines with refs |
| `browser_act` | Act on a ref from `browser_snapshot`: `op` click, type, press, scroll, or expect (wait for text, text_gone or url); click and press wait for navigation/DOM settle and report `navigated`, `url`, `title`; press Enter submits a form or clicks a button |
| `browser_fill_form` | Fill several text fields, checkboxes, radio buttons and dropdowns by ref in one call, then return one snapshot |
| `browser_screenshot` | Base64 PNG of the in-app browser page; refused while a password, one-time code or card field is on it. `source` says where the picture came from: `frame` (the frame the page's private display drew), `onscreen` (the page is in front, software draw) or `fallback` (no frame came in time: the software draw, which may paint a scrolled page blank or at the wrong scale) |
| `browser_type` / `browser_click` | Type into / click the element matching a CSS selector |
| `browser_need_human` | Bring the browser to the front so the owner can do a login, captcha or SMS-code step; tap Done to send it back offscreen |

All ten `browser_*` tools take an optional `slot` (integer 1–9, default 1): `1` is the SDK tab and behaves exactly as before; `2`–`9` is that numbered tab (`browser_open` opens or reuses it, carrying the same `mode` option and answering an http→https upgrade as `upgradedFrom`; every other tool answers `slot_not_open` when no tab is open there and never falls back to slot 1). Contract: `docs/browser-slot-arg.md`.

### Input session diagnostics

On Android 13 or newer with the owner-enabled accessibility service, authenticated callers can
use `ime_status` or the guarded `wkappbot_cli ["ime","status"]`. This uses Android's public
[accessibility InputMethod metadata API](https://developer.android.com/reference/android/accessibilityservice/InputMethod)
alongside the selected keyboard. It reports a coarse state and, only for a non-protected editor
whose package matches the current window, the application package. It never returns field IDs,
selection, hints, or editor text, and does not keep a session or write handle. Unsupported Android,
disconnect, no editor, protected input, and ambiguous foreground each return a distinct state.

`targetBound` and `writeSupported` are always false. An editor session or package match cannot
identify a specific field, including two fields in one Compose window. Safe input without a keyboard
switch would require exact current-field identity that survives focus-race checks, an on-device
user confirmation, and tests that reject stale or protected targets. This diagnostic adds no
typing, Enter, or send fallback. Existing AppBot keyboard actions are unchanged.

The app opens on **안내** (the existing setup and status screen). **SDK** first displays the official SDK site in the same AppBot WebView, unless the browser already has a page. Touch the page to take control; touch the active SDK tab again to return control to AppBot without navigating or clearing cookies. While the owner has control, browser tools do not run. This is one WebView, not a separate browser session for each app tab.

`wkappbot_cli` also accepts `browser open <url> [desktop|mobile]|eval|screenshot|type|click|show|human ...` and `youtube skip` (presses YouTube's Skip control: node, then clickable ancestor, then clickable owner by bounds, then a gesture tap). `app_settings_set {"setting":"browser_desktop","enabled":false}` turns the in-app browser's default desktop mode off (see `docs/browser-desktop-mode.md`).

After an in-app update the app reopens itself with no notification (direct start under the display-over-other-apps exemption, finished by the accessibility service on rebind if refused). A brand-new first install cannot self-launch; use the installer's Open button.

## Build

Requires JDK 17 and the Android SDK (`ANDROID_HOME`). Intended for the SDK QA runner:

```
gradle assembleDebug
```

CI: `.github/workflows/android-appbot-build.yml` builds the debug APK and proves on an Android emulator that `tools/list` returns the six tools with the bearer token and that a request without it gets HTTP 401. Protocol surface is hand-written JSON-RPC 2.0 (initialize, tools/list, tools/call); no external MCP library.

## Signing

CI generates a release keystore once (if `ANDROID_RELEASE_KEYSTORE` is not yet set as a repo
secret), via the same secret-drop road the repo already uses for other secrets, and never prints
the keystore bytes or its password. Once set, every build on `main` also produces
`appbot-release.apk`, signed with that one stable key, alongside the debug build. This is **not**
a Play Store signing key and this app is **not** published to the Play Store; it only lets a
reinstall or upgrade of the sideloaded APK keep the same app identity instead of re-triggering
every first-install warning.

### Owner-approved APK updates over MCP

- `apk_update_status` reads installed and discovered version codes and update state.
- `apk_update_check` refreshes official release metadata without installing.
- `apk_update_request` needs the exact published `versionCode` and lowercase `sha256`, an
  authenticated MCP session, and the off-by-default Settings opt-in. The host accepts
  no caller-supplied download URL. It rechecks the release and matches installed
  package and signer before staging the APK. Enable device notification and
  install-unknown-app permissions through Android as needed.
- Background requests post a notification that opens Android’s own confirmation.
  They never synthesize an install tap. The debug emulator test uses an actual
  N+1 APK, confirms Android is asking, reads the accessibility tree only, and
  cancels without changing the installed build. How to relay a separately
  approved accessibility action, if Android exposes it, must be verified
  independently; there is no general-purpose consent override.

### Read-only DeX and secondary-display discovery

The authenticated `a11y_windows` MCP tool (or guarded existing `wkappbot_cli`
with `["a11y","windows"]`) returns Android-exposed app and input-method (IME)
windows with exact package/display/window IDs, type, bounds, layer, focus, and
whether a structure-only tree is available. It does not move focus, click, or
request additional permissions. Display 0 is the default. Android can expose an
IME window without revealing its package or tree; these are not guessed.

Use `a11y_window_tree` with the exact `packageName`, `displayId`, and
`windowId` from that list. Optional `maxNodes` (1–600, default 200) and
`maxDepth` (0–600, default 600 — the node budget is the real bound, so the
depth cap never cuts a real window) bound traversal; `truncated` reports budget
limits and `filtered` indicates that Android omitted or we skipped nodes.
An editor role and `supportsSetText` reflect Android's own node metadata and
do not promise a write will succeed. Node indexes are local to one response.
Hidden, password, sensitive and mismatched nodes are excluded. Text, resource
names, descriptions, editor contents, keyboard suggestions, and pixels are
never read into this response; Android's public window enumeration does not
supply an authoritative secure-content classification. The preexisting
`a11y_tree` active-window response is unchanged.

For KakaoTalk on another display or beside a different app, use
`kakao_open {"fallback":false}` or find the visible KakaoTalk window in
`a11y_windows`. Pass its `displayId` and `windowId` to `kakao_rooms` or
`kakao_read` (optional `packageName`, if present, must be `com.kakao.talk`).
An unavailable, ambiguous or replaced pinned window is not substituted with
another window. Unpinned reads use the foreground KakaoTalk window, or the
one exposed KakaoTalk window if it is unique. `pages>0` uses the existing
accessibility scroll action only within the originally selected window.

## Python and Node on the phone

arm64 release builds carry Python 3.14 (python.org's Android release) and Node 24 LTS (the Termux build). No new
Android permission. Pinned downloads and digests: `runtimes/pins.json`; licences: `runtimes/licenses/NOTICE.txt`.

```
wkappbot_cli ["exec", "python3", "-c", "print(1)"]
wkappbot_cli ["exec", "node", "-e", "console.log(1)"]
wkappbot_cli ["exec", "python3", "script.py"]          # read once, judged by the harness, and exactly that text runs
wkappbot_cli ["exec", "bash", "-c", "node -e 'console.log(1)' | python3 -c 'print(input())'"]
```

The answer is the same JSON as `exec bash -c`, plus `started` (`waiting` or `fresh`) and `runtimeMs`.

- Every command line passes the harness first. A script longer than 8192 bytes cannot be judged and is refused.
- Code uses the network as `curl` can. It cannot read the app's private data. It writes and deletes only in the work
  folder (Documents, else `files/work`), HOME (`files/work/home`, the same for the shell) and the app's temp folder, leaves `.git` and the harness's own files alone, and starts no program (use `exec bash`
  for shell commands). The limits are inside the binaries, not in a launcher that can be skipped.
- Python's `shutil.rmtree` is refused, so also the clean-up of `tempfile.TemporaryDirectory`.
- No native code is loaded from outside the app's library folder and the system.
- **This is a guard rail for code a model writes, not a sandbox.** The harness reads the command text; it does not
  understand Python or JavaScript. The limits are enforced inside the same process that runs the code, under the same
  Android uid as the app, so they do not defend against code built to break out. `exec bash` runs under that uid too and
  is judged by its text only. Do not give a connection to a client you would not trust with the app's own data.
- Settings has a switch that turns `python3` / `node` off (on by default), also inside `exec bash -c`; a second one
  only stops the waiting processes. A shell running under the app's uid can undo the app's settings.
- `exec` text that names the app's private data is refused. That reads text only; it is not a boundary.
  Wildcard verification streams directory entries within one 4,096-visit command budget, including recursive checks.
  Literal paths do not enumerate directories. An exhausted budget requests a narrower path; other unverified I/O refuses.
  Open-time access denial is an empty expansion only for an ordinary app-owned shell launched under the same UID.
  Generic runtime or unknown authority and iterator-time failures remain unverified; no privilege is added.
- Client tokens are stored as digests only and shown once, when made.
- While the service runs, one idle `python3` and one idle `node` wait, each used once. They are closed under memory
  pressure or battery saver. Settings has a switch (on by default); `core_status` shows `runtimes`.
- `subprocess` in `python3` (also `asyncio.create_subprocess_exec`) asks the app to start the program: the whole command,
  with its folder, environment and input, is judged like `exec bash -c` and then run there. The output is text, up to
  64 KiB per stream, and arrives when the program ends (no live pipes); 30 seconds at most. Longer output that the script
  captures is an error, not a short result; a missing program raises `FileNotFoundError`.
- Not included: `npm`, `pip`, `ctypes`, `readline`, `curses`, native add-ons; Node's locale data is English and Korean.

## LLM-shaped accessibility tools

Addressing on the phone: Compose-style apps expose mostly bare `View` containers with labels on the clickable parents and almost no view ids (measured on one screen: about 30 % of nodes carry text, about 2 % carry an id), so address by label (`a11y_click "text"`) or by the `ref` that `a11y_snapshot` returns; id-based addressing rarely works.

Added for MCP clients such as ChatGPT. They work on any window of any app (not only the active one), and a call without the new arguments is answered by the core exactly as before.

| Tool | What it does |
|---|---|
| `a11y_snapshot` | One window as a compact tree: one line per labelled or actionable node, `<ref> <Class> "text" desc=... id=... flags [l,t,r,b]`. Flags: `c` click, `L` longclick, `e` editable, `s` scrollable, `chk=1/0`, `sel`, `foc`, `dis`, `pw`. `compact:false` gives nested JSON with refs and only non-default state fields. Password text is never returned. |
| `a11y_click` + `ref` / `nth` / `exact` / `package` / `windowId` | Click exactly the node the client read (ref), or the nth match, with one click ladder: the node, its clickable ancestor, the smallest clickable container holding its centre, then a real tap. |
| `a11y_type` + `ref` | `ACTION_SET_TEXT`, else focus then `SET_TEXT`, else the AppBot keyboard. Never into a password field. |
| `a11y_tap`, `a11y_long_press`, `a11y_swipe` | Gestures at a node (`ref`), at x,y, or by direction. Refused outside the display. `canPerformGestures` is currently off in this build, so a coordinate gesture answers `gestures_disabled` (a long press on a node still works through the node action); use `a11y_click` with a `ref`. |
| `a11y_wait` | Wait until a text appears, or with `gone:true` disappears. |
| `a11y_scroll_to` | Scroll a container until a text is visible, return its ref. |
| `a11y_screenshot` | The whole screen as a PNG MCP image (long edge at most 1280 px) so a client can confirm visually what an action did. Android 11+ (`takeScreenshot`; an older device gets a clear `unsupported` error); Android blanks secure windows. Uses the `canTakeScreenshot` service capability. `windowId` alone cuts the window's area out of the display (a covering window is included); `windowOnly: true` with it captures only that window's pixels, see below. |
| `ime_action` | `ACTION_IME_ENTER` on the focused input (search / send / done). |
| `a11y_tree`, `a11y_find`, `a11y_scroll` + `package` / `windowId` / `ref` | The same reads and scrolls on a chosen window or container. |

**Single-window capture** (`a11y_screenshot {windowId, windowOnly: true}`, Android 14+, `takeScreenshotOfWindow`) can read what another window covers, so it is off by default and only the phone owner can turn it on: **MCP 창 캡처 허용** in the app under 고급 설정. Turning it on asks for the phone's own screen lock (PIN, pattern, password or biometric), so a phone without a lock cannot turn it on; turning it off is free. No MCP or settings tool sets it, and as a second check it does not turn on within 10 s of an MCP tool call. It refuses (never falls back to the display crop) without the opt-in, below Android 14, for non-application or AppBot's own windows, for secure windows, for windows with a password or sensitive field or whose tree cannot be read completely, and for windows Android no longer lists (a fully hidden one).

A ref is the child-index path from the window root (`0.3.1`). It names a position in the tree the client just read: an action on a ref that no longer exists answers `stale_ref`, never a different node. Every action waits for the screen to settle (about 300 ms without an accessibility event, at most 2 s) and returns the change: an added/removed diff on the same window, the new compact tree when the window changed.

`canPerformGestures` is a service capability that is off for now (its effect on the emulator proof is unproven); once enabled, after updating the APK, Android may ask for the accessibility service to be turned off and on again before gestures work.

## Desktop parity table

`tools/list` answers, next to `tools`, `result._meta["wkappbot/parity"]`: one row per desktop wkappbot family (a11y, file, skill, speak, screenshot, clipboard, notification, app launch, intent, settings) with `status` (`full`, `partial`, `none`), the Android tools that cover it and the reason for every gap. The table lives in `ParityTable.kt` and the emulator job checks its shape.

## a11y_inspect (the window as an HTML page)

`a11y_inspect {format: html|json, keep, budget, package|windowId|displayId}` renders one window as a page that looks like the screen: every kept node is an absolutely positioned element (inline `left/top/width/height` in window-relative px), its facts are `data-*` attributes (`data-name`, `data-aid`, `data-role`, `data-state`, `data-grap` = `phone:<package>/<ref>`, `data-help`, `data-keep-score`, `data-win`, `data-display`; `data-name-src="res"` when the label came from the resource id), and the look is one shared `<style>` block with a class per role and state.

`keep` (terms separated by `;` or `,`, matched against name, id and description) scores nodes: match +1020, ancestors +300, siblings +100, others -20, a caption next to a kept target takes its score. `budget` (400..60000 bytes, default 6000) then drops the lowest-scored subtrees first, one marker comment per run of dropped siblings, and finally strips attributes (class/help/keep-score, per-node win/display and state, aid); name, geometry, role and grap stay longest. `format=json` prunes the same way.

## Clipboard and selection (node actions)

`a11y_select` (all, or start and end), `a11y_copy`, `a11y_cut` and `a11y_paste` act on an input through accessibility node actions (`ACTION_SET_SELECTION`, `ACTION_COPY`, `ACTION_CUT`, `ACTION_PASTE`): the node `ref`, else the focused input, else the first visible one, in the window named by `package`, `windowId` or `displayId`. AppBot adds no refusal of its own: each tool reports what Android did (`ok`, or the node's own `copy_failed`/`cut_failed`/`paste_failed`/`select_failed`). Copy and cut answer `copiedText`, the node's text at the selection offsets (the text `a11y_snapshot` shows), plus `lengthBefore`/`lengthAfter`. The one real limit: Android 10+ lets only the foreground app or the default keyboard read the clipboard, so no tool returns clipboard content.

## speak

`speak {text, language?, rate?, pitch?, volume?, wait?, stop?}` reads text aloud through the phone's text-to-speech engine (no permission; at most the engine's own limit, reported as `maxCharacters`). With `wait` (default) it returns when the speech has finished; `stop` silences it. `pitch` (0.5..2.0) and `volume` (0..1) default to 1.0, so a call without them is the same call as before. The answer carries the character count, never the text. A phone without a usable engine answers `no_engine`.

`exec wkhush ... --speak` (a `.wasm` program in `$HOME/bin` or `$HOME/.local/bin`, see the wkhush README) hands its stderr `WKHUSH_SPEAK` hook lines to this same `speak` path after the run, through `WkhushSpeakBridge`: an opt-in whisper tone preset (`rate` 0.85, `pitch` 0.90, `volume` 0.35), at most 8 utterances, skipped while `SpeakTool.isSpeaking()`. Any run without `--speak` is unchanged.

## Caller tracking and session files

The app records which app called each MCP tool and keeps the conversation that passed through it, so the owner's harness can read it back. On by default; there is no remote upload: files stay in app-private storage (`files/sessions/`).

- **Who called:** the MCP `initialize` `clientInfo` (name, version) and `protocolVersion`; the MCP session id (`Mcp-Session-Id` header, else a stable UUID derived from the token and client name, never containing the token); and, when the OS lets this app read it, the calling package from the owning uid of the loopback connection (`/proc/net/tcp6` then `/proc/net/tcp`, then `PackageManager`). Android 10 and later usually refuse that read to an ordinary app: then the caller is known by `clientInfo` alone and the folder is named after it.
- **Session file:** `files/sessions/<package-or-client>/<sessionId>.jsonl`, one JSON object per line in the shape of a Claude Code transcript so the harness readers (wkhippo and the transcript tools) read it unchanged: `type` (`system` for the init row, `user`, `assistant`), `uuid`, `parentUuid` (the previous row, `null` for the first), `sessionId`, `timestamp` (ISO 8601 UTC), `cwd` (`appbot://<package>`), `version` (the AppBot versionName) and `appbotClient {name, version, package, uid}`. An incoming `tools/call` is an `assistant` row with a `tool_use` block (`id` = the JSON-RPC id as a string); its reply is a `user` row with the matching `tool_result` block (`tool_use_id`, `content`, `is_error`); a body or prompt text carried in the arguments (`text`, `prompt`, `body`, `message`) is also written as a `text` block. Append-only; a restart keeps appending to the same file and the parent chain continues; at 5 MB the file is renamed `<sessionId>.<n>.jsonl` and a new `<sessionId>.jsonl` continues the chain.
- **A tool that throws** answers with an `is_error` tool result and is recorded like any other failure: its `tool_result` row is written, so a `tool_use` is never left unmatched in the transcript.
- **Redaction:** a Bearer value, any value under a key named like token, authorization, password, secret, api key, credential or cookie, and any run of 40 or more hex characters is replaced by `sha256:<12 hex>` before it is written, so two rows with the same secret still match.
- **What it cannot see:** only what passes through this app's tools. A client's own turns that never reach one of these tools (its prompts to its user, its other tools) are not visible here and are not recorded. `session_list` and `session_read` are not logged into the log.
- **Skill reads and searches, and the locks:** the gateway answers `skill read` and `skill search` itself, so each one that counts is written as a `system` row with `subtype` `skill_receipt` (`kind` `read` with `skill`, `hash`, `listVersion`, or `search` with `words`; `atMs`; `seal`). The `seal` is an HMAC made with a key that stays in the Android keystore, over the token owner, the client and the row: a row without a matching seal, and any file brought in by `session_pull`, never opens a lock. The skills lock and the intent lock look at these files: a client that opens a new MCP session per call reads once. Only files of the same token and the same client folder count, for the same list version and content hash, a read for 24 hours and a search for 30 minutes. A session that named no client, a direct local one and a phone sector read for themselves. Deleting the records in Settings forgets the reads.
- **Calls that land on the Cloudflare Worker** are recorded and gated THERE (services/wksig, `GET /v1/sessions`). `session_pull` (`baseUrl` https, `token` of a pairing with the `sessions.read` scope; used for the requests only, never stored or logged) copies those session files into `files/sessions/wksig-<label>/`, replacing a file by the Worker's whole session, so the owner has one local history next to the app's own.
- **App gate (calls that land on the Worker):** `session_pull` with `gate: true` (token of a pairing with scope `gate.answer`) starts `GateClient`, which holds the bell's `GET /v1/stream`, answers every `event: gate` frame with harness-core (same module, same fixture) via `POST /v1/gate/response`, and reconnects with backoff. The Worker waits at most 1500 ms and falls back to its own verdict, so a slow or absent app never blocks. The token is kept in EncryptedSharedPreferences only while the gate is on; `gate: false` stops it and clears the token.
- **Harness gate:** the local MCP is a call site too: every `tools/call` is judged by harness-core (stub until the extracted module lands, pinned by `docs/guide/harness-stub-fixture.json`) before it runs; a `block` answers `isError` with the guard text and writes a `harness_verdict` row.
- **Read path:** the MCP tools `session_list` (files, sizes) and `session_read` (`client`, `file`, `offset`, `maxBytes`; complete lines per page, at most 256 KB, own app only: names are checked, no path can leave `files/sessions`). Paging through `session_read` until `done` is the export the harness pulls.
- **`exec wkhippo` (read-only):** a bundled small tool for reading these same session files on the phone, with no separate install. The desktop `bin/wkhippo.sh` is a wkwrap shim (`powershell ... wkwrap.ps1 wkhippo`) and the tool behind it is Windows PowerShell, so neither runs on Android (the app refuses `pwsh`/`powershell`); this is the phone-sized stand-in, `runtimes/bin/wkhippo` -> `libwkhippo.so` (runtimes/wkcli.c compiled with `WKHIPPO_SOCKET`) -> `HippoBroker.kt` -> `HippoCore.kt`. `wkappbot_cli ["exec", "wkhippo", "help"]` (or an argv array); it is also in a shell's PATH as `wkhippo`. Commands: `help`, `stats` (sessions, bytes, rows, tool_use / tool_result counts per client), `list [--limit N] [--offset N]` (newest first), `search <words...> [--limit N]` (case-insensitive, bounded, with a short snippet). Every other verb is refused with a fixed text; it writes nothing, starts no program, uses no network and takes no GitHub token. It sees the files `session_list` sees: a `*.jsonl` with an owner sidecar; a file with no sidecar stays hidden. Like the `exec` shell itself, it runs under the app's uid over the app's own session folder and does not filter claimed files by caller.

## Real-phone suite

`android-appbot/scripts/phone-suite.sh` runs the read-only a11y cases against a REAL phone's AppBot MCP endpoint (`APPBOT_URL`, `APPBOT_TOKEN` from the environment of whoever runs it; no secret lives in the repo and none in Actions) and prints one PASS/FAIL/SLOW line with the latency per case, then `RESULT n/m`. With `SKIP_AD_WAIT=<seconds>` it also waits for a REAL YouTube ad to be skipped (play a video with ads first; it reports the press-count change from `/health`). It only reads the screen and scrolls once; it never types, taps or launches anything. Without the two variables it prints SKIP and exits 0 (so the generic script self-test passes).

## Debug-only GitHub endpoint override (CI fake device flow)

A release or Play build always talks to `github.com` / `api.github.com`. A *debuggable* build reads one optional file, `files/github-base`
(for example `http://127.0.0.1:8099`), and sends the owner device flow and the installation/repository reads there instead, so CI can run a
fake GitHub through `adb reverse`. Only a bare `http://127.0.0.1:<port>` or `http://localhost:<port>` origin is accepted; anything else, and
every non-debuggable build, falls back to GitHub. `GitHubEndpointsTest` proves the release rule and runs the whole device flow against a fake
server over real HTTP; its stdout is shown in the CI log.

## JVM host gate proof (runs before the emulator job)

`android-appbot/jvmhost` is a plain-JVM module that compiles the app's own `McpActionGate`, `McpSessionIds` and `McpGateStage` sources (copied from
`app/src/main/java`, so they must stay free of Android imports) and serves them over HTTP `127.0.0.1 /mcp` (bearer auth, server-minted `Mcp-Session-Id`,
Android-only verbs answered from a fixture tree). The `jvm-host-gate` CI job runs `scripts/gate-proof.py` against it, the same script the emulator job runs
against the phone: the on-load and intent locks, then the six-call replay (`RESULT 6/6 replay`). The emulator job needs it, so a gate regression fails in
about a minute instead of after the emulator boots.

## a11y_ocr (read the pixels of a window with no nodes)

`a11y_ocr {lang: korean|latin, displayId, windowId}` captures the screen (or one window) and reads its text with the bundled ML Kit models, on the phone and offline (Android 11+): the screenshot is never sent and nothing is stored, but the recognised text is returned to the calling client, which may be a remote AI through the gateway. It returns `lines` (`text`, the screen centre `x`,`y` to pass to `a11y_tap`, and the `box`) in reading order, and a `via` field naming the recogniser: the text came from pixels by a model, so treat it as less exact than a node's text. `korean` (default) reads Korean and Latin. An image with no text answers `reason: no_text_found`. The empty-read reasons below name this tool. The emulator job proves it on the pixels-only debug fixture.

## media_ocr (read the text of one photo or image file)

`media_ocr {id | ids | path, label?, lang}` reads the text of one image — or a batch of MediaStore photos — on the phone with the same bundled ML Kit recogniser as `a11y_ocr` (`OnDeviceOcr`): `id` is a MediaStore photo id from `media_list` (needs the `media_images` permission), `ids` is an array of such ids OCR'd in one call (`results[]` holds one answer per id, with `batch:true`, `count`, `succeeded`, `elapsedMs`; a bad id is `ok:false` in its own entry), or `path` is a `.png`/`.jpg`/`.jpeg`/`.webp` file — absolute, relative to the exec workspace (`workDir`), or inside a SAF-granted folder when `label` is given (`label` + `path`, like `saf_read`). Nothing is captured, switched, uploaded or stored: the image is decoded downsampled (OOM guard), capped at 2400 px on its longest side, and its text returned only to the caller. The answer carries `text` (all lines joined by `\n`), `blocks` (`text`, `box` in the recognised bitmap's pixels, and `confidence` when the recogniser reports one), `width`, `height` (of the recognised bitmap), `elapsedMs`, `source` (`media_store:<id>`, `file:<path>`, `workspace:<path>` or `saf:<label>:<path>`), `count`, `truncated`, `lang` and `via`. An image with no text answers `ok:true` with empty `text`/`blocks` and `reason: no_text_found`. `korean` (default) reads Korean and Latin.

`media_read` now also decodes a valid MediaStore id again: its bounds-only pass checked `decodeStream`'s return (always null with `inJustDecodeBounds`), so every id answered `image not found or not readable`; the stream open and the decoded bounds are checked separately now.

## Empty reads say why

`a11y_snapshot`, `a11y_tree` and `a11y_inspect` used to return an empty list for a window that draws its own pixels (a game, a video, a canvas), which looked like a
broken tool. They now add `reason` (`<code>: <what it means and what to do>`): `no_child_nodes` (the window exposes no nodes below its root), `no_visible_nodes` (nodes
exist but none is visible to the user) or `no_labelled_nodes` (visible nodes, none with text, a description or an action). The emulator job proves it on a debug
fixture window that draws pixels only (`DebugCanvasFixtureActivity`).

## GitHub tools

The `github_*` MCP tool names follow the ChatGPT GitHub connector by design. Lists report `total_count` and `truncated`;
see [the compatibility inventory](../android-git-proof/GITHUB-CONNECTOR-PARITY.md) for what is implemented.

## Live dictation row states

The latest transcript keeps the same compact live slot while the current
owner-authorized capture is active. It does not add a waiting row to older
history, a stopped session, or a snapshot with genuine source text.

| Actual evidence | Display |
| --- | --- |
| Active capture, no current token | `(대기 중)…` (waiting for data, not a claim of speech) |
| Decoder collecting/decoding, no usable token | `(속기 중)…` (processing) |
| Actual acoustic feature token | Existing labeled acoustic code, not phonetic text |
| Genuine partial text | Source-keyed tentative line; replaces the anonymous slot |
| Finalized archive entry | Existing historical sentence; not a live state |
| Capture off/stopping or authorization no longer current | No live waiting slot |

There is no inferred speaker-assignment state. The microphone foreground
notification, permission checks, and stop controls are unchanged.

### Source-keyed live progress (provider contract)

A complete, current authorized provider snapshot may supply a real source key
with its own acoustic progress and tentative text. The row key stays constant;
actual text wins only on that row, and unrelated source updates do not
restart vertical follow. Each row remains one horizontally scrolling line.
An explicit null-key row is unassigned sound, not another speaker.
The legacy single-stream producer continues to emit the original anonymous
snapshot; this UI seam does not implement source separation or speaker names.

A real provider must keep its source ACTIVE across transient empty tokens,
decode chunks, and overlaps, updating cumulative display text/progress for
that source. Only actual source-local utterance-end evidence marks it ENDED.
ENDED closes just that live preview row; an actual finalized archive sentence
remains in existing history. The UI seam does not create source-specific
final persistence or finalize anything itself.
The UI does not infer ending a turn from another speaker starting, a missing
token, or chunk boundaries. A complete revoked/replaced snapshot clears old
rows; no UI-side cache resurrects them. The existing bounded capture/decode
buffers, actual single-stream endpoint behavior, archive and IME admission
remain unchanged. Debug multi-source samples demonstrate presentation only,
not a product diarization or utterance-boundary guarantee.

### Noise advisory and repeated status rows

The latest view groups exact, unedited digital-silence review rows under a
single expandable advisory; the underlying text is retained. The SILENT hint
requires the entire measured PCM span to be exactly zero, including any
incomplete FFT tail. Other spectral hints remain visible by default, because
a weak whisper or speech mixed with noise is not confirmed noise. An explicit
owner fold is reversible and scoped to the current view/review capture.
Advisories are not speaker labels. Actual active source rows, archive/IME
content and microphone controls remain unchanged.

Identical adjacent status events in the merged displayed timeline are shown
once with a ×N count. Actual sentences, other notices or differing severity
break the group; repeated spoken text is never collapsed by this rule.

## GitHub writing for a pasted-token connection

A connection that uses a named token through the public gateway can read but not write. When it tries to write (owner
release builds only), the phone shows a card naming the connection, and the call answers
`owner_write_consent_pending`. Allow asks for the screen lock. The grant belongs to that token: revoke it in Settings,
and it ends when the token is revoked or rotated. Nothing is granted to loopback or other addresses.
