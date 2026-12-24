# Platform Release pipeline (run book)

`.github/workflows/platform-release.yml` builds, verifies and releases wkappbot for every
platform from this public repo, on the free GitHub-hosted runners. The private core is cloned
with the `WKAPPBOT_CORE_PAT` secret by `.github/scripts/clone-core.sh` (token never printed).

## Build farm

This repo is the build farm for the AppBot core and launcher on every platform. Nothing deploys
unless every platform's build and verify jobs are green.

1. **Trigger.** The core repo's `.github/workflows/sdk-build-dispatch.yml` sends
   `repository_dispatch` `core-updated` with `client_payload.ref` = the pushed core sha whenever
   `csharp/` changes on main (secret `SDK_DISPATCH_PAT` there). The hourly cron here is the fallback.
2. **Resolve** (`.github/scripts/resolve-core.sh`): the ref becomes one sha that every build job
   clones, so all platforms ship the same commit. On the cron it builds only when core main differs
   from the sha kih `bin/` was last published from (the `WKAppBot@<sha>` token in the kih bin commit
   message) and `csharp/` changed between the two.
3. **Build + verify + kih harness QA** per platform (jobs below).
4. **Deploy:** `publish-to-kih` on every green run of `main` (dispatch, cron, push) or a tag; a
   `v*-sdk` tag also cuts the GitHub release. One kih commit per run:
   `bin: platform binaries from WKAppBot@<sha>` with the run URL in the body.
5. **Concurrency:** one run per core ref; two core pushes queue rather than race.

## Jobs

| Job | Runner | What |
|---|---|---|
| build linux-x64 | ubuntu-latest | `dotnet publish core/csharp/src/WKAppBot.CLI.Linux -r linux-x64 --self-contained -p:PublishSingleFile=true` |
| build osx-arm64, osx-x64 | macos-latest | same project, `-r osx-arm64` / `-r osx-x64` |
| build win-x64 | windows-latest | `WKAppBot.CLI` -> `wkappbot-core.exe`; this repo's `WKAppBot.Launcher` -> `wkappbot.exe` |
| build + smoke browser-wasm (ADVISORY) | ubuntu-latest | continue-on-error, outside the needs of checksums / publish-to-kih / release; `dotnet publish core/csharp/src/WKAppBot.Wasm -c Release` (no wasm-tools workload); bundle = `wwwroot` (`index.html`, `main.js`, `a11y.js`, `cdp.js`, `_framework/`); `node tools/wasm-smoke/run.mjs <publishDir>/wwwroot` RESULT PASS and `node tools/wasm-smoke/v1-selftest.mjs` 11/11; artifact `wasm-bundle`. kih `bin/wasm/` publish is the next step. |
| verify (x4) | native runner | Linux / macOS: `install.sh` from the artifact (checksum-verified), then `.github/scripts/portable-smoke.sh` (`--version`, `help`, `skill read on-load` against a seeded skills dir, `skill list`, Hangul file round-trip). osx-x64 runs under Rosetta 2. Windows: core `--version` and `skill read on-load` (120 s budget each), launcher file version. |
| SHA256SUMS | ubuntu-latest | `wkappbot-core.exe` over 100 MB is shipped as `wkappbot-core.exe.xz`; sums for all assets; artifact `release-assets` |
| release | ubuntu-latest | every green run on `main` publishes or refreshes `v<core X.Y.N>-sdk` (marked latest, so `releases/latest/download/<asset>` installers get the newest core); a `v*-sdk` tag push releases that tag. Notes = the CHANGELOG section, else a farm-build note. A release that already holds its files is not changed (see below) |
| resolve | ubuntu-latest | ref -> one core sha; cron decides whether anything changed; full core clone -> `.github/scripts/core-patch.sh` computes the patch ONCE with the core rule (bump = newest commit changing the `<WKAppBotBaseVersion>X.Y</WKAppBotBaseVersion>` line in `csharp/Directory.Build.props`; patch = `git rev-list --count bump..HEAD -- '*.cs' '*.csproj' '*.props' '*.yaml'`) and every core build gets it as env `WKAPPBOT_PATCH` and `-p:WKAppBotPatch`; each verify job REQUIRES `--version` to end in that patch |
| publish-to-kih | ubuntu-latest | green run on `main` (push, dispatch or cron) or a tag; FAILS (red row, nothing published) while `KIH_PUSH_PAT` is unset: `.github/scripts/publish-to-kih.sh` runs kih `tools/wk-bin-acquire.sh publish` per changed binary (`WK_BIN_NO_PUSH=1`), then one `git push origin HEAD:main` with a rebase-retry loop. Unchanged binaries (sha256 equal to the MANIFEST row; the Windows core compared decompressed) make no commit. |

