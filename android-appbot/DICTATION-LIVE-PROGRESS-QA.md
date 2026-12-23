# Dictation live progress (endpoint recognizer)

Scope: official main `4417cf9895eb78d83bf4880cc5c9655f66c25cdd`. The automatic microphone/recognizer path is unchanged.

## Actual provider boundary

The installed recognizer, `BoundedOfflineUtterance`, returns no hypothesis while collecting 20 ms frames; it calls the existing native decoder only at the VAD or 18 s endpoint. `OfflineWhisperSession` returns the complete decoded text. The JNI bridge calls `whisper_full_with_state` and only reads text after it returns. There is no current real streaming or speaker separation provider. Therefore the UI shows a memo-density, non-transcript indicator describing the actual buffered speech interval (including VAD lead/tail), and a distinct decoding phase during the one existing decode/probe. The collecting duration counts retained input frames, not wall-clock time, and can catch up faster than real time after a decode.

The owner-visible snapshot carries either genuine provisional stream rows or this non-text phase; no new archive row, IME candidate, generated text, inferred speaker identity, microphone permission, extra decode or switch. The current source is one unclassified capture. A future genuine multi-source provider may supply stable distinct stream IDs to the list seam: existing row keys and replacement order are independent. The UI displays live content only on the latest/history-home page. The recent-nine confirmed archive projection and edit actions are unchanged.

## Reproducible verification

- Kotlin 2.0.20 `-Werror` compile of the changed worker and real Android API34 AudioRecord graph, plus 16 pure JVM JUnit classes: 94/94 PASS on the host. SQLite archive regression 20/20 PASS. XML parse, source diff and shell syntax check PASS. Full Compose/Android build and Fold5 behavior remain CI/device checks.
- `DictationLiveProgressTest` checks silence, real VAD input frames, quantized updates and one endpoint decode, one lexical probe with no second decode, short false candidate discard, reset, thrown decode/display callbacks, and immutable independent synthetic stream replacement. Added to the existing full framework test script.

## Later segment callback experiment

Pinned whisper.cpp v1.9.6 (build script resolves `96ec4d9823e9d0211944172da35f9f29134af990`) exposes `new_segment_callback(ctx,state,n_new,user_data)` in include/whisper.h. Its src/whisper.cpp calls the callback after completed segment creation, not at each token. Current bridge selects `no_timestamps=true`; upstream suppresses timestamp tokens, and with that setting the end-of-text branch advances by the full 30 s chunk. The existing utterance length is at most 18 s. Thus there is no source basis to claim useful early text from the callback under current settings: measure segment delivery vs final completion before considering any JNI/lifecycle changes. A safe callback would be display-only, bounded cumulative UTF-8 text from the supplied state, cancelled on session/route change, never finalized/archived until existing result succeeds, and no additional decode or invented speaker. Do not change timestamp/decoder parameters just to force UI segments without separate ASR quality evidence.

### VAD-negative acoustic preview (local source candidate)

While the authorized capture route supplies 320-sample frames, the idle recognizer
now uses the same mean-absolute-intensity/crossing-density feature quantization
for non-classified input as for the existing speech-progress preview. Every five
frames (100 ms), one actual feature glyph enters a rolling 12-glyph preview; a
near-silence block clears it. The row is explicitly `미확정 음향 : =...` rather than
a speaker or speech label. A valid voiced frame replaces the idle preview with
the existing VAD phase and existing retained 200ms lead remains unchanged.
No new PCM retention, model invocation, text admission, archive/IME path, sensor,
permission, or background capture route. Existing route authorization and
reset/stop invalidation still apply; the worker cannot promise updates while
the synchronous decoder is busy. This addresses visibility, not speech detection
or recognition accuracy.

Host synthetic regression covers negative-only acoustic activity, canonical
Base64, no decode or archive, bounded 5,000-frame churn, silence/near-silence,
VAD transition, and authorization revocation before the next frame. The real
Fold5 microphone/Android compose display and real whispered-speech recognition
remain independently unverified by these host tests.
