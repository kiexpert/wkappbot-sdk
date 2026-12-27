# Proposed real Guide E2E: actual release APK + virtual microphone

**Initial CI run 51918956645: BLOCKED before APK install** (ABI advertised, discovery unavailable). Corrected launch below is not yet verified. The normal signed r1469 / #1331 app uses real MainActivity → HomeSdkTabs/Guide → HomeDictationCard → PrivateDictationTimeline (polls McpServer.dictationLiveSnapshot) → OwnerOfflineDictation → AndroidDictationPcmSource → OfflineDictationPipeline/VAD/Whisper/admission/SQLite/Guide. The existing debug renderer fixture directly makes synthetic rows, starts DebugDictationProgressFixtureActivity and cannot prove that graph.

Production admission requires BuildConfig.OFFLINE_DICTATION=true and arm64-v8a in Build.SUPPORTED_ABIS (McpServer lines45–46); release only stages pinned ARM64 baseline/dotprod native libraries; debug/default false. The existing x86_64 API34 Google APIs CI emulator is worth probing first because Android API30+ x86 images may support native-bridge ARM binaries. This is NOT guaranteed. A failure is a BLOCKED test, never a pass. Confirm ABI, actual signed APK SHA, actual service active and route UI; only then inject via official emulator virtual microphone, not through app hooks.

## CI execution contract
1. Separate disposable runner, wipe/new AVD, only one ADB device, no user device. Start API34 Google APIs emulator in audio-enabled mode, with authenticated loopback gRPC (explicit -grpc 8554 -grpc-use-token; never pass bare -grpc; IPv4/IPv6 non-loopback INPUT blocked before launch and rechecked before connecting). Explicit verified discovery file, matching serial and exact port; only sanitized counts, no credentials in logs/artifacts. Require authenticated loopback getStatus success and anonymous getStatus rejection before APK install. Verify ro.kernel.qemu=1 and ro.product.cpu.abilist contains arm64-v8a. Otherwise stop BLOCKED.
2. Download the exact signed release APK from the authorized CI artifact, verify SHA and release signature/native libraries as in check-direct-apk.sh; install it only on the isolated AVD, no adb install -g. Launch actual MainActivity via launcher. Complete normal consent screen, notification permission and microphone permission through UI (do not adb pm grant, directly set prefs or invoke worker). Guide text "자동 받아쓰기 켜기" starts real model download/verification; wait until actual active state and visible capture route. Use normal Android UI and existing permission controller. A failure/download denial is real, not bypassed. No account/personal data. Existing source models are pinned Whisper small Q5_1 and Silero.
3. Create Python stubs from the actual SDK emulator/lib/emulator_controller.proto with grpcio-tools/protoc, include SDK proto directory plus grpc_tools _proto include path. Use authenticated emulator discovery. Install eSpeak-NG and FFmpeg through official pinned packages; record versions. Execute guide_e2e.py with explicit test serial, discovery, installed APK SHA and output directory. It re-verifies installed package hash, real Guide and active capture, requires empty archive, then sends silence and two public generated speech cases as 16k mono S16 via gRPC. Output transcript-visible rows, actual progress/preview observation, screenshots and source packet SHA; never upload raw audio or secret. Silence control must admit zero rows. Test both real Guide and real records. UI XML/PNG only disposable synthetic text. Actual top-word hit is not full accuracy proof, score full text separately.
4. After test stop through normal visible Stop or close the isolated emulator; destroy AVD, no owner phone changes. No fake injection of app data, no app patch, no APK change. No physical stereo or multi-speaker claim: production source remains one stream and current virtual injection is mono.

## Architecture alternatives
A Linux x86_64 accelerated emulator plus native bridge supports existing release only if actual ABI preflight passes. If unavailable, use dedicated ARM64 device/emulator (Apple Silicon physical host or controlled lab ARM64 Android) and real public TTS playback to its mic with normal consent, not owner device. GitHub hosted macOS ARM runners lack nested virtualization; Linux ARM Studio unsupported per official docs; ARM64 runner existence does not prove usable AVD. Compiling same bridge.cpp + whisper.cpp with NDK ANDROID_ABI=x86_64 is possible in principle (CMake generic, native loader falls back baseline), but production McpServer ABI guard and Gradle reviewed ARM-only packaging prevent use unchanged. A distinct CI-only application ID/build variant, native x86 library and test-only ABI admission overlay would be a new design, not a real release proof; no production guard changes or release publication. Prefer actual signed APK external virtual mic.

