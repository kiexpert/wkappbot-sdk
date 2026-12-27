# Dictation processing stages: evidence contract

Historical source audit: official SDK main `70b3d3b4786900f8d2965c11ce5fc6b311d1ecd3` (#1291).
Current update (2026-12-27): signed r1546 source `39af0c138c15fdd79ab954791a0ca27d39cafc79`.
The table distinguishes measured production paths from proposed independent stages.
The proposed changes below are not runtime claims. Keep the stable live row and microphone foreground notification,
permission checks, and stop controls unchanged.

## What the owner can see truthfully

| Candidate label | Actual source / evidence | Decision |
| --- | --- | --- |
| 대기 중 | Current owner-authorized capture, no text or usable acoustic token | Existing stable-row design; no assertion that speech exists |
| 구간 수집 중 / 속기 중 | `BoundedOfflineUtterance` → `DictationLiveProgress.COLLECTING` | Existing actual VAD observation; not syllable identity |
| 인식 중 | `DictationLiveProgress.DECODING` is endpoint progress only; `DictationWorkerTiming.Stage.LIVE_PREVIEW` separately maps to `RunningStage.RECOGNIZING` | Endpoint plain/lexical and fallback prefix are separate observed operations (`BoundedOfflineUtterance.kt:147`, `DictationLiveRows.kt:62–64`); optional streaming feed is not individually measured by the fallback counter |
| 미확정 음향 | `DictationLiveProgress.UNCLASSIFIED` | Existing real acoustic features only; never a speaker or phoneme |
| 밀림 / 일부 손실 | `AsyncDictationPump`, `DictationBacklogMonitor`, `DictationStatusEvents` | Existing actual queue/history; keep loss visible and distinguish current pressure |
| 채점 중 | `OfflineWhisperSession.probeLexicalReview` returns measured lexical probability evidence; `WhisperReviewStore.recordArchived` records it | Do not show a separate running stage today: lexical metadata is part of the same ASR call. A future actual independent scoring call may own an explicit state. Probability is not correctness or ground truth. |
| 음향 검토 중 | `DeferredReviewCanary.admit` calls optional `measureAcoustic { WhisperSoundCode.hint(...) }` only for newly archived low-confidence rows, when current and keeping up | Real optional work has a route-current active marker when running, and completed timing counters. It is an advisory noise hint, not noise removal or another decode. |
| 잡음 제거 중 | No product noise-removal pass established by this source path | Do not display; advisory hint is not DSP suppression. |
| 분리 중 / 배치 중 / 새 화자 | `OwnerOfflineDictation.liveSnapshot` still emits unclassified stream IDs; `DictationStereoTrial` reports channel configuration, not diarization | Do not display until real separation/assignment producers expose route-bound events and actual tracks. Channel verification is not speaker identification. |
| 저장 중 | `PrivateOfflineDictationResults` canonical sink calls `PrivateDictationArchive.appendFinal`, then `DictationArchiveRefresh.afterWrite` | Real operation exists, but no in-flight UI signal today; add only around actual sink admission, with separate success/failure. A completion revision is not running work. |
| IME 키 업데이트 중 | `AppBotImeService.loadStrip` uses view-active, editor epoch, loading/inserting and actual archive read/rebuild | Real separate editor operation, not a capture stage. Prefer the IME's own existing header; do not infer keyboard update from archive success or expose editor identity. A future local marker must be current editor-scoped. |
| 확정 문장 | Existing canonical archive rows; IME eligibility is separately verified | Historical text, never a live work marker. |

Existing `DictationWorkerTiming` gives capture-lifetime count, last/max wall and
associated audio spans plus accumulated wall/audio spans for completed
PLAIN_ASR, LEXICAL_ASR and ACOUSTIC_HINT invocations (historical #1291); r1546 adds VAD, ARCHIVE and fallback LIVE_PREVIEW. Its separate
`activeStage()` uses current route and operation identity; the counters alone
do not prove that a stage is running. `WhisperReviewStore`
candidate counts and archive revision changes are likewise results, not active
work. Public research/simulation does not make a production stage available.

## Current worker topology and row continuity

- `AsyncDictationPump` owns capture reads, bounded PCM ring and fresh unclassified
  capture preview. Its consumer is the original decoder worker. The owner UI
  separately polls the live snapshot; current capture/decoding/acoustic hint
  labels only represent independently observed active operations.
- The serial consumer executes VAD and bounded utterance assembly, optional live preview, one endpoint
  decode (plain or lexical review), canonical archive admission, then optional
  metadata review/acoustic hint. The acoustic pass can cancel under queue pressure;
  the existing main path does not retain deferred PCM. It is not a denoiser.
  No LLM correction stage is established.
- Shorthand remains a non-linguistic feature code. r1546 has a same-worker,
  cadence-/queue-gated optional fallback prefix decode and an optional downloaded
  on-device streaming model, when its native engine is ready at utterance start.
  Neither preview is archive/IME text. The single route is not a proved speaker
  track; channel-balance word lanes are not independent speech decoding.
  Keep the anonymous live line continuous without creating guessed identities.
  Attach shorthand to text only with current same-utterance evidence, never
  from a globally queued capture which may be newer. A genuine endpoint and
  current producer source assignment, not UI silence or row position, govern
  finalizing and moving text. Discard, route invalidation or Stop clears
  provisional state without finalizing.

## Optional postprocessing worker (design target; not yet implemented)

Keep capture, ingestion, endpoint decoding and authoritative archive admission
prioritized. The UI/main thread is restricted to rendering and nonblocking
dispatch/application of current immutable snapshots. ASR, candidate search,
database/network I/O and optional review must not block the UI thread.
Asynchronous results carry verified source (or explicitly unknown), utterance
and revision context; stale results are rejected, never reassigned by guessed
speaker. This is an architectural contract, not evidence that an independent
speaker producer or LLM stage exists. Evaluate a bounded independent worker for optional work on immutable
already-admitted review candidates with session, sequence and revision scoped
identity. No raw audio retention, extra mic reads, cloud calls or LLM invocations
are implied. Preserve original archive and IME rules; optional output remains
review-only and never automatically rewrites the archive or types/sends text.
Use queue pressure to defer or cancel review, not to sacrifice required
recognition. Revalidate identity and authority on admission and completion.
Late, replaced or cancelled work cannot change the current preview or candidate.

Measure independently: VAD/assembly, ASR, archive, review, queue wait, backlog
and losses under matched input duration and workload. Use per-stage counts,
audio span, wall-time distribution and real-time factor (wall/audio duration).
Do not add overlapping durations to claim end-to-end latency; measure
capture-to-visible and capture-to-final separately with a defined monotonic
clock and valid capture time. The historical #1291 source measured ASR/acoustic work only. r1546
adds route-current completed VAD, archive and fallback live-prefix invocation
counts, wall/input spans and accumulated microsecond wall totals
(archive input span is explicitly zero). These are diagnostic counters, not
new visible running-stage indicators. Calls are not a count of successful saves
or recognized syllables. Confirm the exact reviewed revision before treating
these counters as available; actual installed-device timings, review queue and
end-to-end measurements remain NOT_RUN until measured. Compare serial and
bounded concurrent variants with exact same fixtures to check throughput,
latency, quality, cancellation, memory and no regression of required work.

## Actual signed baseline (2026-12-27)

- [Run 52062448536](https://github.com/kiexpert/wkappbot-sdk/actions/runs/52062448536): actual r1546 normal Guide, public synthetic virtual mic, CER 17/46, both Korean final rows, first actual VAD ordinal about 4.53s from stream start, finals 66.016s/51.044s after stream end; no live lexical preview/lane words. Optional model was not downloaded.
- Lag observed, no LOST marker observed; numeric diagnostics BLOCKED at ordinary MCP start verification. Actual queue/drop/route-discard/platform estimates and stage wall times unavailable. Do not infer zero loss or assign the delay to a particular stage. The fixed 4,500-entry ring can contain partial samples; entry capacity is not a guaranteed 90s of audio. Optional streaming model readiness and actual word output are separate checks.
- Exact implementation anchors: `OwnerOfflineDictation.kt:148–170`, `BoundedOfflineUtterance.kt:109–141`, `LiveWordPreviewCadence.kt:18–34,45–52`, `OfflineDictationPipeline.kt:67,155–179`, `AsyncDictationPump.kt:132–199`. No Fold5 proof.

## Further presentation instrumentation (separate future patch)

- Maintain independent small, immutable ephemeral snapshots: capture state from
  the existing foreground gate, current decoder stage from the existing
  route-tagged progress, optional work from the actual worker's start/finally,
  and IME presentation status from the IME's current editor epoch only.
- Reuse the existing capture/session + route authority and post-read gate.
  Optional worker status has a local operation identity, so an old completion
  cannot clear new work. Invalidate on route change, Stop, service/worker
  replacement, permission/notification revocation, or editor epoch change.
  A marker adds no microphone permission and must not gate or delay audio.
- Do not use one global sequential state machine: capture can continue while
  decoder work blocks; IME may refresh independently. A bounded enum bitset
  or fixed per-worker enum (not a queue of events) is enough. No transcript,
  PCM, feature tokens, source IDs, paths, account/editor details, remote logs,
  or new persistence in the stage aggregation.
- Keep all existing transcript and error lines unchanged. The one existing
  live slot keeps its height, stable key and horizontal text scroll. Prefer
  the actual code/text; when none is present show the locally applicable
  waiting/processing label. If additional status is useful, use one concise
  inline state description/label in that same slot, not new rows or vertical
  scrolling on stage transitions. Show all independently observed running
  stages concurrently, e.g. `구간 수집 중 · 인식 중 · 음향 검토 중` only if each
  really runs at the same instant. Deduplicate the same enum across producers;
  order capture/queue, decoder, optional review, archive, then IME consistently
  instead of implying sequential completion. Actual code/text stays intact;
  horizontal overflow remains scrollable. Errors and real loss notices keep
  their existing separate treatment. Do not replace the system microphone notice
  or accessible Stop action. Historical browsing receives no live placeholder.
- An operation that completes between the existing 100 ms UI polls may never
  appear as running; do not artificially hold it open or fabricate progress.
  No new ASR passes, IPC, timers, or polling.

## Acceptance tests before claiming a new stage

1. Start-held-finish, failed operation, overlapping capture/decoder, stale
   completion after route replacement, and Stop/permission revocation.
   Only genuine current work is projected, no old marker survives.
2. Optional acoustic cancellation when queued work arrives: never claim
   removal and never turn a cancelled hint into new processing.
3. Archive success/duplicate/failure and actual IME editor replacement:
   committed text and eligibility remain exact; no save implies IME refresh,
   no refresh implies insertion, no candidate text reaches the editor.
4. In a disposable debug fixture, drive waiting → collecting → decoding →
   optional stage → waiting → stopped; check identical row top/height,
   compact row pitch, exact accessible labels, no extra vertical scrolling,
   and stop/notice behavior. Test synthetic overlap without implying real
   speaker separation. Actual Android CI/device verification remains distinct.
