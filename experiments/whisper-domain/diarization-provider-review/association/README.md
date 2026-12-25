# Anonymous activity association: research contract only

No PCM, inference, runtime/Gradle/JNI, archive, IME, permissions, network or handset
changes. The Python fixture consumes fabricated probabilities and route-local
sample intervals only; it is not a model, diarizer, separation engine or latency
benchmark. Run `python3 -S test_association.py` here.

## Existing proof to reuse, not repeat

[Existing Android native experiment README](../../../../android-appbot/experiments/nemotron-diarization/README.md) pins NVIDIA NeMo-Speech.cpp v0.3.1 and Q8 model, separate
runtime Apache2 and OpenMDW1.1 model terms; no model or audio included here.
Original host C smoke reported 6001 frames / 8 slots / 25 segments in 89.389s on
60s AMI fixture. Subsequent #1119 fixed PR head 86b0e343 native emulator Actions
51173196845 job 158048158576 logged DIAR_SMOKE_PASS for 60s/6001 frames/8 slots/
25 segments/131.050s and ANDROID_EMULATOR_NATIVE_PASS x86_64 API34.
ARM64 cross-link is not runtime proof. The emulator wall time is slower than
realtime and not evidence of handset performance, accuracy, or source waveform
separation. Source provenance and exact model pin remain in that existing native experiment README.
[Host evidence](../../../../android-appbot/experiments/nemotron-diarization/host/KNOWLEDGE.md) and [meeting evidence](../../../../android-appbot/experiments/dictation-next/models/ami/KNOWLEDGE.md) record other
existing experiments; do not re-download or rerun them merely for this contract.

## Actual product seam and acceptance boundary

At base f9e8ad53bc5dfb21c11e252fa3361c3bb1ceb7d6:

- OwnerOfflineDictation.liveSnapshot projects the current one-stream preview
  as Row(null, view). DictationLiveRows.Snapshot/Row has a genuine stream ID
  seam only, not a source provider. Null remains the single unknown route.
- DictationPcmRing.Frame exposes route/sequence/count/readAtMillis/gapBefore;
  readAtMillis is not an acquisition sample timestamp; sequence alone cannot
  recover dropped or partial PCM. Need an exact same-input route-local accepted
  sample counter from capture through VAD lead-in and each decoder span.
- WhisperPcmBridge.decode returns text; decodeWithLexicalProbabilities has
  whole-VAD-span probabilities without timestamps. OfflineWhisperSession
  LexicalProbe and LocalCaptionPreview.View are also not time-aligned tokens.
  No current token attribution is established. Do not derive token timings
  from text length, callback/Wall time, token index or VAD duration.
- Native provider outputs need exact interval provenance, accounting for
  padding, input offset, output latency and final partial frames, and a stable
  producer track-lifetime serial. Model slot index or language label alone
  is not proof of a genuine track serial.

## Minimal future interface (not wired)

One optional worker consumes existing authorized accepted PCM, with a bounded
nonblocking feed that drops its own work rather than blocking primary ASR.
On gap, loss, mute, revoke, route replacement, Stop, provider reset or process
restart, invalidate old epoch and clear optional history. A new capture/route
uses a newer epoch. A stopped epoch never reopens. Revoke/Stop authority must
be checked before accepting any result and again at presentation; serialized
worker ownership is an explicit assumption, not a thread-safe UI state machine.
No second microphone, model downloads, record retention, or network.
A bounded immutable result snapshot is published asynchronously; primary
ASR does not wait for it or hold a shared provider lock. Late, missing or
backlogged evidence must leave the ordinary caption unassigned.

Eight finite [0,1] slot values for each full 160-sample interval at 16kHz.
Require complete time coverage, one active and no ambiguous competing slot
throughout every touching frame, and same verified positive source lifetime
serial throughout. Conservative fixture thresholds .8/.2 are uncalibrated and
not production recommendations. Serial provenance must be validated upstream.
No spatial bearing, identity, names, voiceprints, or embeddings in snapshot.
Return at most one opaque (epoch, source serial) or unknown for the entire
verified ASR interval, never split or copy mixed text to multiple rows, never
infer source end from a blank, and never independently finalize or archive.
Present only one immutable text result once (source key or unknown); a real
source-ended event is required for source-specific finalization, out of scope.

Bounded 20s/2000 frame lookback stores only successful categorical associations,
not raw probabilities, audio or text. Delayed/missing/incomplete frames,
overlap, silence, uncertain confidence, track switch, reused serial lifetime,
bad values, overflow, invalidation and stale epoch fail closed. Duplicate or
out-of-order current-epoch evidence closes optional epoch to prevent stale
attribution; no auto recovery inside the same epoch. Old-epoch events ignored.
If a provider cannot preserve uninterrupted real sample alignment or guarantee
serial lifetime continuity, do not connect it.

## Product promotion gates (not run here)

1. Independently verify exact ARM64 JNI/APK packaging, dynamic load, approved
   model/license, attributable time-alignment and slot lifetime semantics,
   finite output and no persistent history (including native provider buffers).
2. Explicitly authorized, licensed and independently annotated speech fixtures
   with clean, overlap, silence, whisper, Korean/English and capacity-exceeded
   controls. Measure overlap DER, miss/false alarm/confusion, source count,
   track switches/fragmentation, abstention coverage and error among accepted
   single-source attributions. No mixed-source copies. Actual ASR CER and
   text/time alignment must be evaluated separately, not inferred from DER.
3. ARM64 reference and authorized Fold5 with original ASR alone vs optional
   provider: activity latency P50/P95/P99, sample backlog, primary queue loss,
   ASR CER/latency, memory/CPU/thermal/power over sustained capture, route and
   cancellation race tests. Slow or unavailable provider remains unknown and
   must never cause a primary regression; native history must be purged on Stop.
   Existing x86_64 emulator smoke does not satisfy these gates.

No default or runtime activation from this source or the prior native smoke.
