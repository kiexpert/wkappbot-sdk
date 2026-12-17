# PARITY: pwsh hub refusal tags vs JS registry rows

Scope: refusal tags printed by Block / Reason / WriteLine emitters in tools/wkharness*.ps1 and the modules under tools/wkharness-*/ (sources read at /home/user/wt-c, branch kih-1123a-int). JS side: tools/wkjs/registry.json (40 rows: pre 31, post 3, stop 6; js 35, shadow 5).

Method: grep for bracketed tags on Block/Reason/WriteLine lines, then check each tag against the registry `tag` and `ps1Tag` fields. Tags that appear only in selftests, status fixtures or Write-Section headings are not refusals and are excluded. This is a best-effort exhaustive pass over the emitters found by grep, not a proof of completeness.

Status key: js = registry row mode js; shadow = mode shadow; MISSING = no registry row carries this tag.

## PreToolUse

| tag | ps1 source file:line | JS registry row |
|---|---|---|
| emergency-edit | tools/wkharness-claude-main/Invoke-WkEmergencyEditDoor.ps1:92 | emergency-edit (js) |
| emergency9 | tools/wkharness-claude-main-earlybudget.ps1:891 | emergency9 (js) |
| wkharness-agent-brief-guard | tools/wkharness.ps1:528 | agent-brief (js) |
| spec-gate | tools/wkharness.ps1:530 | MISSING (agent-brief row covers only the brief guard tag) |
| native-agent-7mb | tools/wkharness.ps1:800 | native-agent-7mb (shadow) |
| anti-knowledge | tools/wkharness.ps1:1081 | bare-like (shadow) |
| busy-fleet-guard | tools/wkharness.ps1:1209 | busy-fleet (js) |
| heart-v2 | tools/wkharness.ps1:1263 | heart-v2 (js) |
| study-lock | tools/wkharness-heart-v2.ps1:572 | study-lock (js) |
| on-load | tools/wkharness-guards-onload-enforce-demix.ps1:402 | on-load (js) |
| forced-study | tools/wkharness-guards-onload-enforce-demix.ps1 (forced-study module) | forced-study (js) |
| skilledit-guard | tools/wkharness.ps1:916 | skill-receipt (js, ps1Tag skilledit-guard) |
| skilledit-bytecap-guard | (ps1 module retired 2026-12-06, js only) | skill-bytecap (js) |
| oversize-skilllocked | tools/wkharness-guards-oversize-skilllocked-block.ps1 | oversize-skilllocked (js) |
| skilledit-stepcount-guard | tools/wkharness-guards-skilledit-stepcount.ps1:117 | MISSING |
| skill-move-guard | tools/wkharness-claude-main-earlybudget.ps1:1157 (skill-delete-guard emitter) | skill-move-guard (js) (tag differs: skill-delete-guard emitted, not checked) |
| skill-delete-guard | tools/wkharness-claude-main-earlybudget.ps1:1157 | MISSING |
| skill-guard | tools/wkharness-guards-write.ps1:64 | MISSING (CodexPreToolPolicy.ps1:384 also emits skill-guard) |
| skill-list-guard | tools/wkharness-guards-write.ps1:129 | MISSING |
| subagent-config-guard | tools/wkharness-guards-write.ps1:158 | MISSING |
| emergency-write-freeze | tools/wkharness-claude-main-earlybudget.ps1:1417 | write-freeze (shadow, ps1Tag emergency-write-freeze) |
| interpreter-write-freeze | tools/wkharness-claude-main-earlybudget.ps1:1356 | MISSING |
| gc-tmp | tools/wkharness/Test-WkLetterGcTmpGate.ps1 | letter-gc-tmp (js) |
| askonly-guard | tools/wkharness-guards-askonly/Test-WkAskOnlyToolBlock.ps1:29 | askonly (js) |
| createsession-model | (create_session model rewrite, no Block tag) | createsession-model (js) |
| intent-lock | tools/wkharness-claude-stop/Test-WkIntentPlanStated.ps1 (plus Get-WkIntentLockV2) | intent-lock (js) |
| named-skill-debt | tools/wkharness-common-forcedlike/Get-WkNamedSkillDebtNote.ps1 | named-skill-debt (js) |
| forced-like-gate | tools/wkharness-guards-agent.ps1:287 (Get-WkForcedLikeDebtNote note, not a Block) | MISSING |
| reflex-pulse-gate | tools/wkharness-guards-agent.ps1:287 (tag named, no Block emitter found) | MISSING (delegation-completion-reflex-like-spec is a spec skill, not a row) |
| agent-brief-spec-todo | tools/wkharness-guards-agent.ps1:222 (spec-todo) | MISSING |
| agent-on-load | tools/wkharness-guards-agent.ps1:203 | MISSING |
| agent-skill-update-guard | tools/wkharness-guards-agent.ps1:156 | MISSING |
| agent-leak-guard | tools/wkharness-guards-agent.ps1:88 | MISSING |
| agent-debrief-gate | tools/wkharness-agent-debrief-codex.ps1:55 | MISSING |
| agent-failure-reflection-gate | tools/wkharness-guards-agent-failure-reflection.ps1:668 | MISSING |
| tier-gate | tools/wkharness-guards-evidence.ps1:322 | MISSING |
| clean-baseline | tools/wkharness-guards-agent.ps1:420 | MISSING |
| opus-budget-guard | tools/wkharness-guards-agent.ps1:300 (opus-budget) | MISSING |
| opus-pace-emergency | tools/wkharness-guards-agent.ps1:329 | MISSING |
| pace-guard | tools/wkharness.ps1:710 | MISSING (pace row absent; pace-95, claude-pace, codex-pace, gemini-pace all MISSING) |
| pace-95 | tools/wkharness-guards-pace.ps1:530,591 | MISSING |
| claude-pace | tools/wkharness-guards-pace.ps1:806-810; tools/wkharness-claude-pace.ps1:544-548 | MISSING |
| codex-pace | tools/wkharness-guards-shell-cluster-2.ps1:106 | MISSING |
| gemini-pace | tools/wkharness-guards-gemini.ps1:270,295 | MISSING |
| stall-guard | tools/wkharness-guards-infra.ps1:240,242 | MISSING |
| KILL-GUARD | tools/wkharness-guards-shell-cluster-3.ps1:8,13 | MISSING |
| cd-noise-guard | tools/wkharness-guards-shell-cluster-1.ps1:129 | MISSING (also harness-cd-noise-guard skill) |
| bash-uses-pwsh-guard | tools/wkharness-guards-shell-cluster-1.ps1:119 | MISSING |
| skill-search 3-word rule | (CLAUDE.md harness:block line only, not a ps1 emitter) | MISSING |
| omega | tools/wkharness-claude-main/Invoke-WkOmegaSourceEditGate.ps1:82 | MISSING |
| busy-fleet-window | tools/wkharness-common-bfwindow.ps1:51 | MISSING (covered by busy-fleet row only for the guard tag) |
| knowledge-op | tools/wkharness-guards.ps1:551 | MISSING |
| stop-init-failed | tools/wkharness-common-stopsessionidentity.ps1:41 | MISSING (Stop phase) |
| first-report | (JS-only row first-report, Stop) | first-report (js) |

