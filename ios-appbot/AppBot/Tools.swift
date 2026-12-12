import AVFoundation
import Foundation
import UIKit

/// Tools: each answers what iOS answers (ok / the platform's own error); none adds a refusal of its own.
enum Tools {
    static var appVersion: String { (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String) ?? "0.1.0" }
    private static let speaker = Speaker()

    static let list: [[String: Any]] = [
        tool("ios_status", "App, OS and foreground state of this app.", [:], []),
        tool("ios_parity", "The iOS-versus-desktop parity table with the reason for every gap.", [:], []),
        tool("ios_speak", "Speak text with the system voice. wait=true answers when speech ends.",
             ["text": ["type": "string"], "language": ["type": "string", "description": "BCP-47, e.g. ko-KR"], "wait": ["type": "boolean"]], ["text"]),
        tool("ios_clipboard_write", "Put text on the clipboard.", ["text": ["type": "string"]], ["text"]),
        tool("ios_clipboard_read", "Read the clipboard text (iOS allows this only while this app is in the foreground).", [:], []),
        tool("ios_open_url", "Open a URL or URL scheme; answers what iOS answers.", ["url": ["type": "string"]], ["url"]),
        tool("ios_app_snapshot", "Accessibility elements of this app's own screen, one line each: Class \"label\" value [l,t,r,b].", [:], []),
    ]

    private static func tool(_ name: String, _ desc: String, _ props: [String: Any], _ required: [String]) -> [String: Any] {
        ["name": name, "description": desc, "inputSchema": ["type": "object", "properties": props, "required": required],
         "annotations": ["readOnlyHint": ["ios_status", "ios_parity", "ios_clipboard_read", "ios_app_snapshot"].contains(name)]]
    }

    /// Runs on the main thread. `done(isError, payload)`.
    static func call(_ name: String, _ args: [String: Any], _ done: @escaping (Bool, [String: Any]) -> Void) {
        switch name {
        case "ios_status":
            let state = UIApplication.shared.applicationState
            done(false, ["app": "AppBot", "version": appVersion, "os": UIDevice.current.systemVersion, "model": UIDevice.current.model,
                         "applicationState": state == .active ? "active" : state == .inactive ? "inactive" : "background"])
        case "ios_parity":
            done(false, ["rows": Parity.rows])
        case "ios_speak":
            guard let text = args["text"] as? String, !text.isEmpty else { done(true, ["error": "invalid_arguments", "message": "text is required"]); return }
            speaker.speak(text, language: args["language"] as? String, wait: (args["wait"] as? Bool) ?? false, done)
        case "ios_clipboard_write":
            guard let text = args["text"] as? String else { done(true, ["error": "invalid_arguments", "message": "text is required"]); return }
            UIPasteboard.general.string = text
            done(false, ["ok": true, "characters": text.count])
        case "ios_clipboard_read":
            let t = UIPasteboard.general.string
            done(false, ["ok": true, "hasText": t != nil, "text": t ?? "", "characters": t?.count ?? 0])
        case "ios_open_url":
            guard let s = args["url"] as? String, let url = URL(string: s) else { done(true, ["error": "invalid_arguments", "message": "a valid url is required"]); return }
            UIApplication.shared.open(url, options: [:]) { ok in done(false, ["ok": ok, "opened": ok, "note": ok ? "" : "iOS did not open this URL (no app handles the scheme, or it is not allowed)"]) }
        case "ios_app_snapshot":
            var lines: [String] = []
            var windows = 0
            for scene in UIApplication.shared.connectedScenes {
                guard let ws = scene as? UIWindowScene else { continue }
                for w in ws.windows { windows += 1; walk(w, 0, &lines) }
            }
            done(false, ["ok": true, "count": lines.count, "windows": windows, "tree": lines.joined(separator: "\n")])
        default:
            done(true, ["error": "unknown_tool", "message": "unknown tool: \(name)"])
        }
    }

    private static func walk(_ o: NSObject, _ depth: Int, _ out: inout [String]) {
        if depth > 40 || out.count > 400 { return }
        if o.isAccessibilityElement {
            let f = o.accessibilityFrame
            let label = (o.accessibilityLabel ?? "").replacingOccurrences(of: "\n", with: " ")
            let value = (o.accessibilityValue ?? "").replacingOccurrences(of: "\n", with: " ")
            out.append("\(type(of: o)) \"\(label)\" \(value) [\(Int(f.minX)),\(Int(f.minY)),\(Int(f.maxX)),\(Int(f.maxY))]")
        }
        if let list = o.accessibilityElements, !list.isEmpty {
            for x in list { if let n = x as? NSObject { walk(n, depth + 1, &out) } }
            return
        }
        let n = o.accessibilityElementCount()
        if n != NSNotFound && n > 0 {
            for i in 0..<n { if let x = o.accessibilityElement(at: i) as? NSObject { walk(x, depth + 1, &out) } }
            return
        }
        if let v = o as? UIView { for s in v.subviews { walk(s, depth + 1, &out) } }
    }
}

final class Speaker: NSObject, AVSpeechSynthesizerDelegate {
    private let synth = AVSpeechSynthesizer()
    private var pending: ((Bool, [String: Any]) -> Void)?
    private var waitForEnd = false
    private var text = ""

    override init() { super.init(); synth.delegate = self }

    func speak(_ t: String, language: String?, wait: Bool, _ done: @escaping (Bool, [String: Any]) -> Void) {
        let u = AVSpeechUtterance(string: t)
        if let lang = language {
            guard let v = AVSpeechSynthesisVoice(language: lang) else { done(true, ["error": "language_unavailable", "message": "no voice for \(lang)"]); return }
            u.voice = v
        }
        pending = done; waitForEnd = wait; text = t
        synth.speak(u)
        DispatchQueue.main.asyncAfter(deadline: .now() + (wait ? 60 : 10)) { [weak self] in
            guard let self, let p = self.pending else { return }
            self.pending = nil
            p(true, ["error": "no_speech_event", "message": "iOS reported neither the start nor the end of speech in time"])
        }
    }
    private func finish(_ event: String) {
        guard let p = pending else { return }
        pending = nil
        p(false, ["ok": true, "event": event, "characters": text.count])
    }
    func speechSynthesizer(_ s: AVSpeechSynthesizer, didStart u: AVSpeechUtterance) { if !waitForEnd { finish("started") } }
    func speechSynthesizer(_ s: AVSpeechSynthesizer, didFinish u: AVSpeechUtterance) { finish("finished") }
    func speechSynthesizer(_ s: AVSpeechSynthesizer, didCancel u: AVSpeechUtterance) { finish("cancelled") }
}
