# wkappbot-kih
Knowledge Intelligence Harness repo. Engine code only.
Every mechanically-enforced rule lives in `REFLEX.md`. This file is what a human reads and judges.
## FROM YOUR PREDECESSOR
Read `HANDOFF.md` first. Prior: `git show HEAD~1:HANDOFF.md`.
## harness:safe (?i)● (?:Bash|PowerShell)\(\s*wk-psrun\.cmd\b
## harness:skill (?i)[/\\]Test-WkRootRepoAlreadyActive\.ps1$
wkappbot skill read spokesman-root-command-constitution-howto  # Usage: ONE ROOT PER REPO rule this enforces
wkappbot skill read proto-to-live-wiring  # Impl: module + one-line seam discipline
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: prove it refuses a real duplicate launch
## Core Mandates
- WillKim tool independence: `willkim-tool-harness-independence-install-location`
- Pillars: integration, sub-1s perf, truth → `harness-gate-log-data-integrity`, `wk-tool-sub-1s-response-time-mandate`
- HARNESS IS CANONICAL (owner 2026-10-27): this repo works with NO WKAppBot checkout. wkhippo lives only in kih `bin/` (+ byte-identical `bin/wkhippo-lib/`); never add a `D:\GitHub\WKAppBot\bin` path, port a WKAppBot-only fix INTO kih instead → `hippocampus-living-memory`
- PROVE ON WINDOWS AND MACOS (owner 2026-10-28: the SDK repo is our per-platform compiler): a harness change made off-PC is verified by the SDK repo's `harness-windows-qa.yml` (windows-latest + macos-latest: machine id, PowerShell parse, hippo path, Python, launcher and Bash self-tests, macOS also under the stock /bin/bash 3.2); a push to a non-main SDK branch that touches the workflow runs it. Examples: run 40526697743 caught the Git Bash `reg query /v` machine-id bug; run 40612984780 caught the missing macOS machine id and a false PASS from an absent sha1sum; run 40613313520 green on kih 534f564.
- Suggest workflow every session → `suggest-co-resolve-2of2`
- >=9 bugs/cycle (live code), daily new detector, fleet-care diagnosis
- OWNER DIRECTIVE 2026-09-14: every NEWLY WRITTEN harness function must open with a profile-mark
  call, so a slow stage never has to be found by guessing after the fact. Bash: `command -v
  wk_stopwatch_lap >/dev/null 2>&1 && wk_stopwatch_lap "<label>"` as the FIRST executable line
  (see `.githooks/lib/handoff-gate-batch.sh` line 54 for the live pattern -- guarded so a missing
  stopwatch stays silent and never changes a verdict). PowerShell: the equivalent `$_wkPerf`
  checkpoint convention already used across `tools/wkharness*.ps1`.
## Tests
Smoke: `./wk-test.cmd`. Per-skill: `wk-agent-test`, `wk-cleanbaseline-test`, `wk-getcontent-test`, `wk-sourceread-test`, `wk-bomfix`, `wk-stop-test`, `wk-formattest`, `wk-likewhy`.
## harness:skill (?i)(?:tools[/\\]wkedit.*\.sh|tools[/\\]wkcodex.*\.ps1|tools[/\\]wkharness.*\.ps1|\.githooks[/\\]pre-push)
wkappbot skill read harness-source-edit-requires-skill-lock-howto  # Usage: default-deny, and extract-then-wire rather than growing a locked host
wkappbot skill read claude-md-harness-rules  # Impl: the rule syntax and the TIER ladder these files implement
wkappbot skill read cross-family-harness-integration  # Impl: one guard, four families -- a call site proves it, a definition does not
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: a guard is judged by what it REFUSES -- run it, never read it
## harness:skill (?i)[/\\]wkharness-common-receipt-checker\.ps1$
wkappbot skill read proto-to-live-wiring  # Usage: module extraction for Test-WkSkillStepIsReceipt function
wkappbot skill read harness-source-edit-requires-skill-lock-howto  # Impl: wired into wkharness-guards-skilledit.ps1 line 11
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: run receipt-checker self-test from canonical
## harness:skill (?i)[/\\]Get-WkOpenLoops\.ps1$
wkappbot skill read proto-to-live-wiring  # Usage: module extraction for open-loops detection (Type 1-4 detection, 1s budget)
wkappbot skill read harness-stop-guard-howto  # Impl: wired into Stop hook descent check
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: run selftest from canonical, verify REPORTED strings match detection type
## harness:skill (?i)[/\\]Get-WkOpenLoops-selftest\.ps1$
wkappbot skill read proto-to-live-wiring  # Usage: self-test for open-loops detection module
wkappbot skill read harness-stop-guard-howto  # Impl: wired into stop-hook descent check
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: run from canonical path, verify all 6 cases pass (4 types + empty + corrupt)
## harness:skill (?i)[/\\]Get-WkStableModelCache\.ps1$
wkappbot skill read guard-feeding-cache-confirm-before-block  # Usage: session-keyed model cache module for busy-fleet hot path
wkappbot skill read proto-to-live-wiring  # Impl: module extraction with file-based cache for process boundaries
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: run selftest from canonical, verify RESULT N/N with cross-process cache operations
## harness:skill (?i)[/\\]Get-WkStableModelCache-selftest\.ps1$
wkappbot skill read proto-to-live-wiring  # Usage: self-test for stable model cache across process boundaries
wkappbot skill read guard-feeding-cache-confirm-before-block  # Impl: validates file-based cache survives process boundaries
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: run from canonical path, verify all 3 cases pass (cross-process write/read, cache update, concurrent writes)
## SKILL TIERS FOR A GUARD (owner ruling 09-07). NO -impl tier. Two homes, split POLICY vs EVENTS:
## `<guard>-howto` IS the implementation+remedy skill -- one short entry per guard: what it refuses,
## the one-move fix, what stays exempt while blocked. `<guard>-ref` takes every dated INCIDENT/BUG/
## RESULT. WHY NO -impl: the harness is mostly POLICY, so an -impl tier fills with restatements, and a
## restatement that drifts becomes a WRONG COPY -- that is how forced-like-gate acquired a ROOT-only
## exemption it never needed. Usage/Impl/Task stay ROLE TAGS in a lock line, where one skill is Impl
## for one file and Usage for another; a suffix would freeze that. THE RULE THAT KEEPS A POLICY TIER
## ALIVE: the score divides by STEP COUNT, so in a -howto `--add-step` is the EXCEPTION and
## `--find/--replace` merge is the DEFAULT. Measured 09-07: appending two long steps took a skill
## 80 -> 0; merging the same content held it at 80.
## THE OPERATING LOOP (owner 09-07): ROOT writes each guard's SPEC into `<guard>-howto` IN ADVANCE
## and puts its TODOs there too; Haiku then executes from that skill. This is the cure for the disease
## the forced-like gate demonstrated -- a gate with no home parks its spec in a neighbour and inherits
## that neighbour's distinctions as law. It is also what makes delegation cheap: a brief assembled
## from the howto costs nothing, while a brief hand-rebuilt each time is why the dearest model ends up
## doing the chore itself. WRITING AHEAD MUST MERGE, NOT APPEND -- the score divides by step count, so
## stacking spec with `--add-step` sinks the very skill the tier-gate then reads, and the dispatch is
## refused for naming it. Dated events go to `-ref`; the howto stays a policy list.
## Liked reflexes [ALL]

