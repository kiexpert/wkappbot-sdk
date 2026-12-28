# Targeted text writes

This is the first shared input contract for the Android APK: structured MCP calls, shell-style CLI calls and the core bridge all use it. It does not port or change Windows input behavior.

1. Read `a11y_find` or `a11y_tree`. Use the explicit `packageName`, `windowId`, and exact node resource `id` (preferred) or content `desc`. The active app/window must still match.
2. Call `a11y_type` with these values as `packageName`, `windowId`, and `target`, and provide `text` as a string. The CLI form is `a11y type <text> <exact-target> <package-name> <window-id>` (quoted string or argument array). An explicit empty string clears the target.
3. Handle `VERIFIED` as success. It means Android accepted the action and the same node returned the new value. A missing/duplicate target, incomplete scan, disabled/ineligible node or stale scope is an error, not permission to choose another destination. After `WRITE_UNVERIFIED`, inspect again before deciding whether to retry. Never switch to keyboard input or send/submit automatically.

Calls that do not name the full identity are not refused: `a11y_type` with a `ref` (from `a11y_snapshot`), or with only `text` and an optional `target`, types into the unique match; when several inputs match it answers `ambiguous_target` and asks for the `ref` of the intended one. A scan cut short still types a unique match; it only answers `INCOMPLETE_TREE` when it found nothing.

The exact-identity form below is the strict one: it verifies the same node and readback. Direct writes do not support password fields. The portal URL helper only accepts a scoped Chrome address bar. Other browsers must expose a validated target before being supported here.
