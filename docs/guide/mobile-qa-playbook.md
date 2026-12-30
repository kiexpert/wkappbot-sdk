# WKAppBot mobile QA playbook: verified recipes

Evidence checkpoint: 2026-12-10. These are reproducible successes, not release notes. Each
recipe names the environment that actually ran it. A debug APK, synthetic fixture, or
simulator run describes that candidate only. For a new change, use the linked workflow as
a starting point and verify the new commit separately.

## Planned wins (not yet verified)

These are next checks, not success stories or shipping claims. Give each item a specific
acceptance test. Move it below with an exact run or device record when it passes. When a
check is blocked, change the test setup or implementation to address the observed cause
instead of rerunning an unchanged job. Remove a plan if there is no supported route.

| Next win | Proof required before promotion |
| --- | --- |
| DeX read-only window inventory | An authorized test lists both displays and the exact app window IDs through the same MCP command, with metadata only. Confirm the secondary app is visible in WindowManager. Report real DeX and emulator evidence separately. |
| Unfocused video ad skip | With focus deliberately held by a different app, the exact button in the video window receives the node action and no other window is touched. Test focus transitions and a decoy control. |
| Inspector for a real secondary window | Select a real secondary-display fixture from the Android app, verify its target, bounds, and byte budgets, then port the same checks to CLI output. |
| Browser view for a real Android window | Over an owner-approved session, render pixels for the selected window and keep semantic controls separate. Verify exact targeting, deliberate control activation, and that capture stops and clears after revocation. |
| Embedded Git through the Android app | The signed candidate should use its in-app native library for the guarded read verbs, verify identical repository bytes before and after, and reject caller paths, URLs, and unsupported verbs. Record x86_64 emulator and ARM64 device checks separately. |
| Skill restore with the real Documents picker | Check backup and restore after uninstall by selecting the actual folder and file in Android's picker, not by transporting the fixture through the CI host. Check an opted-in backup after editing and permission revocation. |
| iPhone assistive-switch and Files device proof | Test pairing, wake/reconnect, and next/select with the settings app closed on a real iPhone. Verify Files access and revocation on the chosen provider separately. |

### Local skill recovery design (planned)

The [public Android skill gateway](../../android-appbot/cloudflare-gateway/src/skills.js)
serves catalog reads. Local editing, commits, backup, and restore are a separate planned
path. An edit without a configured repository belongs in an app-private working
repository with no remote; do not use a disposable cache. Use a stable skill ID and
retain the original version along with each local edit.

