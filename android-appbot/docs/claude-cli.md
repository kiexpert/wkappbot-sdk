# Standalone Claude Code CLI on the phone (`--model claude*`)

The phone AppBot can run a standalone Claude Code CLI (`@anthropic-ai/claude-code`, the `claude` program) as a local
sector, next to the local `agy` CLI and the in-app `codex` ChatGPT-plan sector.

Implementation: `android-appbot/app/src/main/java/kr/kivilab/appbot/ClaudeCommand.kt`, `ClaudeRelease.kt`,
`ClaudeDispatch.kt`, `ClaudeLocal.kt`, `ClaudeRuntime.kt`, `AgentDispatch.kt`, `McpDispatcher.kt`, `McpBackend.kt`,
`McpServer.kt`, `AgyRelease.kt` (one optional entry-name argument for the shared digest-checked untar).
Tests: `ClaudeCommandTest.kt`, `ClaudeReleaseTest.kt`, `ClaudeDispatchTest.kt`, `AgentDispatchTest.kt`,
`AgyReleaseTest.kt`.

## Request

```
wkappbot_cli  args: ["exec", "Agent.cmd", "--model", "claude",          "--brief", "<brief>"]
wkappbot_cli  args: ["exec", "Agent.cmd", "--model", "claude-sonnet",   "--brief", "<brief>"]
wkappbot_cli  args: ["exec", "Agent.cmd", "--model", "claude-opus",     "--brief", "<brief>"]
wkappbot_cli  args: ["exec", "Agent.cmd", "--model", "claude-haiku",    "--brief", "<brief>"]
wkappbot_cli  args: ["exec", "Agent.cmd", "--model", "claude", "--install"]      # explicit opt-in install
```

`--model` values that run the local CLI: `claude`, the aliases `claude-sonnet` / `claude-opus` / `claude-haiku`, and
a full dated Claude model id (`claude-sonnet-5`, `claude-opus-4-8`, `claude-haiku-4-5-20251001`) — see
`ClaudeCommand.isLocal`. The bare tier words `sonnet`, `opus`, `haiku`, an unknown `claude-...` word and a dangling
`claude-` do **not** run the local CLI and keep their paired-AI routing, exactly like the bare `pro`/`flash`/`mini`
words next to `agy` (no peer name is hijacked, no typo falls to the CLI default).

Model alias map (`ClaudeCommand.mapModel`): `claude-sonnet` → `sonnet`, `claude-opus` → `opus`, `claude-haiku` →
`haiku`; a full Claude model id passes through unchanged; bare `claude` passes **no** `--model` flag so the CLI picks
its own default (no hardcoded model id to drift; see skill `claude-family-model-ids`).

## Brief guard and reflection lock

The existing `AgentDispatch` brief guard and `ReflectionLock` apply unchanged. The reflection skill of a `claude-*`
model comes from the existing harness `REFL_MAP` keys inside the name:

| `--model` | reflection skill required in the brief |
|---|---|
| `claude` | none (floor of 3 `wkappbot skill read` lines only — the desktop `REFL_MAP` has no `claude` key either) |
| `claude-sonnet`, `claude-sonnet-5` | `wkappbot skill read sonnet-reflection` |
| `claude-opus` | `wkappbot skill read opus-self-reflection` |
| `claude-haiku` | `wkappbot skill read haiku-reflection` |

## Routing: paired-AI fallback is kept

- `McpServer.runsLocally` adds `ClaudeCommand.isLocal(model)`.
- `McpServer.localReady` answers `claude.ready()` for a claude model: true only when a program file is already present
  (`files/claude/claude` or `HOME/claude/claude`) — the binary, not the sign-in state; a signed-out installed claude
  still runs locally and answers the needs-login line instead of escaping to a paired AI.
- `AgentDispatch.useLocalSector(runsLocally, localReady, hasMatchingPairedPeer)` is the one routing decision (unit
  tested as a matrix): while the local CLI is **not** ready and a paired AI whose name contains `claude` is connected,
  `McpDispatcher` sends the brief to that paired AI over the existing paired path — the routing a caller had before
  this change.
