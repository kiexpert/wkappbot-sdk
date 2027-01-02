# Changelog

All notable changes to WKAppBot SDK are documented here.
Format follows [Keep a Changelog](https://keepachangelog.com/en/1.0.0/).

## [Unreleased]

### Android AppBot: exec gh / GitHub tool fixes

- `exec gh` JSON stays valid JSON under the output budget: `wkappbot_cli exec gh ... --json|--jq|--template` and `gh api` get a 48,000-byte default (`OutputBudget.GH_JSON_DEFAULT`, measured: `pr list --json` with 30 rows was 6,453 B and lost its tail at 6,000); an explicit `budget`/`keep` still wins. When an exec result is still cut, each stream of the command envelope is trimmed on its own: JSON `stdout` keeps its syntax with the core's cut marker, plain text gets the budget footer, and `stdoutTruncated`/`stderrTruncated` become `true` (they used to stay `false` while `stdout` was cut mid-string).
- `wkappbot_cli` answers common input mistakes with the exact shape: `{"argv":[...]}` names `args`; `{"args":"git status"}` names `{"args":["git","status"]}`; `{"args":["core","status"]}` points to the `core_status` MCP tool.
- `wkappbot git status` prints `refreshState: "not_needed"` with `refreshNote` when `signInLasts` is `never_expires` (it printed `missing` beside `never_expires` and read as a sign-in about to lapse).
- Four pending `github_*` writes are implemented: `github_add_issue_labels`, `github_remove_issue_label`, `github_update_issue_comment`, `github_reply_to_review_comment` (25 placeholders remain); the comment-skill rule covers the two comment writes.
- `docs/guide/android-exec-gh.md` documents the budget, `--body-file` with base64-written work-folder files, the `git status` fields, the pending `github_*` list and monitoring without the container `gh`.
- Payload text of a typed command is no longer read as shell syntax by the harness: `CommandPayload` masks the content of `git file-write`/`file-edit`/`commit`, `exec gh` text flags (`--body`, `--title`, `--notes`, `--comment`, and `-b`/`-t`/`-n` where they mean body/title/notes, attached or not), `gh api` field values whose key is payload text (`-f body=...`), and the text fields of a GitHub write body (inline review comments only at each `body` leaf) before the command line is judged; every command word, flag, path, GraphQL field, `force` and comment `path`/`line` stays. A file or comment with more than ten `{a, b}` groups used to be refused with "a brace expansion too large to read" (live: a 1 KB `exec gh pr edit --body` with twelve `{a,b}` groups refused, the same body without them ran).
- `exec gh` socket answer robustness (`ExecGhGateway`/`ExecGhSocket`): a GET/HEAD whose connection fails is tried once more (a write is never sent twice); an answer body that breaks while it is read becomes a 502 JSON answer naming the host and failure instead of a bare `read unix .../gh.sock: read:`; the read-ahead is 4 MiB and a `text/event-stream` answer still streams as it arrives; the socket keeps accepting after a transient accept error, a silent connection times out after 15 s, and the HTTP timeouts (8 s connect, 22 s read) now sit under the 30 s `exec` cap so the answer can come back before the hard stop.
- `exec gh` answers `unable to find git executable in PATH` with a note: `gh pr create` cannot open a pull request without git — use `exec gh api -X POST repos/OWNER/REPO/pulls -f title=... -f head=BRANCH -f base=main -F body=@pr-body.md`.
- `wkappbot git`: help names `status` and `use OWNER/REPO`; `git status` adds the selected `branch`; an oversized text is named with its size and the 1 MiB limit; `file-edit` says before the native edit whether OLD is empty, the file is missing, OLD was not found, or OLD matches more than once (`OwnerGitEdit`).
- Eleven more pending `github_*` writes are implemented (14 placeholders remain): `github_update_review_comment`, `github_add_issue_assignees`, `github_remove_issue_assignees`, `github_lock_issue_conversation`, `github_unlock_issue_conversation`, and the six reaction writes (`github_add_reaction_to_issue_comment`, `github_add_reaction_to_pr`, `github_add_reaction_to_pr_review_comment`, `github_remove_reaction_from_issue_comment`, `github_remove_reaction_from_pr`, `github_remove_reaction_from_pr_review_comment`); each has its typed `gh api` round trip in `GhShape` and the comment-skill rule covers `github_update_review_comment`. Two release reads are added beyond the connector's names: `github_list_releases` and `github_get_release` (latest or by tag).

### Android AppBot: pure-token wkhush syllable decoder host (.wkdec)

- The shipped `wkhush_only` dictation path can decode its own wkhush acoustic tokens into Hangul syllables through a host that **installs, verifies, calls and reports only**: strict `.wkdec` package and release-pin verification (`wkhush-decoder-release/1`), a canonical closed manifest, an atomic install root (`state.json`, monotonic high-water mark, verified `last_good` fallback/rollback, `incoming/` pickup), and a JNI contract to the private core decoder (`libwk_shorthand_jni.so`, `wkhush-decoder-abi/1`). Decoded syllables become the live row text and the archived final (`finals` counts them). No external ASR, sentence LM, dictionary or corrector is called.
- With no package installed (or a refused/corrupt one, or an unwritable disk — every failure is a fixed-code refusal, never a crash) the path is unchanged: no text, no final, no fallback model. Crash-orphaned package folders above the high-water mark and stale staging folders are removed before the next install. `dictation_status` reports `decoder_status` (state, package version, gallery label/ref counts, final counters `wkhush_decoded_syllables` / `wkhush_blank_spans` / `wkhush_tied_spans` / `wkhush_exact_spans` and the separate `preview_decoded_syllables`); the diagnostic is MCP JSON only.
- A package is dropped in the app-private `wkhush-decoder/incoming/` folder (`package.wkdec` + `release.json`) and is installed at the next capture start. See `android-appbot/docs/dictation-wkhush-decoder-host.md`. With no reject radius set, non-speech sound that is not an exact tie can decode to its nearest label: measure silence/noise output before placing a real package on a phone.

### Android AppBot: session transcripts keep up with the calls

- The guard that judges each call reads only the tail of the session file (the last rows), not the whole file: a call is no longer slowed down by a session that grew to its 5 MB limit, and the read no longer races a row still being appended.
- A restart (or a lost active file) finds the previous row's uuid by the same tail read, and resumes the parent chain from the highest-numbered rotation (`<sessionId>.10.jsonl` after `.9.jsonl`, compared as a number instead of by file name).
- A tool that throws now answers with an `is_error` tool result (`internal error: <Type> (outcome unknown; check state before retrying)`) instead of closing the connection, and its `tool_result` row is recorded, so the transcript keeps a matched `tool_use` / `tool_result` pair. Any other method that throws answers a JSON-RPC `-32603` error, a notification gets no reply, and `Error`s (out of memory and the like) still propagate as before.
- One owner-sidecar lookup per written row (the effective session id was resolved three times per row).

### Android AppBot: AI bell nudge trigger and subscribe after a file receipt

- An `ai_send` message queued for a followed AI conversation now reaches the bell nudge path (`AiMailbox.onSent` -> `NoticeFollow` -> `AiBellNudge.onNotice`), so an unanswered message is nudged without waiting for the app to come to the front.
- The bell nudge has no switch and no per-app block list: it is always active (the `ai_bell_nudge` setting, its owner-only `app_settings_set`/`app_settings_get` entry, the AppBot settings card and the bell-nudge-only `SKIP_SENSITIVE_APP` / `looksFinancial` refusal are removed). The WKADB browser's own finance-app boundary and the skills-lock pairing switch are unchanged.
- A `🔔` in the target input is treated as the bell only when AppBot's own write was read back there (`BellOwnership`): a lone `🔔` the owner typed is the owner's draft and is never sent or erased.
- A fresh MCP session that passes the skills lock by the opt-in pairing receipt or the AI app's sealed session-file receipt is no longer locked out of the subscribe step: it is not refused for the subscribe call, and when it calls `ai_recv` itself that call is credited and `NoticeFollow.follow(detect = true)` registers its follow target (the bell nudge's wake target). `McpActionGate.readSatisfied` is the credited-subscribe condition; `onloadRead` keeps meaning the session's own read, so a session that read in-session still owes the subscribe call.

