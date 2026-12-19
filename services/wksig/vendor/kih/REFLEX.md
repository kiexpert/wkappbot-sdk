# REFLEX.md -- the mechanically-enforced half of this repo's rules

Owner directive 2026-09-12. The harness rules split out of CLAUDE.md into a file named for the
BEHAVIOUR rather than for an owner. Both files are read; neither replaces the other.

## THE ADMISSION RULE -- read this before adding a single line

ONLY WHAT THE HARNESS MECHANICALLY ENFORCES GOES IN HERE: a line the parser actually reads to
block, allow, warn or lock. Everything a human reads and judges stays in CLAUDE.md, however
important it is.

`wkappbot skill read reflex-md`

## harness:skill (?i)[/\\](?:wk-install-coverage-check\.js|family-wire\.js|selftest-roads\.mjs)$
wkappbot skill read harness-installer-owns-all-setup  # Usage: the installer owns every family's wiring, one shared routine
wkappbot skill read cross-family-harness-integration  # Impl: a call site proves a wire, a definition does not
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: delete one file and see the check fail

## harness:skill (?i)[/\\]wk-allows-apply(?:-selftest)?\.sh$
wkappbot skill read harness-settings-reinstall-bypass-bug  # Usage: the global allow list this applier force-inserts the learned classifier denials into
wkappbot skill read harness-installer-owns-all-setup  # Impl: install-linux.sh step 4b calls it; every install step records what it added
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: selftest RED against a stub that adds nothing, then GREEN 8/8

## harness:skill **/wkharness-agy-allows/**/*.ps1
wkappbot skill read harness-installer-owns-all-setup  # Usage: removes only rows it recorded
wkappbot skill read cross-family-harness-integration  # Impl: agy allow list
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: foreign-row RED then GREEN

## harness:skill (?i)[/\\]wk-skill-bytecap\.py$
wkappbot skill read skill-readability-optimization-and-healing
wkappbot skill read harness-source-edit-requires-skill-lock-howto
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto

## harness:skill (?i)[/\\]webvm[/\\][\w.-]+\.(html|js|css)$
wkappbot skill read cross-family-harness-integration
wkappbot skill read proto-to-live-wiring
wkappbot skill read verify-tool-or-guard-synthetic-live-static

`wkappbot skill read reflex-md-howto`

## harness:skill (?i)[/\\]wkharness-common-wiredcheck[/\\]Test-WkFileHasLiveCaller\.ps1$
wkappbot skill read wkwish  # Usage: the wish contract this file's verdict feeds
wkappbot skill read wkgc-tmp  # Impl: the sweep that decides what residue survives
wkappbot skill read letter-edit  # Task: the letter gate that consumes the verdict
## harness:skill (?i)wkhippo_reflex_claude_blocked\.py$
wkappbot skill read hippocampus-living-memory  # Usage: the memory organ map
wkappbot skill read proto-to-live-wiring  # Impl: module plus one seam
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: run it

## harness:skill (?i)[/\\]intent-lock-v\d+[/\\][^/\\]+\.ps1$
wkappbot skill read intent-lock  # Usage: the owner design the lock enforces (pairs, required keywords, sharp hyphen keywords)
wkappbot skill read intent-lock-howto  # Impl: proto history and the hard-test recipes
wkappbot skill read proto-to-live-wiring-howto  # Task: the proto build and promotion road

## harness:skill (?i)[/\\](install\.ps1|wk-fresh-windows-tools\.ps1)$
wkappbot skill read cloud-vm-lifecycle-and-setup-script  # Usage: the setup that rebuilds the tools.
wkappbot skill read harness-installer-owns-all-setup  # Impl: the installer wires everything, surgically
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: selftest and dry run before landing

## harness:skill (?i)[/\\]zzreflexlockprobe\.ps1$
wkappbot skill read reflex-md  # Usage: the admission rule that decides what may live in this file
wkappbot skill read reflex-md-howto  # Impl: the two readers and the order they must be taught in
wkappbot skill read reflex-md-ref  # Task: the dated record of what landed and what is still owed
STUDY-LOCK LIVENESS PROBE, the twin of the block probe below. It governs a file that exists only to
be edited as a test. If an edit to that file is REFUSED naming these three skills, the study-lock
reader is reading REFLEX.md. If the edit succeeds, it is not, and NO harness:skill lock may move.

