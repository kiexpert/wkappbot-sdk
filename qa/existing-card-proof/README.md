# Disposable existing-card Android fixture, no microphone acquisition

Standalone test package test.appbot.existingcard; no AppBot or host device integration,
no PCM reader, network, boot, remote entry, or permission bypass. The service is nonexported
and START_NOT_STICKY. Each permission dialog, baseline, Add and mic-type Stop is initiated by
a separate explicit owner tap while visible. The fixture posts one synthetic standing card
with the pinned existing ID 8765/channel appbot_mcp, original field shape, and zero actions.
The type transitions use the same Notification instance and ID. No microphone card is added.
Standard visible device privacy behavior is untouched. This is not a production notice approval.

Only Java statically compiled against verified official Google API34 ext7 r03 (archive SHA1
1f2e9478d6a7601425ceaa553311dc43191f103d), source/target 17, warnings as errors. No APK,
emulator, install or runtime yet. Repeat with Java javac module, -source 17 -target 17
-Xlint:all,-options -Werror and Android API34 android.jar on the classpath.

Suggested next runtime test after review:
1. Use a disposable software-only Android 14+ emulator; no host microphone input and no
   user apps or audio. Grant only through the actual Android permission UI. Attempt type
   enable before baseline, and with microphone denied: no mic-type transition or extra card.
2. Explicitly post the one fixture baseline through its visible button. Verify exact number
   and appearance of shade cards. Press type Add; also run the pending-refresh variant,
   which deliberately queues one normal refresh behind verified promotion. Read status:
   require TYPE_ADDED OK from actual platform bitmask and exact checked notification fields.
   Observe the actual shade/no alert independently. Require Refresh verified when queued.
3. Move to a disposable editor or home; inspect the same card, then return visibly and tap
   mic-type Stop. Require TYPE_REMOVED OK and platform specialUse exactly. Verify actual
   unchanged old card and one total. Test notification removal/app permission revoke and
   wrong generation; any refusal/mutation/missing card holds the real integration.
4. Record only API, architecture, exact fixture hash and structural outcomes. No AudioRecord
   or PCM in this test, so physical microphone use/indicator while recording, background
   transcription, production/Play compliance, Fold5 and quality are unverified.

Canonical protected bytes cover channel, title, text, big text, ongoing/alert flags,
the icon, empty actions and the stable original notification timestamp. Click pending
intent identity and published ID/no tag/count are checked separately. Android transport
parcel metadata is not asserted bit-identical; UI presentation needs actual observation.
