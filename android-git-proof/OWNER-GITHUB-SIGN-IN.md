# Owner GitHub sign-in (Android)

For a previously enrolled credential, authenticated fixed Device Bridge clients can call
`wkappbot git login` as typed argv `["git","login"]`. It checks only WKAppBot's Android
Keystore-backed enrollment, never returns credentials or seeks them from other apps,
and accepts no argument. Call `wkappbot_cli` with `args: ["git","status"]` on the same paired MCP connection for side-effect-free local status. It never launches or clears an Activity and returns only a phase such as `github_verification_pending`, `repository_selection_required`, `saving`, or `credential_enrolled`; it never returns a user code or credential. The signed APK with an available enrollment does not open any
web login. When enrollment is missing or expired and sign-in is provisioned, only a
short-lived native handoff appears in the second tab; the normal SDK page resumes on
dismissal or completion. The user opens the official device sign-in in the Android
browser, never in the automation WebView. A local notification can open the home screen,
but notification permission is not required for the tab. No configured GitHub App returns
`sign_in_unavailable` and opens nothing. Active enrollment is not a live credential check.

GitHub App sign-in is **off unless the build owner supplies the approved registration**.
Create or verify a dedicated GitHub App, enable Device Flow and expiring user access
tokens. Sign-in needs repository Contents: Read and write and Metadata: Read. The owner may grant more
(a job rerun needs Actions: Read and write) and may install it on all repositories: the app still reaches only
the repositories the owner leaves ticked, and only its own fixed verbs.
Use a dedicated, initialized test repository with default branch `main`; protect main at GitHub.
Never enable the classic OAuth App `repo` scope, bundle a client secret or app private key,
or ask an owner to paste a PAT, token, or temporary code into MCP or chat.

Once the maintainers have approved and verified the app, configure these non-secret
GitHub Actions repository variables for the signed Owner Git release job:

| Variable | Value |
| --- | --- |
| `WK_GITHUB_OWNER_CLIENT_ID` | Public GitHub App client ID |
| `WK_GITHUB_OWNER_APP_ID` | Numeric GitHub App ID |
| `WK_GITHUB_OWNER_INSTALLATION_ID` | Numeric selected-repositories installation ID |
| `WK_GITHUB_OWNER_REPOSITORY_IDS` | Comma-separated repository IDs; the build requires the value, it no longer limits what is offered |
| `WK_GITHUB_OWNER_SIGN_IN` | Set to exactly lowercase `true` last, after live provider verification |

Without the last setting, the signed APK is unchanged. With it enabled, Gradle rejects
missing or malformed identifiers rather than producing a silently unprovisioned APK.

GitHub's [device flow](https://docs.github.com/en/apps/creating-github-apps/authenticating-with-a-github-app/generating-a-user-access-token-for-a-github-app)
does not need a client secret; the phone opens the official browser authorization URL.
The authenticated user confirms the discovered, writable repositories left ticked. No redirected
verification URL or broader installation is accepted. On-device owner verification uses
Android's device credential UI when a system screen lock is configured; otherwise GitHub's
browser consent is still required. The short owner code is rendered in a secure window without
accessible node text, clipboard export, or a tool response. No other tool is blocked while the
screen is open. If the existing harness refuses `git login`, there is no UI, notification, or
retry. Only a harness-approved call can ask the owner to open the normal setup notification.
The app stores the expiring user access token and, when GitHub sends one, its refresh token in the same
encrypted enrollment store (never in a log, a tool reply or a checkout). A later sign-in resumes the same
repository and private checkout and branch.

## Automatic renewal (refresh token)

The GitHub App issues an access token that ends after 8 hours (`expires_in` 28800) and, with expiring user
tokens enabled (the app asks for none but GitHub sends it), a refresh token that ends after 6 months
(`refresh_token_expires_in` 15897600). When the GitHub App has opted out of expiry, `expires_in` is absent:
the sign-in is saved with no end and is never renewed.

- **On demand, before expiry.** Every road that uses the sign-in (`github_*` read/write, `exec gh`, native
  `git branch-create|file-write|file-edit|commit|push`, `git login`, `git status`) checks it under one lock.
  When fewer than 10 minutes remain (`RENEW_BEFORE_MS`) or the access token has already lapsed, the app
  spends the refresh token once (`POST /login/oauth/access_token`, `grant_type=refresh_token`, client id
  only — no client secret) and saves the new access token, its expiry, the rotated refresh token and
  `renewedAt` in one commit. There is no background worker: an idle phone renews on the next call, after
  lapse as well.