Every verify job also clones kih (`KIH_PUSH_PAT`) and runs `tools/wk-harness-qa.sh --quick --json`
with `WKAPPBOT_CORE` pointing at the binary under test (`.github/scripts/kih-harness-qa.sh`;
exit 0 pass, 1 fail, 2 cannot evaluate).

Any red job stops the release.

## Asset names are a contract

`wkappbot-linux-x64`, `wkappbot-osx-arm64`, `wkappbot-osx-x64`, `wkappbot.exe`,
`wkappbot-core.exe` (or `.xz`), `SHA256SUMS`. `install.sh` and the kih acquirer download
`releases/latest/download/<name>`; renaming one breaks every installer.

## Secrets

- `WKAPPBOT_CORE_PAT`: read access to the private core repo.
- `KIH_PUSH_PAT`: fine-grained token, Contents read/write on `kiexpert/wkappbot-kih` only.
  `gh secret set KIH_PUSH_PAT --repo kiexpert/wkappbot-sdk` (paste the token at the prompt).

## Triggers

- `workflow_dispatch` with input `core_ref` (default `main`). GitHub only offers this once the
  workflow file is on the default branch.
- `repository_dispatch` type `core-updated`, `client_payload.ref` = core ref.
- push of a `v*-sdk` tag: full run plus release.
- push to `main` or `claude/release-*` touching the pipeline files: build + verify (main also publishes to kih).
- hourly cron (`17 * * * *`, default branch only): builds only when the core moved (see Build farm).

`repository_dispatch`, cron and `workflow_dispatch` run the workflow file from the default branch,
so none of them works until `platform-release.yml` is on `main`.

## Run it

```bash
gh workflow run platform-release.yml --repo kiexpert/wkappbot-sdk -f core_ref=main
gh api repos/kiexpert/wkappbot-sdk/dispatches -f event_type=core-updated -F 'client_payload[ref]=main'
git tag -a vX.Y.Z-sdk -m "WKAppBot vX.Y.Z-sdk" && git push origin vX.Y.Z-sdk
```

Check a run: `gh api repos/kiexpert/wkappbot-sdk/actions/runs/<id>/jobs -q '.jobs[]|.name+" "+.conclusion'`.
The SHA256SUMS lines are printed in the `SHA256SUMS` job log and its step summary.

## Known

- The Linux / macOS build is the minimal CLI (`skill`, `file`, `suggest`, `version`), and its
  `--version` says `linux-minimal` on macOS too (core-side label).
- `release.yml` is the old Windows-only release, kept for manual dispatch only.

## A published release does not change

`.github/scripts/release-upload.sh` does every upload of this pipeline and of `release-portable-assets.yml`,
and the log says which of these happened:

- **SKIP**: the release already holds its files (its `SHA256SUMS` lists them and every line matches an asset).
  Nothing is uploaded. This is what scheduled, dispatch and push runs do for a tag that is already out.
- **not complete**: a new or partly uploaded release gets the whole set of one build.
- **REPLACE**: only a manual run started with the input `replace` = true overwrites a complete release.

`SHA256SUMS` is removed before any file changes and uploaded last. While files are changing there is no
`SHA256SUMS`, so an installer refuses them instead of seeing sums that do not match.

`release.yml` (tags `v*`) uploads with its own commands and does not follow these rules.

One job at a time writes a tag (`concurrency` on the `release` job, one group per tag): a second run waits and
then skips. `publish-to-kih` runs after it and commits only the bytes the release's `SHA256SUMS` lists; where
this run's build differs (a later run of a released tag), it takes the released file.

## Cancelling and skipping
- A newer push to main cancels only the build jobs of an older run. A run that reached `publish GitHub release` finishes.
- A push to main whose version is already released in full stops after `resolve core sha`. To build it again (for example
  to re-run the company-install test and mark it latest), start the workflow by hand.
