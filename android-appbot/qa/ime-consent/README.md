# Stock-keyboard edit consent: protocol-only proof

This folder is outside Android source sets. It adds no Android UI, plugin operation, permissions,
keyboard change, data collection, or write path. `WOULD_ADMIT` is a model verdict, not a write.

## Why no remote writer now

Android 13's [Accessibility InputMethod](https://developer.android.com/reference/android/accessibilityservice/InputMethod)
supplies editor lifecycle metadata and a current input connection, but that does not necessarily
identify a specific node in another app. [EditorInfo](https://developer.android.com/reference/android/view/inputmethod/EditorInfo)
describes the input field and its own identifier; [AccessibilityNodeInfo](https://developer.android.com/reference/android/view/accessibility/AccessibilityNodeInfo)
has a separate optional unique ID and an optional view resource name. The documented contracts do
not establish a universal one-to-one mapping between the two, including virtual Compose fields
sharing one host view. A package/window match or two consecutive observations do not establish a
target. An ordinary confirmation Activity can change foreground focus; launching one and then
returning to the app is not a continuation of the original input session.

`ime_status` remains read-only. The model below cannot mint the program's trusted focus observation.
It assumes a future on-device adapter can prove node/editor identity without reading or logging text,
probably first in a controlled/cooperating test editor. The real app paths remain disabled for this
purpose without that adapter and a demonstrated local confirmation surface.

## Contract to test before any on-device pilot

1. The device owner explicitly opens the on-device review. Display exact, bounded single-line
   text and a local intelligible target identity. An authenticated remote client may propose content
   only; it cannot submit, approve, provide the focus proof, change the pending text, or toggle a
   keyboard. No identifiers or confirmation action provided by an outside client are trusted.
2. Trusted observations must identify the same app, display, window, unique editable node and
   actual editor, with connection epoch and monotonic focus/editor generation. Absent,
   ambiguous, background, password, sensitive or locked editors are ineligible.
3. Any switch, interruption, loss of focus, rebind or input restart invalidates an earlier
   prompt even if the same visible field returns. Use a trusted local tap to consent once.
   Consent consumes the pending request, expires after 12 seconds of monotonic time, and needs
   a fresh matching observation. Explicit dismissal invalidates it.
4. Prove on emulator that the approval surface neither steals focus nor can be activated by an
   MCP/accessibility action masquerading as the local user. Prove exact target binding and
   focus-change/restart handling (including race after approval) immediately before any effect.
   Never reuse a handle if focus changed. Do not send Enter, keys or editor actions; no
   clipboard or global fallback. If exact identity or commit semantics cannot be proved, stop.

The local model exercises same-app wrong field, changed editor/app/window/display, reused visible
field after a session restart, missing IDs or binding, protected/locked eligibility, expiry,
dismissal, one-time replay rejection, and exact bounded multilingual plain text. It does not
independently demonstrate either Android binding or the trusted local tap.

Run with JDK 17:

```sh
out=$(mktemp -d)
javac -encoding UTF-8 --release 17 -d "$out" android-appbot/qa/ime-consent/*.java
java -cp "$out" ConsentOracleTest
rm -rf "$out"
```
