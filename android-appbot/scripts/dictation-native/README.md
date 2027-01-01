# Offline dictation in the existing direct AppBot app

The package stays `kr.kivilab.appbot`. Capture controls, recent finalized
sentences, and the existing app notice are in AppBot's Home and records
screens. The existing IME shows the latest nine eligible sentences only;
an owner must explicitly confirm or correct an exact revision before it
becomes eligible. No auto-send, PCM files, or bundled speech model.

## Build and QA (no second APK package)

Build the pinned native engine with the project script and provide its
stage directory and digest to **the normal** `:app:assembleRelease`.
The native build needs Android NDK 30.0.16248370, CMake 3.31.6, Ninja
1.11.1 and GNU tooling. Local build without a signing key is QA only.
Use the existing AppBot signing key and monotonic version in the
approved direct release pipeline; never substitute a debug key.

```sh
# The script builds two libraries (baseline and armv8.2 dot-product) and prints both digests.
read -r sha dotprod <<< "$(bash scripts/dictation-native/build-direct-arm64.sh "$ANDROID_NDK_HOME" "$stage")"
gradle :app:assembleRelease :app:processPlayMainManifest \
  "-PwkOfflineDictationJniDir=$stage" "-PwkOfflineDictationJniSha256=$sha" \
  "-PwkOfflineDictationDotprodJniSha256=$dotprod"
bash scripts/dictation-native/check-direct-apk.sh app/build/outputs/apk/release/app-release-unsigned.apk \
  "$ANDROID_HOME/build-tools/34.0.0" "$sha,$dotprod"
```

Add `--signed` to the audit for a signed release. The direct feature
adds the microphone permissions and engine only to `release` when
its exact stage is supplied. Standard debug fixtures and Play keep
capture disabled. The Android ABI gate limits capture to devices
supporting the supplied ARM64 library. The browser, portal, app updater,
and existing package stay unchanged.

Before publication, use the official signing pipeline and verify on
Fold5 that the approved upgrade keeps old AppBot data, owner-selected
capture survives a switch to Notes, old IME buttons can't insert into
a different input field, and the visible microphone Stop works.
In the direct AppBot package, select **자동 받아쓰기 켜기** once and grant
Android’s microphone permission. AppBot then downloads the two data-only
models (multilingual Whisper small Q5_1 and Silero VAD v6.2.0, around 191 MB)
from the immutable upstream revisions, with no model picker or manual import, validates
their exact length and SHA-256, and stages them in app-private storage.
No audio or transcripts are sent during this download. Future openings
start automatically only for that opted-in user, subject to ordinary
Android foreground and microphone rules. Stop clears the opt-in and
cancels setup as well as active capture; a restart or update does not
override Stop. Keep the OS permission, microphone indicator and existing
visible Stop. Weights are not bundled.

