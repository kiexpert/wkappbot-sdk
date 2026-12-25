# Accepted sample interval: review-only source contract

Baseline SDK f9e8ad53bc5dfb21c11e252fa3361c3bb1ceb7d6. Run
`python3 -B -m unittest -v test_interval` in this directory. No imports into app,
microphone, PCM, source model, speech, timestamp decoding, download or device.

Actual source seams:
- `AsyncDictationPump.kt`: `DictationPcmRing.offer` stores **count**, not
  hardware sample index. `poll` provides `Frame(route, sequence, count,
  readAtMillis,gapBefore)`; sequence increments once per attempt including lost
  frames and synthetic platform gaps, and resets on route invalidation.
  `AsyncDictationPump.tick` checks route then passes the actual count and gap to
  decoder. **Do not** use sequence*320, callback time or estimated loss to
  fabricate a continuous hardware sample timeline.
- `OfflineDictationPipeline.kt`: gap clears the route/recognizer before the
  next admitted count. Recognition consumes a 320-or-shorter buffer. In future,
  pass a local ephemeral run identity and contiguous half-open observed-sample
  interval through this exact admission seam. Reset on every recognizer reset,
  route change, revocation or discontinuity; the synchronous and explicit
  whisper-window paths need separately proven equivalent hooks.
- `BoundedOfflineUtterance.kt`: partial reads are assembled into exact
  320-sample VAD frames; actual lower-bound lead ring copied count (up to ten
  frames), existing frame appends and actual retained native count
  `(frames-(quiet-TAIL).coerceAtLeast(0))*FRAME` define a contiguous extent.
  Hook at actual copy events; **never** infer lead/tail from text length or
  duplicate detector decisions. Metadata-only bounded ledger tracks count,
  latest at most 11 full-frame spans and one in-progress/pending interval.
- `OfflineWhisperSession.probeLexicalReview` returns `LexicalProbe(reviewText,
  evidence)`; `WhisperPcmBridge.java` explicitly says no timestamps. An
  interval can qualify whole decode input only; successful current native
  result plus exact pending operation is required. No token-level timestamp,
  speaker association, source identity or physical position can follow from it.
  Do not modify the native decoder's timestamp/model configuration.

The model counts only delivered/admitted sample counts in **one known
continuity run**, not ADC frame positions, absolute elapsed time, speech duration
or signal from another route. A platform gap of unknown extent starts a new
coordinate epoch instead of guessing how many samples vanished. The model
deliberately requires the actual producer's lead, append and retained count
events; it is not a second VAD or a production adapter. It demonstrates exact
partial-frame assembly, lead ring trim, tail trim, route/gap/stop/failure,
one-shot result binding, and no late result after next read.

Before production, verify every live branch supplies exact metadata synchronized
with the borrowed PCM; use same run and sample coordinates for any *real*
source-activity provider. A moving handset, independent stereo route and
physical AudioRecord BOOTTIME/frame-position synchronization are separate
problems. Source-specific dynamic lexical lines additionally require a genuine
aligned token-time provider; whole endpoint interval alone is insufficient.
No new output/default or additional PCM retention and no model performance claim.
