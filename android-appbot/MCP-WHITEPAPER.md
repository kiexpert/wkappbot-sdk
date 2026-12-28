# AppBot MCP Whitepaper: Connecting AI Agents to an Android Phone

Status: v1 (2026-12). Scope: the Android AppBot app, the Cloudflare gateway in `android-appbot/cloudflare-gateway`, and public skills.

## 1. Summary

The Android AppBot app runs the automation logic on the phone (accessibility service). MCP is only the transport: an AI client calls one tool, `wkappbot_cli`, with the same command line a user would type after `wkappbot` on Windows. A stable public Cloudflare Worker sits in front of the phone, so clients get a permanent HTTPS URL even though the phone has no public address.

## 2. Architecture

```
 Claude / ChatGPT / Claude Code
        |  HTTPS  (MCP, OAuth 2.1)
        v
 Cloudflare Worker  wkappbot-mcp  (src/index.js)
   |-- /skills/mcp  public, read-only skill search (src/skills.js, no phone needed)
   |-- /mcp + OAuth endpoints --> DeviceConnection Durable Object
        ^                                  | (hibernating WebSocket)
        |  outbound WebSocket from phone   v
 Android AppBot app  <---------------------+
   McpServer.kt: wkappbot_cli -> AppBotA11yService (a11y tree/click/type/scroll/global)
```

- **Worker**: stable origin, OAuth metadata, request-size limits, and the public skills endpoint.
- **DeviceConnection Durable Object**: holds the phone's single WebSocket and forwards requests. A new phone connection replaces the old one.
- **Outbound phone WebSocket**: the phone dials out to `/device/connect` with a 256-bit device key, so no inbound port or tunnel is required.
- The OAuth server lives on the phone; the gateway only relays. Encrypted OAuth sessions are persisted so grants survive Worker restarts. Credentials are provisioned only through CI secrets and never appear in the repository, logs or URLs.

## 3. Endpoints

| Endpoint | Auth | Purpose |
|---|---|---|
| `GET /health` | none | `{gateway, configured, transport, deviceOnline}` |
| `POST /mcp` | OAuth bearer | Full phone MCP (`tools/list`, `tools/call`). Unauthenticated requests get `401`, which starts OAuth discovery; `503` when the phone is offline. |
| `/.well-known/oauth-*`, `/register`, `/authorize`, `/token` | OAuth | Discovery and flow for clients |
| `POST /skills/mcp` | none, read-only | MCP endpoint exposing only `wkappbot_cli skill search/read/list` over this repository's public `skills/` tree. Works with the phone offline. |

Skill subcommands also work inside `/mcp` (when a bearer is presented) so one connector serves both phone control and skill lookup.

## 4. The `wkappbot_cli` tool

One tool, same name as the Windows MCP tool. Argument `args` is a string or an argv array of everything after `wkappbot`:

```
{"name":"wkappbot_cli","arguments":{"args":"a11y tree"}}
{"name":"wkappbot_cli","arguments":{"args":["a11y","click","Settings"]}}
{"name":"wkappbot_cli","arguments":{"args":"skill search android a11y mcp"}}
{"name":"wkappbot_cli","arguments":{"args":"skill read wkedit"}}
```

Phone commands: `a11y tree|find|click|type|scroll`, `global <back|home|recents|notifications|quick_settings|power_dialog|lock_screen>`, `portal <url>`. The older `a11y_*`, `global_action` and `open_portal` tools remain as aliases.

### Skill search (offline-capable)

The gateway lists `skills/APP/ID.skill.json` through the Git tree API (cached 10 minutes), ranks by id words (all query words in the id +6, id equal to the joined query +10, `-ref`/`-t3` −3 and `-howto` −1 only when the id matched), reads top candidates from `raw.githubusercontent.com` and adds a title/description/tag score capped at 10. Only this repository is contacted; no token is required (an optional `GITHUB_TOKEN` Worker secret only raises the API rate limit). If the GitHub API is rate-limited, the Worker falls back to a skill index bundled at deploy time; file reads come from `raw.githubusercontent.com` and are not API-limited.

## 5. Connecting clients

**ChatGPT (developer mode)**: Settings → Connectors → Developer mode → Create. URL `https://wkappbot-mcp.kiexpert.workers.dev/mcp`, auth OAuth. Approve on the phone when prompted. For skills only, use `/skills/mcp` with no authentication.

**claude.ai custom connector**: Settings → Connectors → Add custom connector → the same `/mcp` URL; complete OAuth.

