---
name: connect-android
description: Connect WKAppBot to an Android device and safely inspect or control its accessibility UI.
---

# Connect WKAppBot

1. Confirm the WKAppBot Android app is installed and its accessibility service is enabled.
2. Ask the owner to enable **Device Bridge** on the phone. Do not claim the phone is online until a live connection succeeds.
3. Authenticate through the registered WKAppBot OAuth flow, using owner approval on the phone. Never request that the owner paste device keys, OAuth codes, or bearer tokens in chat.
4. Start with the connected MCP tool listing and a read-only accessibility inspection. Execute taps, text entry, or scrolling only after the owner requests them.
5. For messages, purchases, account changes, or other consequential actions, request explicit confirmation; honor Android-side approval and refusal. Never disable Android permissions or bypass a consent prompt.
6. If the phone is offline, the tool reports 503, authorization fails, or required permissions are missing, explain the specific blocker instead of simulating a successful action.

The permanent endpoint is `https://wkappbot-mcp.kiexpert.workers.dev/mcp`. It does not require a temporary URL. A user-installed plugin and a successfully paired, authorized handset are both required.
7. The `github_*` tool names follow the ChatGPT GitHub connector by design. A list reply with `truncated: true` is not the whole list; continue from `next_page`.
