# Cold-start Compose snapshot regression

The real two-voice emulator job on renderer PR #1619, workflow 52579889347 / job
162693755937, failed before microphone injection or metric rendering. Artifact
18168609603 contained the app's main-thread crash:
`IllegalStateException: Reading a state that was created after the snapshot was taken`
with `SnapshotKt.readError → SnapshotMutableStateImpl.getValue →
DictationAutoStartup.getRevision → DictationAutoStartup.Run → MainActivity.onCreate`.
No graph function was on the crash stack. The subsequent voice-model button search
was on SystemUI NotificationShade, not AppBot; both MCP connection attempts timed
out. The startup source blobs were identical in the passing #1618 comparison
(306c9276) and failing #1619 head (4a8694c).

A deterministic fresh-host-JVM comparison compiled the exact original and
patched startup sources with Kotlin 2.0.21's Compose compiler plugin and Android
Compose runtime 1.7.3 (from BOM 2024.09.03). Android service, preference, model
and parcel adapter operations throw if invoked; the host Looper adapter supplies
only thread identity. It does not emulate an Android activity or microphone.

| Fresh JVM schedule | Original | Warm before first snapshot |
|---|---|---|
| Singleton first access inside abandoned mutable snapshot, then read globally | pass | pass |
| Main takes old mutable snapshot, a second thread initializes singleton, main enters old snapshot and reads revision | same IllegalStateException, exit 1 | pass, exit 0 |

The fixed source initializes the singleton on the activity main path immediately
before setContent creates the first composition snapshot; the delegates'
creation must not depend on a concurrent first read. It performs no preference
write, permission grant, service request, model initialization or audio access.

The actual emulator proof now checks the specific app/process startup crash
signature after the initial model button attempt and each existing capture phase.
The voice proof refuses taps/swipes outside AppBot foreground. Existing button,
voice, active-status, and metric graph criteria remain required. Host helper tests
reject unrelated crash signatures and background gestures. Android emulator
rerun is needed to demonstrate the full activity and expanded graph path; the
host comparison is not a device-rendering claim.