- When it is not ready and no paired AI matches, the local road answers `claude_not_installed` with the `--install`
  hint. No sector starts and nothing is downloaded.
- Once a program is installed, a claude model runs locally (like `agy` and like a signed-in `codex`).
- `--install` is answered **before** any routing (`Parsed.Install` → `McpBackend.agentInstall`): a paired Claude AI or
  a not-ready local CLI can never swallow an `--install` call.

## One sector

`ClaudeDispatch` mirrors `AgyDispatch` without the agy/codex hook proof (the harness hook file format is agy/codex's):

- Google Play build refused: `not_available_in_this_build`.
- Non-claude model refused: `not_local_model`.
- A brief that starts with `-` refused: `invalid_brief` (it would sit next to `--print` and could be read as a CLI
  option, e.g. `--dangerously-skip-permissions`). The existing brief guard already requires skill-read lines; this is
  the extra argv-shape check.
- **Family hook gate.** Like `AgyDispatch`, the road takes `hooks: () -> FamilyHookResult` and refuses
  `hooks_not_ready` unless it is `Ready`. The phone's `wk-family-hook.sh` + `FamilyHookSetup` wire only `agy`
  (`~/.gemini/config/hooks.json`) and `codex` (`~/.codex/hooks.json`); Claude Code's settings-hook format is not wired
  or verified yet, so `ClaudeLocal` passes a `NotReady` reason: **a claude sector refuses `hooks_not_ready` and never
  runs unwired.** Wiring the claude PreToolUse hook (settings file + hook-sh script family `claude`) is the follow-up
  that unlocks sectors; it needs on-device verification.
- Program absent refused: `claude_not_installed` (message names `Agent.cmd --model <model> --install`).
- App-wide single-process slot and 2-sector limit: `claude_busy`.
- One one-shot run per sector, 20 minute limit:

```
/system/bin/linker64 <files>/claude/claude --print <BRIEF> --output-format text --permission-mode plan [--model <alias>]
```

The brief is one argv element (no shell) and is never logged. `--permission-mode plan` is the CLI's read-only mode, the
same intent as agy's `--mode plan`; `--dangerously-skip-permissions` and `bypassPermissions` are never passed. The
binary is started through `/system/bin/linker64` because Android does not execute a file the app wrote (the same
mechanism agy uses). The child environment is `ShellTool.childEnvironment` with every Anthropic/Claude credential
variable removed (`ClaudeCommand.CREDENTIAL_ENV` set to null: `ANTHROPIC_API_KEY`, `ANTHROPIC_AUTH_TOKEN`,
`CLAUDE_CODE_OAUTH_TOKEN`, …) so the app's own environment never lends a credential to the model CLI.

The answer is delivered as `[sector <id>] <text>` through the existing sector answer notice. Verdicts:

- exit 0 → the masked output;
- non-zero with a not-signed-in text (`not logged in`, `please run /login`, `invalid api key`, `authentication
  failed`, `oauth token … expired`) → the single line `AGENT-CLI claude needs-login`, which `AgentCliNotices` already
  reads as model `claude` (the same `AGENT-CLI <model> needs-login` contract agy uses; it is not a snake_case error
  code because that line is the existing needs-login notice contract);
- anything else (including `429 rate limit`) → the masked output;
- timeout → `timed out after 20 minutes`.

Every output path goes through `ClaudeCommand.reply` → `mask`: an unexpected exception is reduced to its class name,
and no sector output, reply or log line carries a sign-in address, bearer token, JWT, API key or code — `mask`
replaces `https?://…` with `[login-url]`, `Bearer …` with `Bearer [token]`, `eyJ….….…` with `[token]`, `sk-ant-…` with
`[api-key]`, `code|state|token|api_key|key|refresh_token|access_token|id_token|code_verifier|session_key=…` with
`…=[code]`, and an `XXXX-XXXX` shape with `[code]`. Ordinary failure codes (`android_native_not_published`) and text
with no `=` pair are left untouched. Tokens and sign-in values must never be pasted into a brief, a chat message or a
sector output; the phone's own sign-in path for a future Android build is **not implemented and not verified**
(`UNVERIFIED_ON_DEVICE`). The `.claude` config folder and `work/home` stay inside the app's private data folder.

## Opt-in install (`--install`)

`Agent.cmd --model claude --install [--version 2.1.358]` is an explicit action, not a sector: no brief, no sector id,
no reflection debt. `McpDispatcher` calls `McpBackend.agentInstall(model, version)`; on the phone
`ClaudeLocal.install(version)`:

1. If a program is already present (`files/claude/claude` or `HOME/claude/claude`) → `{ok:true, installed:true,
   alreadyPresent:true}`.
2. Otherwise `ClaudeRuntime.install()` (synchronized app-wide: a second concurrent `--install` waits, then finds the
   binary in place instead of writing over the same `.part`) calls `ClaudeRelease.installFromRegistry()`, which reads
   `https://registry.npmjs.org/@anthropic-ai/claude-code/latest` (or `…/claude-code/<version>` when pinned) and looks
   for `optionalDependencies["@anthropic-ai/claude-code-linux-arm64-android"]`.
   - **Absent → `ok:false, error:"android_native_not_published"`** with one plain sentence. Nothing is downloaded: the
     check is made before the archive URL is fetched (a unit test pins that only the one metadata URL was requested).
   - Present → reads `https://registry.npmjs.org/@anthropic-ai/claude-code-linux-arm64-android/<version>` for
     `dist.tarball` (must be https on `registry.npmjs.org`, under the Android package's `/-/` folder) and
     `dist.integrity` (`sha512-<base64>` → 128-hex), downloads the tarball, checks the sha512 of every packed byte and
     unpacks the single `package/claude` entry through `AgyRelease.install(entry = "package/claude")` (limits: 512 MiB
     packed / 768 MiB unpacked) to `files/claude/claude`, executable. The digest is verified before the atomic rename;
     only the exact entry name is accepted (any path or `..` name is skipped), and a failure leaves neither the file
     nor its `.part`. The sha512 integrity comes from npm over HTTPS (the same source npm itself uses); there is no separate signature.
3. Every failure is `{ok:false, error:<code>, message:<sentence>}`: `registry_unreachable`,
   `package_metadata_unreachable`, `package_metadata_invalid`, `url_rejected`, `integrity_malformed`, `digest_mismatch`,
   `entry_missing`, `invalid_version`, `packed_too_large`, `unpacked_too_large`, `rename_failed`, `archive_http_<n>`, …
   Each sentence ends with "nothing was installed" and carries no URL, no token and no stack trace. Network reads have
   connect/read timeouts (15 s / 30–60 s).

A sector call never installs anything; only this explicit `--install` does. The node/npm package manager is not used
(the phone has no npm); the init reads and verifies the npm registry tarball itself.

## Android arm64 constraints (measured 2027-01-01 KST)

These are the reasons `--install` answers `android_native_not_published` today.

- **npm package shape.** `@anthropic-ai/claude-code@2.1.358` (latest, published 2026-12-24) is a 213 KB wrapper whose
  `bin` is `bin/claude.exe`; `install.cjs` copies a per-platform native binary from `optionalDependencies`:
  `linux-x64`, `linux-arm64` (glibc), `linux-x64-musl`, `linux-arm64-musl`, `darwin-x64/arm64`, `win32-x64/arm64`.
  None of the 592 published versions lists an Android dependency, and
  `@anthropic-ai/claude-code-linux-arm64-android` answers 404 on the registry — although `install.cjs`'s `PLATFORMS`
  table already has a `linux-arm64-android` key, so the same npm route is expected to work the day Anthropic publishes
  it. Platform packages are `os:["linux"], cpu:["arm64"], libc:["glibc"]` / `["musl"]`: Android's libc is bionic, so
  even a manual download of the linux-arm64 tarball (350 MB unpacked) would not load under Android's linker.
- **Last pure-JS release.** 2.1.112 (2026-04-16, `bin: cli.js`, 49 MB unpacked); 2.1.113 (2026-04-17) switched to the
  native wrapper. So there is no current JS build for the phone's Node either.
- **Phone Node.** The APK packages Termux `nodejs-lts 24.24.0-1` (aarch64) `bin/node` only, as `libwknode.so`; npm is
  not packaged (`runtimes/prepare.py`). `wknode.c` runs code only as `node -e CODE` (no script file, no stdin — the
  command gate must see it), and `wkfs.c` lets node start no program (so the JS CLI could not spawn `rg` or anything
  else) and write only in the work folder/HOME/tmp, leaving `.claude` untouched.
- **Executing a downloaded binary.** Android does not exec a file the app wrote; `agy` loads its binary through
  `/system/bin/linker64`. A glibc/musl ELF cannot be loaded by Android's bionic `linker64`; only a bionic (Android)
  build can use this road.
- **`agent usage --model claude*`** answers `unverified` (`no_local_usage_source`): there is no local usage read.

**UNVERIFIED_ON_DEVICE**: no Android build has been installed or run on a real phone yet; the one-shot flags
(`--print`, `--output-format text`, `--permission-mode plan`, `--model` aliases), the not-signed-in text patterns and
the sign-in path of a future Android build are written from the npm package and CLI documentation, not from a phone
run. When Anthropic publishes `@anthropic-ai/claude-code-linux-arm64-android`, the first on-device checks are: the
install result, `claude --version` through the linker, one plan-mode sector, and a signed-out run for the needs-login
line.

## Tests

- `ClaudeCommandTest` — linker argv, read-only plan mode, no `dangerously-skip-permissions`, alias map, tightened
  `isLocal` scope (bare tier words, `claude-` and `claude-foo` stay paired), option-safe brief check, credential env
  cleaning, verdicts, the needs-login line read by `AgentCliNotices` as `claude`, masking (URL, Bearer, JWT,
  `sk-ant-*`, code/state/token/verifier pairs) and that ordinary failure codes are not over-masked.
- `ClaudeReleaseTest` — the real 2.1.358 metadata shape refuses with `android_native_not_published` and a sentence
  with no URL; an Android dependency makes it `Ready`; malformed metadata refused; package URL/`integrity` parsing and
  host/path checks; `package/claude` extraction with sha512 check; the install decision path with a fake network source
  (`installFromRegistry`): no Android dependency requests only the latest metadata and opens no archive at all, a
  pinned version reads `…/claude-code/<version>`, an Android release is read, verified and installed end to end; every
  failure code has a plain sentence.
- `ClaudeDispatchTest` — non-claude refusal, Play refusal, the default `hooks_not_ready` refusal (nothing runs), a
  leading-dash brief refused `invalid_brief`, `claude_not_installed` with the `--install` hint (nothing runs or
  downloads), home-folder copy used, sector answer delivered under the sector id, needs-login line, masking, timeout,
  exception class name, shared 2-sector limit and single-process slot.
- `AgentDispatchTest` — `--install` / `--version` parsing; the routing matrix (`useLocalSector`); the `claude-*`
  reflection map and bare `claude` floor.
- `AgyReleaseTest` — unchanged default entry name still installs `antigravity`.

## Known gaps (honest)

- The Claude PreToolUse hook is not wired: `ClaudeLocal` passes `FamilyHookResult.NotReady(...)`, so on a phone a
  claude sector answers `hooks_not_ready` even if a binary were placed by hand. Wiring `wk-family-hook.sh` for a
  `claude` family and merging a settings-hook entry needs an Android Claude build to verify the hook JSON it reads.
- The phone sign-in path, the one-shot flag behaviour and the not-signed-in text of an Android build are
  `UNVERIFIED_ON_DEVICE` until a build exists (see above).
