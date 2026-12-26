# AppBot Android findings (source read and CI history; no handset, no emulator run of new code)

Paths are under android-appbot/app/src/main/java/kr/kivilab/appbot unless stated.
"core" = can ship in the self-updating signed core; "host" = needs a new APK.

## Seed bugs
1. B1 swipe says changed:false after a real scroll. CONFIRMED in code: A11yLlmTools.kt sig() drops ref and bounds, after() compares label sets, so rows that only move compare equal. Fix: count moved bounds, say "unknown" with a reason when the tree cannot tell. host.
2. B2 a11y_tree near-empty while the screen has text. CAUSE UNCONFIRMED: dumpTree() roots at activeOrTopRoot(), skips null children silently and adds no empty-tree hint (snapshot() does). Fix: hint a11y_ocr with windowId. host.
3. B3 skills lock stays shut after a first skill read. CONFIRMED: McpDispatcher credits a read only when OutputBudget left it unchanged; wkappbot_cli defaults to 6000 bytes; the refusal (McpActionGate.skillsText) does not say so. Fix: name the call {"args":["skill","read",ID],"budget":40000} in the refusal. host.
4. B5 red check on PR 1372 (job 160684472151): the installer confirmation window never appears after the update notice tap; screen stays on "waiting for install confirmation". The same step passes on main (run 51975110890), so the cause is in that PR's update path (UpdateManager automatic flag / attempt gate); exact line NOT confirmed. Not fixed (dot branch).
5. B6 background jobs are lost on restart. CONFIRMED: BackgroundTasks keeps them in memory with daemon threads, no persistence. host.
6. B7 intent DELETE / UNINSTALL_PACKAGE says ok, no dialog. CONFIRMED: ok means only that startActivity did not throw (AppLaunchTools.fireIntent); started from applicationContext; manifest has no REQUEST_DELETE_PACKAGES. LIKELY cause (Android docs require that permission); not reproduced. host (manifest).
7. B8 click answers no_window for a window the tree read. CAUSE UNCONFIRMED: resolveRoot returns null when the window's root is null; click (A11yLlmTools) has no retry and no display hint. Needs a two-display emulator run.

## Sweep
8. Run verbs exist but are hidden: exec bash -c, exec python3/node (-c, -e, script) work (ExecTool.kt) while HostCliVerbs shows only "exec <package-or-label>". host (help string).
9. git status is missing from HostCliVerbs; read verbs added on claude/phone-git-read-1227a (PR 1378).
10. core.js lists skill and reflex as core verbs, then answers them with an error. core.
11. help omits: browser show, git pr search --sort/--order (core.js), ai list|send|recv|ack|status, agent.
12. a11y_scroll description promises a fresh tree and movedPx; the no-ref path returns a bare boolean (McpServer.kt).
13. No emulator call for these MCP tools: a11y_history, app_focus, browser_need_human, code_wait, media_list, media_read, perm_request, session_export, session_pull, task_cancel, ai_send, ai_recv, ai_ack.
14. No emulator call found for these CLI forms (sector claim, zero-hit grep): a11y tree/find/click/type/scroll, a11y scroll-to phone:, browser verbs, flow record/stop, global, portal, agent, ai. 72 github_* schemas have no call either; 39 of them answer not_implemented.
15. No TODO/FIXME in the app source.
16. Errors swallowed with no trace: AppBotImeService.kt:232 (caption insert), SafStore.kt:263 (grant notice), McpServer.kt:387 (service notice).
17. Refusals with no remedy: McpSessionIds session not found / store unavailable; AppLaunchTools not_launchable, launch_rejected, foreground_unconfirmed; AppSettingsTools overlay errors; a11y wait / scroll_to misses; skip-ad.
18. android-appbot has no Gradle wrapper (CI pins Gradle 8.9).
19. PhoneShellTest fails 2 tests where LANG is unset: the test JVM encodes argv as ASCII, so the Korean self-check row fails (reproduced with a 5-line Java program: unset=false, C.UTF-8=true). CI passes; test environment, not product.

## Android workflows on main, last 20 runs each
20. android-appbot-build: 2 failures. 51967935021 release asset publish got HTTP 403 "Resource not accessible by integration". 51764250253 HostVadScratchProof assertion oldAlloc==2 && fixedAlloc==0. 7 cancelled (superseded).
21. android-appbot-release-runtimes: 3 failures, job "Release asset rows (API 36, google_apis_ps16k)": "MCP server never answered" (51912134836), one unread cause (51905639436), "node timed call used the waiting process" (51825685116).
22. android-real-guide-mic-e2e: 3 failures of 4: 51956822299 capture route lost during speech; 51933748537 and 51928719283 cause not read past the step exit.
23. Older only (before 12-23): cloudflare 2 (one an AssertionError in the line-cap step), oauth-once 8, portal-scan 5, provision-bridge 7; causes not read.

## What forces an APK, and how a wider host API would avoid it
24. git read verbs (PR 1378): the host answers git before the core and keeps the token and enrollment. Avoid: host ops "github read with the current access rules" and "owner git state", verbs parsed in the core.
25. Items 1-3, 5, 7: a11y, gate and task logic are Kotlin. Avoid: host ops for window list, node snapshot and node action; a durable key/value and job store.
26. Item 6 needs one manifest permission. Avoid later cases: declare the agreed permission superset once; generic intent-with-result and permission-request ops.