**Claude Code** (`.mcp.json`):
```json
{ "mcpServers": {
    "appbot-phone":  { "type": "http", "url": "https://wkappbot-mcp.kiexpert.workers.dev/mcp" },
    "appbot-skills": { "type": "http", "url": "https://wkappbot-mcp.kiexpert.workers.dev/skills/mcp" } } }
```
Then run `/mcp` in Claude Code and authenticate `appbot-phone`.

## 6. Troubleshooting

| Symptom | Cause | Fix |
|---|---|---|
| `/health` → `deviceOnline:false` | App closed, no network, or service killed | Open the app; keep it excluded from battery optimisation |
| `/mcp` → 503 | Phone offline (fail-closed) | Reconnect phone; `/skills/mcp` still works |
| `/mcp` → 401 | No/expired OAuth token | Re-run the client's connect/authenticate flow |
| `Accessibility service is not enabled` | WKAppBot accessibility service off | Settings → Accessibility → WKAppBot → On |
| `skill index unavailable` | GitHub API unreachable and no cache | The Worker falls back to the skill index bundled at deploy time (`src/skills-index.json`), so this appears only if raw file reads also fail; retry later |
| `unsupported command` | Command family not on Android | See parity table |
| 413 | Body over 1 MiB (`/skills/mcp`: 64 KiB) | Send a smaller request |

See also: field notes from a live connection (owner pairing code exchange, Cloudflare Error 1010 on Python urllib, skills-lock then intent-lock on a new mcp-session-id, `github_no_matching_current_enrollment` fallback) are in `docs/APPBOT-MCP-CONNECTION-LESSONS.md` and the public skill `skill read appbot-mcp-pairing-and-session-gates`.

## 7. Windows vs Android parity

### Android verb inventory (from `McpServer.kt`)

| MCP tool | `wkappbot_cli` form | Phone handler |
|---|---|---|
| `wkappbot_cli` | any line below | `runCli` dispatcher |
| `a11y_tree` | `a11y tree` | `dumpTree()` |
| `a11y_find` | `a11y find <text>` | `findByText()` |
| `a11y_click` | `a11y click <text>` | `clickByText()` |
| `a11y_type` | `a11y type <text> [target]` | `setText()` |
| `a11y_scroll` | `a11y scroll [back]` | `scroll()` |
| `global_action` | `global <back\|home\|recents\|notifications\|quick_settings\|power_dialog\|lock_screen>` | `globalAction()` |
| `open_portal` | `portal <url>` | `openPortal()` (allow-listed OpenAI/ChatGPT registration pages) |
| (gateway) | `skill search\|read\|list` | Answered by the Worker, never reaches the phone; the phone replies with a hint if it ever receives one |

### Command families

Android implements the commands an on-device accessibility service can perform. Mapping from the Android tool list (`McpServer.kt`) to Windows `wkappbot` command families:

| Windows family | Android | Status / reason |
|---|---|---|
| `a11y inspect` / tree dump | `a11y tree` | Parity (JSON node tree) |
| `a11y find` | `a11y find <text>` | Parity (text/desc/id match; no glob/`#scope` yet) |
| `a11y click` / `invoke` | `a11y click <text>` | Parity for click; `invoke` maps to click |
| `a11y type` / `set-value` | `a11y type <text> [target]` | Parity for set-text; `--hotkey` N/A |
| `a11y scroll` | `a11y scroll [back]` | Parity (first scrollable node) |
| `a11y close/minimize/maximize/move/resize/focus/windows` | `global back|home|recents` | Gap: Android has no window geometry; `global` covers system navigation |
| `toggle/expand/collapse/select/set-range/read/wait` | not yet | Gap: AccessibilityNodeInfo supports them; planned |
| `a11y screenshot` / `ocr` | not yet | Gap: needs MediaProjection or `takeScreenshot` (API 30+) |
| `skill search/read/list` | via gateway | Parity, works offline |
| `ask`, `chat`, `agent` | none | Out of scope: cloud/desktop browser automation |
| `slack`, `eye`, `schedule`, `newchat` | none | Out of scope: Windows daemon features |
| `file`, `logcat`, `windows --deep`, `taskkill` | none | Gap: sandboxed app has no host file/process access (use adb from a PC) |
| grap patterns (`#scope`, JSON5) | plain text only | Gap: planned; reuse of the shared matcher |

## 8. Security notes

- The skills endpoint is read-only and serves only public repository content.
- Phone control requires OAuth; unauthenticated calls fail closed; the device WebSocket requires a 256-bit key held in CI secrets.
- `a11y click/type` can affect any foreground app: treat the connector as owner-only.