### Android AppBot: recorded flows

- `flow save NAME --last N` turns what was just done into a `.flow` file; `flow run NAME` does it again on the phone with no model, stops at the first step that does not fit, asks for password blanks each time, and needs `--confirm` for a send, pay or delete step.

### Android AppBot: exec wkhippo (read-only)

- `exec wkhippo help | stats | list | search` is bundled in the APK (runtimes/bin/wkhippo -> libwkhippo.so -> HippoBroker -> HippoCore) and needs no separate install. It is the phone's read-only reader of the app's recorded session files (files/sessions, the files with an owner sidecar); every other verb is refused, and it writes, fetches and starts nothing. The desktop `bin/wkhippo.sh` is a PowerShell wkwrap shim and cannot run on Android.

### Android AppBot: python3 modules

- `import subprocess`, `asyncio`, `venv` and `sqlite3` work on the phone.
- `subprocess.run`, `check_output`, `Popen` with `communicate` and `asyncio.create_subprocess_exec` run programs through the app's command gate.

### Android AppBot: in-app browser

- `browser_eval` / `cdp eval` of an expression that returns a promise answers what it settles to (10 s at most), not `{}`.
- `cdp close --tab N` closes a numbered tab. A tab being worked in is no longer the one recycled when all are taken.
- `cdp open` in a numbered tab waits for the page and reports its title or why it failed; a redirect is reported; two opens on one tab no longer take each other's answers.
- A click or type that matches nothing, and JavaScript that throws, now answer `ok:false` with the reason instead of `ok:true`.

### Android AppBot: background jobs

- A `setsid` or `nohup` job started as the last thing of an `exec` call is no longer killed by the end-of-call cleanup when it is still starting.
- Below Android 14, a background job that was still starting when its call ended could keep running; it now ends with the call.

### Android AppBot

- Home's "최근 사용" activity cards are now one vertical, live re-sorted feed like the dictation box: session cards and browser tabs (slot 1..9) are direct items of the home list (stable key + `animateItem`), newest activity on top. A session is one card per `session:<pairing scope>:<client>:<id>` (the authenticated pairing's one-way scope, the client folder, and the client's own `claudeSessionId` when sent, else the hashed MCP session number) so one conversation stays one card across MCP reconnects while another pairing with the same client/session strings stays a separate card, and an initialize-only connection with no tool call is never a card (no orphan/empty session cards). The owner-notice target follows only the newest authenticated connection generation (assigned when the MCP session number is issued, persisted with it, and restored conservatively at generation 0 from a legacy line) and is verified against the mailbox seat's owner/session at send time (a stale, replaced or discarded seat is refused with no fallback). Internal identifiers stay whole (no display-sanitizer cut) and key parts are losslessly percent-encoded. Any successful `browser_*` call on a slot now counts as that tab's activity. Single tap pins a card on top for 5 seconds (re-tap, another tap or the timeout releases it); double tap opens the full-screen view: the slot's browser, or a session intervention screen whose bottom notice box sends a message to that exact session through the existing `AiMailbox` owner path (blank text blocked, success/failure shown). No new switch or app restriction.
- The home tab row no longer crashes with `IndexOutOfBoundsException: Index 3 out of bounds for length 3` (Material3 `ScrollableTabRow`) when a browser tab moves between the owner's and the AI's groups as the app loses and regains focus: the strip is a plain scrolling row and selection follows the tab id, not the row slot.
- Accessibility tree reads (`a11y_tree`, `a11y_find`, `a11y_click` by text, `a11y_type`, `a11y_snapshot`, `a11y_inspect`, `a11y_window_tree`) no longer stop at a fixed depth (32 / 40 / 24), so a labelled control behind 36-60+ Compose / WebView wrapper panes is reached. Each walk is bounded by its existing node budget and now also skips a node it has already visited; `a11y_window_tree` `maxDepth` accepts 0-600 with default 600 (the node budget is the real bound).
- A connection from outside the phone subscribes to phone notices once, after its on-load read (`ai_recv {"timeoutMs":0}`); until then other phone tools answer with a refusal that names this call. If the Claude or ChatGPT app is in front with the conversation when the call arrives, a later notice can wake it; a box with text in it is never touched.
- The shipped OpenSSH is 10.7p2. Its `ssh-keygen` creates ECDSA P-384 keys by default, so the phone's `ssh` offers `id_ecdsa` as well as `id_ed25519`; host and user names typed on the command line may no longer contain `* ? [ ]`.
- `exec gh ...` now carries the saved Owner Git sign-in: the token never enters a child process: the bundled gh holds a placeholder and talks to a socket of the app, which adds the token (renewed first through the existing sign-in refresh when it is due) for GitHub's API hosts and answers only that gh process. Downloads and logs still work (other hosts get no sign-in); a command that starts `git` does not; `GH_TOKEN` / `GITHUB_TOKEN` are removed from every other launch (`exec bash -c`, `sh`, `python3`, `node`, wasm); `gh auth token`, `gh auth status --show-token`, `gh auth git-credential`, `gh auth setup-git`, `gh auth login` and `gh auth refresh` are refused before the token is resolved, and a missing or expired sign-in answers a fixed code with no token injected.
- `exec gh` needs the same owner approval as the `github_*` tools: without it gh gets no sign-in, and a command that could carry the sign-in and is not known to only read (merge, release create, secret set, issue and pull request writes, a POST `api` call) asks the owner on the phone. Alias, config, extension and other words that never get the sign-in ask nobody. With the sign-in, gh runs in a private empty home with no other program on `PATH`, delete commands and GraphQL mutations are refused, and the token is masked in output.
- `exec bash -c` / `exec sh -c` run on the APK's own shell (`wksh`) on Android 14 and later, after a short self-check at app start; older phones keep `/system/bin/sh`. Every answer names the shell (`shell`, `shellReason`), and `core_status` reports it. The time limit and the end of a call now end the processes the call started; `nohup` and `setsid` jobs keep running.
- HOME of `exec`, `python3` and `node` is `files/work/home`.
- A command still running after 12 seconds answers with a `task_id` to read with `task_status`, instead of failing with a gateway 502.
- `a11y_inspect` stays within its `budget` and keeps named and actionable nodes instead of empty panes.
- `skill read`, `skill search`, `skill list` and `reflex` answer within a `budget` when one is given.
- `core_status` carries a read-only `precheck` block: process facts (pid, process name, version name/code, Play flag, ABIs, heap and device memory, process uptime and start time), bundled runtime file availability (`libwkcli`, `libwkhippo`, `wksh`, Python, Node, bundled `gh`, `wkhush`), child-process counts (waiting runtimes, background tasks, python3-requested programs), permission and overlay state (accessibility service, overlay permission, notification permission, Shizuku installed, battery optimization), AI mailbox counts (recipients, live receive leases, whether any wake target is set, queued messages), the skills-lock list version, the Owner Git login state word (`enrolled` / `expired` / `none`) and the screen metadata: display IDs, the focused window (`focusedPackage`, `focusedWindowId`, `displayId`), the input-method window when it is up (`imeVisible`, `imePackage`, `imeBounds`), and a `changes` summary of focus changes and keyboard show/hide, bounds and package changes seen across snapshots. Counts and booleans only: no token, session id, message text, recipient id, wake target, input text, keyboard suggestion or password is reported.

