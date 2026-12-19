# Android caption IME instrumentation draft (not compiled)
Use only in an isolated debug checkout containing the separately tested CaptionImeInsertion.kt.
Merge fixture AndroidManifest entries into src/debug/AndroidManifest.xml if it already exists.
No runner dependency: instrumentation targets the debug fixture app process.
SDK 34, Gradle wrapper/dependencies, adb and a disposable, unlocked emulator are required.
Never run on a real phone, production app/profile, or emulator containing personal data.

1. Assemble Debug normally and inspect debug/release manifests: fixture Activity, IME, instrumentation
   entries and fixture Kotlin must exist only in Debug; no added app permissions.
2. Install the isolated Debug APK on the disposable emulator. Use Android Settings to select
   Debug synthetic caption IME, or adb shell ime enable/set the debug fixture service on that emulator
   only (this is normal OS test registration, not a requested AppBot permission or production change).
3. Run adb shell am instrument -w <actual-debug-application-id>/kr.kivilab.appbot.CaptionFixtureInstrumentation.
   Verify status success, the exact fixture log, and no exceptions; remove the disposable emulator afterward.

The first caption uses a screen tap against the real native IME window; stale callback is then
invoked as a deterministic replay after rebinding another field. It must not type again.
No real archive data. Fixture row captions are synthetic labels, no participant names. No microphone.
No clipboard API is used by the fixture IME; instrumentation observes only the clipboard-change event
count (no contents or mutation). IME action count must remain zero.

Not a passing remote privacy test. Production Guide and IME windows separately require:
- Start a matched AppBot read/screenshot on safe window, reveal caption surface while queued, and require
  non-content denial or safe-deferred target. Issue fresh exact and wildcard tree, OCR, capture and
  relative/absolute click requests while open; verify no synthetic strings or pixels, zero protected click
  dispatch, no stale refs/clipboard/session logs. Before/after ordinary unrelated typed status must work.
- AppBot McpServer.kt guards pre-dispatch, and A11yLlmTools.kt/AppBotA11yService.kt resolve actual window
  and guard immediately before reading/capturing/acting and before serialization. Use generation to
  invalidate outstanding results; guard narrowly only operations that can see or affect this surface.
- Use FLAG_SECURE and no producer for shared/remote transcript content; local TalkBack stays usable.
  A screenshot rule alone is not an accessibility forwarding rule. Never claim the chosen external
  target app cannot sync text after an explicit user insertion.
- Production IME remains untouched: revalidation of input lease must occur on the IME main thread,
  including on restart/focus/hide, strict known-safe text fields, PIN/OTP/password/private semantics,
  input boolean check, and no fallback, autoclick or send. Fixture policy coverage is intentionally
  narrow to its ordinary and password test fields.
