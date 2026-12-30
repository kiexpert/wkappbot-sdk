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
The app keeps the expiring user access credential and, when GitHub issues one with it, the `ghr_`-prefixed
refresh token and its expiry, in the same Keystore-encrypted enrollment. Within ten minutes of the access token's
expiry, or after it, the first use of the sign-in spends the refresh token once on GitHub's pinned HTTPS endpoint
for a new access token and the rotated refresh token, and saves both in one commit; one renewal runs at a time.
A refusal, a lapsed refresh time or a network fault never erases the saved sign-in: only Disconnect or a new completed
sign-in replaces it, and a refused renewal is asked again after five minutes. While GitHub cannot be reached for a
due renewal the lapsed sign-in waits (`credential_renew_pending`, `github_sign_in_renew_later`); GitHub's refusal
is what ends it in `credential_expired`. Token values never appear in a log, error or tool answer. Disconnect
immediately clears local credentials; to revoke issuer-side access, the owner can also open GitHub's official
authorization management page. No automatic issuer-side revoke is attempted.

A GitHub write checks the saved sign-in before any consent card. With none, or an expired one, it raises the
same prompt as `git login` and answers `owner_github_sign_in_pending`; a sign-in for another repository or for other
app settings answers with its own error. The prompt lapses after five minutes only until a code is issued, then lives
as long as the code. Network errors while waiting for approval are retried. When the approval arrives, a notification
opens the repository choice, and `git status` reports how the last attempt ended (`lastSignIn`, kept in memory).

On Android 9 and later "GitHub에서 승인" opens GitHub's sign-in pages inside AppBot, in a separate process with its
own WebView data directory: the device page and, when the flow leads there, the sign-in, two-factor and permission
pages. The phone's password manager (Android Autofill) fills the sign-in name and password; the screen never asks
for or stores the password. The app types the device code, presses Continue and Authorize only after this run's own
code fill was confirmed, and presses Sign in once both fields are filled; two-factor and other pages are never
pressed by the app. A one-time code that arrives as a phone notification is typed and confirmed for the one sign-in
run that asked, on two-factor and new-device pages, never through the clipboard; an authenticator code is not read.
The tool-driven browser cannot read that page or its cookies, the screen is `FLAG_SECURE`, only the enrollment
screen can start it, and every tool call is refused while it is open. A call already running when it opens is not
stopped. The GitHub session stays in that directory. The external browser remains as the second button.

**The boundary is the installation and the owner's tick, no longer repository ids fixed in the build** (owner's
order). The app id and installation id stay pinned; every repository of that installation with push permission, `main`
as default branch, not archived or disabled is offered. The `WK_GITHUB_OWNER_REPOSITORY_IDS` value is still required
by the build but no longer limits what is offered. The sign-in lists them all ticked; one press enrolls the ticked ones in
one commit. A call naming any of them works with the same sign-in, checked per repository as before. Native Git works
on one of them at a time (`git use OWNER/REPO`, `git status` lists them), each with its own checkout and working
branch. An earlier single enrollment is read as a list of one. Disconnect removes the credential for all of them.

The code page is opened as soon as the code is issued, and its one-character boxes are filled and read back: the
nine-box page (`user-code-0..3,5..8`, with a read-only dash at 4) or the hyphen-less eight-box page (`0..7`), each
box found by id and then by `name="user-code-N"`, with eight usable `input[data-next]` boxes in page order and a
single field as the fallbacks; a box the owner typed in is left as it is. The page is asked again for up to 24 s
(60 × 400 ms) until the boxes hold the code, and after a fill it is read back at 400, 900 and 1500 ms so a late
re-render that empties the boxes is filled again. The fill script itself only types. While the sign-in screen is
up, `app_focus`, `app_launch` and `intent` answer `owner_github_sign_in_in_progress`. The CI job "Owner sign-in
page proof" runs this on an emulator against a local copy of the nine-box page, not against GitHub.

Tests: `gradle :app:testDebugUnitTest --tests kr.kivilab.appbot.GitHubOwnerAuthTest --tests kr.kivilab.appbot.OwnerSignInKeptTest --tests kr.kivilab.appbot.OwnerGitLoginStatusTest --tests kr.kivilab.appbot.OwnerSignInFlowTest --tests kr.kivilab.appbot.OwnerGitDeviceFlowTest --tests kr.kivilab.appbot.OwnerSignInCodeTest`.
Before enabling for users, verify a registered app's real user token over GitHub HTTPS Basic
auth in an isolated, approved repository via the actual WKAppBot native clone/push path, then
verify an OAuth Device Bridge call cannot use other repositories/branches and revocation stops
writes. GitHub documents a direct HTTPS command for installation tokens, not an equivalent
command here for user tokens. Synthetic tests do not establish live provider interoperability.
