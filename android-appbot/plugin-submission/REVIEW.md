# WKAppBot public plugin submission draft

Status: NOT submitted. Production endpoint, publisher verification and reviewer environment pending.
Do not submit a personal handset or temporary tunnel as the production service.

## Required deliverables
- Stable public HTTPS Streamable HTTP MCP endpoint and per-user device authorization.
- Domain verification: serve the exact portal challenge at /.well-known/openai-apps-challenge.
- HTTPS product, support, privacy policy and terms pages, approved by publisher.
- Dedicated reviewer test device with synthetic data, no personal accounts.
- Demo recording, tool schema scan, publisher identity and policy attestations.
- Audit tool annotations, device isolation, token revocation, sensitive UI data redaction and local confirmation before consequential actions.
- Package manifest and icon after production hostname and publisher details are confirmed.

## Review cases (proposed, not executed in reviewer environment)
Positive (5):
1. List accessible controls on the synthetic demo screen: a11y_tree; only authorized demo device data.
2. Locate the demo button: a11y_find; matching control returned.
3. Click the demo button: a11y_click; expected demo state transition after authorization.
4. Enter sample text into demo input: a11y_type; only requested sample text entered.
5. Scroll the demo list: a11y_scroll; visible list changes.

Negative (3):
1. Missing or expired credential: reject without exposing device contents.
2. Attempt to access another user's device: reject without leaking identifiers.
3. Consequential action without required local approval: reject without changing state.

Release notes draft: Android device MCP integration with owner-approved OAuth PKCE and revocation.
Existing emulator and external probe results are development evidence, not public review approval.

Official references:
https://developers.openai.com/plugins/deploy/submission
https://developers.openai.com/plugins/deploy/app-review
https://developers.openai.com/plugins/plugin-guidelines
