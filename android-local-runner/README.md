# WKAppBot Android local runner prototype

Separate APK/UID on purpose: the companion does not share WKAppBot credentials,
files, accessibility grant, or network permission. No service, receiver, app link,
MCP route, installer permission, downloads, root, or Intent-based command execution.
Only a button in the on-device UI triggers execution. Use only commands you trust.

- `sh / Toybox` uses the Android system binaries at their absolute paths, not GNU Bash.
- First run creates the private `files/work` directory. Later runs reuse it. No executable
  is copied to writable storage and no installation prompt is raised for the system tools.
- Output is capped, the conventional command process group is timed, and stdin is closed.
  This is not an adversarial code sandbox: scripts can still modify this companion's files,
  and the deadline is not a guarantee against intentionally detached descendants.
- Shared Documents is not a raw working directory. A later integration may explicitly
  import a selected document with the system picker, run from the private workspace, and
  export a chosen result; no blanket storage permission.
- Python and PowerShell are not included. For future runtimes use a versioned signed Android
  package/companion built for the supported ABI, with only bundled data initialized on first
  use. Do not execute binaries fetched into writable app storage or provision tooling silently.
  Signed companion install/updates require Android's own confirmation.

The build pins wkappbot-code 1.0.19 and verifies both the npm archive and the embedded
hook digest. Android calls the real shell PreToolUse hook before a command and refuses
if no clean verdict is received. This first stage is the Bash/sh risk-floor arm only,
not the full JavaScript/PowerShell harness or a boundary against untrusted scripts.
The Android WKAppBot QuickJS core is still in its separate host process; no fake core
command or new cross-app/remote bridge is provided by this prototype.

Draft only. Not part of the production WKAppBot build and not released.