Sources:
- AOSP proto injectAudio https://android.googlesource.com/platform/external/qemu/+/refs/heads/emu-35-4-release/android/android-grpc/services/emulator-controller/proto/emulator_controller.proto
- Android test engine authenticated emulator gRPC https://android.googlesource.com/platform/tools/base/+/bc7f8d0046fd290832154f770d8b02ececd8f624%5E%21/
- Android Emulator ARM translation release notes https://developer.android.com/studio/releases/emulator
- Linux ARM unsupported https://developer.android.com/studio/install
- GitHub hosted macOS ARM limits https://docs.github.com/en/actions/reference/runners/github-hosted-runners

Optional normal_onboarding.py automates the fresh emulator's own consent and explicitly identified notification/microphone prompts only, after release APK install. It never uses adb pm grant, prefs or hidden intents. It backs out of unrelated Settings permission pages and fails closed if controls differ. This is proposed and has not been exercised on actual emulator; if it fails, inspect the synthetic-only UI and adjust exact selector instead of bypassing admission.

## r1469 exact UI/native correction
The route label is not tagged in r1469 and only rendered noncompact, so the host probe reads active Guide text then the visible Advanced settings route label and returns to Guide. Signed APK is installed with standard test-only --abi arm64-v8a after ABI advertisement and verifies real primaryCpuAbi. Two Korean speech cases are required; English is diagnostic because r1469 language is ko. Report stores observed text and CER, not a 100% assertion.

Pinned run artifact expires 2027-03-26. If inaccessible/expired, this exact-artifact workflow is BLOCKED; it never silently uses a rolling release. GitHub actions are commit-pinned, same-repo PR/manual owner-repo job only.

Official qemu startup source explains the original blocker: gRPC setup can be skipped when an explicit emulator port is supplied without the gRPC option; explicit gRPC may bind wildcard, hence the test-only firewall rule. https://android.googlesource.com/platform/external/qemu/+/emu-master-dev/android-qemu2-glue/qemu-setup.cpp

## Second actual run and onboarding correction
Run 51920019278 / job 160524822303 verified signed APK, authenticated loopback, anonymous rejection, and actual APK install with primaryCpuAbi=arm64-v8a. Evidence artifact 17901446323 SHA-256 12daffe8a9ff59ee7a32a935458183528daf3868071aef1c6eb073f44a75b28d showed real Guide and the visible notification requirement, before any capture/injection. r1469 DictationCanaryControls.kt 130–131 refuses start before notification permission. MainActivity.kt 620–626 and 647–665 exposes normal checklist_button_4 to request this permission. The corrected disposable AVD test scrolls to only that exact UI item, verifies Android's AppBot-specific prompt, grants via normal UI, checks read-only package permission state and returns to normal Guide before start; no other Settings permission is granted. Evidence includes ordinary checklist, OS prompt, granted state, start, and active state screenshots/XML when actually reached. Native model wait now has its own 12-minute bound after start, still within the job timeout. Not yet verified in CI.

## Third actual run and Guide return correction
Run 51921231774/job 160528687703 artifact17901980992 SHA-256 7484c4319c0fe00df8d145c0eae76d591442f5b1ca124448aad0255c6d6fa795 verified real OS notification and microphone consent, actual active Guide, and real capture route `현재 입력: 독립 채널 확인 불가 · 모노 복귀`. The final screenshot/XML already showed the normal Guide, Advanced collapsed, genuine live progress, and queue lag status `받아쓰기가 밀리고 있어요.`; the old return predicate required the initial active-status text and falsely treated the queue lag as navigation failure. No speech was injected. r1469 McpServer.kt242–248 provides the capture-backed snapshot and DictationLiveRows.kt65 shows a live slot only with capture-active/current progress. The corrected return predicate is used only after the strict initial active and route proofs, requires two consecutive ordinary Guide snapshots with an actual live slot and exact active/lag status, rejects stopped/restart or expanded screens, and retains real status in evidence. It does not normalize the lag away or weaken silence, live recognized Korean speech, or archive checks. State records microphone subprocess start and success only when actually reached. Pure predicate tests are not real app QA.