For an in-place upgrade, reuse the existing local history. For a full uninstall and
reinstall, offer an opt-in repository snapshot in a user-selected Documents folder
via the [Android system file picker](https://developer.android.com/training/data-storage/shared/documents-files).
Restore after the owner selects the folder again. Preserve old snapshots until a new
one has been written and verified; include no tokens or unrelated application data.

Restore the snapshot into staging, then do a three-way merge of the original base,
the user's edits, and the current skill. Keep local changes to distinct fields and
preserve both versions when the same field conflicts; never silently overwrite a
user edit. A restore of the same snapshot is a no-op. Keep this route local:
restoring a snapshot does not create a remote or push content.

## Android accessibility and exact targeting

- **Read-only discovery.** Drive a stock Android 34 emulator through the public MCP entry
  point. Search once for a known label and once for a deliberately absent label, so a demo
  proves both positive and empty results without tapping a control. The
  [public emulator demo](https://kiexpert.github.io/wkappbot-sdk/review/wkappbot-emulator-demo.html)
  shows this with Android Settings and can be replayed without a test handset.
- **Make absence explicit.** The
  [window discovery checks](https://github.com/kiexpert/wkappbot-sdk/pull/783) exercise a
  real empty result separately from an unavailable active accessibility window.
  Bound traversal, and label a clipped search as such instead of calling it a complete
  miss. Keep these cases distinct in fixtures.
- **Write only to the selected node.** Keep the exact package, window, and editable node
  identity as one contract, use the node's set-text action, and read back the same node.
  The [Android 34 fixture](https://github.com/kiexpert/wkappbot-sdk/actions/runs/48523805641/job/149074010056)
  checked exact input, clearing a hintless field, and deliberate stale-window and
  ambiguity cases. For a blank, hintless field, a null readback can represent empty text
  after the target identity is revalidated.
- **Synthetic ad button.** The
  [primary-display fixture](https://github.com/kiexpert/wkappbot-sdk/actions/runs/48601984266/job/149352544122)
  measures from the fixture's own button-visible timestamp to the action, not from
  activity launch or UI-dump time. With the automation enabled, the event-window route
  pressed the fixture in **196 ms** on the Android 34 emulator's primary display. Use a
  package- and window-bound node action and keep a synthetic fixture separate from the
  real video app.
- **One video automation setting.** The
  [combined-toggle test](https://github.com/kiexpert/wkappbot-sdk/actions/runs/48548334652)
  exercised the shared setting and ten rotation-policy cases. Keep the rotation
  recovery tied to an identified player control, recent ad activity, and unchanged
  physical orientation; fixtures cover distinguishing manual rotation and other apps.

## Android window layout and rendering

- **Freeform window on a secondary display.** Set up the emulator display, launch the
  WKAppBot activity in freeform mode, then confirm the activity's actual display ID,
  surface, and windowing mode in WindowManager, not just the launch response. The
  [freeform run](https://github.com/kiexpert/wkappbot-sdk/actions/runs/48600450036/job/149345756249)
  proved this for the WKAppBot activity and checked that opening the tunnel and checking
  for updates left its focus unchanged. The
  [screenshot artifact](https://github.com/kiexpert/wkappbot-sdk/actions/runs/48600450036/artifacts/16432440296)
  shows the candidate on the emulator.
- **Native Inspector sample.** Start in the Android app before porting the format to
  the CLI. In the [native UI fixture](https://github.com/kiexpert/wkappbot-sdk/actions/runs/48601619751/job/149349514944),
  the Save target and the permission-description keep term survived requested UTF-8
  budgets of 1,200 and 4,000 bytes. Actual outputs were **1,093** and **3,692** bytes.
  Count bytes rather than characters, prioritize the target and its neighbors, keep
  explicit keep terms, and put long preview output in its own bounded scroll region.
  Treat semantic HTML as structure and measured node bounds as geometry; screenshot
  pixels are the source for visual fidelity.
- **Browser viewer contract.** The
  [Windows browser fixture](https://github.com/kiexpert/wkappbot-sdk/actions/runs/48588099056/job/149300106804)
  selected an exact window, decoded the corresponding PNG, acted only on an explicit
  control, and cleared a protected frame. Keep accessibility nodes as a separate
  semantic layer from image pixels. That fixture exercises the browser contract
  independently of a live phone.

- **A WebView that stops loading after it was shown and then left alone.** Reproduce: put
  the view on a screen, take it off, load a web page in it, wait about 6.5 minutes, then
  open a `data:` page. It stays at progress 20, `loading`, attached to no window
  ([5 of 5 stuck](https://github.com/kiexpert/wkappbot-sdk/actions/runs/52850376388/job/163611810516);
  a view that was never shown, or left only 30 s, did not stick). Cure: give the stuck
  view a private off-screen window and keep the same load, with no second request, then
  take it back ([3 of 3 finished](https://github.com/kiexpert/wkappbot-sdk/actions/runs/52858833741/job/163640719359), about 2.7 s in all). The code is
  `StallWait.kt` (pull request #1711). Why Chromium stops the load is not known.

## Android runtime, installs, and mobile CLI

- **Signed release evidence.** For the
  [build 420 Android APK](https://github.com/kiexpert/wkappbot-sdk/actions/runs/48563268398),
  run upgrade-install plus in-app Settings and authenticated MCP checks on the exact
  signed APK. Fetch the published manifest and APK again and match the downloaded
  SHA-256 to the tested artifact, not just the filename. The published build 420
  artifact and its metadata matched. Preserve separate labels for the APK version,
  bundled or installed runtime, and native core release.
  The same gate verified independent [Settings build 443](https://github.com/kiexpert/wkappbot-sdk/actions/runs/48614315680)
  [accessibility-search build 447](https://github.com/kiexpert/wkappbot-sdk/actions/runs/48617338632),
  and [default-display video rotation build 450](https://github.com/kiexpert/wkappbot-sdk/actions/runs/48624949887)
  releases. Finish the signed-file and public-byte verification for one slice before
  merging the next Android slice, so a replacement asset cannot hide the evidence.
- **Show the runtime that answered.** The
  [Settings QA](https://github.com/kiexpert/wkappbot-sdk/actions/runs/48581374381)
  cross-checked Settings, core status, and the guarded CLI version, without needing the
  diagnostic buttons. The [downloaded-runtime checks](https://github.com/kiexpert/wkappbot-sdk/pull/789)
  exercise signed-manifest verification and use runtime identity rather than a display
  alias. Keep current runtime version as the source for the UI string.
- **Preserve the owner update decision.** The
  [installer checkpoint](https://github.com/kiexpert/wkappbot-sdk/actions/runs/48591486900/job/149313959176)
  demonstrated an authenticated request reaching Android's system installer on a
  synthetic signed upgrade. Passive accessibility located the installer confirmation
  node and the installed version was unchanged at that checkpoint. Verify package,
  signer, build ordering, and published hash before handing off to the system; the
  checkpoint is not an installation receipt.
- **Guarded command path.** The
  [local Android runner](https://github.com/kiexpert/wkappbot-sdk/pull/791) verified
  Android sh/Toybox, creation and reuse of the app-private working directory, and the
  pinned command gate. Use a canary to prove allowed commands reach the intended
  executor and blocked or unverifiable commands do not dispatch. Android sh is not a
  claim of Bash, PowerShell, or a global package manager.
- **Embedded Git.** The
  [Bionic proof](https://github.com/kiexpert/wkappbot-sdk/actions/runs/48600902880/job/149346695483)
  cross-built pinned libgit2 for ARM64 and x86_64, then executed **x86_64** on Android
  34. It detected a modified tracked file and an untracked file, read HEAD, and
  produced the expected unstaged diff without a system Git binary. Hash every fixture
  file before and after, including the index and other repository metadata, to prove
  the reads leave bytes unchanged. Keep native build proof separate from the APK/MCP
  entry point and use typed read verbs rather than redirecting a general shell.
  The [x86_64 Android 34 debug APK proof](https://github.com/kiexpert/wkappbot-sdk/actions/runs/48611297719/job/149384061628)
  ran authenticated MCP `git status`, `git log`, and `git diff` through JNI,
  rejected unauthenticated calls and unsupported arguments, and checked that all
  files in the app-private fixture were byte-identical after the requests.
- **Skills lookup.** The
  [catalog regression suite](https://github.com/kiexpert/wkappbot-sdk/actions/runs/48500352484)
  covered 956 public skills and 30 cases. Use exact `app/skill` to disambiguate equal
  names; include title/tag matches for discovery and retain the last good public
  index for reads. Exercise a real catalog as well as small deterministic fixtures.

- **Local skill recovery after uninstall.** The [Android 34 debug APK proof](https://github.com/kiexpert/wkappbot-sdk/actions/runs/48613144096/job/149390669906)
  committed the synthetic skill locally, uninstalled the app, installed it again, and
  restored the exported checkpoint on the fresh app. The merge preserved independent
  catalog and local edits, kept both sides of a conflict out of the write path, and
  repeated restore kept the same HEAD. Stock Git separately checked the bare repositories
  and the restored file bytes, with no remote configured. The emulator transported the
  synthetic checkpoint through the CI host; this success exercises the app recovery engine.
- **Opt-in skill backup with the real picker.** The [Android DocumentsUI backup checkpoint](https://github.com/kiexpert/wkappbot-sdk/actions/runs/48617326609/job/149405728657)
  granted a synthetic Documents folder using the system picker, verified a new backup
  after a changed commit and no extra file on a no-op, compared existing file hashes,
  and confirmed that revoking access or switching backup off stopped further writes.
  Keep local commits separate from external backup outcomes and write new snapshot
  files rather than replacing the last known good one.

## iPhone and assistive devices

- **Device-first interaction.** The [iPhone prototype](https://github.com/kiexpert/wkappbot-sdk/pull/784)
  built the BLE HID firmware and the iOS settings app, and installed
  and launched the latter on a simulator. Use two physical switch actions for next
  and select, keep the app for configuring mappings, and let the operating system's
  accessibility controls handle navigation. The behavior model exercised 10,000
  inputs, simultaneous presses, reconnection, debounce, and clock rollover. These
  are firmware/model and simulator checks, not a physical BLE pairing test.
- **Real Files UI in simulator.** The
  [nine iOS UI tests](https://github.com/kiexpert/wkappbot-sdk/actions/runs/48579315681/job/149268339671)
  exercised file selection, cancel, copy, revocation, and folder lookup in the native
  simulator UI. Use a deterministic fixture, wait for the native export action,
  and hash both the original and saved copy. File and folder scope comes from the
  user's picker selection. Simulator Files evidence applies to the simulator and
  test provider.

## Running mobile QA from a phone

1. Isolate a candidate in GitHub Actions. Read the exact SHA, run, job, and attempt;
   a passing check from another attempt is not evidence for the current candidate.
2. Use a disposable fixture and the same in-app or MCP path a user would exercise.
   State success at the boundary actually checked: host model, cross-build,
   emulator/device execution, browser fixture, or exact signed release.
3. Capture the smallest artifact that proves it: a pass marker with inputs and
   observed output, the app's screenshot, or a hash against the signed release.
4. Add a new recipe only when it has reproducible evidence. Include the test path
   and environment; omit credentials, private screen content, and release claims
   for drafts.

## Secondary (external) display: Skip Ad press and input focus

Measured on the CI emulator (API 34, `adb emu multidisplay add`; CI runs 50506833775, 50511575095, 50514134667):

- Create the second display with the emulator console, not `overlay_display_devices`. Android's accessibility manager ignores
  `TYPE_OVERLAY` displays (`dumpsys accessibility`: "Accessibility Display Listener: 1 valid display: 0"), so the service never lists their windows.
- On a real external display, `AccessibilityNodeInfo.performAction(ACTION_CLICK)` and a display-addressed tap gesture both move the **top
  focused display** to that display (first seen 245 ms to ~1.2 s after the click). `ACTION_ACCESSIBILITY_FOCUS` on the previously active window does
  not bring display 0 back, and a synthetic tap on display 0 is not allowed (it would press in whatever the owner has open there).
- Documented behaviour (owner ruling 2026-12-19): on an external display, pressing Skip Ad moves the input focus to that display; on the phone
  screen the press never moves focus. The emulator proof asserts: the press lands within 1 s, nothing other than the fixture is switched
  (`wm_on_top_resumed_gained_called` / `wm_set_resumed_activity` in the events log), and the display-0 `mFocusedApp` is unchanged.
- `wm_focused_root_task` is absent from the events log on this image; use `wm_on_top_resumed_gained_called`, `wm_set_resumed_activity` and
  `wm_task_to_front` (`adb logcat -b events -v epoch`).
- The debug fixture takes `keep_open` (do not finish after the press: finishing hands a real display's focus to its launcher) and `delay_ms`.

## Recipe: the emulator MCP check is red right after a Worker deploy (skills-lock instead of intent-lock)

Seen 2026-12-20 on `android-appbot-build` run 50592024113 (main a56fc876, job "Emulator MCP check (API 34)", step "Run emulator and check MCP"): `gate-proof.py` failed with `REFUSED[skills-lock]: ... required skills (list version 802dd8bad516) ... on-load` where it expected `REFUSED[intent-lock]`. Cause: the debug app on the emulator fetched the live `GET /skills/required` (served by the Worker only after the PR 1057 merge deployed it) and enforced it, so every emulator proof that passed before the deploy hit the new lock. Not a flake and not an infrastructure failure: the PR head had passed because the Worker route did not exist yet.

How to read it: open the failing job log, search for `FAIL: command failed (exit 1) at line N` (the script's ERR trap prints the failing command); the Python traceback above it quotes the refusal text. A `REFUSED[<lock>-lock]` of a lock the proof did not expect names the cause.

Fix and rule: a debug build loads and fetches the required list only when `files/required-skills-enforce` exists in the app's files dir (`RequiredSkillsSync`); release and play builds always require a list and fail closed with `required skill list not received (<reason>); retrying on next call`. The fail-closed path is proven on the JVM host (`host-receipts-proof.py`, `HOST RECEIPTS RESULT 12/12`), not on the emulator. Fixed by PR 1061 (main a25046e4): `android-appbot-build` run 50596537505 passed and published release `android-appbot-r1107`.

See also (2026-12-27, live gateway connection): the owner pairing code exchange, the skills-lock then intent-lock order on a fresh `mcp-session-id`, the Cloudflare Error 1010 User-Agent block, and the `github_no_matching_current_enrollment` fallback are recorded in `docs/APPBOT-MCP-CONNECTION-LESSONS.md` and the public skill `appbot-mcp-pairing-and-session-gates` (with `-howto` and `-ref`).

Second recipe, same day (PR 1063 job 156128282703): `FAIL: the foreground changed from 'X' to 'X X'` in the update-stays-in-background check. `dumpsys window` prints one `mCurrentFocus` line per display that has a focus; compare only the first (`| head -n 1`).

