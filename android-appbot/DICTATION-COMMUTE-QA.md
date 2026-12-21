# Commute dictation: release acceptance

## Default workflow
Offer persistent dictation as the normal flow after the owner enables it.
Start with the app visible and standard Android microphone permission, then
keep that session across app focus changes. Keep a normal system microphone
indicator and a visible stop action; do not start silently on boot or just
because a non-dictation background component is running. An ordinary app
switch must not require another tap. Render “듣는 중” only when audio input
is actually active, and show an interruption separately from a stopped
session. Permission denial, revocation, process death and explicit Stop
must not display an active session. Do not write or upload microphone audio.

## Bus announcement cases (synthetic names, no rider data)
* “이번 정류장은 솔바람마당, 다음 정류장은 새벽빛다리입니다.”
* “이번 정류장은 새벽빛다리, 다음 정류장은 여울별공원입니다.”
* A new test route with names not supplied as glossary or tuning hints.
* Negative controls: road noise without speech, cut-off stop name, and
  overlapping conversation containing a similar name.

In an authorized environment, play test PA audio with road noise off a
separate speaker and measure on the Fold5, not via direct recognizer input.
Use the phone's microphone in the foreground, after switching to a memo
app or KakaoTalk, and with its screen off. Include a contention/recovery
case and an explicit Stop/permission-revocation case. True on-bus tests
should confirm only public announcements, without collecting passenger
conversation as test evidence. Keep transient audio in RAM only.

Score exact current-stop and next-stop names **separately**, preserving
role and sequence. Score spelling (ignore spacing/punctuation only) and
report count/denominator for each condition. Do not round a near match or
a swapped pair to correct; count guessed stops on the negative controls
separately. Measure release-to-IME latency from the end of the spoken stop
name, and inspect whether a wrong pending name ever becomes an IME button.
Report background and screen-off runs separately from foreground runs.
No release claim from synthetic transcript fixtures alone.

## Local capture seam
The Android API29+ AudioRecord adapter is local and does not start a service
or request permission. The owner must wire it only after a documented user
start, microphone FGS, and permission; on older APIs the seam fails closed.
A single worker uses nonblocking reads with an idle wait (never a busy loop),
discards PCM if OS-silenced or routed device changes during the read, and
wipes its reusable 20 ms buffer. Any synchronous local decoder integration
must reset itself when the route lease changes and never retain that buffer.
The adapter and injected-source unit tests do not open a real microphone.
An injected-recognizer pipeline regression exercises valid PCM→decoder→
preview/private-result boundary, mid-decode permission revocation, context
reset on mute and Stop, and at most one exact retry on a transient archive
error. The recognizer under this test is scripted, not a model; genuine
local language recognition, Android FGS binding, and handset UI remain
release gates.