## Fourth actual run: r1469 historical baseline (not a pass)
Run 51922169069/job 160531778897 artifact17901777776 SHA-256 f671ac1042eb42099c81f7e19e215a1e85fc7c77414b0bb380dca6989180a20a verified signed APK, ARM64 primary ABI, authenticated loopback, real normal notification/mic consent, actual Guide, mono fallback route, and successful virtual microphone streams for silence and both Korean cases. Silence admitted 0 rows. Two real anonymous utterance rows were visible. Korean1 CER 13/22 (59.09%); Korean2 CER 7/24 (29.17%); aggregate CER 20/46 (43.48%). First matched the existing keyword gate, second did not. The strict job failed; full archive navigation and English challenge were not reached. Actual UI reported queue lag. Saved live snapshots showed a progress slot, no text preview in those snapshots. Approximate first-live-snapshot to row evidence times 70s/60s include UI, stream, translation and queue; no decoder-only latency measurement. PCM hash was not retained by the earlier failing run. Do not rerun or reinterpret this baseline as passing.

## Diagnostic and candidate-only execution
PR updates now run source checks only. No automatic historical r1469 rerun. Explicit manual dispatch or authorized same-run reusable workflow call must pass the exact signed artifact ID, signing build run ID, ZIP digest, APK digest, source commit, and versionCode. The verifier checks fixed repository identity, main-only approved signing workflow path, successful signed APK job, artifact metadata and exact source commit, ZIP and APK bytes, required ARM64 libraries, fixed release cert SHA-256 and package/version. The same-run callable additionally requires the caller run ID and commit. No release signing key, publication, owner phone, or raw PCM artifact in this workflow.

Each case writes PCM SHA/sample count, monotonic synthesis/stream start/end, UI first progress (possibly an existing idle slot), first non-idle, first preview, first final observed row, status changes including queue lag, CER, and failure evidence immediately. Measured final-row latency includes UI observation/queue and is not decoder-only. Negative offsets can denote an already visible idle slot before the stream. Explicit absence of preview is retained. The result is marked complete/strict_pass only after both Korean strict key checks, silence gate, during-subprocess live gate, and full records check. A failed case leaves partial evidence and a failing exit; no matching gate is relaxed.

## Signed r1488 v9 actual-run readiness finding
Run 51933748537/job160568460019, evidence artifact17906204403 SHA-256 ff0db45ef7b7c85442e38704c2d09676cb89c476f861ca7feac7858ea16db507, verified exact candidate/signer/ARM64 install and actual OS notification/mic consent. Same-run onboarding recorded strict real Guide active with live progress. At subsequent wait(s,active,180), the actual Guide was still present with current live slot and visible queue lag (받아쓰기가 밀리고 있어요.) before speech, so the repeated strict transient status label timed out. No virtual PCM was injected and no recognition score was produced. Corrected QA requires same-run strict onboarding evidence, two consecutive current normal Guide snapshots with genuine capture-backed live slot and exact active/lag event, read-only current notification/mic grants, and the existing independent actual route + return proof before speech. Lag is recorded, not treated as success or removed. No app/runtime change and no relaxation of silence/speech/preview/archive criteria.

Fresh signed-app readiness snapshots now use unique disposable-emulator dump paths, require the exact uiautomator success marker and nonempty XML with nodes, reject mixed-package/fixture XML, and never reuse prior dump content. Normal OS consent UI still uses fresh snapshots but may include the expected system permission controller; initial activation evidence must exclusively contain actual AppBot nodes.

