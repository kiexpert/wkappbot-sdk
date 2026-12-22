# Stereo route cost audit (local source / host fixture)

Base: `b8da809f7aee4ea6ae10f247d05529b2c04c51c8`, #1100. No production changes in this audit.

## Reproducible checks

- `StereoRouteCostAuditTest` exercises the real pure Kotlin `StereoCaptureContract.Reader`, `LocalPcmCapture`, and lifecycle on synthetic 320-sample frames. It recreates synthetic direct route metadata at each check; it never opens Android recording or stores audio.
- 20 s at 16 kHz, 320 samples per block = 1,000 blocks. All 320,000 samples reach the synthetic ASR callback and observer. 2,000 direct-route checks, 2,000 device-ID checks and 1,000 pulls; no worker pause while full frames remain.
- A same-device-ID microphone mapping transition during pull rejects the entire block: no observer callback, ASR consume, or backlogged status for that block.
- 20,000 warmup + 10,000 measured full blocks. Host Kotlin 2.0.20 compiler, -Werror, JUnit 4.13.2. One local run: p50 602 ns, p95 1,751 ns. Includes Kotlin metadata model/verification, PCM copying and synthetic callbacks/lifecycle; excludes Android record, HAL/Binder, actual DSP, permission calls, decoder and I/O. Numbers are **not** Fold5 latency or a prediction.
- Run the three host test classes `StereoRouteCostAuditTest`, `StereoCaptureContractTest`, `LocalPcmCaptureTest` with project JVM test runner, or compile their pure JVM dependencies using the Kotlin version pinned in android-appbot/build.gradle.kts and run JUnitCore. Local exact three-class run passed 17/17.

## Why preserve boundaries

On the candidate Android path each successful stereo block has two calls to `directRoute` around the pull and two calls to `activeDeviceId` around `read`. Static source counts per full 1,000-block catch-up: up to 4,000 `activeRecordingConfiguration`, 4,000 `routedDevice`, 2,000 `activeMicrophones`, 2,000 record-format reads and 1,000 native reads. These are getter calls, not verified Binder transactions. At steady 50 full blocks/s the corresponding source counts are 200, 200, 100, 100 and 50/s; idle empty polls can be more frequent and fallbacks change counts. Actual framework caching and contention require physical measurement.

Do not reuse a route snapshot across blocks or defer validation until after observer emission: the routed device ID can remain constant while microphone identities or DIRECT mappings change. Both boundary checks are necessary to detect a change during the nonblocking pull. Fusing calls or relying on routing callbacks introduces an observation-window/visibility assumption that has not been demonstrated on the actual device. Avoid trading a tiny host-only cost for loss of route identity.

Next authorized physical canary: measure complete per-block latency distribution and catch-up RTF with actual AudioRecord route metadata and current ASR/DSP on Fold5; check battery, thermal, backlog, route changes and permission revocation. Collect aggregate timing/counts and state only, no PCM or private microphone descriptors. Record empty polling separately and compare mono and stereo under the same controlled conditions. Until supported independent direct stereo and real-time cost are verified, keep #1100 draft and existing mono release.