### wkappbot-code (npm) 0.3.56 and 0.3.57

The SDK launcher and core versions are unchanged (7.11.0-sdk); this entry covers the `wkappbot-code` npm package published from this repository's `npm-publish-wkappbot-code` workflow.

**0.3.57 (2026-11-24)**
- Uninstall finishes cleanly on Windows, macOS and Linux even while the first-use setup is still running: it finds the detached setup worker by its command line when no record exists, waits for it, and only then ends a leftover.
- The Windows process query used by the uninstall runs in a filled Windows environment through one process runner; an empty query now names its cause (error code, exit status or signal).
- Uninstall removes the `wkroot` and `wkpush` copies a Git Bash install leaves in the link folder; a `wkroot` or `wkpush` file of your own stays.
- Python acquisition on Windows takes its environment from the caller, so its PowerShell calls are testable and use the absolute Windows PowerShell path.
- Proof: Harness QA run 45317448699 read every harness leg green (Windows and macOS opencode-e2e `PASS u1-uninstall -- rc 0, state identical to before install`, 16/16).

**0.3.56 (2026-11-23)**
- A first-use finish waiting on the setup lock can no longer reinstall after an uninstall (the uninstall leaves a mark).
- The setup worker no longer keeps the parent's copy of `postinstall.log` open, so the OpenCode host cannot pin the log and block its removal.

---

## [7.14.386-sdk] - 2026-12-30

### Fixed

- A git call that waits on an Eye which does not answer now ends after 30 seconds, instead of waiting without end, and says the command was most likely not started.
- Words such as "usage limit" typed in wkchat no longer end the session.
- `CMD --help` answered by the Eye prints the help and exits 0, and later commands keep their output.
- A skill marked private stays private after an edit, and its tags and requirements survive edits.
- In the built-in shell (`wksh`), `[[ ]]` with `=~` and repeated groups, `$HOME` and `$USER` answer as in bash.
- `kill %1` right after `cmd &` succeeds, as in bash.

### Known issues

- An already started spare core sends no acknowledgement, so a git call through it still waits as before.

---

## [7.14.328-sdk] - 2026-12-28

### Fixed

- `file edit` with a multi-line `--old-string` no longer removes the blanks outside the match.
- `eye stop` ends the background Eye on macOS and returns once it is really gone.
- The built-in shell (`wksh`) reads and runs a script one complete command at a time, as bash does, so a command can change how the lines after it are read.
- `wksh`: a write that fails, for example on a full disk, prints one line and returns non-zero instead of ending in an exception.
- `wksh`: `sort` says why a file cannot be read, and process substitution names the command that failed.

## [7.14.310-sdk] - 2026-12-26

### Fixed

- **In wksh, commands that write to the same redirected file at the same time keep all their output.** Parts of a pipeline, background jobs, or a second `>>` on one file could lose output or leave NUL bytes in it. 7.14.309 has this fault.
- **On Windows, `rg` and a screenshot or inspection sent to standard output reach the caller when the Eye answers them.** This was a known limit of 7.14.309.
- **Only one Eye starts at a time**, also when several commands ask for it at once.
- **wksh file name patterns work in any part of a path**, for example `*/../*.c`, and `LINENO` gives the line number.
- **A command wksh refuses ends the script** instead of going on with the next line.
- **`wait` in wksh forgets a finished background job as bash does**, and `wc` no longer pads its columns for a plain file.

### Changed

- **The Eye uses less memory while it is idle.**
- **An error on opening a redirected file uses the system's words**, and a redirection no longer takes a file lock.

### Known issues

- A group that mixes a process substitution with a redirected file, such as `{ cat <(echo p); echo b; } > file`, can hang on rare runs (12 of 2000 in a test).
- `exec 3</dev/null; echo hi >&3` returns 0; bash returns 1.
- On macOS, `cut -c`, `uniq -s` and `uniq -w` count bytes where the system's tools count characters, and `wc -w`, `wc -m` and `${#x}` can count differently from bash on text that is not UTF-8.

---

## [7.14.309-sdk] - 2026-12-26

### Added

- **Flows on the desktop: do it once, run it again without a model.** `wkappbot flow save NAME --last N` turns the last changing commands into an editable file, and `flow run NAME` replays it: it waits for each target, stops at the first step that does not fit and says how to go on. Passwords and values that look like keys or tokens are saved as blanks and asked for at run time. A step that sends, pays, signs, deletes or closes needs `--confirm`, and a file that was not saved on this machine is shown first.
- **A journal for `flow save`**: successful changing commands are kept per session, without secrets, at most 500 steps, and removed after two quiet days.
- **`cdp snapshot`** prints a page as a short tree with references such as `e23`. `cdp click e23`, `cdp type e23 TEXT`, or `--role` and `--name` with `--wait`, act on that element and nothing else. A reference from a page that has changed is refused. A word like `e23` after `cdp click` or `cdp type` is now read as a reference.
- **Browser control on Linux and macOS** (`cdp open`, `tabs`, `navigate`, `click`, `type`, `snapshot`, `close`), with its own browser profile. Flows and browser control have had limited testing on macOS.

### Changed

- **`a11y type` and `a11y hotkey` send keys or paste only when the target has the front and the keyboard.** Otherwise nothing is sent (`NOT SENT`), the clipboard is put back, and the output names the window that has the front.
- **Another program's ordinary window over the target no longer stops a focusless action.** The target's own popups and always-on-top windows still do.
- **Text typed with `a11y type` and `a11y set-value` is no longer written to logs**, only its length, and the read-back shows the length and whether it matched. `--stdin` takes the text from a pipe. `cdp type` text is still logged.
- **`declare -p NAME` and `typeset -p NAME` in wksh print only the named variables**, no longer every variable of the environment, and an unknown name answers "not found" with exit code 1, as in bash.