## PostToolUse

| tag | ps1 source file:line | JS registry row |
|---|---|---|
| token-waste | tools/wkharness-common-forcedlike/Get-WkNamedSkillDebtNote.ps1:82 | token-waste-like (js, ps1Tag token-waste) |
| web-result-skill-edit | (JS-only, no ps1 twin) | web-result-skill-edit (js) |
| core-skill-budget | (JS-only, no ps1 twin) | core-skill-budget (shadow) |
| evidence-lint | tools/wkharness-post-mdcompile/Invoke-WkMdCompile.ps1:70 | MISSING |
| skill-currency | tools/wkharness-claude-post.ps1:455 | MISSING |
| hook-errors | tools/wkharness-agy-post.ps1:103 | MISSING |

## Stop

| tag | ps1 source file:line | JS registry row |
|---|---|---|
| stop-lint-first | tools/wkharness-claude-stop/Get-WkStopLintFirstReason.ps1:49 | stop-lint (js, ps1Tag stop-lint-first) |
| debt-at-stop | tools/wkharness-claude-stop/Get-WkStopDebtVerdict.ps1:69 | debt-at-stop (js) |
| stop-frame | tools/wkharness-claude-stop/Get-WkStopFrameVerdict.ps1 | stop-frame (shadow) |
| skill-ref-gate | tools/wkharness-claude-stop/Test-WkStopGates.ps1:905 | skill-ref (js) |
| skill-tier-gate | tools/wkharness-claude-stop/Test-WkStopGates.ps1:863 | MISSING |
| skill-keep-gate | tools/wkharness-claude-stop/Test-WkStopGates.ps1:917 | JS twin: tools/wkjs/guards/stop/skill-ref.js:140 |
| skill-keep-recited-gate | tools/wkharness-claude-stop/Test-WkStopGates.ps1:758 | JS twin: tools/wkjs/guards/stop/stop-predicates.js:267 |
| skill-keep-relevance-gate | tools/wkharness-claude-stop/Test-WkStopGates.ps1:933 | JS twin: tools/wkjs/guards/stop/skill-ref.js:151 |
| skill-distinct-paragraph-gate | tools/wkharness-claude-stop/Test-WkStopGates.ps1:580 | JS twin: tools/wkjs/guards/stop/stop-predicates.js:148 |
| skill-reflection-in-ordinary-gate | tools/wkharness-claude-stop/Test-WkStopGates.ps1:911 | JS twin: tools/wkjs/guards/stop/skill-ref.js:135 |
| reflex-two-lines-gate | tools/wkharness-claude-stop/Test-WkStopGates.ps1:598 | JS twin: tools/wkjs/guards/stop/stop-predicates.js:164 |
| promise-gate | tools/wkharness-claude-stop/Test-WkStopGates.ps1:1019 | no live caller on main (definition + selftest only) |
| fix-gate | tools/wkharness-claude-stop/Test-WkStopGates.ps1:1084 | no live caller on main (definition only, no selftest) |
| sector-report-gate | tools/wkharness-claude-stop/Test-WkStopSectorMode.ps1:53 | JS twin: tools/wkjs/guards/stop/stop-predicates.js:438 |
| stop-loop | tools/wkharness-claude-stop.ps1:716 | MISSING |
| stop-breaker | tools/wkharness-claude-stop.ps1:709 | MISSING |
| stop-budget | tools/wkharness-guards-stop-checks.ps1:751 | MISSING |
| stop-check-timeout | tools/wkharness-guards-stop-checks.ps1:758 | MISSING |
| stop-global-budget | tools/wkharness-guards-stop.ps1:510 | MISSING |
| gc-tmp (stop purge) | tools/wkharness-guards-stop-checks/Test-WkStopTmpPurge.ps1:27 | MISSING (letter-gc-tmp row is PreToolUse) |
| forced-like-stopcheck | tools/wkharness-guards-stop-checks/Test-WkStopCheckForcedLike.ps1:54 | MISSING |
| formatstrike | tools/wkharness-guards-stop-formatstrike.ps1:263 | MISSING |
| classifier-denial | (JS row, ps1Tag classifier-denial) | classifier-denial (js) |

