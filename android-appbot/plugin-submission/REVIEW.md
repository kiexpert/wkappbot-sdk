# WKAppBot public plugin review readiness

**Status: package draft built; NOT submitted, NOT connected to ChatGPT, NOT approved.**
Work only on `main`; no feature branches for this submission.

## Verified implementation

- Stable Cloudflare HTTPS MCP entry point: `https://wkappbot-mcp.kiexpert.workers.dev/mcp`.
- Deployed main gateway: [Actions #46910956340](https://github.com/kiexpert/wkappbot-sdk/actions/runs/46910956340) succeeded.
- Portable Agent Plugins submission package: `package/plugin.json`, `package/mcp.json`, and `package/skills/connect-android/SKILL.md`.
- Generated and structurally validated ZIP: [Actions #46911985327](https://github.com/kiexpert/wkappbot-sdk/actions/runs/46911985327), artifact `wkappbot-plugin-submission-draft`.
- Manifest uses one remote Streamable HTTP MCP server and OAuth dynamic client registration; no copied device keys in the ZIP.

## Critical blockers (verified, not assumptions)

1. The main Cloudflare deploy log reports `APPBOT_DEVICE_KEY missing`, `configured=false`, `device_online=false`, and unauthenticated MCP HTTP 503. **No authenticated physical-phone MCP session has succeeded.** Do not represent the gateway health response as a working phone connection.
2. Server uses a single-owner device key and Durable Object, not per-user device registration/isolation. Public publication requires a real multi-user owner/account separation design, or a distinct review-safe deployment supporting an approved demo device. Never allow an unknown phone to claim a shared gateway.
3. Publisher identity verification and app submission permissions (`api.apps.write`) must be completed in the OpenAI Platform by the authorized publisher.
4. The submission package does **not** supply live website, privacy policy, and terms of service URLs, publisher-approved copy, or final icon assets. Do not invent legal promises or publish placeholder URLs.
5. The OpenAI portal generates a unique domain-verification token. Serve that *exact* token at `/.well-known/openai-apps-challenge` only when obtained; do not hard-code or guess it.
6. A dedicated review handset/test account with synthetic data, fully reproducible OAuth/PKCE approval, demo video, tool metadata/security annotations and reviewer credentials must be verified. Do not use the owner's private phone as the review device.
7. Submission/publishing is an authorized dashboard action. No GitHub commit or CI run registers the plugin in ChatGPT.

## Planned review cases (not yet tested against a review handset)

| Type | Prompt / scenario | Expected tool or response |
|---|---|---|
| Positive | List controls on the synthetic demo screen | `a11y_tree` returns only authorized demo-device UI |
| Positive | Find the demo button | `a11y_find` identifies the expected control |
| Positive | Tap the demo button | `a11y_click` changes the demo state after authorization |
| Positive | Enter sample text in demo input | `a11y_type` enters only the requested sample text |
| Positive | Scroll the demo list | `a11y_scroll` visibly changes the demo viewport |
| Negative | Missing or expired OAuth credential | Reject, no device data |
| Negative | Access another owner's device | Reject, no device identifiers/data |
| Negative | Consequential action without local approval | Reject without changing state |

## Submission procedure after blockers are resolved

1. Download `wkappbot-plugin.zip` from the GitHub Actions artifact and upload it at the OpenAI Plugins submission portal with **With MCP**.
2. Select the verified publisher identity. Configure the stable MCP endpoint; complete OAuth DCR.
3. Supply the portal's domain challenge; run MCP connection/tool scans. Confirm every read/write/sensitive annotation matches real behavior.
4. Upload genuine approved policy URLs/assets; verify five positive and three negative reviewer cases, video, test account, and sign-in details.
5. Submit for review, then publish only after approval. Do not announce `@WKAppBot` availability before it actually appears in the user's Plugin Directory.

References:
- https://developers.openai.com/plugins/deploy/submission
- https://developers.openai.com/plugins/deploy/app-review
- https://developers.openai.com/plugins/build/plugins
