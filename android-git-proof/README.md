# Android built-in Git proof

CI-only technical proof. It cross-compiles [libgit2 1.9.7](https://github.com/libgit2/libgit2/releases/tag/v1.9.7) with the NDK, statically links it into a fixture-sized probe and checks ARM64/x86-64 Bionic binary metadata. On an Android API 34 x86-64 emulator it reads status, the last commit, and an unstaged diff from a synthetic local repository, with HOME unset, and checks that file hashes remain identical. The host Git binary only generates the test fixture and is never copied to or run on Android.

This is not an APK feature, a Git CLI replacement, an MCP tool, or a release. It accepts no target path, URL, credentials or caller arguments. HTTPS and SSH support are disabled and there is no transport entry point. Before APK integration, route typed, allowed `wkappbot git` verbs through the existing Android harness to an in-app native library scoped to an app-owned repository. Do not redirect `exec git` or run an external process. Production scope, permission tests, upstream license notices, packaging and ARM64 runtime checks remain follow-up work.

## Debug APK pilot
This draft also packages a JNI library only when the debug build is explicitly passed
`-PwkGitPilotLibDir=/absolute/path/to/per-ABI-libraries`. CI uses `wkGitPilotProof=true`
for its test instrumentation. The existing WKAppBot CLI accepts exactly `git status`,
`git log` (HEAD only), or `git diff` (unstaged only) after the command gate; it accepts
no working directory, arbitrary path, remote or credentials. Only CI seeds a synthetic
checkout in the app's no-backup sandbox, and verifies hashes across the actual authenticated
requests. There is no APK release, user repository import, external Git or exec forwarding.
