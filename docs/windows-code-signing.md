# Windows code signing

`platform-release.yml`, job `sign-windows`, signs `wkappbot.exe`, `wkappbot-core.exe` and `wksh.exe`
(SHA-256, RFC 3161 timestamp, description `WKAppBot`, product URL) after the Windows build and before
the install check, compression, `SHA256SUMS`, the GitHub release and `publish-to-kih`. It overwrites
the `bin-win-x64` artifact, so every later job reads the signed bytes. The logic is in
`.github/scripts/sign-windows.ps1`.

Third-party DLLs keep their own signatures. No DLL of ours ships as a separate file: the core's own
assemblies are inside its single-file bundle and are covered by the signature of that file.

## Owner setup (nothing is signed until all of it is done)

1. Create the environment `release-signing` (Settings, Environments) **before** anything else.
   - Deployment branches and tags: **Selected branches and tags**, add `main`.
   - Release tags (`v*-sdk`) also request the environment. With only `main` listed, a tag release
     **stops** while a provider is set. Add the tag rule `v*-sdk` to sign tag releases.
   - Required reviewers are optional; with them every release, including the hourly one, waits.
2. Protect `main` (required review), and limit who can push `v*-sdk` tags if you add that rule.
3. Put the secrets of **one** provider in that environment (not in repository secrets):
   - `artifact-signing`: `AZURE_CLIENT_ID`, `AZURE_TENANT_ID`, `AZURE_SUBSCRIPTION_ID`,
     `ARTIFACT_SIGNING_ENDPOINT`, `ARTIFACT_SIGNING_ACCOUNT`, `ARTIFACT_SIGNING_PROFILE`.
     In Azure: add a federated credential to the app registration with subject
     `repo:kiexpert/wkappbot-sdk:environment:release-signing`, and give it the role
     *Artifact Signing Certificate Profile Signer* on the certificate profile. No client secret.
   - `esigner`: `ESIGNER_USERNAME`, `ESIGNER_PASSWORD`, `ESIGNER_TOTP_SECRET`
     (an SSL.com account with exactly one eSigner code signing certificate).
4. Last, set the **repository** variable `WINDOWS_SIGN_PROVIDER` to `artifact-signing` or `esigner`.
   Removing it turns signing off again.

## Rules

| Run | Provider not set | Provider set |
|---|---|---|
| push / schedule / dispatch on `main` | unsigned, one notice line | signed, or the release stops |
| `v*` tag | unsigned, one notice line | signed, or the release stops |
| other branch (`claude/release-*`, dispatch elsewhere) | unsigned | unsigned; these runs publish nothing |

With a provider set, a core sha that is not on core `main` is not signed and the run stops
(`workflow_dispatch` `core_ref` and `repository_dispatch` `client_payload.ref` choose the source).

The workflow has no `pull_request` or `pull_request_target` trigger, and the environment's branch rule
refuses any other ref, so a pull request or fork cannot reach the secrets.

`release.yml` (tags `v*`) is a separate path and does **not** sign.

## Install check

The job `verify win-x64` runs this on the downloaded artifact before anything is published, and the
rest of the job then runs those signed files:

```powershell
./.github/scripts/sign-windows.ps1 -Dir bin -VerifyOnly
```

On an installed copy:

```powershell
'wkappbot.exe','wkappbot-core.exe','wksh.exe' | ForEach-Object {
  $s = Get-AuthenticodeSignature $_
  if ($s.Status -ne 'Valid' -or -not $s.TimeStamperCertificate) { throw "$_ : $($s.Status)" }
}
```

## What signing changes for consumers

- Signing appends a certificate table, so every signed file has a new sha256. `SHA256SUMS`, the release
  zip, `install`/`core-fetch` and the launcher guard all hash the bytes after signing.
- The timestamp differs on every run: a rebuild of the same core is not byte-identical, so
  `publish-to-kih` commits the Windows files again even when the core did not change.
- npm packages `wkappbot-core-*` built from earlier files stay unsigned until they are rebuilt.