### Fixed

- **A script without a `#!` line runs in wksh as it does in bash.** A program that cannot be started now says why and ends with the status bash gives, instead of 127 with no message.
- **wksh pipelines end when their reader leaves**, as in bash: for example a long `seq` through `uniq` into `head`, and a process substitution read only in part. On macOS a reader that leaves no longer ends the whole shell.
- **Ending a background job by number (`kill %1`) works while its program is still starting.**
- **On Windows with a non-UTF-8 system code page (for example Korean), commands answered by the Eye return their output again.** Known limit on Windows: answered by the Eye, `rg`, and a screenshot or inspection sent to standard output, may not reach the caller.
- **`eye tick` right after `eye stop` brings the Eye up** (Linux and macOS), and a failed start names its reason.
- **A command answered by the Eye no longer ends before its last output**, and a command that fails early still answers its caller.
- **On Windows, a failed `skill` call answered without the Eye ends with the same result line** as one answered through it.
- **After `cd` into a linked folder, wksh opens `../x` from the folder the link leads to, as bash does** (Linux and macOS): `cat ../x`, `> ../x`, `sed -i ../x` and `../*` took the link's parent before. `pwd` still shows the name you went in by, and `pwd -P` the real folder; `readlink -f` follows the same rule. Windows is unchanged.
- **On macOS, `mkdir -p` no longer leaves the parent folders it makes unreadable to their owner.** This includes `mkdir -p` through `../` after `cd` into a linked folder.

---

## [7.14.181-sdk] - 2026-12-25

### Fixed