- **Refused.** GitHub answers a dead refresh token with HTTP 400 (or 401) and a JSON error body
  (`bad_refresh_token`, `invalid_grant`, `incorrect_client_credentials`). That body is read as a refusal:
  the saved sign-in is kept, the same refresh token is not offered again for 5 minutes, and the next
  answer names `refreshState: refused`. Once the access token lapses the sign-in is `credential_expired`
  and the tool answer is `github_sign_in_expired` — the owner signs in again once.
- **Pending.** A network error, GitHub 429/5xx or a malformed reply is not a refusal: the saved sign-in is
  kept, `cause` answers `github_sign_in_renew_later` / `credential_renew_pending` and the next call tries again.
- **Kept until the owner disconnects.** Nothing GitHub answers removes a saved sign-in; only `git status`'
  disconnect (owner UI) or a completed new sign-in overwrites it.
- **Diagnostics (`git status`).** Beyond `signInLasts` (`renews_itself`, `ends_within_8_hours`,
  `never_expires`), a saved app sign-in reports `hasRefreshToken`, `refreshState`
  (`missing` | `ready` | `renewed` | `pending` | `refused`), `expiresAt` and `refreshExpiresAt` (epoch ms;
  `expiresAt` omitted when the token never ends), `lastRenewedAt`, and `signInReason` when an owner sign-in
  is needed (`refresh_missing`, `refresh_refused`, `renew_pending`, `not_signed_in`, or the local state
  code). No token, code or account name is ever included. `ends_within_8_hours` therefore means exactly one
  thing: the saved app sign-in has no refresh token (a grant saved before the refresh build), so one owner
  sign-in is needed to get a renewable one.
- **`git login` answer.** When the explicit `git login` needs the owner, the reply is
  `{"ok":false,"state":"owner_approval_required","reason":...,"nextStep":{"tab":"second (SDK)",
  "button":"GitHub 로그인 계속","notification":"앱봇에서 GitHub 연결","screen":"OwnerGitEnrollmentActivity"}}`
  with the same sign-in facts. Generic `github_*` calls still never raise a prompt: their answer tells an AI
  to report once and use its own GitHub connection, and to run `wkappbot git login` only when the owner
  explicitly asks to sign in or renew.

Disconnect immediately clears the local token and refresh token; to revoke issuer-side access, the owner can
also open GitHub's official authorization management page. No automatic issuer-side revoke is attempted.

A GitHub write checks the saved sign-in before any consent card and raises no prompt: with none it answers
`github_sign_in_required`, with an expired one `github_sign_in_expired`, and a sign-in for another repository or for
other app settings answers with its own error. A sign-in starts only from `git login` or the owner's own tap. The prompt lapses after five minutes only until a code is issued, then lives
as long as the code. Network errors while waiting for approval are retried. When the approval arrives, a notification
opens the repository choice, and `git status` reports how the last attempt ended (`lastSignIn`, kept in memory).

On Android 9 and later "GitHub에서 승인" opens GitHub's device page inside AppBot, in a separate process with its
own WebView data directory, and types the code (it presses nothing). The tool-driven browser cannot read that page
or its cookies, the screen is `FLAG_SECURE`, only the enrollment screen can start it, and every tool call is refused
while it is open. A call already running when it opens is not stopped. The GitHub session stays in that directory.
The external browser remains as the second button.

**The boundary is the installation and the owner's tick, no longer repository ids fixed in the build** (owner's
order). The app id and installation id stay pinned; every repository of that installation with push permission, `main`
as default branch, not archived or disabled is offered. The `WK_GITHUB_OWNER_REPOSITORY_IDS` value is still required
by the build but no longer limits what is offered. The sign-in lists them all ticked; one press enrolls the ticked ones in
one commit. A call naming any of them works with the same sign-in, checked per repository as before. Native Git works
on one of them at a time (`git use OWNER/REPO`, `git status` lists them), each with its own checkout and working
branch. An earlier single enrollment is read as a list of one. Disconnect removes the credential for all of them.

The code page is opened as soon as the code is issued, and the eight one-character boxes are filled and read back
(a single field is the fallback); a box the owner typed in is left as it is. While the sign-in screen is up,
`app_focus`, `app_launch` and `intent` answer `owner_github_sign_in_in_progress`. The CI job "Owner sign-in page
proof" runs this on an emulator against a local copy of the nine-box page, not against GitHub.

Tests: `gradle :app:testDebugUnitTest --tests kr.kivilab.appbot.GitHubOwnerAuthTest --tests kr.kivilab.appbot.OwnerSignInFlowTest`.
Before enabling for users, verify a registered app's real user token over GitHub HTTPS Basic
auth in an isolated, approved repository via the actual WKAppBot native clone/push path, then
verify an OAuth Device Bridge call cannot use other repositories/branches and revocation stops
writes. GitHub documents a direct HTTPS command for installation tokens, not an equivalent
command here for user tokens. Synthetic tests do not establish live provider interoperability.
