# Dictation processing stages: evidence contract

Source audit: official SDK main `905ac428f18f6fc160a2c3e56449c0577c5f2d44` (#1270).
This is a proposed follow-up design, not a claim that the stages below are
implemented. Keep the stable live row and microphone foreground notification,
permission checks, and stop controls unchanged.

## What the owner can see truthfully

| Candidate label | Actual source / evidence | Decision |
| --- | --- | --- |
| 대기 중 | Current owner-authorized capture, no text or usable acoustic token | Existing stable-row design; no assertion that speech exists |
| 구간 수집 중 / 속기 중 | `BoundedOfflineUtterance` → `DictationLiveProgress.COLLECTING` | Existing actual VAD observation; not syllable identity |
| 인식 중 | `DictationLiveProgress.DECODING` | Existing actual endpoint decoder; includes the single lexical-probe path where applicable |
| 미확정 음향 | `DictationLiveProgress.UNCLASSIFIED` | Existing real acoustic features only; never a speaker or phoneme |
| 밀림 / 일부 손실 | `AsyncDictationPump`, `DictationBacklogMonitor`, `DictationStatusEvents` | Existing actual queue/history; keep loss visible and distinguish current pressure |
| 채점 중 | `OfflineWhisperSession.probeLexicalReview` returns measured lexical probability evidence; `WhisperReviewStore.recordArchived` records it | Do not show a separate running stage today: lexical metadata is part of the same ASR call. A future actual independent scoring call may own an explicit state. Probability is not correctness or ground truth. |
| 음향 검토 중 | `DeferredReviewCanary.admit` calls optional `measureAcoustic { WhisperSoundCode.hint(...) }` only for newly archived low-confidence rows, when current and keeping up | Real work exists; no current start/end publication. A narrowly scoped future marker can surround this exact call. It is an advisory noise hint, not noise removal or another decode. |
| 잡음 제거 중 | No product noise-removal pass established by this source path | Do not display; advisory hint is not DSP suppression. |
| 분리 중 / 배치 중 / 새 화자 | `OwnerOfflineDictation.liveSnapshot` still emits unclassified stream IDs; `DictationStereoTrial` reports channel configuration, not diarization | Do not display until real separation/assignment producers expose route-bound events and actual tracks. Channel verification is not speaker identification. |
| 저장 중 | `PrivateOfflineDictationResults` canonical sink calls `PrivateDictationArchive.appendFinal`, then `DictationArchiveRefresh.afterWrite` | Real operation exists, but no in-flight UI signal today; add only around actual sink admission, with separate success/failure. A completion revision is not running work. |
| IME 키 업데이트 중 | `AppBotImeService.loadStrip` uses view-active, editor epoch, loading/inserting and actual archive read/rebuild | Real separate editor operation, not a capture stage. Prefer the IME's own existing header; do not infer keyboard update from archive success or expose editor identity. A future local marker must be current editor-scoped. |
| 확정 문장 | Existing canonical archive rows; IME eligibility is separately verified | Historical text, never a live work marker. |

Existing `DictationWorkerTiming` gives capture-lifetime last/max/count only
for completed PLAIN_ASR, LEXICAL_ASR and ACOUSTIC_HINT operations. These
counters cannot prove a stage is currently running. `WhisperReviewStore`
candidate counts and archive revision changes are likewise results, not active
work. Public research/simulation does not make a production stage available.

## Proposed implementation (separate future patch)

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
