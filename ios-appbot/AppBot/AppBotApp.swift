import SwiftUI
import UIKit

@main
struct AppBotApp: App {
    init() { MCPServer.shared.start() }
    var body: some Scene {
        WindowGroup { ContentView() }
    }
}

/// A UIKit label: its accessibility element exists without any assistive technology attached, so ios_app_snapshot can read it.
/// (SwiftUI builds its own accessibility tree only while an assistive technology such as VoiceOver is attached.)
struct AXLabel: UIViewRepresentable {
    let text: String
    let style: UIFont.TextStyle
    let identifier: String
    func makeUIView(context: Context) -> UILabel {
        let l = UILabel()
        l.numberOfLines = 0
        l.textAlignment = .center
        l.adjustsFontForContentSizeCategory = true
        l.font = UIFont.preferredFont(forTextStyle: style)
        l.accessibilityIdentifier = identifier
        l.setContentCompressionResistancePriority(.required, for: .vertical)
        return l
    }
    func updateUIView(_ l: UILabel, context: Context) { l.text = text }
}

struct ContentView: View {
    @State private var status = MCPServer.shared.statusLine
    var body: some View {
        VStack(spacing: 16) {
            AXLabel(text: "AppBot", style: .largeTitle, identifier: "title")
            AXLabel(text: "iPhone을 AI가 쓸 수 있게 해 주는 로컬 MCP 서버예요.", style: .body, identifier: "about")
            AXLabel(text: status, style: .footnote, identifier: "server-status")
        }
        .padding()
        .onReceive(Timer.publish(every: 1, on: .main, in: .common).autoconnect()) { _ in status = MCPServer.shared.statusLine }
    }
}