Sources: [Whisper weights (MIT)](https://huggingface.co/ggerganov/whisper.cpp/blob/fb5ed9369c26eaf08392504d8446da431e0fffb9/ggml-small-q5_1.bin)
and [Silero VAD v6.2.0 (MIT)](https://huggingface.co/ggml-org/whisper-vad/commit/9ffd54a1e1ee413ddf265af9913beaf518d1639b).

The existing signed release job enables this stage only when the owner-approved
repository setting `WK_ANDROID_OFFLINE_DICTATION` is true. Leave it off until
the integrated build passes device QA and review.

### Streaming VAD fresh-state proof (host JNI)

Build the same pinned whisper.cpp v1.9.6 and `bridge.cpp` as a host JNI
shared library (JDK headers, no Android mic), then compile `HostVadInitProof.java`
with the app's `WhisperPcmBridge.java` using JDK 21. Run:

```sh
java -cp CLASSES kr.kivilab.appbot.ui.HostVadInitProof HOST_JNI_LIBRARY PINNED_VAD_MODEL [PUBLIC_PCM16LE]
```

The optional fixture is bounded public mono 16 kHz PCM16LE; otherwise use a
deterministic synthetic signal. The test verifies the exact VAD model length and
hash, churns prior native contexts, and compares 24 fresh initializations with
explicit recurrent-state resets. Leading silence must never trigger. It uses no
device audio and makes no claim about physical handset latency or recognition.
The streaming no-reset API preserves LSTM state by design; reset once on
successful open, and continue to reset only at existing route discontinuities.

### Fixed VAD scratch allocation proof

`g++ -O3 -std=c++17 -Wall -Wextra -Werror android-appbot/scripts/dictation-native/HostVadScratchProof.cpp -o /tmp/wk-vad-scratch-proof && /tmp/wk-vad-scratch-proof` from repository root. Synthetic numeric inputs only, no JNI, model, capture or network.

The exact 512-sample JNI VAD probability path uses 3 KiB of fixed per-call
stack scratch instead of two heap vectors. Both buffers are zero-initialized
and wiped with volatile stores on every exit, including C++ unwinding; no
persistent or extra audio buffer is added. PCM conversion, native VAD state,
JNI signature and result remain unchanged. The host proof checks two old
vector allocator requests and strictly zero observed global allocations for
the fixed path, with positive interceptor controls before and after. Global
allocation counts for the old vector path are diagnostic only: the compiler
may elide replaceable allocations. Both destructor byte wipes and bit-exact
conversion on 64 x 512 values including extrema and silence remain required. Host timing includes only synthetic
buffer copy/conversion/read/wipe, not JNI or inference. Example on this host:
un-instrumented old/fixed p50 711.0/658.7 ns, p95 921.9/895.9 ns;
allocation-count proof build p50 654.9/618.2 ns, p95 919.2/936.1 ns.
The tiny latency effect is mixed and not a claimed phone speed increase;
the deterministic benefit is removing two vector allocator requests per VAD update;
observed global allocation counts are compiler-dependent.
Actual native Android compilation and Fold5 inference/thermal measurement
remain separate.

## WkHush capture tracker JNI and the WASI shim: public source, prebuilt and external source

`android-appbot` must build without the public `experiments/wk-shorthand-cpp/` source tree.
The WkHush JNI (`libwk_shorthand_jni.so`) and the WASI preview1 shim (`run_wasi_shim.js`) are
resolved in two ways: a **prebuilt artifact** or an **external (private) source checkout**, with
the in-repo `experiments/wk-shorthand-cpp/` tree kept as the legacy fallback until the public
cleanup merge. No private source and no large binary is committed to this repository.

### `build-wkhush.sh NDK STAGING ABI` (ABI: `arm64-v8a` | `x86_64`)

Prints only the staged library's 64-hex SHA-256 digest on stdout. First match wins:

| Order | Knob | Input | Notes |
| --- | --- | --- | --- |
| 1 | `WKHUSH_PREBUILT_DIR` | `<dir>/<ABI>/libwk_shorthand_jni.so` | Copy + SHA-256 check only. No source, no CMake, no NDK. |
| 2 | `WKHUSH_SRC_DIR` | private `wkhush/shorthand-cpp` checkout (`CMakeLists.txt` with the `wk_shorthand_jni` target) | CMake + NDK build, same flags as before. |
| 3 | (in-repo) | `experiments/wk-shorthand-cpp/` | Legacy fallback; present until the public cleanup merge. |
| — | `WKHUSH_ALLOW_STUB=1` | none of the above | Safe no-op: nothing staged, no digest, stderr says `STUB`, exit 0. |
| — | none of the above | — | Exit 1 with guidance. |

Expected digest for the prebuilt path (a mismatch or no expected digest refuses staging):
`WKHUSH_PREBUILT_SHA256_<ABI>` (`arm64-v8a` → `WKHUSH_PREBUILT_SHA256_ARM64_V8A`,
`x86_64` → `WKHUSH_PREBUILT_SHA256_X86_64`) → `WKHUSH_PREBUILT_SHA256` →
`<dir>/<ABI>/libwk_shorthand_jni.so.sha256` → `<dir>/<ABI>.sha256` → `<dir>/SHA256SUMS`
(`sha256sum` format, lines `arm64-v8a/libwk_shorthand_jni.so` or `libwk_shorthand_jni.so`).

With no arguments the script runs its self-test (argument guards, no staging folder on a
refused call, and the `wk_shorthand_jni` wiring grep on whichever source tree exists; a
prebuilt-only checkout skips the wiring grep). A build from `WKHUSH_SRC_DIR` prints only the failed step and its
exit code, because compiler output quotes private source lines into a public log. `script-selftest.yml` runs this on Windows too.

### Prebuilt artifact layout (`wkhush-prebuilt.tar.gz`)

```
arm64-v8a/libwk_shorthand_jni.so
x86_64/libwk_shorthand_jni.so
SHA256SUMS                (sha256sum lines for the files above)
```

Suggested carrier: a release of the private core `kiexpert/WKAppBot` (the existing
`WKAPPBOT_CORE_PAT` secret can read it; a GitHub Actions secret itself is capped at 48 KB and
cannot hold the binaries). Pin the tarball digest in the repository variable below.

### CI (`ci-wkhush.sh NDK STAGING ABI [STATE_FILE]`)

Used by `android-appbot-build.yml` and `dictation-status-mcp-proof.yml`. Resolution order:

1. `WKHUSH_PREBUILT_DIR` / `WKHUSH_SRC_DIR` already set by the job.
2. In-repo `experiments/wk-shorthand-cpp/` (legacy; the proof jobs of a pull request take this path). A job that
   names `WK_WKHUSH_PREBUILT_RELEASE` or `WK_WKHUSH_CORE_REF` skips it and goes to 3 and 4; with no
   `WKAPPBOT_CORE_PAT` or no source there the job fails, it returns neither to the in-repo copy nor to the stub.
   The log names the source that was built: in-repo, the core commit, or the prebuilt archive digest.
3. Prebuilt release: repository variable `WK_WKHUSH_PREBUILT_RELEASE` (tag of `kiexpert/WKAppBot`
   with asset `wkhush-prebuilt.tar.gz`) + secret `WKAPPBOT_CORE_PAT` + repository variable
   `WK_WKHUSH_PREBUILT_SHA256` (required trust anchor: the 64-hex tarball digest; a release without
   this digest is refused before extraction).
4. Private core sparse checkout of `wkhush/shorthand-cpp/` at `WK_WKHUSH_CORE_REF`
   (the signed release job uses the repository variable, else the workflow's `WKHUSH_COMMIT`; without a ref the script
   takes `WKSH_COMMIT`, else `main`) + secret `WKAPPBOT_CORE_PAT`.
   Only the compiled library is taken from it. The token is dropped before the build starts.
5. `WKHUSH_ALLOW_STUB=1` (proof jobs only, which get no core token; the signed release never sets it, so a
   missing source stops the release instead of shipping an app without the tracker): builds the APK without the WkHush tracker and
   emits an `::notice::` (same idea as a fork build without the exec shell). No digest is emitted
   and the Gradle `-PwkWkHush*` properties are omitted.

State emitted: `WK_WKHUSH_SHA` (64-hex digest or empty) and `WK_WKHUSH_SHIM` (path to
`run_wasi_shim.js` or empty) — appended to `$GITHUB_ENV`, as `sha=` / `shim=` in `$GITHUB_OUTPUT`,
and as shell assignments in `STATE_FILE` for use later in the same step. The workflows only
verify/pass `libwk_shorthand_jni.so` to Gradle (`-PwkWkHushDebugJniDir`/`-PwkWkHushJniDir` and
their SHA-256) when a digest was emitted.

### WASI shim in `android-appbot/app/build.gradle.kts`

Staged as the asset `wasm/run_wasi_shim.js` (what `exec <name>` runs a `$HOME/bin/<name>.wasm`
with). First existing file wins:

1. `-PwkWasmShim=<path>` or environment `WKHUSH_WASM_SHIM`
2. `experiments/wk-shorthand-cpp/wasm/run_wasi_shim.js` (legacy in-repo source)
3. `android-appbot/scripts/dictation-native/wasm/run_wasi_shim.js` — bundled generic public copy
   of the preview1 shim (8 KB plain JS; no WkHush code). This keeps APK builds self-contained after
   the public cleanup removes the experiments tree.

The APK carries this file as readable text, so neither a prebuilt folder nor the private source supplies it.

If none exists the build fails with a message naming the knobs above.

### Merge order (public cleanup dependency)

1. This dependency-split PR (prebuilt / external source resolution; `experiments/` untouched).
2. Configure one of: private `kiexpert/WKAppBot` release + `WK_WKHUSH_PREBUILT_RELEASE`
   (+ `WK_WKHUSH_PREBUILT_SHA256`), or `WK_WKHUSH_CORE_REF` pointing at a core commit that has
   `wkhush/shorthand-cpp/` (after private PR #384 merges; or bump `WKSH_COMMIT`).
3. Public cleanup Draft PR (`experiments/wk-shorthand-cpp/` reduced to the frozen token spec header).
