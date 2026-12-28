# Native token timing extraction, estimated review-only

No production edits, audio, model, inference, device, source identity or location.
The C++ header only reads a caller's completed state; the tests link fake
completed-state getters against the exact official header. No Whisper model
library is loaded or executed. Token intervals are advisory evidence, never
source-eligible, and cannot authorize source-specific text or finalization.

## Source and exact API

App baseline SDK f9e8ad53bc5dfb21c11e252fa3361c3bb1ceb7d6. App build
`android-appbot/scripts/dictation-native/build-direct-arm64.sh` pins whisper.cpp
v1.9.6, commit 96ec4d9823e9d0211944172da35f9f29134af990. Primary references:
- [Pinned upstream header](https://github.com/ggml-org/whisper.cpp/blob/96ec4d9823e9d0211944172da35f9f29134af990/include/whisper.h):
  `whisper_token_data`, `whisper_full_params`, context params,
  `whisper_full_get_token_data_from_state` and segment/token APIs.
- [Pinned upstream source](https://github.com/ggml-org/whisper.cpp/blob/96ec4d9823e9d0211944172da35f9f29134af990/src/whisper.cpp):
  `timestamp_to_sample` around line 8789; `whisper_exp_compute_token_level_timestamps`
  around 8801; DTW backtrace around 9310; completed-state data getter around
  8266. Source inspected directly, including VAD time remapping.

Data t0/t1 is centiseconds, therefore at 16kHz one unit is 160 input samples.
Experimental native t0/t1 is **not validated precise phonetic ground truth**:
upstream fills unknown intervals proportionally using token voice length,
then adjusts using signal energy. Its public token data does not identify
which individual bounds were directly supported versus interpolated. Even
finite, monotonic values remain **estimated, unavailable for automatic speaker
attribution**. Lexical confidence p is not boundary confidence.

DTW is configured at context creation (separate experimental context flag and
model-specific alignment heads; SMALL preset for the pinned multilingual small
model). Upstream code disables this path with flash attention enabled. Its
t_dtw stores an estimated point on a 20ms frame grid, expressed in centiseconds,
not a start/end pair. Never subtract neighboring points to fabricate duration;
no DTW collector or mode change here. A future explicit offline review
experiment would compare native t0/t1 vs DTW points separately, measuring
alignment accuracy and extra CPU/RSS/latency before any production decision.

Current AppBot bridge.cpp uses fresh state, ko language, no_context=true,
no_timestamps=true, print flags false, bounded audio_ctx, and native VAD upstream
of ASR. lexical_probabilities.h returns probabilities only. WhisperPcmBridge.java
explicitly exposes no timestamps. Existing native-host-speech experiment uses
actual bridge; this source-only contract does not repeat its inference or alter
its model/configuration. No current app token timing or word confidence claim.

## Review contract

For a future separately authorized offline review with already-approved model
and input, the explicit experimental call would pass no_timestamps=false,
token_timestamps=true, offset_ms=0, duration_ms=0, internal vad=false to the
same completed state; the baseline remains unchanged. These flags can themselves
change decoding text, cost and alignment. Do not relabel baseline tokens by
ordinal from a different timestamp-enabled decode. No second decode in live
production. The extractor takes exact parameters and the verified same-operation
retained input interval from the caller; it cannot verify these facts from the
state alone. The accepted-sample-interval research addresses only the route
extent, not native timing. Require a fresh success and current route/operation
again on delivery, Stop/revoke/gap invalidates, no replay.

Skip IDs >= whisper_token_eot(ctx) as the existing lexical collector does.
Retain only native segment/token/lexical ordinals and estimated half-open
sample interval; no token ID, text, probabilities or waveform returned.
Require >0 positive duration, chronological nonoverlapping lexical bounds,
valid containing native segment bounds, exact retained sample count and
operation identity, max 18s, bounded counts, no overflow. Reject malformed,
missing, zero, negative, padded-tail, reordered/conflicting or out-of-range
bounds for the entire review batch; no clipping/rescaling/interpolation by
this adapter. Reject internal Whisper VAD mappings and offset/duration
processing: raw token data is not equivalent to mapped API in that case.
Require external VAD lead/tail exact extent from actual copied/retained samples
and continuous route, not callback time, frame count guesses or text length.
All returned intervals have fixed WHISPER_EXPERIMENTAL_ESTIMATE provenance
and source_eligible=false; missing/interpolated provenance stays unknown for
routing. No collection of arbitrary ambient speech, persistent timestamps,
identity data, source-specific text, or product enablement.

Whisper lexical tokens are not Korean syllables, graphemes or words. A token may
be a partial UTF-8 sequence, a subword or span multiple written characters.
Korean combining jamo, punctuation and English mixing must not be split by
byte/token or equal character duration. Reconcile with same-decode text only
through validated exact UTF-8/native token spans and independent linguistic
alignment, otherwise abstain from word/grapheme display. Never normalize,
resegment, duplicate or allocate guessed per-character durations here.

## Source-only reproduction and limits

Use the immutable upstream header plus ggml headers from the exact source
checkout above (MIT), no model or audio required. The tested command from this
directory was:

    g++ -std=c++17 -Wall -Wextra -Werror -I/path/to/whisper/include \
      -I/path/to/whisper/ggml/include estimated_token_intervals_fixture.cpp \
      -o /tmp/wk-token-interval-test
    /tmp/wk-token-interval-test

Observed 31 synthetic validity checks. These are pure interface/overflow/
metadata fixtures; fake getters are never real ASR. No actual timestamp outputs,
alignment quality, recognition, latency or handset evidence collected.
Official raw header SHA256 a7d19f7feb5be52426628ff07e0602de28a30dc4312d0d0603e1e536753f76dd,
source .cpp SHA256 11a5b65894485c357239d5cdc4bbb407782fadfc9bf23f85927bf8a082957d71.
No upstream source copied into this repo.

Before any future source-routing use: evaluate separately using consented/
licensed held-out time-annotated speech with Korean/English/whisper/overlap,
known single and mixed speaker intervals, uncertain segmentation, padding
and discontinuity cases. Compare boundary MAE, tail P95, coverage/abstention,
false source attribution at turn changes, token/text divergence, CER, wall
latency and resources; distinguish source diarization, waveform separation and
model-native timing estimates. Confirm actual ARM64/Fold5 performance and exact
continuity provenance, privacy/Stop lifecycle, no primary ASR degradation.
No default promotion or source identity from the source-only fixture.

CI wrapper downloads only five immutable upstream public API headers with individual SHA256 checks, compiles the fake-state fixture with UBSan and runs it. No model/weights/audio/runtime lib. For already-present verified flattened headers use `python3 test_token_timing.py --headers /path/to/headers`. For explicitly authorized header-only CI use `python3 test_token_timing.py --fetch-headers`.