## Summary (rows by status)

JS registry rows: 100 total (js 79, shadow 21, off 0).

Measured 2026-12-04 by `node tools/wkjs/parity-gate.js <repo root>` on origin/main bd5cbc90a: `ROWS total=100 js=79 shadow=21 off=0` and `TAGS ps1=55 js=36 missing=33`, `PASS PARITY`, `RESULT 2/2`; with `PARITY_MAX_MISSING=1` the same run prints `FAIL PARITY: missing 33 > 1` and exits 1.
The gate counts distinct ps1 refusal TAGS, the tables above count guard rows, so the two never match one to one: the gate is the authority. The committed ceiling in parity-gate.js is PARITY_MAX_MISSING=39 and PARITY_MAX_SHADOW=60.

## MISSING, in priority order

1. forced-like: forced-like-stopcheck (Stop), forced-like-gate (PreToolUse note), named-skill debt has a row but the forced-like debt ledger does not.
2. reflex-pulse: reflex-pulse-gate (wkharness-guards-agent.ps1:287). No Block emitter found by grep.
3. tier-gate: tier-gate (wkharness-guards-evidence.ps1:322); skill-tier-gate (Test-WkStopGates.ps1:863).
4. agent-tier routing: E12 tag not found in any ps1 emitter. Routing refusals present: agent-brief-spec-todo, agent-on-load, opus-budget-guard, opus-pace-emergency, agent-skill-update-guard, agent-leak-guard. Tier name to be confirmed in E12 spec.
5. clean-baseline (wkharness-guards-agent.ps1:420).
6. cd-noise: cd-noise-guard (wkharness-guards-shell-cluster-1.ps1:129). The skill harness-cd-noise-guard exists; no JS row.
7. skill-search 3-word: no ps1 emitter. The refusal is the CLAUDE.md harness:block rule; no JS row.
8. pace: pace-guard (wkharness.ps1:710), pace-95 (wkharness-guards-pace.ps1:530), claude-pace (wkharness-guards-pace.ps1:806), codex-pace (wkharness-guards-shell-cluster-2.ps1:106), gemini-pace (wkharness-guards-gemini.ps1:270).
9. stall: stall-guard (wkharness-guards-infra.ps1:240).
10. kill-guard: KILL-GUARD (wkharness-guards-shell-cluster-3.ps1:8). Only the section heading "[kill-guard]" in selftests matches the lowercase form.
11. omega: omega (wkharness-claude-main/Invoke-WkOmegaSourceEditGate.ps1:82).
12. the rest: spec-gate, busy-fleet-window, knowledge-op, skilledit-stepcount-guard, skill-delete-guard, skill-guard, skill-list-guard, subagent-config-guard, interpreter-write-freeze, bash-uses-pwsh-guard, evidence-lint, skill-currency, hook-errors, skill-tier-gate, skill-keep-gate, skill-keep-recited-gate, skill-keep-relevance-gate, skill-distinct-paragraph-gate, skill-reflection-in-ordinary-gate, reflex-two-lines-gate, promise-gate, fix-gate, sector-report-gate, stop-loop, stop-breaker, stop-budget, stop-check-timeout, stop-global-budget, stop-init-failed, and the remaining tags listed in the three tables above.

