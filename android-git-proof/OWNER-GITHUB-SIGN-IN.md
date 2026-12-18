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
tokens, request only repository Contents: Read and write and Metadata: Read
(no account or administration permissions), and install it on **selected repositories only**.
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
| `WK_GITHUB_OWNER_REPOSITORY_IDS` | Comma-separated approved immutable test repository IDs |
| `WK_GITHUB_OWNER_SIGN_IN` | Set to exactly lowercase `true` last, after live provider verification |

Without the last setting, the signed APK is unchanged. With it enabled, Gradle rejects
missing or malformed identifiers rather than producing a silently unprovisioned APK.

GitHub's [device flow](https://docs.github.com/en/apps/creating-github-apps/authenticating-with-a-github-app/generating-a-user-access-token-for-a-github-app)
does not need a client secret; the phone opens the official browser authorization URL.
The authenticated user confirms one discovered, allowed, writable repository. No redirected
verification URL or broader installation is accepted. On-device owner verification uses
Android's device credential UI when a system screen lock is configured; otherwise GitHub's
browser consent is still required. The short owner code is rendered in a secure window without
accessible node text, clipboard export, or a tool response. No other tool is blocked while the
screen is open. If the existing harness refuses `git login`, there is no UI, notification, or
retry. Only a harness-approved call can ask the owner to open the normal setup notification.
The app keeps the expiring access and refresh credentials together in the existing encrypted,
device-local preferences. In-place signed APK updates preserve that store; uninstall, data
clear, and another device do not. A supported owner Git operation serializes and persists
refresh rotation before using the new access token; read-only Git status never refreshes,
reopens approval, or exposes a credential. Temporary failures are reported for retry without
clearing enrollment. A legacy enrollment that never saved a refresh credential needs a fresh
owner approval after its access token expires; the same repository resumes the same branch.
Expired or GitHub-rejected refresh credentials need explicit sign-in. Disconnect clears
both local credentials; issuer-side access is managed by the owner in GitHub. No broader
GitHub App permissions, repository allowlist, or credential export is added.

Tests: `gradle :app:testDebugUnitTest --tests kr.kivilab.appbot.GitHubOwnerAuthTest`.
Before enabling for users, verify a registered app's real user token over GitHub HTTPS Basic
auth in an isolated, approved repository via the actual WKAppBot native clone/push path, then
verify an OAuth Device Bridge call cannot use other repositories/branches and revocation stops
writes. GitHub documents a direct HTTPS command for installation tokens, not an equivalent
command here for user tokens. Synthetic tests do not establish live provider interoperability.