## harness:skill (?i)[/\\]wkharness-wkcodex(?:-npmexe)?\.ps1$
wkappbot skill read harness-codex-pace-guard  # Usage: the wkcodex launcher's guards and its zero-growth line count
wkappbot skill read codex-hook-wiring  # Impl: which codex exe the launcher picks decides whether the Stop hook fires
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: prove it by a live wkroot codex run that shows a codex-stop row

## harness:skill (?i)[/\\]wkharness-guards-emergency9(?:-selftest)?\.ps1$
wkappbot skill read emergency9-guard  # Usage: T1 core reflexes -- do not fight E3, and what is exempt
wkappbot skill read emergency9-guard-howto  # Impl: THE guard skill -- E1-E9 spec + the E3 sandbox-exempt scope
wkappbot skill read verify-tool-or-guard-synthetic-live-static-ref  # Verify: judged by what it REFUSES
Moved here from CLAUDE.md 2026-09-15, owner directive -- the wiredcheck liveness probe above already
proved the study-lock reader enforces REFLEX.md, so this lock moves too.

## harness:skill **/emergency9-sandbox-exempt/**/*.ps1
wkappbot skill read emergency9-guard  # Usage: T1 core reflexes for this module's guard
wkappbot skill read proto-to-live-wiring  # Impl: module + self-test convention, ROOT wires the seam
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: run the self-test, never read it

## harness:skill **/emergency9-quarantine/**/*.ps1
wkappbot skill read emergency9-guard  # Usage: T1 core reflexes -- the two-step freedelete confirmation
wkappbot skill read proto-to-live-wiring  # Impl: module + self-test convention, ROOT wires the seam
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: run the self-test, never read it

## harness:block (?i)core\.hooksPath(?:=(?:""|''|\s)|\s+(?:""|''|/dev/null))|--unset(?:-all)?\s+core\.hooksPath
Git hook security: core.hooksPath must never be empty or unset -- the pre-push hooks block secret exposure.
Every repo, every OS (moved here from the sdk CLAUDE.md so kih and core enforce it too, 2026-10-23).

## harness:block (?i)● Bash\(\s*zzreflexprobe\b
REFLEX.md LIVENESS PROBE. This rule exists to be TRIGGERED. Run `zzreflexprobe` from Bash: a
refusal naming this file proves the reader loads it, and an execution proves it does not. The
token is deliberately meaningless so triggering it is harmless. Do not delete it -- it is the only
thing standing between a working split and one that looks healthy while enforcing nothing.

## SAFE AND WARN TIER (from CLAUDE.md 2026-09-13; order: reflex-md step 4).

## harness:safe (?i)● (?:Bash|PowerShell|shell_command)\(\s*(?:pwsh\s+-NoProfile\s+-File\s+\S*[/\\]wk-stop-lint\.ps1|python3?\s+\S*[/\\]wkharness-rootboard\.py|(?:bash\s+\S*[/\\])?wkpush\.sh|node\s+\S*[/\\]selftest\.js|wkhippo\s+(?:reflex|trace|roots|studied|recent|pending))\b
Spokesman essential tools (owner 2026-11-01).

## harness:safe (?i)● mcp__claude-code-remote__(?:send_message|list_sessions|get_session|list_events|get_event)\(

## harness:safe (?i)\A? (?:Bash|PowerShell|shell_command)\([ \t]*Get-Content(?:[ \t]+-Encoding[ \t]+UTF8)?[ \t]+-LiteralPath[ \t]+'[A-Za-z0-9_ ./\\:-]+\.md'[ \t]*\)\z
Single literal Markdown read only; no pipelines, command chaining, expressions, or source writes (owner 2026-09-09).

## harness:safe (?i)● (?:Bash|PowerShell|shell_command)\(\s*wc\b
Category 4 exemption (2026-08-25) -- read-only, frequent, safe from busy-fleet.

## harness:safe (?i)● (?:Bash|PowerShell|shell_command)\(\s*(?:Agent\.cmd|wkroot(?:\.cmd)?|wkcodex|wkclaude|wkgpt|wkopus|wksonnet|wkhaiku|wkgroq|wkcerbras|wkgemini|wkagy|agy|codex|wkhippo\s+(?:recall|foresee|status|export)|\.\/wk-gg-main|\.?\/?wk-pstest|\.?\/?wk-parsecheck|\.?\/?wkgc-tmp(?:\.cmd)?\s+-Dry)\b

## harness:safe clean:git status

## harness:safe clean:git diff

## harness:safe (?i)● PowerShell\(.*wkharness[\w-]*\.ps1(?:.*-(?:Test|Status|-Test)\b|$)