Caveat: the grep found Block emitters by line shape. Tags built by variable interpolation, and refusals that a module returns as a Reason string, can be missed. Re-run the same grep before relying on the count.

## Node-port backlog: pwsh calls on the lite path

Scope: tools/wkharness-lite.sh, tools/wkjs (hub, guards, stop), wkappbot-code (bin, lib, plugin), install.cmd, scripts/. Selftest files excluded. Raw matches across these folders are about 568; this table lists the rows read directly with file:line. Remaining matches are comments, selftests, PARITY-only runners, or docs.

| file:line | what it calls | on lite path | priority |
|---|---|---|---|
| tools/wkjs/guards/stop/stop-lint.js:115 | refusal text `[stop-lint-first]` tells the model to run `pwsh -NoProfile -File wk-stop-lint.ps1` | yes (stop hook routes to lite JS) | P1 |
| tools/wkjs/guards/stop/stop-lint.js:185 | refusal text `[stop-lint-last]` tells the model to run `pwsh ... wk-stop-lint.ps1` until LINT CLEAN | yes | P1 |
| tools/wkjs/guards/pre/send-message-lint.js:41 | refusal text tells the model to run `pwsh -NoProfile -File wk-stop-lint.ps1` before send_message | yes (PreToolUse lite) | P1 |
| tools/wkjs/guards/stop/stop-frame.js:941 | `spawnSync('pwsh', [... -EncodedCommand])` runs Invoke-WkStopLint on non-Windows; `''` on error (fail-open, lint silently skipped) | yes (stop-frame lint path) | P2 |
| tools/wkjs/guards/stop/stop-frame.js:805 | `psRun(['powershell.exe', ... Get-CimInstance Win32_Process])` process map; Windows-only, returns null elsewhere | yes (verify caller reach) | P2 |
| tools/wkjs/guards/stop/skill-ref-parity.js:131,137 | `spawnSync('pwsh', [-File PS1_WRAPPER])` and `pwsh --version`; `--no-pwsh` skips it | unverified (parity runner, not confirmed on lite hook) | P2 |
| tools/wkjs/guards/pre/letter-gc-tmp.js:38 | warning text names powershell as the launcher that did not start; gate skipped | yes (PreToolUse) | P2 |
| tools/wkjs/guards/stop/stop-parity.js:150,156 | `spawnSync('pwsh', [-File ps1Copy])` parity runner, dev-only | no (dev parity tool) | P3 |
| tools/wkjs/guards/pre/heart-v2/writetarget.js:31 | regex `^(pwsh\|powershell)$` detects nested shells; no spawn | yes, detection only | P3 |
| tools/wkjs/guards/pre/busy-fleet.js:222 | list of shell names incl. pwsh; detection only | yes, detection only | P3 |
| tools/wkharness-lite.sh:681 | comment: every other harness hook (pwsh guards) stays out of the VM | comment only | P3 |
| wkappbot-code/bin/wkappbot-code.js:151,517-520 | `which pwsh/powershell` and an install log line; no pwsh spawn | install-time, log only | P3 |
| install.cmd:5 | `powershell.exe -File install.ps1` in the Windows cmd branch | no (Linux/macOS run bash branch) | P3 |
| scripts/npm-postinstall-selftest.sh:15 | readlink of a pwsh symlink in a selftest | no (selftest) | P3 |

P1 count: 3. P2 count: 4. P3 count: 8 (grouped rows above; stop-parity and the wkappbot-code log rows counted once each).

Top P1 rows: stop-lint.js:115, stop-lint.js:185, send-message-lint.js:41. Only three P1 rows were found in the read scope; a Linux seat without pwsh cannot clear these stop and send refusals, so each needs a node port of wk-stop-lint or a JS lint path before the refusal text can drop the pwsh command.
