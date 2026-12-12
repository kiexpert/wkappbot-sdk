import Foundation

/// The iOS counterpart of the Android parity table: one row per desktop wkappbot family, with the iOS tools that cover it and
/// the reason for every gap. A reason names what iOS itself does, never a rule invented by this app.
enum Parity {
    static let rows: [[String: Any]] = [
        row("a11y", "partial", ["ios_app_snapshot"],
            "iOS has no API that lets one app read or drive another app's UI. This app's own screen is readable (UIKit elements always; SwiftUI-only content only while an assistive technology such as VoiceOver is attached, because iOS builds that tree on demand). VoiceOver and Switch Control are user-side features, not an API."),
        row("file", "none", [],
            "Not built yet. iOS limits an app to its own sandbox plus files the user picks in the document picker; the iPhone prototype (ios-wkswitch) exercises that picker."),
        row("skill", "none", [], "Not built yet: the skill store and the signed core are not ported to iOS."),
        row("speak", "full", ["ios_speak"], ""),
        row("screenshot", "none", [],
            "Not built yet. This app's own screen can be rendered; other apps' screens need a ReplayKit broadcast that the user starts by hand."),
        row("clipboard", "partial", ["ios_clipboard_read", "ios_clipboard_write"],
            "iOS reads the clipboard only for the foreground app and shows a paste notice when the content came from another app."),
        row("notification", "none", [],
            "Not built yet. iOS lets an app read only its own notifications, never another app's."),
        row("app launch", "partial", ["ios_open_url"],
            "iOS opens other apps only through URL schemes and universal links; there is no list of installed apps and no arbitrary launch."),
        row("intent", "none", [], "Not built yet. The iOS counterpart is App Intents and Shortcuts, which the user enables."),
        row("settings", "none", [],
            "Not built yet. iOS lets an app open only its own page in Settings."),
        row("background", "partial", [],
            "The MCP server runs while the app is in the foreground; iOS suspends it shortly after the app leaves the screen unless a background mode applies."),
    ]
    private static func row(_ family: String, _ status: String, _ tools: [String], _ reason: String) -> [String: Any] {
        ["family": family, "status": status, "tools": tools, "reason": reason]
    }
}