## harness:warn wkedit.*--line.*\\

## harness:skill (?i)[/\\](?:wkharness-lite[\w-]*\.(?:sh|awk)|harness-install(?:-test)?\.sh)$
wkappbot skill read harness-installer-owns-all-setup  # Usage: in-VM lite hooks, web install (DECAY-SWAP 2026-11-21: webvm-browser-linux scores 37; restore once it recovers to 60+)
wkappbot skill read intent-lock  # Impl: the lock the lite pre arm enforces
wkappbot skill read wk-tool-sub-1s-response-time-mandate  # Task: hooks under 1 s

## harness:block (?i)● (?:Edit|Write|MultiEdit|NotebookEdit)\(.*[\\/]+Users[\\/]+kiexp[\\/]+\.claude[\\/]+[^\\/)]*\.md
Global md (%USERPROFILE%/.claude/*.md) is edited ONLY with wkappbot file edit (owner first-aid 2026-09-28: the built-in Edit/Write reached it unrefused). Use: wkappbot file edit --old-file .tmp/old.txt --new-file .tmp/new.txt %USERPROFILE%/.claude/CLAUDE.md
See: wkappbot skill read wkedit

## harness:block (?i)● (?:Bash|PowerShell)\(.*(?:Remove-Item|\brm\b|\bdel\b|Move-Item|Set-Content|Out-File|Clear-Content|New-Item)[^)]*[\\/]\.git[\\/]
Never touch files inside a .git folder (owner 2026-09-28: a Remove-Item on .git/index.lock raised a sensitive-file APPROVAL PROMPT that halted the spokesman -- a halt is worse than the act). index.lock File exists means another session's git command is running: wait, then retry the same git command. Only git itself may write under .git.
See: wkappbot skill read spokesman-root-command-constitution-howto

## harness:block (?i)● (?:Bash|PowerShell)\(.*(?:Copy-Item|Get-Content|\bcp\b|\bcat\b|Move-Item)[^)]*[\\/]Users[\\/]kiexp[\\/]\.claude[\\/]
A shell command touching %USERPROFILE%/.claude raises a sensitive-file APPROVAL PROMPT that halts the session (owner 2026-09-29: block it, never prompt). To read it use the Read tool; to copy the global CLAUDE.md to the kih mirror use: wkappbot file write D:/GitHub/wkappbot-kih/global-CLAUDE.md --source-file %USERPROFILE%/.claude/CLAUDE.md
See: wkappbot skill read wkedit

## harness:block (?i)^● Monitor\(
The Monitor tool raises an approval prompt that halts the session (owner 2026-09-28: block it, never prompt). Use a Bash or PowerShell call with run_in_background=true that waits on the event (Wait-Process, a file poll) -- its completion notification wakes you.
See: wkappbot skill read spokesman-root-command-constitution-howto

## harness:block (?i)● (?:Bash|PowerShell|shell_command)\(\s*wkappbot\s+skill\s+edit\b[^)]*--step\s+\d+\s+--content\b
Blind-index step edit BLOCKED (07-20). Use `--find`/`--replace` -- content-anchored, cannot hit a shifted index. -> skill-edit-step-ordering-spec

## harness:block (?i)● Bash\(\s*wkedit\b[^);|]*CLAUDE\.md

## harness:block (?i)(?:Agent(?:\.cmd)?|wkcodex(?:\.sh|\.cmd)?|wkclaude|wkagy|codex)\b[^\n]*model[=:\s"']+(?:claude-)?(?:sonnet|opus|gpt-[45](?![\w.]*-(?:luna|mini)\b)|o[34]\b|[\w.-]*-pro\b)

## harness:block (?i)● (?:Bash|PowerShell|shell_command)\(\s*(?:wkopus|wksonnet)\b

## harness:block (?i)WKHARNESS_CODEX_DELEGATION\s*=

## harness:block (?i)(?:env\s+)?WKHARNESS_BUSYFLEET\s*=
Live kill switch for busy-fleet-guard, never authorized. Delegate to open the fleet window, never disable the guard.

## harness:block (?i)(?:env\s+)?WKHARNESS_MD_DIET_OK\s*=
Bypass of the <60 BLOATED block. If the scorer breaks, git revert it -- no override env var.

## harness:block (?i).*wkappbot\s+skill\s+edit\s+tier-gate\b.*--title\b

## harness:block (?i)● (?:Bash|PowerShell|shell_command)\(\s*(?:Rename-Item|Move-Item|\bmv\b|git\s+mv)\b(?![^)]*\.tmp[/\\][^)]*-(?:proto|probe))[^)]*\btools[/\\][^)]*\.(?:ps1|psm1|psd1|py|cs|sh|cmd)\b
A study-locked source cannot be renamed. SANDBOX PROMOTION IS EXEMPT (owner 09-11): the lookahead lets a move through when a `.tmp/...-proto` or `.tmp/...-probe` SOURCE appears in the same command, because that move is the sanctioned promotion route this repo prescribes, and refusing it left a verified fix stranded while the plain rename it was aimed at stayed blocked. BOTH SUFFIXES, and `-probe` is the one that actually fires: the harness RENAMES any new source a cheap tier creates to `<name>-haiku-probe`, so a delegated fix arrives as a probe and a proto-only exemption would miss the common case entirely. -> wkappbot skill read claude-md-harness-rules ; wkappbot skill read proto-to-live-wiring

## harness:block (?i)● (?:Bash|PowerShell|shell_command)\([^)]*(?:Remove-Item|\brm\b|\bdel\b|\berase\b|Clear-Content|Move-Item|\bmv\b)[^)]*[/\\]?\.tmp[/\\]forced-(?:like|study)-
A forced-LIKE or forced-STUDY ledger is a DEBT, and a debt you can delete is not a debt (owner 2026-09-06). The file is the block: while it names an unpaid id, edits stay refused. Pay it -- wkappbot skill edit <id> --like '<verbatim fragment>' --why '<takeaway>' -- and the recorder clears the id. Deleting the ledger to get moving is the same class as an override env var. -> delegation-completion-reflex-like-spec

## harness:block (?i)(?:Bash|PowerShell|shell_command)\((?!\s*wkappbot\s+skill\s+search\b)[^)]*(?:(?<!\bgit\s+)\brm\b(?!(?:\s+-[a-zA-Z]+)*(?:\s+/(?:var/)?tmp/(?![^\s)]*\.\.)[\w.*-][\w./*-]*)+\s*\))|Remove-Item|git\s+clean)\b
SAFE ROAD: commit only your own paths; a /tmp-only rm passes.
PROOF 1: git status --short

## harness:block (?i)(?:Bash|PowerShell|shell_command)\([^)]*(?:\brm\b|Remove-Item|del|erase)\b[^)]*\.git[/\\](?:[^)]*lock)\b
SAFE ROAD: never delete a lock file; wait for the owning git process to finish, then retry the same git command.
PROOF 1: Get-Process git -ErrorAction SilentlyContinue
PROOF 2: git status --short

## harness:block (?i)(?:Bash|PowerShell|shell_command)\([^)]*git\s+push\b[^)]*(?:\bmain\b|refs[/\\]heads[/\\]main)\b
SAFE ROAD: fetch origin main, prove the branch is not diverged, and use the sanctioned path-scoped push only after the proof is clean.
PROOF 1: git fetch origin main
PROOF 2: git rev-list --left-right --count main...origin/main

## harness:block (?i)(?:env\s+)?WK_ALLOW_FAT_GROWTH\s*=
BACKDOOR. Never add an escape env var; extract the concern instead. -> harness-no-verify-guard
INERT as a declarative ban (measured 09-13); emergency9:E13 enforces it.

## harness:skill (?i)[/\\](?:wkappbot-code[/\\].*\.(?:js|json|sh|md)|wk-ai\.sh|wk-not-on-main(?:-selftest)?\.sh|(?:x64-\w+|appbot-dummy)-test\.js)$
wkappbot skill read agent-harness-landscape-2026-howto  # Usage: wkappbot-code
wkappbot skill read harness-installer-owns-all-setup  # Impl: install
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: selftest

## harness:skill (?i)[/\\]Get-WkAgentDelegationIndex[\w.-]*\.ps1$
wkappbot skill read proto-to-live-wiring  # Usage: module and seam
wkappbot skill read harness-source-edit-requires-skill-lock-howto  # Impl: lock shape
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: run it

## harness:block (?i)(?:Bash|PowerShell)\(.*(?:>>?|\btee\b)\s*['"]?(?:\$|[\w./\\:-]*\.(?:cs|csproj|sln|csx|py|pyw|ps1|psm1|psd1|c|cc|cpp|cxx|h|hh|hpp|hxx|vb|fs|fsx|go|rs|java|kt|ts|tsx|js|jsx|rb|php|swift|m|mm)\b)
Shell redirect/tee write to a SOURCE file is blocked (covers > >> tee, hidden $var/$() targets, and all important code extensions). Edit source via the Edit/Write tool or 'wkappbot file edit' -- those go through harness:skill review.

## harness:skill **/Test-WkOwnerKeywordSearch.ps1
wkappbot skill read harness-stop-guard  # Usage: the intent-lock spec (owner 2026-10-15), 70 percent Korean-tag coverage, at most 3 refusals per owner message
wkappbot skill read proto-to-live-wiring  # Impl: module plus one seam line in tools/wkharness-guards.ps1
wkappbot skill read wk-tool-sub-1s-response-time-mandate  # Task: a PreToolUse check stays under 300 ms on a real transcript tail

## harness:block (?i)● (?:Bash|PowerShell|shell_command)\(\s*(?:wk)?appbot\s+a11y\s+(?:maximize|minimize|resize|move)\b
Never resize or move the owner's windows (owner directive 2026-09-20). The owner's screen is his workspace, not the agent's. a11y reads and presses controls by NAME off-screen, so window width and position were never part of the contract. If a control will not resolve, read the tree again and take its printed name; never widen the window to find it.
See: wkappbot skill read wk-cdp

## harness:skill (?i)[/\\](?:install-linux|cloud-setup|wk-global-md-sync|wk-session-pull(?:-selftest)?)\.sh$
wkappbot skill read cloud-vm-lifecycle-and-setup-script  # Usage: what a fresh VM loses and what these scripts restore
wkappbot skill read on-load  # Impl: SESSION PULL FIRST and the 5b/5c/5d install steps
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: selftest against a temp HOME and repo, never the real ones

## harness:skill (?i)[/\\]wkcmd\.sh$
wkappbot skill read codex-tool-wrappers  # Usage: the shared .cmd launchers whose line-1 bash mark calls this runner
wkappbot skill read proto-to-live-wiring  # Impl: change it as a .tmp proto plus selftest, then promote
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: run a real marked .cmd under bash, never read the runner

## wksplit-400-lock wkhippo_reflex_module.py (auto: 476 lines, 2026-10-24)
## harness:skill (?i)[/\\]wkhippo_reflex_(?:module|claude_parity|md|md_args|cicd)\.py$
wkappbot skill read proto-to-live-wiring  # Usage: seam
wkappbot skill read proto-to-live-wiring-ref  # Impl: each wiring defect + its check
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: run-verify after edit

## wksplit-400-lock wkhippo_reflex_families.py (auto: 519 lines, read on 2026-10-24)
## harness:skill **/wkhippo_reflex_families.py
wkappbot skill read proto-to-live-wiring  # Usage: seam discipline (howto 59: swap back)
wkappbot skill read proto-to-live-wiring-ref  # Impl: every wiring defect paired with the check that caught it
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: run-verify after edit


## harness:skill (?i)[/\\]wk-skill-remote\.sh$
wkappbot skill read skill-read-if-newer  # Usage: remote-change verdict on skill read, fetch once per 10 minutes
wkappbot skill read proto-to-live-wiring  # Impl: tool plus one seam in the hook launcher
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: fixture selftest 8/8, never the real repo
## harness:skill (?i)[/\\]wkharness-run\.sh$
wkappbot skill read skill-read-if-newer  # Usage: pre arm pulls a newer skill fast-forward only, then installs it
wkappbot skill read cross-family-harness-integration  # Impl: the Linux hook launcher for pre, post and stop
wkappbot skill read hippocampus-living-memory  # Task: stop arm launches the trajectory archive detached after a passing verdict (DECAY-SWAP 10-26: verify-...-howto 52)
## harness:skill (?i)[/\\]Invoke-WkPaceModelDowngrade(?:-selftest)?\.ps1$
wkappbot skill read agent-harness-landscape-2026  # Usage: the owner-described Sonnet switch this file implements (DECAY-SWAP 10-26: pace-95-circuit-breaker 45, harness-active-model-scoping 17)
wkappbot skill read cross-family-harness-integration  # Impl: the Claude stop hook that calls it
wkappbot skill read cloud-vm-lifecycle-and-setup-script  # Task: prove the stop hook still runs after the change
## harness:skill (?i)[/\\](?:wk-hippo-archive(?:-selftest)?\.sh|wk-stop-archive-e2e-selftest\.sh|wk-hippo-jsonl\.py|wkhippo[-_]reflex(?:_blocked)?\.py)$
wkappbot skill read hippocampus-living-memory  # Usage
wkappbot skill read cross-family-harness-integration  # Impl
wkappbot skill read skill-read-if-newer  # Task

## wksplit-400-lock wk-harness-qa.sh (auto: 436 lines, read on 2026-10-24)
## harness:skill **/wk-harness-qa.sh
wkappbot skill read wksplit-cs-utility  # Usage
wkappbot skill read wksplit-smart-multi-language-dedup-round-trip-spec  # Impl
wkappbot skill read verify-tool-or-guard-synthetic-live-static  # Task

## harness:skill (?i)[/\\](?:user-prompt-submit|session-start)\.sh$
wkappbot skill read on-load  # Usage: session briefing; these hooks pull, print OWNER.md, backfill
wkappbot skill read hermes-agent-vs-reflex-harness  # Impl: OWNER.md loader and skill drafts
wkappbot skill read cloud-vm-lifecycle-and-setup-script  # Task: run the hook, read its output

## wksplit-400-lock wkhippo-trace.py (auto: 578 lines, read on 2026-10-27)
## harness:skill **/wkhippo-trace.py
wkappbot skill read wksplit-cs-utility  # Usage
wkappbot skill read wksplit-smart-multi-language-dedup-round-trip-spec  # Impl
wkappbot skill read verify-tool-or-guard-synthetic-live-static  # Task

## wksplit-400-lock Invoke-WkHippoRecent.ps1 (auto: 522 lines, read on 2026-10-31)
## harness:skill **/Invoke-WkHippoRecent.ps1
wkappbot skill read wksplit-cs-utility  # Usage
wkappbot skill read wksplit-smart-multi-language-dedup-round-trip-spec  # Impl
wkappbot skill read verify-tool-or-guard-synthetic-live-static  # Task

## harness:skill (?i)[/\\]wk-(?:harness-min-copy|public-mask(?:-selftest)?|global-hooks)\.sh$
wkappbot skill read skill-store-one-home-per-skill-spec
wkappbot skill read harness-installer-owns-all-setup  # DECAY-SWAP 2026-11-21: proto-to-live-wiring scores 56; restore once it recovers to 60+
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task

## JS harness (tools/wkjs/README.md): a row flips to js only at 100% parity on both OSes.
## harness:skill (?i)tools[/\\]wkjs[/\\].*\.js$
wkappbot skill read agent-harness-landscape-2026-howto  # Usage: module + registry row (DECAY-SWAP 2026-11-13: proto-to-live-wiring scores 50; restore it once it recovers to 60+)
wkappbot skill read harness-guard-exemption-ladder-spec  # Impl: no pwsh needed (DECAY-SWAP 2026-11-13: harness-installer-owns-all-setup scores 35)
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: parity vs ps1

## Installer entry: install.cmd runs by its first line on Linux/macOS (no bash prefix); cmd.exe runs its branch.
## harness:skill (?i)[/\\]install-(?:seat|ps1)-selftest\.sh$
wkappbot skill read harness-installer-owns-all-setup  # Usage: the selftests of the ONE public installer
wkappbot skill read cross-family-harness-integration  # Impl: one entry for every family and shell
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: both directions, red first then green

## harness:skill (?i)[/\\]install\.cmd$
wkappbot skill read harness-installer-owns-all-setup  # Usage: the ONE public installer and its first-line contract
wkappbot skill read cross-family-harness-integration  # Impl: one entry for every family and shell
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: run it from each shell, never trust a read


## Installed hook scripts (owner 2026-11-13: every installed harness source carries a study lock; wkappbot-code/selftest-studylock.mjs lists any file without one)
## harness:skill (?i)[/\\]\.claude[/\\]hooks[/\\][\w.-]+\.py$
wkappbot skill read harness-installer-owns-all-setup  # Usage: the hooks the installer wires
wkappbot skill read agent-harness-landscape-2026-howto  # Impl: the user-install hook road
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: prove it by running the hook
## wksplit-400-lock stop_intent_coverage.py (auto: 440 lines, read on 2026-11-08)
## harness:skill **/stop_intent_coverage.py
wkappbot skill read wksplit-cs-utility  # Usage: six split-safety gates + 0-token determinism
wkappbot skill read wksplit-smart-multi-language-dedup-round-trip-spec  # Impl: round-trip + dedup spec
wkappbot skill read verify-tool-or-guard-synthetic-live-static  # Task: run-verify not parse-only

