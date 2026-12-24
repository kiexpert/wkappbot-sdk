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

### 소리시각 · mono temporal strength background

The currently deployed capture format remains 16,000Hz `CHANNEL_IN_MONO`; it cannot establish spatial direction, range, XYZ or speaker identity. The compact home and latest full dictation timeline now optionally draw a faint, decorative **time** strip from the last at most twelve measured shorthand glyphs already supplied by the authorized worker (mean absolute level bin 0–4, ignoring crossing-density class). Bar order is oldest→newest, not a map; height indicates bin only, not confidence or physical position. `세기 · 공간 미확정` appears in the existing horizontally scrolling signal row, not a new control or transcript row. No visual in shared notification form, browsed history, external text previews, decoded retained utterance, real live text priority, near-silent tail or unknown/malformed glyphs. A repeated identical progress snapshot expires 500ms after its UI-observed change, because this snapshot has no fresh producer timestamp; a steady repeated level may conservatively disappear. Route stop/revocation clears with the existing next UI poll. No new capture, buffers containing audio, persistence, sensor permission, model/VAD/decoder invocation, text admission or speaker assignment. Draw modifier has no size or interactive nodes and does not affect timeline item count or follow mode.

Host pure Kotlin/JUnit proof includes five `DictationAcousticEvidenceTest` tests: actual existing synthetic PCM-frame→shorthand→bin pipeline, identical crossing-density classes, bounded tail, mono spatial abstention, unknown/silent/decode and freshness/clock guards. In the isolated source checkout host suite 124/124 and SQLite 20/20 passed; local API34 framework test could not compile without Robolectric jars, and Compose/Android build and device behavior await CI. The debug-only existing emulator fixture now also exercises the exact production row and backdrop with synthetic glyphs and the spatial-unresolved label; existing exact prefix/code assertions remain, and clearing removes the row. No actual microphone or 3D proof is claimed.

### Session-relative orientation reference (not acoustic localization)
- Only in the authorized current owner timeline (never browsed history, external preview or notification form), the live route can show a faint centered virtual reference plane with the label `중력 기준 수평면 · 공간 미확정` (or `수평 기준 미확정 · 공간 미확정` when level provenance is missing). Its orientation uses the inverse of the current displayed-screen quaternion relative to the gravity-referenced horizontal frame, with initial yaw removed; unknown provenance uses a neutral screen-baseline reference only. Its graphic dimensions are arbitrary; no physical room coordinate, range, absolute/yaw calibration, speaker position, bearing, identity or count is available. There is no reticle, selection, target line, or navigation.
- Missing/invalid orientation hides the reference. Rotation remapping/freshness/session reset are the orientation adapter's responsibility. Current mono PCM cannot supply a direction-driven vertical ellipse; the subtle fixed horizontal haze only accompanies existing bounded active non-silent acoustic evidence, and does not encode a position.
- `scripts/test-dictation-orientation-reference.sh` executes the pure Java projection against synthetic input; this proves graphic behavior only. Android/Compose integration and device sensors require CI and Fold verification.

The centered level plane uses the existing rotation-vector/game-vector orientation only, and its perspective height changes under actual measured tilt. Android defines sensor reference Z normal to ground; game-vector yaw is arbitrary (see Android [SensorEvent](https://developer.android.com/reference/android/hardware/SensorEvent) and [Sensor](https://developer.android.com/reference/android/hardware/Sensor)). Initial yaw is removed; no compass direction is published. It is a virtual graphic through the conceptual device center,
not measured stereo geometry; it works with unresolved mono, cannot convey
vertical translation, and disappears near edge-on to avoid an ambiguous line.
The genuine acoustic time strip/haze remains separate and does not move with
the plane, because current fallback capture supplies no bearing or source location.