## Exact signed r1499 renderer candidate profile
Official published r1499 version7.14.544.1499, source d626782a055cd13f3819127d6bcff7266d248ace,
artifact17911037769 / signing run51944621219, ZIP SHA3cda3aa105496b0b3804e5133c6ba5d30fa4a8d276f5bb2bf9bd4ec525411980,
APK SHA24389ee9ffa0a54f7b2ab8c7541174943e175b1efc7666dd0b0fc83d43b91d7a.
Seven UI/route/lifecycle blobs are byte-identical to independently audited PR #1331 head34fadf2a.
Only this exact signed renderer identity is admitted; no unknown-source fallback. Known exact legacy artifacts retain v10
behavior and old acceptance criteria. Unknown identities fail before the Guide
starts; there is no selector auto-fallback or arbitrary runner override.
New renderer readiness requires actual current ACTIVE label, enabled exact Stop,
one real live slot, current queue and verified settled route in the compact
ordinary Guide, exclusively actual package fresh XML and read-only grants.
Before each case two quiet current queue/live snapshots are required. Speech
cases get the same 120s final-row window, explicit in-stream idle/nonidle/preview
samples and measured expected-word/latency advisories; old keyword/silence/archive
gate unchanged. Word-preview advisory excludes raw =code/prefix/archive. Current
MCP numeric queue probe remains NOT_RUN unless separately authenticated and
approved. Local pure tests do not verify actual signed rendering or real speech.

A measured idle-only verdict means only the *observed* PCM stream samples,
which include leading/trailing silence padding; it never asserts uninterrupted
idle while a voice was physically present. Each fresh sample records actual
settled route as well as queue state, so in-case route changes remain visible.

### Exact r1510 VAD-row profile (source-only until real run)

The profile binds published source `dfe3d9e1a2722b2c5f995234d9929419ca005c12`, versionCode 1510, exact APK SHA-256 `9443d8cdfc346735b6d912ee1e80ac8691d1b03fdf704103dc1309895066d056` and existing signer (official run 51975110890, artifact 17923380644). Its actual compact Guide may have no row after genuine quiet settle; readiness still requires the authoritative active header, route, queue and enabled Stop. A live untagged neutral acoustic slot is not VAD or a recognized word. Only the source-audited `dictation_live_utterance_<N>` ancestor with its actual progress/preview child is accepted as a genuine positive session-local utterance ordinal. Each required Korean case records canonical acoustic-bin changes, tagged progress before actual preview, two distinct recognized text hypotheses under the same ordinal, expected word, temporal archive handoff and retirement. Distinct next-case ordinal, silence without VAD ordinal and ordinary Stop are required. Missing/ambiguous observations fail rather than infer; separate old strict archive/recognition/loss gates remain. Actual XML and nearby PNG are evidence, not a synchronized exact timestamp. The report uses UI observation bounds, not the 20ms producer frame as measured end-to-end latency. Source tests only; no r1510 actual Guide success or physical Fold/whisper/multi-speaker claim.

### Exact signed r1546 streaming words (source-only profile)

The fixed r1546 source and APK identity add the real streaming-word branch without
changing the r1510 historical criteria. The VAD ordinal wrapper and anonymous
speaker prefix are unchanged. The actual row keeps its legacy progress/preview
tag; recognized streaming words appear under its horizontal-body Column as
unique left, centre or right lane tags. Lanes are channel-energy classifications,
not speaker identities or measured positions. The compact route labels are
unchanged; pending stereo attempts are still not a ready route.

A required speech case must meet the earlier VAD/code/preview/retirement and
archive gates, and additionally show two distinct lexical streaming lane
revisions (mere channel relocation is insufficient), an expected word in one
lane, and a streaming lane observation during input. Missing stream model or
early acoustic observations fail the applicable quality proof, rather than
claiming the fallback is real streaming. No claim of measured device latency,
actual speaker separation, or signed emulator success follows from these host
tests.

### Optional streaming model on exact r1546
The prior actual signed r1546 run52062448536 displayed the model-download button throughout,
so its no-lane outcome did not establish a failure of the optional streaming engine.
Manual direct-main dispatch can separately request streaming_model=true only after exact
signed artifact validation. In the fresh disposable AVD, ordinary own Guide button is
tapped at most once before Start; bounded UI progress waits for two fresh file-ready labels.
This is not engine-loaded proof: only actual lane words in the synthetic speech test establish it.
No owner-phone download, arbitrary file copy, permission bypass, or model default change.
Default baseline still requires genuine speech/ordinal progression/preview and archive as
before, but marks the optional lane test NOT_RUN. Requested model readiness failure records
NOT_OBSERVABLE and does not begin a mislabeled speech test.
