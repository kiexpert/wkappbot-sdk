# Authenticated work-session lifecycle: isolated draft

The user requested a server-issued Dot work-session identifier. The live problem
is a transport session changing between an on-load skill read and a subsequent
tool call. #1200 distinguished that from receipt loss. In the current connector
the stable host identity is not independently verified.

The [MCP 2026-07-28 changelog](https://modelcontextprotocol.io/specification/2026-07-28/changelog)
describes moving cross-call application state to explicit server-issued handles.
That does not itself authenticate a host or authorize a call.

This **test-only** model has no imports from production, no real host verifier,
no connector schema, no receipt transfer and no protected call dispatch.
It models opaque issuance, correlation, expiry, close, fresh trusted binding
and bounded storage using synthetic fixtures. Hashes are pseudonymous fixture
values only. It never treats a matching handle as permission.

Prerequisite for any integration: the official connector must supply independent
verified host identity (trusted chain and current identity, not a client hint),
a current authenticated grant and separately verified work-context binding.
The verifier must return fresh immutable bindings and nonreusable epochs
across revocation/regrant, catalog rollbacks or device reset. It must never infer
identity from the handle, bearer alone, conversation hint or request fields.
Without the proven verifier the production gate must remain unchanged.

Separate review is required for actual integration, including cross-host,
cross-device, cross-grant and cross-work isolation, revocation, expiry, replay
and concurrency; same current on-load, intent and action permission checks
remain mandatory. No existing explicit continuation is broadened. No arbitrary
tool call is enabled by this draft. Tests use only synthetic data; never log
handles or sensitive inputs.

Run: `node test/work-session-model-test.mjs`.
