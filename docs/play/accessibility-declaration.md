# Play AccessibilityService declaration and demo script (draft)

**Play AccessibilityService declaration (for a build that enforces these limits).** WKAppBot uses AccessibilityService to read Android-exposed UI labels, text and controls and perform a user-requested action such as tapping, scrolling or entering text through a connected MCP client. WKAppBot shows an in-app disclosure and asks the user to agree before Android Accessibility settings open. The user can stop MCP, disconnect the remote pairing, or disable AccessibilityService in Android Settings.

**30-second demo script.** 0-5s: clean launch; service is off; tap Set up accessibility. 5-13s: hold on the readable in-app disclosure before system settings; tap Not now and show no change. 13-21s: reopen; tap Agree; show Android settings opening only now and the user manually enabling WKAppBot. 21-27s: using dummy data, explicitly request one scroll and show that single action. 27-30s: turn the service off and show the disabled state.

Before submitting: the Play accessibility API policy (https://support.google.com/googleplay/android-developer/answer/10964491) forbids autonomous decision, planning and execution through this API; if the build can do that, fix the behavior or do not submit that build. Consider the isAccessibilityTool flag only if the app's primary purpose is disability support.
