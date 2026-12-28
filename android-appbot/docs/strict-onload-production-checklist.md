# Strict Android on-load: production decision and compatibility gates

## State on 2026-12-23

- Android release builds enforce a versioned required-skill list (`GET /skills/required`, currently `on-load`), added after the check below by [#1057](https://github.com/kiexpert/wkappbot-sdk/pull/1057).
- With release `android-appbot-r1249` and the Worker from [#1142](https://github.com/kiexpert/wkappbot-sdk/pull/1142) and [#1146](https://github.com/kiexpert/wkappbot-sdk/pull/1146), two read-only status calls (`dictation status`, `apk-update status`) succeeded on the paired phone through the explicit continuation path, as reported in [this #1142 comment](https://github.com/kiexpert/wkappbot-sdk/pull/1142#issuecomment-7992830503).
- **Not verified:** continuity for ordinary named tools or actions on a hosted client that opens a new session per call.
- The notification inbox ([#1095](https://github.com/kiexpert/wkappbot-sdk/pull/1095)) needs its own owner consent. Nothing above grants it.

## Earlier record (checked at `651abf947`, 2026-12-19)

The rest of this page is that dated record. Status then: technical proof passed, no production startup manifest selected, no rollout approved here.

## What is authoritative today

| Source | What it establishes | What it does not establish |
| --- | --- | --- |
| [Android McpActionGate](../app/src/main/java/kr/kivilab/appbot/McpActionGate.kt) | A briefing and three-word session readiness rules already shipped in Android. | A required skill inventory, delivery receipts, or a complete Android startup policy. |
| [AppBot MCP gateway skill](../../skills/wkappbot-sdk/appbot-mcp-gateway.skill.json) and [public gateway catalog](../cloudflare-gateway/src/skills.js) | How to connect a phone, and how to look up public skills even while it is offline. The bundled index is a discovery/fallback index. | Which skills are mandatory on Android, which content revision is authoritative, or whether an authenticated phone observed a read. |
| [Workflow on-load](../../skills/wkappbot-workflow/on-load.skill.json) | Main agent workflow, including mandatory suggest-workflow and ask-suggest-priority-batching reads for its host backlog flow. | A mobile product allowlist. Do not copy its other workflow, shell, handoff, or host-agent steps into a phone gate. |
| [Agent on-load](../../skills/wkappbot-workflow/agent-on-load.skill.json) | The subagent-specific briefing subset. | The Android or hosted ChatGPT startup contract. |

The current SDK Android, skill, and guide sources were checked at `651abf947fc02cb1d7473f96fbf9c2ce0e02bb77`; no versioned Android mandatory-startup manifest was found. Test-only fixture names, recent prompted reads and a successfully returned public catalog response do not resolve this decision.

## Product decisions to record before enabling

1. Confirm the exact canonical mobile skill IDs, the authority that maintains each body, and the approved revision of the list and content. Use one versioned manifest and exact immutable bodies; require a new revision for any changed body or membership. Do not invent IDs, inherit a host list, allow an empty set, or resolve ambiguous IDs silently.
2. Confirm the initial client and endpoint scope: the already approved AppBot `/mcp` connection. Keep the same phone owner boundary and existing OAuth scopes and approvals. Notification subscription/receipt approval is separate; no automatic expansion or change to that permission.
3. Confirm the startup allowlist: only existing protocol initialization/discovery and validated skill search/read bootstrap can run before all required skills are recorded. Keep all ordinary tools (including reads and writes) locked. Existing harness and per-tool authorization still apply after the strict lock opens. Public discovery stays separate.

## Minimal implementation path and compatibility checklist

- **Android authority.** Bind the manifest and full content to the handset build or another product-approved trusted source. Use the existing bearer-and-owner check plus the server-issued verified session, not a caller assertion or display label. Keep only approved IDs and delivery state; do not copy bearer values, raw session IDs or transcripts into outputs/logs. Complete a receipt only after the exact full response is emitted successfully. Search, partial/budgeted/failed/replaced deliveries and responses from other sessions do not count. Invalidate on session closure, revision or content change; fail closed if not verifiable. Delivery does not prove comprehension.
- **Gateway and host.** On the authenticated `/mcp` path, route exact eligible bootstrap commands to the existing authorized phone. Forward the handset-issued session through the existing authentication-preserving transport with the original credential; never create a session from a header or local result. Preserve structured refusal status and reason instead of mislabeling valid blocked calls as invalid parameters. Keep anonymous `/skills/mcp` unchanged and never count its response. Default unrelated clients remain unchanged while pilot routing is unapproved.
- **Protocol compatibility.** In the **actual ChatGPT hosted connector**, capture only sanitized facts proving the negotiated route retained the same server-issued session across initialize → skill search → each exact full required read → ordinary call. Verify the client really sends the issued header or has an independently approved server-verified binding; an in-memory fixture, browser screenshot or MCP support statement does not prove this. Missing header/session stays blocked, never silently falls back. Do not re-register or reauthorize a working connection unless a separate verified UI flow and owner consent require it.
- **Functional go/no-go.** In a disposable owner-approved test, assert valid named and CLI ordinary read/write both refuse before all reads, including after public and filtered reads. Confirm no byte changes. After all full reads on A the same verified session, confirm one write and exact readback. B and new or revised sessions remain blocked. Negative cases: unavailable content, true bad arguments versus typed policy refusal, interrupted output, failed/stale authentication, and unchanged policy for ordinary production clients. Verify cleanup, signed build provenance and exact run IDs before a release decision.

## Evidence already available

- [#1027 proof job](https://github.com/kiexpert/wkappbot-sdk/actions/runs/50478342272/job/155754721516): exact test-only Android APK, authenticated local session, real SAF writes and readback, isolation and cleanup.
- [#1033](https://github.com/kiexpert/wkappbot-sdk/pull/1033): opt-in real Worker algorithm tested with a synthetic two-session handset stand-in. Defaults unchanged; no production variables were enabled.
- [#1034 proof job](https://github.com/kiexpert/wkappbot-sdk/actions/runs/50498785336/job/155817250656): real Worker and DeviceConnection framing to actual disposable Android via isolated ADB loopback; public and partial requests did not satisfy the lock, authenticated A required full bodies, B remained denied, and temporary SAF grant was revoked. This did **not** test live Cloudflare WebSocket enrollment or ChatGPT hosted connector session retention.

No change here activates or merges the feature, grants access, proposes a live skill list, or promotes a package.