- **The zoom highlight of a click no longer swallows the press** it is drawn over.
- **A click that was sent exits 0** also when nothing changes in its window; a line says it is unverified.
- **The MCP answer to such a click carries `_meta.unverified`.** A click that nothing compared (browser, `--count`, no before-snapshot, `--repeat`'s further presses) says "sent, not checked" and carries `_meta.checked=false`.
- **`toggle`, `select`, `expand` and `collapse` with no change seen** still fail, and say the press was sent and to check the state first.
- **`a11y dblclick` works**, `--dbl` presses twice on an element without a window handle, and `--dbl`/`--right` reach the browser path.
- **`--fl` presses an element without a window handle through its accessibility pattern**, or says there is no such road and fails.
- **`a11y invoke` falls back to one focusless click** when the element offers no invoke; after an invoke that may have acted it presses nothing.

---

## [7.14.174-sdk] - 2026-12-25

### Fixed

- **A plain `a11y click` could press twice; now it presses once.** Without `--dbl` or `--right` it could also right-click.
- **A click that may already have landed is not sent again.** The browser click stops and says to check the page, and it no longer clicks past a needed approval.
- **`--repeat` acts only on dialogs that appear after the action**, each once, only to click or invoke, and never in the middle of a dialog that lacks the named element.
- **Nothing runs with administrator rights unless `--sudo` asks for it**, and a command typed in an elevated console keeps that console's rights. A refusal that is already certain is said before the rights question.
- **The administrator Eye shows a gold border.**
- **`eye start` returns** once the Eye answers, also when its output is captured.
- **A command that reads no input leaves it alone**, so a `while read` loop that calls `wkappbot.exe` runs for every line.
- **Piped text is added as an argument only for `ask`, `agent <ai>` and `speak` with no text.**
- **`exec` and `run` pass waiting input to the program.** Such a call runs outside the Eye, and `--only-eye` refuses it. An empty or silent input stays with the Eye.
  - Limit: input that first arrives more than 50 ms after the command starts is not passed on. Carrying input to the Eye is next.
- **`skill read` shows the title** through `wkappbot.exe`, and a skill that moved into its repository no longer prints "Load failed".

---

## [7.14.172-sdk] - 2026-12-24

### Fixed

- **An option before the command no longer lands in a file.** `wkappbot --timeout 60 file write P` wrote to a file named `60` and exited 0; `file read` read it. Options may now stand before the command in both spellings (`--timeout 60`, `--timeout=60`); an unknown one, or a bad value, is refused and nothing runs. `eye stop` behind an option stops the Eye.
- **A command that may already have run is not run again.** If the Eye leaves before it confirms, the call ends with exit 76 and says to check before repeating. Only a few verified read-only commands are repeated.
- **`--only-eye` never runs a command without the Eye.** It refuses with the reason.
- **`-h`, `--help` and `--regression` given as text reach the command** on Windows (`file write P --text -h` printed help and wrote nothing). `--help` through `wkappbot.exe` exits 0.
- **Skill merges keep one step per edited step** instead of two copies that grow.
- **`eye stop` waits for the Eye that answers**, also after a hand-over.
- **The administrator proxy serves only WKAppBot itself, for the project the question was answered for.** This narrows who can use it, but it is no wall against hostile code that is already running as the same user. A folder with no project marker shares the program folder's project. A command without `--sudo` that the Eye used to forward for an elevated window now asks for `--sudo`.

---

## [7.14.171-sdk] - 2026-12-24

### Fixed

- The Windows shell that runs `bash` no longer changes text that is not UTF-8 when it reads, counts, matches or passes it on, and converts Unix-style paths for Windows programs as Git Bash does. Traps run on `kill` of the shell itself.
- A failed tool call through the Eye's MCP server says why instead of answering with an empty error.
- On Linux and macOS, `--help` and `-h` after `skill`, `file`, `suggest` or `eye` only print help; before, `skill install --help` ran the install there. Windows already printed help.

### Known limits

- Bytes that are not UTF-8 arrive already changed when another Git Bash starts the shell, and file names that are not UTF-8 are refused by name.
- Where the Windows shell cannot behave as Git Bash does, it now stops with an error naming the feature, for example listing jobs that have finished.

---

## [7.14.170-sdk] - 2026-12-24

### Fixed

- `eye shutdown` returns when the Eye is gone; a running command finishes and keeps its exit code. If the Eye is still there the output says `STILL THERE` and the exit code is 3.
- Administrator Eye: the new Eye takes over at once and a running command is not cut.
- A command still running after 60 seconds is no longer lost on an update or hand-over. The launcher sets no time limit of its own on a command the Eye has; when your own `--timeout` ends the wait, the command goes on and the message names the file that receives the rest of its output and its exit code.
- `grap` run through the Eye ends.

---

## [7.14.162-sdk] - 2026-12-24

### Fixed

- The Eye stays on screen: it starts in the top right corner of the screen and comes back when it was pushed off it, also at 125 % and 150 % scaling.
- A command that runs inside the Eye can no longer close the Eye; if the Eye does go away, the reason is written to `%TEMP%\wkappbot-eye-exit.log`.
- An update no longer leaves waiting helper processes of the previous Eye behind.

### Known issues (fixes are planned for the next release)

- A command that is still running for more than 60 seconds when an update arrives can lose its result.
- `grap` or `grap --help` run through the Eye does not end.

---

## [7.14.160-sdk] - 2026-12-24

### Fixed

- An update now really ends on the new Eye. Commands that are still running finish first.
- Consoles and chats stay open across the update.

### Changed

- The Eye goes to the top right corner when its window is gone, follows a window that moves, and is half transparent while it lies over another window.
- `wkappbot eye stop` stops the Eye.

### Known issues

- Two waiting helper processes can stay after an update.
- A command or MCP session that is running during this one update from an older release can be interrupted.
- One Eye exit seen on an earlier test build is unexplained. The Eye now writes the reason to `%TEMP%\wkappbot-eye-exit.log`.

---

## [7.14.126-sdk] - 2026-12-24

### Fixed

- `a11y` commands no longer minimize or hide a large window just because it looks uniformly black, consoles included.
- `a11y close --force` and `kill` by pattern no longer take other windows or a shell with them; `kill` says, for each name it left alone, the command that ends it.
- A core update no longer ends a running `wkappbot chat`; the newer core applies at the next chat start.
- `wkappbot chat` starts its chat again instead of answering `Unknown command`.

### Changed

- After an update, an older Eye that still runs from another folder is asked to leave, so the new build takes over. If it cannot be asked, one line tells you to restart the PC.

---

## [7.14.120-sdk] - 2026-12-24

### Fixed

- `exec` no longer closes or ends a program it did not start itself.
- Windows: no more stray console windows. Programs started by WKAppBot or its built-in shell without a console no longer get a visible one.
- Built-in shell: `kill` and background jobs leave alone what hosts other work, such as terminals, console hosts, editors and AI sessions.
- Hot swap: the old Eye is ended only after checking that the process number still belongs to that Eye.

---

## [7.14.107-sdk] - 2026-12-24

### Fixed

- The Eye no longer moves, closes or ends a console, window or program it does not own. A console that an Eye is run in stays where it is.
- A hot swap leaves running commands alone.
- Already in 7.14.72-sdk: the automatic screensaver and the Eye cleanup no longer close consoles, terminals or other programs' windows.
- Built-in shell (wksh), `grep`: matches Git's `grep` on late binary data and rare characters, and `grep -m` leaves the rest of its input for the next command. A recursive search over more than 500 files is left to the installed `grep`.
- Built-in shell, `comm`: unsorted input gives the same lines, messages and exit code as GNU `comm`, in the same order.
- Built-in shell, standard input: commands and programs that share input or a file no longer lose data; a background job has its own variables; on Windows `<(command)` and `/dev/stdin` work with the built-in tools.

---

## [7.14.0-sdk] - 2026-12-12

### Aligned with WKAppBot core v7.14: eye pipe hardening, a faster eye client, smaller core

From v7.13 to v7.14 the eye pipe was stress-tested on Linux, macOS and Windows and the defects found are fixed. A forwarded call is now faster than a direct one on macOS and Linux, and the core got smaller.

- **Upgrade note: restart the eye.** The name of the eye's socket changed in this release. A running eye from an older version must be restarted after upgrading (`wkappbot eye stop`, then `wkappbot eye start`). Until it is, commands do not use the old eye and fall back to running directly, which is correct but slower.
- **Eye hardened on Linux and macOS.** 32 parallel clients no longer lose calls, one silent client no longer blocks the others, a client gets a reply timeout (default 120 s, `WKAPPBOT_EYE_REPLY_TIMEOUT_MS`) that ends with exit code 3, and `eye stop` finishes in-flight replies first.
- **No client crash when the eye dies mid-call.** A read-only command with no output yet runs locally; anything else exits 3 and a write is never re-run.
- **`--raw` and `--budget` now reach the eye's output limiter.** `file read --limit 100000 --raw` returns the full output through the eye (it was cut to about 7 KB).
- **Faster than a direct call.** On macOS the eye path measured 99 ms against 108 ms direct (it was 120 ms vs 96 before). The `[PIPE]` trace line now ends with `client=native`, `client=managed` or `client=local`. `WKAPPBOT_EYE_NATIVE=0` selects the old client.
- **Eye hot-swap guard and in-process `rg`.** A debounced, version-checked swap of the core with `[eye] hotswap <old> -> <new>` lines; `wkappbot rg` runs inside the eye; the launcher prints why it started a core (`eye unavailable: <reason>`).
- **Smaller core.** The Slack feature was removed, the whisper plugin moved out of the core, an unused reporting reference was dropped, and only English framework resources ship (about 22 MB smaller).
- **`a11y inspect --format html`.** A page that looks like the window, steered by `--keep` and `--budget`.
- **`phone:` grap and a viewer** for a connected Android phone.
- **Eye follows the caller window; portable eye tick and read-only git** served by the eye.
- **Known gaps:** on Windows, 32 parallel clients can still lose a few calls to connect timeouts, and a concurrency bug in the in-process step profiler is not fixed in this release.

---

## [7.13.2-sdk] - 2026-12-02

### Aligned with WKAppBot core v7.13 (v7.12 rolled up into this release)

**Added**
- **Eye MCP** -- the Eye runs the a11y/UIA work in a separate MCP worker process (JSON-RPC over a pipe), isolating UI automation from the Eye itself.
- **Headless Eye** -- the Eye can run without a visible window.
- **Intent chips** -- intent chips in the harness prompt flow.
- **In-process git** -- common git operations run inside the core process instead of spawning git.
- **One intent line on every Eye card** -- the Windows Eye card shows intent-lock progress with the same renderer and chip rules as the headless card (the same fixture prints byte-identical intent lines on Windows, Linux and macOS).
- **Eye card placement and reflex cards** -- the Eye card opens at the top-right of the right-most monitor's work area, and reflex cards replace the old chat card on the Eye card.
- **Skill fork rules and skill dedupe** -- skills follow fork rules, and duplicate skills are removed on contribute.

**Changed**
- **Pipe fast path and frozen-Eye safety** -- the Eye pipe has a fast path, and a frozen Eye can no longer hang the commands waiting on it.
- **Auto-push no-rewrite** -- auto-push never rewrites history.

**Known gaps in this release**
- Forwarding commands to an elevated Eye is not yet supported.
- `skill edit` can interleave with a concurrent edit.
- On Windows the Eye is not yet split into separate processes.
- The core repo's automatic SDK build trigger needs a refreshed credential; the SDK build is started by hand until then.

## [7.11.0-sdk] - 2026-09-30

### Aligned with WKAppBot core v7.11 — macOS Portable Phase 1 + CLI Improvements

**Core highlights**
- **macOS Portable Phase 1**: net8.0 multi-targeting for Abstractions, Shared, PluginContract, Android; Portable.slnf build path; EnableWindowsTargeting for macOS CI validation
- **Global options from any position**: --keep, --budget, --sudo, --timeout peel before subcommand via PeelPreCommandGlobalOpts (wkappbot-cli-argument-order-spec compliant)
- **file-edit diff output**: ANSI background coloring in diff hunks plus byte-change counts plus explicit success indicators
- **a11y-find output cleanup**: removed JSON and ANSI escape pollution from System and Mouse sections
- **Launcher safety**: PID verification before TerminateProcess prevents wrong-process kill

**Fixes**
- skill-search: --budget flag now properly consumes its value argument
- help: add missing ime-relay-daemon entry to CommandHelpMap
- Portable CI: relax global.json rollForward to latestFeature; correct Portable.slnf JSON format

See [WKAppBot SDK v7.11.0-sdk release](https://github.com/kiexpert/wkappbot-sdk/releases/tag/v7.11.0-sdk) for full details.

---

## [7.10.0-sdk] - 2026-09-28

### Aligned with WKAppBot core v7.10 — Indexer & Executor Consolidation

**Core highlights**
- **Memory system: wkhippo indexer parity** — regex search over Claude/Codex transcripts with persistent weekly cache; `wkhippo trace SID` for one-session event tails
- **ReadFormatter: exact-phrase then keyword fallback** — copy-pasted quotes never return "no match" when words are present
- **Executor & spawn-site: one core-path resolver** — every spawn call through `Program.ResolveExistingCoreExe`
- **Hotswap: swap only, never kill** — stale-worker kill loop removed from `PerformHotSwap`
- **Harness reflex** — branch-switch refusal in shared working trees; bash-pwsh flag-only refusal
- **Skill 3-tier migration** — `wk-unwired` fully tiered; SkillCommand.Edit gained delete-step verbatim-quote guard
- **Raw command line pipeline** — launcher forwards caller raw command line to Eye; MCP runner hands it via `WKAPPBOT_RAW_CMDLINE`

**SDK maintenance since v7.6.0-sdk**
- Bash-pwsh block refinement: matches only powershell/pwsh CALLED with a flag; path-prefixed powershell.exe still refused
- Codex SKILL.md mirrors retired at call site
- wkdoctor agy integration carried forward from 7.6.0-sdk

See [WKAppBot SDK v7.10.0-sdk release](https://github.com/kiexpert/wkappbot-sdk/releases/tag/v7.10.0-sdk) for full details. Note: SDK jumps 7.6.0-sdk → 7.10.0-sdk by design to align with core minor.

---

## [7.6.0-sdk] - 2026-06-09

### Added
- **`wkdoctor` agy integration**: check 08-harness-connection for antigravity CLI and Gemini settings auto-recovery
- **Alias symlink auto-repair**: doctor auto-heals tool alias breaks, routes to PATH order or doctor-bin fallback

### Fixed
- **Claude settings validation**: aligned validation with wildcard bypass rules in 08-harness-connection
- **agy wrapper shim policy**: reverted overly strict wrapper policy; delegates alias repair to wrapper install
- **Alias routing**: prefer PATH appbot bin for aliases; fallback to doctor folder when PATH missing
- **agy alias** + **gemini cli routing**: direct agy to Gemini for compatibility; routes via direct gemini CLI when configured

### Changed
- **Doctor ghost score/depth penalty**: normalized scoring for multi-repo diagnostics
- **Harness alias resolution**: english notes and summary for alias root labels

## [7.5.35-sdk] - 2026-06-04

### Added
- **gg-main health check enhancements**: release-notes quality check, dev-repo build status verification, GitHub service status monitoring
- **Skill browser v2**: deep-linking via URL hash (SEO-safe), sidebar navigation, sonnet-reflection 7-step display, 44-char preview limits for marketing appeal
- **Watchdog emergency-kill**: reap-protect logic for AI-spawned processes (pythonw/node/codex), priority-based process ranking (CPU/mem)
- **GHA auto-build**: GitHub Actions workflow (6h cron + on-push) to regenerate skill browser pages (443+ skills)
- **CLAUDE.md session tracking**: session-based pending item logging, gg-main autonomous fix documentation

### Fixed
- **Chrome health check**: count only main browser instances via MainWindowHandle filter, exclude renderer/GPU subprocesses (resolves false-positive multiplication alerts)
- **gg-main auto-cleanup**: route Stop-Process to wkappbot taskkill for kill-protection compliance (prevent accidental active-session termination)
- **Skill browser**: fetch path corrections, nav link structure migration (app/{id}.html), iframe sidebar integration
- **CI paths**: UX Audit and skill-page checks updated for v2 directory structure

### Changed
- **Skill browser architecture**: migrated to app/{id}.html structure (from flat index), separated index (nav-only) from skill pages (content-only)
- **Pending tracking**: session-based logging in CLAUDE.md (Pending block) with automated compress checkpoints (15-item threshold)

## [7.5.0-sdk] - 2026-05-30

### Fixed
- **wkask.sh**: `exec` line had stray `\n` literal between `Bypass` and `-File`, which broke the streaming relay entirely. Restored to a single line.
- **wkask.ps1**: colour-helper prefixes (`ok`/`inf`/`wrn`/`err`/`hdr`) were stored as mojibake bytes, rendering as `??` in console output. Replaced with clean ASCII tags (`[OK]/[INFO]/[WARN]/[ERR]/==`).
- **wkcdp-mon.ps1** (`Invoke-KillIdle`): off-screen check used negative-coord regex `^-\d{3,}`, false-positive on multi-monitor setups where the left monitor has large negative X. Now uses `MonitorFromPoint` (`WkWin32::IsOnAnyMonitor`), matching the anomaly-report logic.
- **wkzombie.ps1**: verified `try/catch` around `StartTime` returns `age=-1` and skips the process (Access Denied no longer kills protected wkappbot-core).
- **wkci.sh**: file mode set to executable (was `100644`, now `100755`) so CI helpers run without explicit `bash` prefix.

### Added
- **gg-main-enhanced**: Chrome multiplication auto-cleanup (>5 → kill duplicates, keep 2 oldest) integrated into the 3-hour health check loop.
- **MyCdpContext.ChromeHealthCheck**: `DiagnoseExcessiveChromeProcesses()` and `CleanExcessiveChromeProcesses()` for SDK-side mitigation when Core `FindRunningChromePortAny` guard is not yet deployed (deploy verification pending on Core repo).

### Notes
- WKAppBot core repository commit `41f722f49` carries the `wkask`/`wkcdp-mon` source fixes. Local mitigation is active in the SDK launcher and operator scripts.

## [7.4.0-sdk] - 2026-05-25

### Added
- **`wkdoctor`**: flutter-doctor-style SDK health check tool (`bin/wkdoctor.ps1`) — 10 checks with self-healing, plugin modules in `bin/wkappbot.hq/doctor/`, `-Json` flag for CI integration
- **Bootstrap auto-build**: `setup.ps1` auto-builds launcher from source on first clone; `build.cmd` creates `wkappbot.exe` inline (no subprocess calls)
- **Nightly schedule guard**: globalized to `~/.claude/settings.json` PreToolUse hook; no longer per-project `settings.local.json`

### Fixed (CRITICAL)
- **`cdp open` 6-minute hang on auth-wall sites** (claude.ai, gemini.google.com, groq.com, perplexity.ai, character.ai): `NavigateAsync` blocked until readyState complete; `EvalAsync` retries (SPA-title loop x10 + `InjectBarAsync`) stacked to 6+ min on Cloudflare/OAuth redirect pages. Fix: cap `NavigateAsync` to 3s in `WebCommands.Part3.cs` — port is live after `ConnectCdp`, full page load is Chrome's job.

### Fixed
- **CDP smoke test**: `--timeout` 9s (3s=fast site, 9s=human patience limit); log upload changed to `if: always()` so cancelled jobs also upload artifacts
- **build-skills-registry**: UTF-8 BOM strip before JSON parse; push set to `continue-on-error`
- **cross-repo-claude-notify skill**: PROCWD CLASS step recovered after pipe separator split bug corrupted step content

## [7.3.1-sdk] - 2026-05-16

### Fixed (CRITICAL)
- **CDP popup auto-dismiss**: `CdpClient.PopupDismiss.cs` runs before prompt injection on all ask flows (GPT/Gemini/Claude). Stage 1: ChatGPT login prompt — clicks "Stay logged out"/"Use as guest" to maintain anonymous session. Stage 2: generic modal/dialog overlay — finds and clicks X/close button. Exception: AI service cookie consent banners on chatgpt.com, gemini.google.com, claude.ai, copilot.microsoft.com are intentionally skipped.
- **Chrome content size stabilization**: 800×600 viewport enforced on all CDP-managed Chrome windows (outer 804×710 accounting for browser frame). Prevents layout reflow from triggering session restore geometry.
- **SetWindowBounds drift retry**: `SetWindowBoundsAggressiveAsync` wraps SetWindowBoundsAsync with 3-attempt poll-and-correct loop (500ms delay). Corrects position drift >50px after initial placement. New Chrome launches: DRIFT=OK confirmed.

## [7.3.0-sdk] - 2026-05-16

### Added
- **`wkfind`**: unified code + Claude-session search tool with multi-keyword GlobCoverageScore ranking — PHRASE/AND/OR tiered scoring, git-diff + time-range fallback (`--day`/`--week`/`--month`/`--year`/`--unlimited`), top 3 sessions + top 10 code matches per tier
- **`wkask`**: real-time ask (Stage 3) pipeline health monitor — fires question, streams live response color-coded by AI (GPT/Gemini/Claude), detects Stage 2/3 placement corrections, reports timing
- **HWND validation persistence**: launcher writes off-screen / PseudoConsole / desktop / process-mismatch rejections to `cdp-state.jsonl` for postmortem audit
- **Daily market triad teaser workflow**: CI workflow dispatches daily market triad (GPT + Gemini + Claude) on branch push, reuses latest KST daily issue, centralizes issue resolution
- **Standard window skills**: `standard-appbot-window` + `standard-chrome-window` reference skills documenting IPC and DPI conventions

### Fixed (CRITICAL)
- **Chrome session restore position override**: two-layer fix — `ChromeLauncher.SessionRestore` clears cached geometry on restart, `CdpClient.WindowStabilize` re-asserts target rect post-restore. Eliminates Chrome jumping to last-session position on hot-swap
- **Launcher caller HWND resolution**: `ResolveCallerTerminalHwnd` now walks the process ancestor chain only — no P1/P3 foreground fallbacks. P2 finds nearest ancestor with any window (not just terminal-class); visible windows apply `GA_ROOT` filter; hidden ConPTY windows are included via `GetWindowRect` (one HWND for placement and input)
- **Off-screen caller rejection**: launcher rejects zero / `PseudoConsoleWindow` / desktop / off-screen callers fail-fast with explicit error; auto-resolves to valid alternative window or falls back to primary monitor anchor
- **On-screen Chrome placement guard**: prevents window position mismatch (RIQUA-SAFE) by anchoring Chrome to on-screen rect even when caller geometry is partly off-screen
- **Caller HWND via process chain**: replaces foreground-based detection with parent-process window lookup (`NtQueryInformationProcess`); forwards `WKAPPBOT_CALLER_HWND` through IOCP env block + Eye-pipe path
- **IME Relay jamo-sync**: Korean Hangul jamo state stays in sync across focus transitions; ConPTY toggles no longer race with `ImmSetConversionStatus` (Core v7.3)
- **Stage 2 fail-fast**: log all CDP / WebSocket / `/json/list` errors to stderr immediately; reduce selector-unavailable timeout 10s → 3s; fail fast on CDP error frames instead of timeout
- **`cdp-mon` multi-monitor off-screen false positive**: regex `'^-\d{3,}'` replaced with `MonitorFromPoint` Win32 API — matches `IsWindowOnScreen` behavior, no longer flags negative-x monitor as off-screen
- **Chat command default model**: defaults to Haiku; `claude` keyword + model-name argument supported
- **Publish self-extract defense**: `IncludeAllContentForSelfExtract=true` suppresses `System.IO.FileSystem.Watcher` shim-assembly `FileNotFoundException` false positive during hot-swap

### Changed
- **Launcher partial split**: `MyCdpContext.cs` split from 1281 lines into 6 partials (each ≤ 291 lines) — under the 400-line soft cap
- **Chrome placement**: 18×9 compensation factor + validation threshold adjustment for high-DPI multi-monitor setups
- **Caller-HWND validation**: extended to `cdp` command path with foreign-process guard

### Docs
- `wkfind` GlobCoverageScore algorithm, time-range synchronization, multi-keyword discovery flow
- `wkask` real-time monitoring usage in CLAUDE.md internal tools
- Scope of Work section in CLAUDE.md (SDK launcher ownership boundary vs Core repo)
- `cdp-mon` off-screen false-positive gotcha for multi-monitor setups
- BUG-AUTO false-positive notes for CLR shim assemblies (`System.IO.FileSystem.Watcher`, `PublicKeyToken`, `Culture=neutral`)
- Suggest evidence scripts: Chrome window position mismatch, session CommandHelpMap fix, hidden-mode MCP hang, FSW false positive
- Stale version reference cleanup (`v5.8` → `v7.2.0`)

## [7.2.0-sdk] - 2026-05-08

### Added
- **`wkappbot session list`**: unified session discovery for Claude + Codex + Gemini — `--claude`, `--codex`, `--gemini`, `--cwd`, `--days N`, keyword filter; shows slug/thread name, size, age in seconds; chains to `claude-session-handoff` for recovery
- **CDP dialog auto-handling**: `Page.javascriptDialogOpening` unconditionally handled in `CdpClient` receive loop — auto-dismiss + `[CDP:DIALOG:BLOCKED]` red log + `wkappbot speak` audible alert on every connection
- **Triad dialog recovery**: `EvalAsync` retries once after dialog auto-dismiss (5s window, 300ms delay) — triad gives 3/3 results even when one tab has a blocking alert
- **Node error inspection**: `[CDP:NODE-ERROR]` red log + background page dump on node access failures (`No node`/`Cannot find context`/`detached`) — outputs URL, title, readyState, dialog nodes, top-8 interactive targets with selectors for retargeting
- **`EnsureClaudeGuideSetup`**: auto-creates/appends `CLAUDE.md` on first run — global gets Session Start block (workflow keywords), project gets skill search line (tech-stack keywords) + gg workflow template; 30-day marker prevents repeat

### Fixed
- **Korean skill search**: `SkillRecord.SearchText` used `JavaScriptEncoder.Default` escaping CJK to `\uXXXX` — switched to `UnsafeRelaxedJsonEscaping` so `wkappbot skill search 뉴비` finds tagged skills
- **IME Han/Yeong key**: ConPTY has no IME context so `IsSystemImeKoreanMode()` always returned false, immediately overwriting manual toggles via focus-sync. Fixed with 1.2s grace period (`_lastToggleTickMs`) + `ForceSystemImeMode()` calling `ImmSetConversionStatus` directly on the foreground window

### Fixed
- **`--new-tab` was dead parameter**: now clears `AskTargetRegistry` sandbox key before `GetOrCreateSandboxedTabAsync`, forcing a fresh tab instead of cache reuse
- **Tab cap enforcement path**: `EnforceTabCapAsync` now fires fire-and-forget on every ask entry (`EnsureCdpConnection`), not just `CdpTabManager.CreateScoped`
- **Idle tab recycling**: `PurgeIdleTabsAsync` tries to recycle (ping 1s + `Page.navigate` fire-and-forget) before closing — alert dismiss (500ms) before ping, 2s total budget; renderer dead or dialog stuck → kill + new tab

### Changed
- `RecycleIdleTabAsync`: simplified from 15s (switch 3s + ping 2s + navigate 8s + url-check 2s) to 2s (switch 1s + ping 1s) — navigate fired without waiting, URL validation handled by next ask

## [7.1.4-sdk] - 2026-05-08

### Fixed
- **Args leak**: launcher-injected flags (`--exit-event`, `--exit-file`) leaked into `speak` TTS text, `ask` prompts, and `suggest` text — now stripped globally before dispatch
- **`--caller-pid` preserve**: SpeakCommand needs `--caller-pid` for overlay targeting; fix to only strip `--exit-event`/`--exit-file`, not all launcher flags
- **Chrome position mismatch auto-report**: `SetWindowBoundsAsync` now verifies actual position post-set; if drift > 50px, auto-files `[BUG-AUTO]` suggest with callstack (Chrome session restore override detection)

## [7.1.3-sdk] - 2026-05-08

### Fixed (CRITICAL)
- **Chat startup loop**: `ChatStartupKeyName()` used `GetHashCode()` (randomized per-process) causing 203 duplicate registry entries under `WKAppBot_Chat_*`. Every reboot launched 203 wkchat processes simultaneously, crashing the system. Fixed to use `DerivePort()` (SHA256-stable) -- key is now `WKAppBot_Chat_{port}` (e.g. `WKAppBot_Chat_9740`), one entry per project.
- `FindRunningChromePortAny()`: unregistered Chrome (port file missing) was accepted; now requires strict port file match
- Foreign Chrome rejection in `WebOpenCommand` reuse check via 4-port block
- `CdpTabManager.GetSessionTag()` used `GetHashCode()` vs SHA256 mismatch with `WebCommands`
- `CdpTabManager.CreateScoped()` still used HWND for sandbox key; unified to SHA256 CWD hash

### Changed
- Launcher `ResolveCoreExe()`: only uses `.new.exe` when it is **newer** than current core (timestamp check)

## [7.1.0-sdk] - 2026-05-08

### Added
- CDP port isolation: SHA256-based deterministic 4-port block per project CWD (9300-9995)
- `ev-cdp-isolation.ps1`: evidence script verifying CDP isolation fixes (9 checks)
- IME daemon self-update: exits on newer binary detection (10s check cycle)
- Eye tick auto-replaces old IME daemon every 60s -- no wkchat restart needed
- `DeployLauncherTask` in csproj: rename-old + copy-new deploys to all bin dirs on publish

### Changed
- `DerivePort()`: SHA256 instead of `GetHashCode()` (non-deterministic across processes)
- Port derivation uses parent process CWD via `NtQueryInformationProcess` (Claude changes dirs)
- `BuildSandboxKey()`: CWD hash instead of HWND -- stable across sessions
- Chrome always launched with `--window-position`; geometry file persistence removed
- `ResolveCoreExe()`: uses `.new.exe` only when newer than current core (timestamp check)

### Fixed
- `FindRunningChromePortAny()`: rejects unregistered Chrome (registered=0 now skips)
- Foreign Chrome rejection in `WebOpenCommand` reuse check via 4-port block validation
- `--port N` outside project block: `AppBotExit(1)` with clear error message
- `cdp open` sandbox key used HWND → tab duplicated on each session; fixed to CWD hash
- `CdpTabManager.CreateScoped()` still used HWND for key; unified to SHA256 CWD hash
- `CdpTabManager.GetSessionTag()` used `GetHashCode()` vs `WebCommands` SHA256 mismatch
- IME relay: `ImmGetContext` side-effect created IME context on ConPTY -- caused tripling
- IME relay: proxy always initializes Korean mode; `_koreanMode` syncs with system
- Chat command intercept disabled in `PseudoConsoleRunner` (caused I/O corruption)
- Nested `chat` sessions route as one-shot via `WKAPPBOT_CHAT_SESSION` env inheritance

## [6.5.21-sdk] - 2026-04-29

### Added
- `publish-core-for-sdk.yml` CI workflow: dev core binary auto-released as standalone asset
- MIT `LICENSE` file
- `CONTRIBUTING.md`, `CODE_OF_CONDUCT.md`, `SECURITY.md`
- Issue templates (bug, feature, license question), PR template
- GitHub Discussions enabled

### Changed
- Recommended install path updated to `%USERPROFILE%\Documents\wkappbot` (privacy rationale)
- `build.yml`: `fetch-depth: 0` for correct patch version counting
- `build.yml`: core binary now downloaded from dev `core-*` release, source build as fallback
- `find-stable-release.ps1`: `gh auth token` local fallback, `-Force` flag, JSON guard

### Fixed
- Launcher `WKAppBot.Launcher.csproj`: added `ProjectRoot.cs` compile include (Hash8 build error)
- `build.yml`: volatile `runtime/` excluded from artifact upload (ENOENT race)
- `build.yml`: `GH_TOKEN` forwarded to smoke test for license auth

### Security
- Removed Slack `webhook.json`, `.mcp.json`, `.wkappbot/`, `docs/handoff/`, `.ci-test-tmp/` from full git history
- Replaced hardcoded internal paths in `AgentsPolicy.cs` and `AppBotEyePromptInfo.cs` with env vars
- `AppBotUpdateCommand`: default repo changed from private to `kiexpert/wkappbot-sdk`

## [6.5.0-sdk] - 2026-04-28

### Added
- Initial v6.5 SDK release
- Per-repo Eye isolation via `ProjectRoot.Hash8()` pipe names
- ECDSA offline license system (`LicenseManager.cs`)
- `build.cmd --download-only` for binary-only install
- GitHub collaborator-based license tier auth (in closed core)

## [6.0.0-sdk] - 2026-04-28

### Added
- Initial public SDK release
- MIT launcher source (`WKAppBot.Launcher`)
- AOT-compiled launcher binary (~1 MB)
- Automated smoke test suite (25 basic checks)