- VERIFIED: restart a pushed branch -> wkappbot skill read sonnet-reflection --keep 'VERIFIED: restart a pushed branch'
- ONE SECTOR BUILDS ALL THREE PROTOS -> wkappbot skill read proto-to-live-wiring --keep 'ONE SECTOR BUILDS ALL THREE PROTOS'
- THE BRIEF ENDS AT .tmp (ROOT WIRES CANONICAL) AND NEVER ASKS FOR THE PROMOTION -> wkappbot skill read proto-to-live-wiring --keep 'THE BRIEF ENDS AT .tmp (ROOT WIRES CANONICAL) AND NEVER ASKS FOR THE PROMOTION'
- (A) session start or post-compaction, run steps 1+2 below. -> wkappbot skill read on-load --keep '(A) session start or post-compaction, run steps 1+2 below.'
- Two evidence lines under reflex: the Reflex-reinforce paragraph carries a wkappbot file read line -> wkappbot skill read harness-stop-guard --keep 'Two evidence lines under reflex: the Reflex-reinforce paragraph carries a wkappbot file read line'
- five CONTENT rules ride inside the ten parts -> wkappbot skill read agent-brief-standard-template --keep 'five CONTENT rules ride inside the ten parts'
- THE GATE DOES NOT RUN WHERE YOU ARE STANDING -> wkappbot skill read proto-to-live-wiring --keep 'THE GATE DOES NOT RUN WHERE YOU ARE STANDING'
- The three-artifact contract says BUILD three protos, never LAND them -> wkappbot skill read proto-to-live-wiring --keep 'The three-artifact contract says BUILD three protos, never LAND them'
- ONE-SHOT STOP REPLY, THE ROAD THAT PASSES ON THE FIRST TRY -> wkappbot skill read harness-stop-guard --keep 'ONE-SHOT STOP REPLY, THE ROAD THAT PASSES ON THE FIRST TRY'
- CITATION SPEC (owner 2026-10-03; EVIDENCE LINE FORM + IMPROVEMENT PARAGRAPH owner 2026-10-04 -> wkappbot skill read harness-stop-guard --keep 'CITATION SPEC (owner 2026-10-03; EVIDENCE LINE FORM + IMPROVEMENT PARAGRAPH owner 2026-10-04'
- once a sector can write canonical the byte-diff control stops working -> wkappbot skill read proto-to-live-wiring --keep 'once a sector can write canonical the byte-diff control stops working'
- keep source ASCII-only (code/comments) or plain Hangul; a PR body file takes no emoji -> wkappbot skill read harness-cp949-guard --keep 'keep source ASCII-only (code/comments) or plain Hangul; a PR body file takes no emoji'
- DECISION: the seam in canonical is a Test-Path, a dot-source, and ONE call -> wkappbot skill read proto-to-live-wiring --keep 'DECISION: the seam in canonical is a Test-Path, a dot-source, and ONE call'
- THE LIKE WINDOW: a like lasts until the next compaction, or the whole session before one -> wkappbot skill read harness-stop-guard --keep 'THE LIKE WINDOW: a like lasts until the next compaction, or the whole session before one'
- SAFETY: Get-WkStopNudgeDecision runs on the Stop event and layers checks in strict -> wkappbot skill read harness-stop-guard --keep 'SAFETY: Get-WkStopNudgeDecision runs on the Stop event and layers checks in strict'
- INPUT REFLEXES: ONE giyeok alone = YES, continue the in-progress task -> wkappbot skill read on-load --keep 'INPUT REFLEXES: ONE giyeok alone = YES, continue the in-progress task'
- RULE: keep 2 or fewer UNCONNECTED proto-suffix sources per folder. -> wkappbot skill read proto-cleanup-discipline --keep 'RULE: keep 2 or fewer UNCONNECTED proto-suffix sources per folder.'
- TRIGGER: a sector hands back workflow run results, deployment confirmations -> wkappbot skill read haiku-reflection --keep 'TRIGGER: a sector hands back workflow run results, deployment confirmations'
- ROAD: diff artifact before wiring and run its selftest yourself -> wkappbot skill read haiku-reflection --keep 'ROAD: diff artifact before wiring and run its selftest yourself'
- THE FAIL DIRECTION OF AN IDENTITY TEST FLIPS WHEN YOU MOVE IT -> wkappbot skill read harness-stop-guard --keep 'THE FAIL DIRECTION OF AN IDENTITY TEST FLIPS WHEN YOU MOVE IT'
- ps1 which fires after the block decision at -> wkappbot skill read sonnet-reflection --keep 'ps1 which fires after the block decision at'
- ROAD: diff artifact before wiring and run its selftest yourself, then rerun it on the merged tree -> wkappbot skill read haiku-reflection --keep 'ROAD: diff artifact before wiring and run its selftest yourself, then rerun it on the merged tree'
- run the diff yourself before reading one other number -> wkappbot skill read haiku-reflection --keep 'run the diff yourself before reading one other number'
- NEVER LEAVE VERIFIED-OR-UNVERIFIED SOURCE UNCOMMITTED -> wkappbot skill read proto-to-live-wiring --keep 'NEVER LEAVE VERIFIED-OR-UNVERIFIED SOURCE UNCOMMITTED'
- Every report paragraph carries an evidence citation. -> wkappbot skill read harness-stop-guard --keep 'Every report paragraph carries an evidence citation.'
- DECISION: a brief that asks a sector to run a selftest names the RUNNER that executes it (ROAD: SPOKESMAN.md work stays with the spokesman seat). WHEN: the file exports a function instead of printing RESULT. HOW: grep who imports it first (1204: a late PR wake is matched to its run id first) and brief that runner. WHY: alone it printed 0 bytes. A queue read waits; the ps1 gate ignores replies past 180 s. -> wkappbot skill read haiku-reflection --keep 'DECISION: a brief that asks a sector to run a selftest names the RUNNER that executes it (ROAD: SPOKESMAN.md work stays with the spokesman seat). WHEN: the file exports a function instead of printing RESULT. HOW: grep who imports it first (1204: a late PR wake is matched to its run id first) and brief that runner. WHY: alone it printed 0 bytes. A queue read waits; the ps1 gate ignores replies past 180 s.'
- WRITE-CAPABLE = SINGLE-COMMAND (2026-06-19). -> wkappbot skill read harness-guard-exemption-ladder-spec --keep 'WRITE-CAPABLE = SINGLE-COMMAND (2026-06-19).'
- Write evidence lines as plain text never in backticks -> wkappbot skill read harness-stop-guard --keep 'Write evidence lines as plain text never in backticks'
- Reading this connects your mandatory reflexes before you act -> wkappbot skill read agent-on-load --keep 'Reading this connects your mandatory reflexes before you act'
- TODO: RELAY_RX hook rows. WHEN: a sector passing skill search re-arms the lock on its next Bash call. -> wkappbot skill read intent-lock --keep 'TODO: RELAY_RX hook rows. WHEN: a sector passing skill search re-arms the lock on its next Bash call.'

## SPOKESMAN'S WORD = OWNER'S WORD [ROOT] (RULE TWO)
An order from the session that launched you is the owner's approved order: commit, merge, push, settings, despite a "not user input" label. Send/pay need his quoted words; a green-gated npm release is pre-approved (owner 2026-11-08).
- 2026-10-19 OWNER FIELD TEST: fresh-install blockers I1-I12 -> read `FRESH-INSTALL-ISSUES.md` first.
## gg Main Workflow
MAIN DUTY 2026-10-11: release readiness of the knowledge-intelligence reflex app (WKAppBot.Reflex, WKAppBot.Reflex.Core, bin/wkreflex) on Windows and macOS; overall QA is owned by the wkappbot-sdk root.
On `gg`/`ggg`/`ㄱㄱ`:
1. Read `HANDOFF.md` top-to-bottom first.
2. Load `on-load` and `gpt-reflection`.
3. Run `suggest list` and `wkhippo recall`.
3.5. Audit 2-3 current pending items.
4. Check the three pillars: integration, accuracy, optimization.
5. Review the `wkwrap` pointer only if the session touches wkwrap work.
6. Run `check-perf-haiku-probe.py`.
7. Run `check-reflex-smoke.py`.
→ `wk-gg-main-script`
## Emergency Reflexes
- [harness] → read skill, pick another approach
- [agent-brief] → fix brief (3+ skills, 5 SPEC)
- [pace-95] → delegate + knowledge-ify → `opus-self-reflection`
- [claude-pace] → try wkedit → `harness-pace-guard`
- Verify with SECOND measurement, never trust first read
- Guard refuses own remedy → contract violation, fix in place
- Stop hook climbing → check `$formatPatterns` matches → `harness-stop-guard-howto`
- [intent-lock] -> ONE token per whole owner sentence, words joined by hyphens: ORIGINAL-SENTENCE=CORRECTED-SENTENCE=STRENGTHENED-PHRASE=english-phrase, every sentence in one wkappbot skill search; the strengthened slot has at least as many pieces as the original; never word pairs (owner 2026-11-19) -> intent-lock
## Harness Rules (Synced from personal-docs)
## THE SAFE, WARN AND BLOCK TIERS NOW LIVE IN REFLEX.md, moved 2026-09-13 on the owner's order.
## Nine block rules, six safe rules and one warn rule left this file; their patterns and bodies are
## unchanged, only their address. Both readers load REFLEX.md at the repo root and at the global
## user path, on the same fail-open terms as this file. THE ORDER WAS THE POINT: safe and warn
## crossed first because an exemption that stops being read is LOUD -- the next `git status` or `wc`
## is refused within minutes -- while a lock that stops being read is SILENT, since the edit simply
## succeeds. The study locks below are the silent class and move LAST, only once a refusal proves
## the study-lock reader enforces what REFLEX.md says. -> wkappbot skill read reflex-md
## harness:skill (?i)[/\\]?wkareyouready\.(?:cmd|ps1|sh)$
wkappbot skill read wkareyouready  # Usage: the three exit codes, why exit 2
wkappbot skill read harness-busy-fleet-guard  # Impl: the residue blockers it reports
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: run it, never trust a read (tag must be Task, not Verify -- `wkareyouready` 9)
## harness:skill (?i)[/\\]Get-WkAyrRefusalText[\w-]*\.ps1$
wkappbot skill read wkareyouready  # Usage: -Start-only contract; a tree-state count is unsatisfiable
wkappbot skill read git-concurrent-guard  # Impl: touch-only-your-own pinset, MEASURED not assumed
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: live no-override run, never a green fixture suite
## ENV VAR REFLEX: caller-settable gate var = BACKDOOR, delete; harness-set-from-lineage read-only var = SIGNAL, keep (WKHARNESS_AGENT_MODEL). The line is AUTHORSHIP. First aid: neutralise at init.
## A BRIEF PROVES READING BY QUOTING, NOT BY NAMING (owner 09-11). Counting `skill read` lines is
## satisfied by three unrelated ids, which is how a session pads a brief to keep the work in its own
## hands. Every dispatch must carry >=1 VERBATIM fragment (>=40 chars) from a named skill that is
## neither `agent-on-load` nor a `*-reflection` -- boilerplate proves nothing. A padded skill has no
## sentence to quote. -> agent-brief-standard-template
## A BRIEF ASKING FOR A NEW SOURCE FILE MUST SPELL OUT THE TWO-STEP CREATE (owner 09-11), both paths
## written: Write the full content to a `.txt` under `.tmp`, then `wkappbot file write <target>
## --source-file <that .txt>`. The suffix does NOT save a create -- root-wkedit-only fires on the
## EXTENSION alone, `-proto` included. Measured 09-11: a sector given a bare `.ps1` target tried
## redirect, Set-Content, Add-Content and `[IO.File]`, was refused four times, and landed two 0-byte
## files. An empty file is worse than none: it reads as a deliverable. -> haiku-reflection-howto 21
## WHAT GOES IN WHICH TIER (owner 09-11): a CORE holds REFLEXES only. A spec, an implementation or a
## procedure goes to `-howto`. A work record, a dated incident or anything else goes to `-ref`. The
## score divides by step count, so a core that accumulates specs sinks and seals every lock naming it.
## NO SCOPE-EXIT HOOK EXISTS IN PS 5.1 -- no destructor, no defer; local disposal is GC-timed. To
## instrument function exit, AST-REWRITE at dot-source time (wrap each body in try/finally); never a
## proxy command, which changes pipeline semantics. The entry tracer needs none of this: a span is
## next-timestamp minus this one, so one terminal marker at flush closes the last span.
## DELEGATE TO THE YOUNGEST ONLY (owner 08-30). Every delegation tool, choice set of exactly one. Naming a dearer tier is never correct -- that is the SYSTEM's call, and an unmatched family is equally forbidden. Youngest stuck? Fix the BRIEF. -> claude-code-agent-tier-routing
## ── PER-SOURCE SPEC LOCKS ──
## harness:skill (?i)[/\\]wkharness-(?:claude-(?:main|stop)|guards-stop(?:-checks)?)\.ps1$
wkappbot skill read harness-stop-guard
## harness:skill (?i)[/\\]wkharness-claude-stop[/\\].*\.ps1$
wkappbot skill read cross-family-harness-integration  # DECAY-SWAP 2026-09-27: harness-stop-guard 43/LOW; restore once score recovers to 60+
wkappbot skill read proto-to-live-wiring-howto
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto
## harness:skill (?i)[/\\]wkharness-guards-git(?:-(?:read|write|mgmt))?\.ps1$
wkappbot skill read wkharness-guards-howto
## harness:skill .tmp/**/*-proto*.*
wkappbot skill read proto-cleanup-discipline
wkappbot skill read verify-tool-or-guard-synthetic-live-static
wkappbot skill read harness-source-edit-requires-skill-lock-howto
## harness:skill .tmp/**/*-probe*.*
wkappbot skill read proto-cleanup-discipline
wkappbot skill read verify-tool-or-guard-synthetic-live-static
wkappbot skill read harness-source-edit-requires-skill-lock-howto
## gg quick-diag per-step locks
## harness:skill (?i)[/\\]gg[/\\]?gg_main\.py$
wkappbot skill read wk-gg-main
wkappbot skill read wk-gg-main-script
wkappbot skill read wk-tool-sub-1s-response-time-mandate
## harness:skill (?i)[/\\]gg[/\\]_common(?:-haiku-probe)?\.py$
wkappbot skill read wk-gg-main-script
wkappbot skill read wk-gg-main
wkappbot skill read verify-tool-or-guard-synthetic-live-static
## harness:skill (?i)[/\\]gg[/\\]check-stepcount(?:-haiku-probe)?\.py$
wkappbot skill read wk-gg-main-script
wkappbot skill read on-load
wkappbot skill read claude-md-harness-rules
## harness:skill (?i)[/\\]gg[/\\]check-letter(?:-haiku-probe)?\.py$
wkappbot skill read wk-gg-main
wkappbot skill read on-load
wkappbot skill read wk-gg-main-script
## harness:skill (?i)[/\\]gg[/\\]check-pace(?:-haiku-probe)?\.py$
wkappbot skill read harness-pace-guard
wkappbot skill read wk-gg-main-script
wkappbot skill read wk-tool-sub-1s-response-time-mandate
## harness:skill (?i)[/\\]gg[/\\]check-suggest(?:-haiku-probe)?\.py$
wkappbot skill read suggest-workflow
wkappbot skill read suggest-co-resolve-2of2
wkappbot skill read ask-suggest-priority-batching
## harness:skill (?i)[/\\]gg[/\\]check-pending(?:-haiku-probe)?\.py$
wkappbot skill read harness-pending-protect
wkappbot skill read wk-gg-main-script
wkappbot skill read on-load
## harness:skill (?i)[/\\](?:gg[/\\]check-lockscore|wk-lockscore-sweep)[\w.-]*\.(?:py|ps1)$
wkappbot skill read harness-tier-score-guard-howto
wkappbot skill read claude-md-harness-rules
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto
## harness:skill (?i)[/\\]gg[/\\]check-guardlog(?:-haiku-probe)?\.py$
wkappbot skill read guard-block-recurrence-failure-score
wkappbot skill read incident-trauma-reflex
wkappbot skill read claude-md-harness-rules
## harness:skill (?i)[/\\]gg[/\\]check-perf(?:-haiku-probe)?\.py$
wkappbot skill read wk-tool-sub-1s-response-time-mandate
wkappbot skill read wktool-pattern
## harness:skill (?i)[/\\]gg[/\\]check-stuckloop(?:-proto)?\.py$
wkappbot skill read guard-block-recurrence-failure-score
wkappbot skill read wk-gg-main-script
wkappbot skill read verify-tool-or-guard-synthetic-live-static
## harness:skill (?i).*wk-promote-codex-adapter-fallback-(?:probe|selftest)\.ps1$
wkappbot skill read codex-cli-wkappbot-usage
wkappbot skill read codex-opus-agent-delegation
wkappbot skill read verify-tool-or-guard-synthetic-live-static
wkappbot skill read harness-source-edit-requires-skill-lock
## harness:skill **/wk-guardtest-suites/**/*.ps1
wkappbot skill read repo-official-verifier
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto
## harness:skill **/wkharness-guards-promotesize/**/*.ps1
wkappbot skill read proto-to-live-wiring-howto
wkappbot skill read proto-cleanup-discipline
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto
## harness:skill **/wkharness-guards-backup/**/*.ps1
wkappbot skill read wkedit  # Usage: the .bak-<stamp>.txt destination format this writes, and why beside the file beats the TEMP folder
wkappbot skill read proto-to-live-wiring-howto  # Impl: ONE routine for four former copies -- the seam is a dot-source plus one call, nothing else
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: prove it by restoring a backup and comparing BYTES, never by the returned path
## harness:skill **/wkharness-write-target/**/*.ps1
wkappbot skill read harness-source-edit-requires-skill-lock-howto
wkappbot skill read proto-to-live-wiring
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto
## harness:skill (?i)[/\\]Test-WkSlowBlockExempt[\w.-]*\.ps1$
wkappbot skill read harness-slow-timeout-guard
wkappbot skill read proto-to-live-wiring-howto
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto
## harness:skill (?i)[/\\]Get-WkSkillStoreRoots\.ps1$
wkappbot skill read harness-tier-score-guard-howto
wkappbot skill read proto-to-live-wiring-howto
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto
## harness:skill **/wkharness-post-context/**/*.ps1
wkappbot skill read harness-stop-guard-howto
wkappbot skill read proto-to-live-wiring
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto
## harness:skill **/wkharness-common-posthook/**/*.ps1
wkappbot skill read proto-to-live-wiring-howto
wkappbot skill read cross-family-harness-integration
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto
## brief-reftier-gate: a brief must never require a delegate to read a dated -ref incident archive.
## harness:skill **/wkharness-common-briefreftier/**/*.ps1
wkappbot skill read agent-brief-standard-template  # Usage: the ten-part brief shape this check protects
wkappbot skill read proto-to-live-wiring  # Impl: module + seam discipline this check follows
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: proven by live-fire from canonical, not the proto
## harness:skill **/wkharness-agy-post/**/*.ps1
wkappbot skill read agy-harness-integration-howto  # Usage: the agy hook contract
wkappbot skill read cross-family-harness-integration  # Impl: is the RECOVERY reachable
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: prove it by BREAKING the subject
## harness:skill **/wkharness-codex-post/**/*.ps1
wkappbot skill read proto-to-live-wiring-howto  # Usage: a move is not a copy
wkappbot skill read cross-family-harness-integration  # Impl: the codex post hook contract and its own self-test flag
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: prove it by BREAKING the subject
## harness:skill **/wkharness-common-initguard/**/*.ps1
wkappbot skill read proto-to-live-wiring-howto  # Usage: seam + module discipline
wkappbot skill read cross-family-harness-integration  # Impl: is the RECOVERY reachable
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: prove it by BREAKING the SUBJECT, never the recovery
## harness:skill **/wkharness-claude-post/**/*.ps1
wkappbot skill read proto-to-live-wiring-howto  # Usage: seam + module discipline
wkappbot skill read cross-family-harness-integration  # Impl: is the RECOVERY reachable
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: prove it by BREAKING the load, never by a healthy run
## harness:skill (?i)[/\\]create-session-model(?:\.selftest)?\.js$
wkappbot skill read agent-harness-landscape-2026-howto
wkappbot skill read proto-to-live-wiring
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto
## Two consumers read two scores: a passing study-lock is no proof the tier-gate passes. Trim by count.
## harness:skill (?i)tools[/\\].*\.(?:ps1|cs)$
wkappbot skill read harness-source-edit-requires-skill-lock  # Usage: default-deny + extract-then-wire
wkappbot skill read proto-to-live-wiring  # Impl: module + one-line seam, ROOT wires canonical
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: is the RECOVERY reachable -- run it, never read it (keep every lock of this catch-all at score 60 or more, or no new tools file can be created)
## stepdedupe: counts DISTINCT steps so HQ union-merge dupes stop dragging a skill under the gate. emergency9: the 9 classes the LIVE PreToolUse path allowed 08-01, called from wkharness.ps1 ABOVE every early exit -- that placement IS the guard. Both reads decay-swapped 09-05/06.
## E15: a promotion file must never load a -proto/-probe dep.
## harness:skill (?i)[/\\]wkharness-guards-e15-delete[\w.-]*\.ps1$
wkappbot skill read harness-skill-delete-guard  # Usage: the precedent
wkappbot skill read proto-to-live-wiring-ref  # Impl: manufactured-green (step 9)
wkappbot skill read harness-source-edit-requires-skill-lock  # Task: default-deny + placement
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Verify: prove the RED first
## E16 delete-step sibling verify. INVARIANT: wire ABOVE wkharness.ps1 ~L770 early-exit, never in wkharness-guards.ps1 (unreachable, live 08-23). Same lesson as E1/E14/E15.
## harness:skill (?i)[/\\]wkharness-guards-e16-deletestep[\w.-]*\.ps1$
wkappbot skill read harness-skill-delete-guard  # Usage: the incident this guard closes
wkappbot skill read proto-to-live-wiring-ref  # Impl: placement-is-the-fix (incident 1)
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Verify: live-fire, not self-test
## WHO IS CALLING -- root or subagent. INVARIANT: derive it, never seed false. Once computed below its consumer, emergency9's nine classes went inert at 78/78.
## harness:skill (?i)[/\\]wkharness-common-subagentid\.ps1$
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: step 20 IS this incident
wkappbot skill read wkharness-guards-howto  # Impl: who reads isSubagent
wkappbot skill read proto-to-live-wiring  # Usage: rationale in module, one seam line
## Draft-completeness predicate (INVARIANT: import field list, never retype).
## harness:skill (?i)[/\\]wkharness-common-draftcomplete\.ps1$
wkappbot skill read harness-stop-guard-howto  # Task: the field contract
wkappbot skill read proto-to-live-wiring  # Impl: module + one seam line
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Usage: inject paths, .tmp lies
## The ONE knowledge-op predicate (two copies disagreed). SCORE TRAP: an --add-step LOWERS a score.
## harness:skill (?i)[/\\]wkharness-common-knowledgeop\.ps1$
wkappbot skill read claude-md-harness-rules  # Usage: what a knowledge-op is
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: read case NAMES, not the tally
wkappbot skill read proto-to-live-wiring
## Fleet-window ladder by session SIZE (INVARIANT: delegation stays permitted at every tier).
## harness:skill (?i)[/\\]wkharness-common-bfwindow\.ps1$
wkappbot skill read harness-busy-fleet-guard
wkappbot skill read proto-to-live-wiring
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto
## harness:skill (?i)[/\\]wkharness-common-stepdedupe\.ps1$
wkappbot skill read harness-tier-score-guard-howto
wkappbot skill read claude-md-harness-rules
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto
## harness:skill **/wkharness-stop-draft/**/*.ps1
wkappbot skill read harness-stop-guard-howto
wkappbot skill read proto-to-live-wiring
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto
## harness:skill **/wkharness-guards-stop-checks/**/*.ps1
wkappbot skill read harness-stop-guard
wkappbot skill read proto-to-live-wiring
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto
## harness:skill (?i)[/\\](?:Test-WkStopNoFormatRecite|wkharness-stop-escalation)\.ps1$
wkappbot skill read proto-to-live-wiring
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto
wkappbot skill read claude-md-harness-rules
## harness:skill (?i)[/\\]wkharness-guards-stop[/\\][\w.-]+\.ps1$
wkappbot skill read harness-stop-guard-howto
wkappbot skill read proto-to-live-wiring
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto
## harness:skill (?i)[/\\]wkharness-common-delegation[/\\][\w.-]+\.ps1$
wkappbot skill read harness-busy-fleet-guard-howto
wkappbot skill read wkharness-guards-howto
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto
## harness:skill (?i)[/\\]wkharness-guards-stop-(?:next)?readiness\.ps1$
wkappbot skill read harness-stop-guard-howto
wkappbot skill read agent-debrief-gate-howto
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto
## harness:skill (?i)^wk(?!.*-(?:sonnet|haiku|opus)\b)[\w.-]*(?<!-probe)(?<!-proto)\.(?:cmd|ps1)$
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto
wkappbot skill read proto-cleanup-discipline
wkappbot skill read harness-edit-write-skill-bypass
## harness:skill (?i)[/\\]Agent\.(?:cmd|ps1|routing\.ps1)$
wkappbot skill read agent-cmd
wkappbot skill read codex-opus-agent-delegation
wkappbot skill read claude-code-agent-tier-routing
## harness:skill (?i)[/\\]?wk-reflexpay\.(cmd|ps1)$
wkappbot skill read reflex-integrity-guard
wkappbot skill read delegation-completion-reflex-like-spec
wkappbot skill read reflex-merit-lifecycle
## harness:skill wk*agent-name*
wkappbot skill read gpt-reflection
wkappbot skill read wkagent-name-tool
wkappbot skill read wktasklist-intelligent-management
## harness:skill (?i)[/\\]model-detect[/\\]claude\.ps1$
wkappbot skill read wkagent-name-tool
wkappbot skill read wkagent-name-tool-ref
## harness:skill (?i)[/\\]wkharness-codex-modelvalidate[\w.-]*\.ps1$
wkappbot skill read codex-tool-wrappers
wkappbot skill read harness-codex-pace-guard
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto
## harness:skill (?i)[/\\]Get-WkCodexPaceInfo(?:-proto)?\.ps1$
wkappbot skill read guard-feeding-cache-confirm-before-block
## harness:skill (?i)Get-WkWriteLocationVerdict\.ps1$
wkappbot skill read proto-to-live-wiring
wkappbot skill read verify-tool-or-guard-synthetic-live-static
wkappbot skill read harness-source-edit-requires-skill-lock
## Stop-format modules. Format-strike VERDICT (INVARIANT: extract, never inline).
## harness:skill (?i)[/\\]wkharness-guards-stop-formatstrike-verdict\.ps1$
wkappbot skill read harness-stop-guard-howto  # Task: step 57 IS this module's spec
wkappbot skill read proto-to-live-wiring  # Impl: never dot-source a probe filename
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Usage: run from CANONICAL
## harness:skill (?i)[/\\]wkharness-guards-stop-(?:emergencylink|nextaction|passreceipt|userlang)\.ps1$
wkappbot skill read harness-stop-guard-howto
wkappbot skill read wkharness-guards-howto
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto
## agentchild/wiringcheck/hooks-heal modules (see harness-guards-howto for details).
## harness:skill (?i)[/\\](?:wkharness-guards-(?:agentchild|wiringcheck)|wkharness-claude-hooks-heal)\.ps1$
wkappbot skill read proto-to-live-wiring
wkappbot skill read wkharness-guards-howto
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto
## Lock-repoint exemption predicate (breaks self-referential deadlock at proto time). -> HANDOFF.md
## harness:skill (?i)[/\\]lockrepoint-exempt-module\.ps1$
wkappbot skill read claude-md-harness-rules  # Usage: study-lock semantics
wkappbot skill read harness-tier-score-guard-howto  # Impl: the score bands
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto
## Commit-time gates (INVARIANT: per-file 3-skill; role tag Usage/Impl/Task, never Verify). COMMENT PLACEMENT IS LOAD-BEARING (08-30): notes go ABOVE the pattern, reads follow with nothing between -- a note between reads cuts the entry count 4->2. Applies to EVERY lock here.
## harness:skill (?i)[/\\]\.githooks[/\\]lib[/\\][\w.-]+\.sh$
wkappbot skill read proto-to-live-wiring-howto  # Usage: where a commit gate sits; fix the script, not its caller
wkappbot skill read cross-family-harness-integration  # Impl: the letter contract these gates enforce (DECAY-SWAP 2026-09-27: claude-session-handoff-howto 53/LOW; restore once howto oversize clears)
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: run it, not a diff read
## harness:skill (?i)[/\\]migrate-claudemd-inline-locks\.ps1$
wkappbot skill read deterministic-task-write-tool-not-agent-manual-loop
wkappbot skill read harness-diet-score-guard-ref
## harness:skill (?i)[/\\]Test-WkLetterGcTmpGate\.ps1$
wkappbot skill read wkgc-tmp  # Usage: the purge these gate, and its traps
wkappbot skill read claude-md-harness-rules  # Task: study-lock and glob semantics
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Verify: BOTH directions
## wkharness.ps1 modules: own small lock, not the hub's fourteen (Test-WkLetterGcTmpGate uses the specific lock above). HANDOFF.md edit on the .tmp purge at TOOL-CALL time (Stop is per-family, dead for agy/codex).
## harness:skill **/wkharness/**/*.ps1
wkappbot skill read wkgc-tmp  # Usage: the purge these gate, and its traps
wkappbot skill read claude-md-harness-rules  # Task: study-lock and glob semantics
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Verify: BOTH directions
## harness:skill (?i)[/\\]wkharness-guards-infra[/\\][\w.-]+\.ps1$
wkappbot skill read harness-stall-guard  # Usage: the stall window, its resets and its exemptions
wkappbot skill read proto-to-live-wiring  # Impl: module plus a one-line seam, the old lines kept as a rollback branch
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: run the module selftest, then evaluate the seam
## HOT-PATH READER. INVARIANT + the 835ms measurement: `harness-source-edit-requires-skill-lock-howto` step 21.
## harness:skill **/wkharness-common-onload-scan/**/*.ps1
wkappbot skill read wk-tool-sub-1s-response-time-mandate  # Usage: the hot-path budget this exists to meet
wkappbot skill read proto-to-live-wiring  # Impl: module + net-zero seam, canonical path never .tmp
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: the false-block control is the only case that matters
## FORCED-STUDY REFUSAL. INVARIANT: returns TEXT or EMPTY, never a new refusal -- an empty parse keeps the caller's existing block, so the only new outcome is a sharper message. Lived in the enforcer copy the live path never loads.
## harness:skill **/wkharness-common-forcedstudy/**/*.ps1
wkappbot skill read claude-md-harness-rules
wkappbot skill read proto-to-live-wiring
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto
## FORCED-LIKE DEBT. INVARIANT: only ever APPENDS to a refusal already in flight -- a NEW block here would refuse DELEGATION, the escape every other guard points at. Fails open to empty. Ledger lives under .tmp beside forced-study; the two are one concern and share one directory rule.
## harness:skill **/wkjs/guards/stop/**/*.*
wkappbot skill read harness-stop-guard  # Usage: Stop gates ported here, ps1 order
wkappbot skill read proto-to-live-wiring  # Impl: one module per gate
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: selftest + stop-parity.js
## ON-LOAD COMPLIANCE HOST: forced-STUDY clears on a READ by design (Get-WkStudiedFromChatlog.ps1:4).
## harness:skill (?i)[/\\]wkharness-common-onload-compliance\.ps1$
wkappbot skill read on-load  # Usage: what the session-start pipeline owes and when it runs
wkappbot skill read claude-md-harness-rules  # Impl: study-lock semantics and the TIER ladder
wkappbot skill read delegation-completion-reflex-like-spec  # Task: the like-versus-read contract this host will move to

## FORCED-LIKE: no ROOT/agent axis; empty means NOT RUNNING or PAID, so verify live. Seams -> forced-like-gate
## harness:skill **/wkharness-common-forcedlike/**/*.ps1
wkappbot skill read forced-like-gate
wkappbot skill read proto-to-live-wiring
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto
## harness:skill **/wkharness-guards-onload-enforce-demix/**/*.ps1
wkappbot skill read harness-source-edit-requires-skill-lock-howto  # Usage: extract-first, own-folder-own-lock
wkappbot skill read proto-to-live-wiring  # Impl: module + selftest, ROOT wires the seam
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: self-test run from canonical, not .tmp
## Test-WkDeleteStepHasSibling refuses a delete-step whose content has no SIBLING-tier copy. CORRECTED 09-07, the 09-06 line claiming same-skill merge-delete passes 8/8 is WRONG: merging into another step of the SAME skill was refused twice, and the quote must match a sibling near-verbatim -- migrate to the sibling first, then delete. -> harness-skill-delete-guard
## harness:skill (?i)[/\\]wkharness-common-deletestepverify\.ps1$
wkappbot skill read harness-skill-delete-guard  # Usage: the incident this guard closes (step 8 TODO)
wkappbot skill read harness-source-edit-requires-skill-lock-howto  # Impl: extract-then-wire; E16 must read full skill text
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto
## INVARIANT: a gate must not remove the only route to what it gates. -> HANDOFF.md letter-gate
## harness:skill **/self-test.sh
wkappbot skill read wksplit-cs-utility  # Usage: six split-safety gates + 0-token determinism
wkappbot skill read wksplit-smart-multi-language-dedup-round-trip-spec  # Impl: round-trip + dedup spec
wkappbot skill read verify-tool-or-guard-synthetic-live-static
## harness:skill **/Build-WkChatlogIndex.ps1
wkappbot skill read wksplit-cs-utility  # Usage: split-safety gates
wkappbot skill read wksplit-smart-multi-language-dedup-round-trip-spec  # Impl: round-trip + dedup
wkappbot skill read verify-tool-or-guard-synthetic-live-static
## harness:skill (?i)[/\\]session_index\.py$
wkappbot skill read hippo-indexer-master  # Usage: spec step 7 is the contract this file implements
wkappbot skill read proto-to-live-wiring  # Impl: module + seam discipline; ensure_sessions_table=ensure_schema alias, refresh_delta folder-mtime delta
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: 8/8 tests confirm alias; second refresh proves 0 folders scanned
## wksplit-400-lock global_indexer.py (auto: 682 lines, read on 2026-09-29)
## harness:skill **/global_indexer.py
wkappbot skill read proto-to-live-wiring-howto  # Usage: the brief shape and the promotion sequence
wkappbot skill read proto-to-live-wiring-ref  # Impl: every wiring defect paired with the check that caught it
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: run-verify after edit


## harness:skill (?i)[/\\]wkhippo_\w*selftest\.py$
wkappbot skill read hippocampus-living-memory  # Usage: what dump_raw keeps
wkappbot skill read proto-to-live-wiring  # Impl: both bin/ copies byte-identical
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: all hippo selftests from canonical
## harness:skill (?i)[/\\]wkharness-rootboard\.py$
wkappbot skill read harness-stop-guard  # Usage: printed by the stop hook after inbox; fail-open contract
wkappbot skill read wk-tool-sub-1s-response-time-mandate  # Impl: must complete under 1 second; read lease files only
wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: run it, verify output, never trust a read


## Skill news [ALL]

- wkappbot skill read harness-stop-guard --keep 'ROAD 1217a: judge a hub-route Stop proto under real Codex before wiring.' --keep 'ROAD 1210: reply = the linted draft, byte for byte, with the'
- wkappbot skill read proto-to-live-wiring --keep 'ROAD 1217b: draft a new source as a txt, no proto suffix.'
- wkappbot skill read haiku-reflection-howto --keep 'a named-skill debt clears by a fresh bare read of the referenced' (add-step) --keep 'tier-score gate: when a referenced skill scores below 60, the brief is' (add-step) --keep 'on-load gateway: mandatory skill reads block all Bash calls until wkappbot skill' (add-step)
- OWNER 2026-12-11 seat 1211, typed by him: "818도 분류기 막히면 같은 방식으로 머지해". Scope: merge kiexpert/wkappbot-sdk PR 818 only, pinned sha 6195cadbba646a4a3d9c48580781b5e508e8b599. Safe: one workflow step retries npm publish 3x only on the sigstore TLOG 500; provenance kept, no secret printed.

## CLOUD FIRST CALL [ALL]
Every seat runs `./install.cmd` (or `bash install.cmd`) first (`--seat` for a spokesman). `install.cmd` runs by its first line on Linux/macOS, so no bash prefix is needed there; cmd.exe still runs its Windows branch. Study predecessors YOURSELF, never through a sector (owner 2026-11-25): from the repo root `wkhippo reflex --remote --since 3d` lists the sessions archived on the origin history branch, `wkhippo reflex --remote SID --summary` opens one; never dump `--rows` of everything into the session. -> spokesman-root-command-constitution step 4

## SPOKESMAN HANDOFF [SPOKESMAN ONLY]
Read SPOKESMAN.md in this repo with the Read tool, whole (one section per seat, PC and mobile).
