Two-UID Android mic contention probe (standalone emulator debug fixture)
=====================================================================
Official semantics:
https://developer.android.com/media/platform/sharing-audio-input#two-ordinary-apps
https://developer.android.com/reference/android/media/AudioRecordingConfiguration#isClientSilenced()
https://developer.android.com/studio/run/emulator-extended-controls#microphone
https://developer.android.com/develop/background-work/services/fgs/service-types#microphone

Use fresh single emulator API 34, check adb shell getprop ro.kernel.qemu returns 1, and confirm extended controls
Microphone > Virtual microphone uses host audio input OFF before any installation/start. Do not use a connected
phone, physical microphone, assistant roles, app control bypasses, or a device where this toggle cannot be verified.
A and B install as different applications (different Android UIDs, no shared UID). Both use the same normal MIC
source and ordinary runtime permission. This fixture never calls AudioRecord.read, never receives/copies PCM into the
app, and has no network/storage/privileged permissions or app-auth exceptions. No speech or sample content is generated.
Only synthetic emulator audio plumbing may exist beneath the OS; verification uses active-configuration callback flags.

Build with JDK 17 and Gradle 8.7 + Android SDK 34:
  gradle :app:assembleEndpointADebug :app:assembleEndpointBDebug
Install both APKs only on disposable emulator. Do not grant runtime permission via adb or AppOps:
open A, tap Start, accept standard Android microphone dialog, tap Start again. Expect recorderStarts=1,
REQUEST_STARTED,OS_ACTIVE before B is opened. If accessibility/privileged recorders already use input, or virtual mic
cannot expose the active callback with host input OFF, mark blocked and stop; don't change settings to defeat arbitration.
Bring B forward, tap Start, accept its microphone dialog, tap Start again. Wait for B OS_ACTIVE, keep it visible, then
tap Stop probe and close. Come back to A; one recorderStarts and ordered OS_ACTIVE,OS_SILENCED,OS_ACTIVE, all real
recording configuration flags, is PASS. Read the transition memory after B stops; do not bring A to top while B probes.
Run 3 repeated B start/stop cycles and require all 3 pairs and no A restart. Stop A; force-stop/uninstall fixtures from
only the same disposable emulator. Any missing transition/START_ERROR/second A recorderStarts is a non-pass.
This is OS arbitration proof only, not Samsung/Google assistant policy, audio quality, runtime ASR, or Fold5 proof.
